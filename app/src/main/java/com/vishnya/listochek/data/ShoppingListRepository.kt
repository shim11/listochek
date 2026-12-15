package com.vishnya.listochek.data

import com.vishnya.listochek.data.input.NoteReview
import com.vishnya.listochek.data.input.NewVoiceCorrection
import com.vishnya.listochek.data.input.conflictingPurchaseNotes
import com.vishnya.listochek.data.input.mergePurchaseNotes
import com.vishnya.listochek.data.local.VoiceCorrection
import androidx.room.withTransaction
import com.vishnya.listochek.data.catalog.AliasProblem
import com.vishnya.listochek.data.catalog.AliasValidation
import com.vishnya.listochek.data.catalog.CatalogEdits
import com.vishnya.listochek.data.catalog.CatalogSettings
import com.vishnya.listochek.data.catalog.CatalogSnapshot
import com.vishnya.listochek.data.catalog.CategoryChoice
import com.vishnya.listochek.data.input.DuplicateDecision
import com.vishnya.listochek.data.input.PurchaseAddition
import com.vishnya.listochek.data.input.exactMatch
import com.vishnya.listochek.data.input.possiblePurchaseDuplicates
import com.vishnya.listochek.data.input.mergePurchases
import com.vishnya.listochek.data.input.productPercentage
import com.vishnya.listochek.data.input.purchaseNameKey
import com.vishnya.listochek.data.local.UserAlias
import com.vishnya.listochek.data.local.UserCategory
import com.vishnya.listochek.data.local.UserProduct
import com.vishnya.listochek.data.local.ShoppingItemEntity
import com.vishnya.listochek.data.local.ShoppingListDatabase
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal sealed interface ItemWriteResult {
    data class Saved(val item: ShoppingItem) : ItemWriteResult
    data class Duplicate(val item: ShoppingItem) : ItemWriteResult
    data class Repeated(val item: ShoppingItem, val wasPurchased: Boolean) : ItemWriteResult
    data class InvalidAlias(val name: String, val problem: AliasProblem) : ItemWriteResult
    data object Missing : ItemWriteResult
}

internal data class DeletedShoppingItem(val row: ShoppingItemEntity, val existingNamesakes: Set<String>) {
    val item: ShoppingItem get() = row.toItem()
}

internal data class CatalogDeletion(
    val productId: String,
    val name: String,
    val hasActive: Boolean,
    val hasPurchased: Boolean,
)

internal sealed interface NewSheetResult {
    data class ConfirmationRequired(val activeCount: Int) : NewSheetResult
    data class Cleared(val deleted: List<DeletedShoppingItem>) : NewSheetResult
}

internal data class RestoreItemsResult(val restoredCount: Int, val firstDuplicate: ShoppingItem?)

internal class ShoppingListRepository(
    private val database: ShoppingListDatabase,
    private val settings: CatalogSettings = CatalogSettings(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val dao = database.shoppingItemDao()
    private val catalogDao = database.userCatalogDao()
    private val corrections = database.voiceCorrectionDao()

    fun observeVoiceCorrections(): Flow<List<VoiceCorrection>> = corrections.observeAll()

    suspend fun deleteVoiceCorrection(entry: VoiceCorrection) =
        corrections.delete(entry.language, entry.spellingKey, entry.revision)
    private val initialization = Mutex()
    private var initialized = false

    fun observeItems(): Flow<List<ShoppingItem>> = flow {
        initialize()
        emitAll(dao.observeAll().map { rows -> rows.map(ShoppingItemEntity::toItem) })
    }

    fun observeCatalog(): Flow<CatalogSnapshot> = flow {
        initialize()
        val updates = database.invalidationTracker.createFlow(
            "user_products", "user_categories", "user_aliases", "product_preferences",
        )
        emitAll(updates.map { database.withTransaction { catalog() } })
    }.flowOn(Dispatchers.IO)

    private suspend fun catalog() = CatalogSnapshot(
        database.builtinCatalog.value, settings, catalogDao.products(), catalogDao.categories(),
        catalogDao.aliases(), catalogDao.preferences(),
    )

    private suspend fun initialize() = initialization.withLock {
        if (initialized) return@withLock
        database.withTransaction {
            val unlinked = dao.unlinkedItems()
            if (unlinked.isEmpty()) return@withTransaction
            val catalog = catalog()
            val customIds = mutableMapOf<String, String>()
            val seededNames = mutableSetOf<String>()
            // Обрабатываем только строки без связи. Пользовательский каталог и все ссылки
            // записываются одной транзакцией, поэтому после сбоя можно безопасно повторить работу.
            for (row in unlinked) {
                val key = itemNameKey(row.displayName)
                val id = catalog.resolve(row.displayName) ?: customIds.getOrPut(key) { newProduct(row.displayName) }
                val preference = catalog.preference(id)
                if (preference.preferredName == null && seededNames.add(id)) {
                    catalogDao.save(preference.copy(preferredName = row.displayName))
                }
                dao.update(row.copy(nameKey = key, productId = id, categoryId = catalog.categoryId(id)))
            }
        }
        initialized = true
    }

    suspend fun addItem(displayName: String, suggestedId: String? = null): ItemWriteResult {
        val name = cleanItemName(displayName)
        require(name.isNotEmpty())
        val result = addPurchases(listOf(PurchaseAddition(name, suggestedId, explicitName = suggestedId == null)),
            keepSuggestionLabel = true, reviewPotential = false)
        val change = (result as? PurchaseGroupResult.Saved)?.changes?.singleOrNull() ?: return ItemWriteResult.Missing
        return if (change.before == null) ItemWriteResult.Saved(change.after.toItem())
        else ItemWriteResult.Repeated(change.after.toItem(), change.before.isPurchased)
    }

    suspend fun addPurchases(
        additions: List<PurchaseAddition>,
        keepSuggestionLabel: Boolean = false,
        reviewPotential: Boolean = true,
    ): PurchaseGroupResult {
        require(additions.isNotEmpty())
        initialize()
        return try {
            database.withTransaction {
                val catalog = catalog()
                val merged = linkedMapOf<String, PurchaseAddition>()
                val aliases = mutableMapOf<String, MutableList<String>>()
                val voiceRequests = mutableMapOf<String, MutableList<NewVoiceCorrection>>()
                for ((index, addition) in additions.withIndex()) {
                    val name = cleanItemName(addition.name)
                    require(name.isNotEmpty())
                    val selected = addition.productId?.takeIf(catalog::containsProduct)
                    val owners = catalog.inputOwners(name)
                    val learned = addition.appliedCorrection
                    if (learned != null && (catalog.inputOwners(learned.spelling).isNotEmpty() ||
                            corrections.get(learned.language, learned.spellingKey) != learned)) {
                        throw PurchaseConflict(PurchaseGroupResult.Conflict(learned.spelling))
                    }
                    if (!keepSuggestionLabel &&
                        (addition.productId != null && selected == null ||
                            addition.useOwnName && owners.size == 1 ||
                            selected == null && owners.size > 1)) {
                        throw PurchaseConflict(PurchaseGroupResult.Conflict(name))
                    }
                    val product = if (addition.useOwnName) null else selected ?: catalog.resolve(name)
                    val normalized = addition.copy(name = name, productId = product,
                        previewIndex = addition.previewIndex.takeIf { it >= 0 } ?: index)
                    val key = merged.entries.firstOrNull { (_, existing) ->
                        normalized.exactMatch(existing.productId, existing.name)
                    }?.key ?: purchaseNameKey(name)
                    merged[key] = merged[key]?.let { mergePurchases(it, normalized) } ?: normalized
                    addition.alias?.let { aliases.getOrPut(key) { mutableListOf() }.add(it) }
                    addition.voiceCorrection?.let { voiceRequests.getOrPut(key) { mutableListOf() }.add(it) }
                }
                val oldPreferences = catalogDao.preferences().associateBy { it.productId }
                val originalRows = dao.itemsToClear(purchasedOnly = false)
                val candidates = if (reviewPotential) {
                    possiblePurchaseDuplicates(merged.values.toList(), originalRows.map(ShoppingItemEntity::toItem))
                } else emptyMap()
                val assigned = mutableSetOf<Pair<String?, Int?>>()
                val needsReview = merged.values.any { addition ->
                    val options = candidates[addition.previewIndex].orEmpty()
                    when (val decision = addition.duplicateDecision) {
                        null -> options.isNotEmpty()
                        DuplicateDecision.Separate -> false
                        is DuplicateDecision.Merge -> decision.target !in options ||
                            !assigned.add(decision.target.existingId to decision.target.draftIndex)
                    }
                }
                if (needsReview) return@withTransaction PurchaseGroupResult.DuplicateReview(candidates)

                val planned = planPurchases(merged, originalRows)
                    ?: return@withTransaction PurchaseGroupResult.DuplicateReview(candidates)
                val firstActive = originalRows.firstOrNull { !it.isPurchased }
                val now = clock()
                var sortKey = (dao.firstSortKey() ?: 0L) - planned.size
                val reservedNames = merged.values.groupBy { itemNameKey(it.name) }
                val stagedAliases = mutableMapOf<String, String>()
                val changes = mutableListOf<PurchaseChange>()
                val voiceChanges = linkedMapOf<Pair<String, String>, VoiceCorrectionChange>()
                for (purchase in planned) {
                    val (key, addition, replacement) = purchase
                    val nameKey = itemNameKey(addition.name)
                    val selected = addition.productId
                    val label = when {
                        keepSuggestionLabel -> catalog.preferredUserName(selected) ?: addition.name
                        addition.explicitName -> addition.name
                        addition.voiceLabel != null -> addition.voiceLabel
                        else -> selected?.let { catalog.inputLabel(it, addition.name) } ?: addition.name
                    }
                    val labeledAddition = addition.copy(name = label)
                    val labelKey = itemNameKey(label)
                    val duplicate = replacement ?: if (addition.useOwnName && catalog.inputOwners(addition.name).size > 1) {
                        null
                    } else {
                        (dao.matchingItems(selected, nameKey) + if (labelKey != nameKey) {
                            dao.matchingItems(selected, labelKey)
                        } else emptyList()).firstOrNull { row ->
                            addition.exactMatch(row.productId, row.displayName) ||
                                labeledAddition.exactMatch(row.productId, row.displayName)
                        } ?: originalRows.filter {
                            addition.exactMatch(it.productId, it.displayName) ||
                                labeledAddition.exactMatch(it.productId, it.displayName)
                        }.minByOrNull { it.isPurchased }
                    }
                    val noteCheck = NoteReview(duplicate?.note, addition.note)
                    if (conflictingPurchaseNotes(noteCheck.existing, noteCheck.incoming) &&
                        addition.reviewedNote != noteCheck) {
                        throw PurchaseConflict(PurchaseGroupResult.NoteConflict(addition.previewIndex, noteCheck))
                    }
                    val nextNote = if (addition.note == null) duplicate?.note else mergePurchaseNotes(duplicate?.note, addition.note)
                    val created = if (selected == null && (duplicate?.productId == null || replacement != null)) {
                        UserProduct("user:${UUID.randomUUID()}", addition.name).also { catalogDao.insert(it) }
                    } else null
                    val productId = duplicate?.productId?.takeUnless { replacement != null } ?: selected ?: requireNotNull(created).id
                    val insertedAliases = mutableListOf<UserAlias>()
                    for (alias in aliases[key].orEmpty().distinctBy(::itemNameKey)) {
                        val aliasKey = itemNameKey(alias)
                        if (reservedNames[aliasKey].orEmpty().any { it.productId != productId } ||
                            stagedAliases[aliasKey]?.let { it != productId } == true) {
                            throw PurchaseConflict(PurchaseGroupResult.Conflict(alias, AliasProblem.CONFLICT))
                        }
                        when (val validation = catalog.validateAlias(alias, label, productId, emptySet(), emptySet())) {
                            AliasValidation.Existing -> Unit
                            is AliasValidation.Invalid ->
                                throw PurchaseConflict(PurchaseGroupResult.Conflict(alias, validation.problem))
                            AliasValidation.New -> {
                                val entry = UserAlias(aliasKey, productId, cleanItemName(alias))
                                catalogDao.insert(entry)
                                insertedAliases += entry
                                stagedAliases[aliasKey] = productId
                            }
                        }
                    }
                    for (request in voiceRequests[key].orEmpty().distinct()) {
                        if (request.productId != productId || !catalog.containsProduct(productId)) continue
                        val spelling = cleanItemName(request.spelling)
                        val spellingKey = itemNameKey(spelling)
                        if (catalog.inputOwners(spelling).isNotEmpty() || spellingKey in reservedNames) {
                            throw PurchaseConflict(PurchaseGroupResult.Conflict(spelling))
                        }
                        val lookup = request.language to spellingKey
                        val staged = voiceChanges[lookup]
                        if (staged != null && staged.after.productId != productId) {
                            throw PurchaseConflict(PurchaseGroupResult.Conflict(spelling))
                        }
                        val previous = if (staged != null) staged.before else corrections.get(request.language, spellingKey)
                        val entry = VoiceCorrection(request.language, spellingKey, spelling, productId,
                            now, UUID.randomUUID().toString())
                        corrections.save(entry)
                        voiceChanges[lookup] = VoiceCorrectionChange(previous, entry)
                    }
                    val placement = if (planned.size == 1 && duplicate != null &&
                        (firstActive == null || firstActive.id == duplicate.id)) duplicate.sortKey else sortKey
                    sortKey++
                    val nextQuantity = addition.quantity ?: duplicate?.quantity
                    val nextUnit = if (addition.quantity == null) duplicate?.unit
                        else addition.unit ?: duplicate?.unit ?: "шт.".takeIf { addition.quantity.all(Char::isDigit) }
                    val row = if (duplicate == null) {
                        ShoppingItemEntity(
                            id = UUID.randomUUID().toString(), displayName = label, nameKey = labelKey,
                            quantity = nextQuantity, unit = nextUnit, note = nextNote, isPurchased = false,
                            sortKey = placement, createdAt = now, updatedAt = now, productId = productId,
                            categoryId = catalog.categoryId(productId),
                        ).also { dao.insert(it) }
                    } else {
                        duplicate.copy(
                            isPurchased = false, sortKey = placement, quantity = nextQuantity, unit = nextUnit, note = nextNote,
                            displayName = if (replacement == null) duplicate.displayName else label,
                            nameKey = if (replacement == null) duplicate.nameKey else labelKey,
                            productId = productId,
                            updatedAt = if (replacement != null || duplicate.isPurchased || duplicate.quantity != nextQuantity ||
                                duplicate.unit != nextUnit || duplicate.note != nextNote) now else duplicate.updatedAt,
                        ).also { if (it != duplicate) dao.update(it) }
                    }
                    val previous = oldPreferences[productId]
                    val preference = if (replacement == null && (duplicate == null || duplicate.isPurchased)) {
                        recordAddition(catalog, productId, label.takeIf { addition.explicitName }, now)
                    } else previous
                    val peers = if (duplicate != null) originalRows.filter { it.sortKey == duplicate.sortKey }
                        .map { it.id }.toSet() else emptySet()
                    changes += PurchaseChange(duplicate, row, created, previous, preference, insertedAliases, peers)
                }
                PurchaseGroupResult.Saved(changes, voiceChanges.values.toList())
            }
        } catch (conflict: PurchaseConflict) {
            conflict.result
        }
    }

    private data class PlannedPurchase(
        val key: String,
        val addition: PurchaseAddition,
        val replacement: ShoppingItemEntity? = null,
    )

    private fun planPurchases(
        merged: Map<String, PurchaseAddition>, originalRows: List<ShoppingItemEntity>,
    ): List<PlannedPurchase>? {
        val entries = merged.values.associateBy { it.previewIndex }
        val overrides = mutableMapOf<Int, PlannedPurchase>()
        val used = mutableSetOf<Int>()
        for ((key, addition) in merged) {
            val target = (addition.duplicateDecision as? DuplicateDecision.Merge)?.target ?: continue
            val existing = target.existingId?.let { id -> originalRows.firstOrNull { it.id == id } }
            val sibling = when {
                target.draftIndex != null -> entries[target.draftIndex] ?: return null
                existing != null -> entries.values.firstOrNull { other ->
                    other !== addition && other.exactMatch(existing.productId, existing.displayName)
                }
                else -> return null
            }
            if (!used.add(addition.previewIndex) || sibling != null && !used.add(sibling.previewIndex)) return null
            val order = minOf(addition.previewIndex, sibling?.previewIndex ?: addition.previewIndex)
            val inherited = sibling?.let { mergePurchases(it, addition) }
            val mergedAmount = addition.copy(quantity = inherited?.quantity ?: addition.quantity,
                unit = inherited?.unit ?: addition.unit, note = inherited?.note ?: addition.note)
            val preferred = if (productPercentage(addition.name) != null) addition
                else sibling ?: existing?.let { PurchaseAddition(it.displayName, it.productId, explicitName = true) }
                ?: return null
            val incoming = mergedAmount.copy(name = preferred.name, productId = preferred.productId,
                explicitName = preferred.explicitName, voiceLabel = preferred.voiceLabel)
            overrides[order] = PlannedPurchase(key, incoming, existing)
        }
        return merged.mapNotNull { (key, addition) ->
            overrides[addition.previewIndex] ?: PlannedPurchase(key, addition).takeUnless { addition.previewIndex in used }
        }
    }

    suspend fun undoPurchases(saved: PurchaseGroupResult.Saved): PurchaseUndoResult = database.withTransaction {
        val currentRows = dao.itemsToClear(purchasedOnly = false)
        val rowsById = currentRows.associateBy { it.id }
        val eligible = saved.changes.filter { rowsById[it.after.id] == it.after }.toMutableList()
        // Оставляем более поздние перестановки и правки на месте, включая занятые ими старые ключи.
        do {
            val movingIds = eligible.map { it.after.id }.toSet()
            val changed = eligible.removeAll { change ->
                val before = change.before ?: return@removeAll false
                before.sortKey != change.after.sortKey && currentRows.any { row ->
                    row.sortKey == before.sortKey && row.id !in movingIds && row.id !in change.originalSortPeers
                }
            }
        } while (changed)

        for (change in eligible) {
            val before = change.before
            if (before == null) dao.delete(change.after.id)
            else if (before != change.after) dao.update(before)
        }

        var catalogConflicts = 0
        val preferences = catalogDao.preferences().associateBy { it.productId }
        val aliases = catalogDao.aliases().associateBy { it.nameKey }
        for (change in saved.changes) {
            val id = requireNotNull(change.after.productId)
            val previous = change.beforePreference
            val current = preferences[id]
            val created = change.newProduct
            val catalogChanged = previous != change.afterPreference || created != null || change.aliases.isNotEmpty()
            if (!catalogChanged) continue
            val unchanged = change in eligible && current == change.afterPreference &&
                change.aliases.all { aliases[it.nameKey] == it } &&
                (created == null || catalogDao.findProduct(id) == created &&
                    dao.itemsForProduct(id).isEmpty() && !corrections.hasForProduct(id) && aliases.values.none { it.productId == id && it !in change.aliases })
            if (!unchanged) {
                catalogConflicts++
                continue
            }
            for (alias in change.aliases) catalogDao.deleteAlias(id, alias.nameKey)
            if (previous != change.afterPreference) {
                if (previous == null) catalogDao.deletePreference(id) else catalogDao.save(previous)
            }
            if (created != null) {
                corrections.deleteForProduct(id)
                catalogDao.deleteProduct(id)
            }
        }
        for ((before, after) in saved.corrections) {
            if (corrections.get(after.language, after.spellingKey) != after) {
                catalogConflicts++
                continue
            }
            if (before != null && (catalogDao.findProduct(before.productId) != null ||
                    database.builtinCatalog.value.products.any { it.id == before.productId })) {
                corrections.save(before)
            } else corrections.delete(after.language, after.spellingKey, after.revision)
        }
        PurchaseUndoResult(saved.changes.size - eligible.size, catalogConflicts)
    }

    suspend fun editItem(
        id: String,
        displayName: String,
        quantity: String,
        unit: String,
        note: String,
        edits: CatalogEdits = CatalogEdits(),
    ): ItemWriteResult {
        val name = cleanItemName(displayName)
        require(name.isNotEmpty())
        val key = itemNameKey(name)
        initialize()
        return database.withTransaction {
            val current = dao.findById(id) ?: return@withTransaction ItemWriteResult.Missing
            val catalog = catalog()
            val sameName = key == current.nameKey
            val existingId = if (sameName) current.productId else catalog.resolve(name)
            // Если к товару привязано голосовое исправление, сохраняем его владельца при смене имени.
            val rename = !sameName && existingId == null && current.productId?.let {
                catalog.isUserProduct(it) && corrections.hasForProduct(it)
            } == true
            val resolvedId = if (rename) current.productId else existingId
            val sameProduct = resolvedId != null && resolvedId == current.productId
            // Разрешаем менять детали у сохранённых миграцией строк с одинаковой идентичностью.
            if (rename || !sameProduct && !sameName) {
                dao.matchingItems(existingId, key).firstOrNull { it.id != id }?.let {
                    return@withTransaction ItemWriteResult.Duplicate(it.toItem())
                }
            }
            val promotion = if (sameProduct && !sameName) catalog.aliasPromotion(resolvedId, name) else null
            val removedAliases = if (promotion == null) edits.removedAliases
                else edits.removedAliases + promotion.promotedKey - promotion.previousKey
            val stagedKeys = mutableSetOf<String>()
            val aliases = mutableListOf<String>()
            for (rawAlias in edits.addedAliases + listOfNotNull(promotion?.previousName)) {
                val alias = cleanItemName(rawAlias)
                if (alias.isEmpty()) continue
                when (val validation = catalog.validateAlias(alias, name, resolvedId, removedAliases, stagedKeys, promotion)) {
                    AliasValidation.Existing -> Unit
                    AliasValidation.New -> {
                        aliases.add(alias)
                        stagedKeys.add(itemNameKey(alias))
                    }
                    is AliasValidation.Invalid -> return@withTransaction ItemWriteResult.InvalidAlias(alias, validation.problem)
                }
            }
            val productId = resolvedId ?: newProduct(name)
            val categoryId = when (val choice = edits.category) {
                is CategoryChoice.Existing -> requireNotNull(catalog.category(choice.id)).id
                is CategoryChoice.New -> {
                    val label = cleanItemName(choice.name)
                    require(label.isNotEmpty())
                    catalog.categoryWithName(label)?.id ?: newCategory(label)
                }
                null -> if (sameProduct) current.categoryId else catalog.categoryId(productId)
            }
            for (aliasKey in removedAliases) catalogDao.deleteAlias(productId, aliasKey)
            if (rename || promotion != null) catalogDao.renameProduct(productId, name)
            if (promotion != null && catalog.aliases(productId).none {
                    it.userDefined && itemNameKey(it.name) == promotion.previousKey
                }) {
                catalogDao.insert(UserAlias(promotion.previousKey, productId, promotion.previousName))
            }
            for (alias in aliases) catalogDao.insert(UserAlias(itemNameKey(alias), productId, alias))
            val preference = catalog.preference(productId)
            val changedPreference = preference.copy(
                preferredName = if (name != current.displayName) name else preference.preferredName,
                categoryId = categoryId.takeIf { edits.category != null } ?: preference.categoryId,
            )
            if (changedPreference != preference) catalogDao.save(changedPreference)
            val edited = current.copy(
                displayName = name,
                nameKey = key,
                quantity = quantity.trim().ifEmpty { null },
                unit = unit.trim().ifEmpty { null },
                note = note.trim().ifEmpty { null },
                updatedAt = clock(),
                productId = productId,
                categoryId = categoryId,
            )
            dao.update(edited)
            ItemWriteResult.Saved(edited.toItem())
        }
    }

    private suspend fun newProduct(name: String): String {
        val id = "user:${UUID.randomUUID()}"
        catalogDao.insert(UserProduct(id, name))
        return id
    }

    private suspend fun newCategory(name: String): String {
        val id = "user:${UUID.randomUUID()}"
        catalogDao.insert(UserCategory(id, name, itemNameKey(name)))
        return id
    }

    private suspend fun recordAddition(catalog: CatalogSnapshot, productId: String, chosenName: String?, now: Long) =
        catalog.preference(productId).let { preference ->
            preference.copy(preferredName = preference.preferredName ?: chosenName,
                additions = preference.additions + 1, lastAddedAt = now)
                .also { catalogDao.save(it) }
        }

    suspend fun setPurchased(id: String, purchased: Boolean): Boolean {
        initialize()
        return dao.setPurchased(id, purchased, clock()) != 0
    }

    suspend fun deleteItem(id: String): DeletedShoppingItem? = database.withTransaction {
        val current = dao.findById(id) ?: return@withTransaction null
        dao.delete(id)
        captureDeletion(current)
    }

    suspend fun catalogDeletion(productId: String): CatalogDeletion? {
        initialize()
        return database.withTransaction {
            val product = catalogDao.findProduct(productId) ?: return@withTransaction null
            val name = catalog().preferredUserName(productId) ?: product.name
            val linked = dao.itemsForProduct(productId)
            CatalogDeletion(productId, name, linked.any { !it.isPurchased }, linked.any { it.isPurchased })
        }
    }

    suspend fun deleteCatalogProduct(productId: String): Boolean {
        initialize()
        return database.withTransaction {
            if (catalogDao.findProduct(productId) == null) return@withTransaction false
            dao.deleteForProduct(productId)
            catalogDao.deleteAliases(productId)
            corrections.deleteForProduct(productId)
            catalogDao.deletePreference(productId)
            catalogDao.deleteProduct(productId)
            true
        }
    }

    suspend fun clearPurchased(): List<DeletedShoppingItem> {
        initialize()
        return database.withTransaction {
            val rows = dao.itemsToClear(purchasedOnly = true)
            if (rows.isEmpty()) return@withTransaction emptyList()
            dao.clearItems(purchasedOnly = true)
            rows.map { captureDeletion(it) }
        }
    }

    suspend fun startNewSheet(confirmedActiveCount: Int? = null): NewSheetResult {
        initialize()
        return database.withTransaction {
            val rows = dao.itemsToClear(purchasedOnly = false)
            val activeCount = rows.count { !it.isPurchased }
            if (activeCount > 0 && activeCount != confirmedActiveCount) {
                return@withTransaction NewSheetResult.ConfirmationRequired(activeCount)
            }
            if (rows.isNotEmpty()) dao.clearItems(purchasedOnly = false)
            NewSheetResult.Cleared(rows.map { DeletedShoppingItem(it, emptySet()) })
        }
    }

    private suspend fun captureDeletion(row: ShoppingItemEntity) = DeletedShoppingItem(
        row,
        dao.matchingItems(row.productId, row.nameKey).map { it.id }.toSet(),
    )

    suspend fun restoreItem(deleted: DeletedShoppingItem): ItemWriteResult {
        val result = restoreItems(listOf(deleted))
        return when {
            result.restoredCount != 0 -> ItemWriteResult.Saved(deleted.item)
            result.firstDuplicate != null -> ItemWriteResult.Duplicate(result.firstDuplicate)
            else -> ItemWriteResult.Missing
        }
    }

    suspend fun restoreItems(deleted: List<DeletedShoppingItem>): RestoreItemsResult = database.withTransaction {
        var firstDuplicate: ShoppingItem? = null
        // Проверяем конфликты до вставки, чтобы сохранить дубли, уже существовавшие в старой базе.
        val eligible = deleted.mapNotNull { (row, existingNamesakes) ->
            val productId = row.productId
            if (productId != null && productId.startsWith("user:") && catalogDao.findProduct(productId) == null) {
                return@mapNotNull null
            }
            val duplicate = dao.findById(row.id)
                ?: dao.matchingItems(productId, row.nameKey).firstOrNull { it.id !in existingNamesakes }
            if (duplicate == null) row else {
                if (firstDuplicate == null) firstDuplicate = duplicate.toItem()
                null
            }
        }
        // Сохраняем позиции снимка. При коллизии освобождаем ключ, сохраняя порядок остальных строк.
        for ((sortKey, rows) in eligible.groupBy { it.sortKey }.toSortedMap()) {
            if (dao.hasSortKey(sortKey)) dao.shiftSortKeys(sortKey)
            for (row in rows) dao.insert(row)
        }
        RestoreItemsResult(eligible.size, firstDuplicate)
    }

    suspend fun moveItem(id: String, targetId: String): Boolean = database.withTransaction {
        val active = dao.activeItems()
        val from = active.indexOfFirst { it.id == id }
        val to = active.indexOfFirst { it.id == targetId }
        if (from < 0 || to < 0 || from == to) return@withTransaction false

        // Меняем порядок только среди активных строк. Купленные сохраняют свои позиции.
        val reordered = active.toMutableList()
        reordered.add(to, reordered.removeAt(from))
        for (index in minOf(from, to)..maxOf(from, to)) {
            dao.setSortKey(reordered[index].id, active[index].sortKey)
        }
        true
    }
}

internal fun ShoppingItemEntity.toItem() = ShoppingItem(
    id, displayName, quantity, unit, note, isPurchased, sortKey, createdAt, updatedAt, productId, categoryId,
)
