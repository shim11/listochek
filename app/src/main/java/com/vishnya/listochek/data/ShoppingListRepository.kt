package com.vishnya.listochek.data

import com.vishnya.listochek.data.input.NoteReview
import com.vishnya.listochek.data.input.SetIngredientSource
import com.vishnya.listochek.data.input.NewVoiceCorrection
import com.vishnya.listochek.data.input.conflictingPurchaseNotes
import com.vishnya.listochek.data.input.mergePurchaseNotes
import com.vishnya.listochek.data.local.VoiceCorrection
import com.vishnya.listochek.data.local.ProductSet
import com.vishnya.listochek.data.local.ProductSetAlias
import com.vishnya.listochek.data.local.ProductSetItem
import com.vishnya.listochek.data.local.ProductSetTemplate
import androidx.room.withTransaction
import com.vishnya.listochek.data.sync.capture
import com.vishnya.listochek.data.sync.enqueueSet
import com.vishnya.listochek.data.sync.withPreviousName
import com.vishnya.listochek.data.sync.overlay
import com.vishnya.listochek.data.sync.setChange
import com.vishnya.listochek.data.sync.encode
import com.vishnya.listochek.data.sync.addedId
import com.vishnya.listochek.data.sync.operation
import com.vishnya.listochek.data.sync.pending
import org.json.JSONArray
import org.json.JSONObject
import com.vishnya.listochek.data.catalog.AliasProblem
import com.vishnya.listochek.data.catalog.AliasValidation
import com.vishnya.listochek.data.catalog.CatalogEdits
import com.vishnya.listochek.data.catalog.CatalogSettings
import com.vishnya.listochek.data.catalog.CatalogSnapshot
import com.vishnya.listochek.data.catalog.CategoryChoice
import com.vishnya.listochek.data.input.DuplicateDecision
import com.vishnya.listochek.data.input.PurchaseAddition
import com.vishnya.listochek.data.input.exactMatch
import com.vishnya.listochek.data.input.existingSetPurchase
import com.vishnya.listochek.data.input.possiblePurchaseDuplicates
import com.vishnya.listochek.data.input.mergePurchases
import com.vishnya.listochek.data.input.productPercentage
import com.vishnya.listochek.data.input.purchaseNameKey
import com.vishnya.listochek.data.local.UserAlias
import com.vishnya.listochek.data.sync.CatalogChanges
import com.vishnya.listochek.data.sync.withPendingRenames
import com.vishnya.listochek.data.sync.currentName
import com.vishnya.listochek.data.sync.refreshListNames
import com.vishnya.listochek.data.sync.isCatalog
import com.vishnya.listochek.data.local.UserCategory
import com.vishnya.listochek.data.local.UserProduct
import com.vishnya.listochek.data.local.PurchaseHistoryEntity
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

internal class FamilyListFull : Exception()

internal sealed interface ItemWriteResult {
    data class Saved(val item: ShoppingItem, val renameRejected: Boolean = false) : ItemWriteResult
    data class Duplicate(val item: ShoppingItem) : ItemWriteResult
    data class Repeated(val item: ShoppingItem, val wasPurchased: Boolean) : ItemWriteResult
    data class InvalidAlias(val name: String, val problem: AliasProblem) : ItemWriteResult
    data object Missing : ItemWriteResult
}

internal data class Deletion(val client: String, val operation: String, val rejectedAdd: Boolean = false)
internal data class DeletedShoppingItem(
    val row: ShoppingItemEntity,
    val existingNamesakes: Set<String>,
    val deletion: Deletion? = null,
) {
    val item: ShoppingItem get() = row.toItem()
}

internal data class CatalogDeletion(
    val productId: String,
    val name: String,
    val hasActive: Boolean,
    val hasPurchased: Boolean,
    val affectedSets: List<String> = emptyList(),
    val family: Boolean = false,
    val sharedSets: Boolean = false,
) {
    val canDelete get() = affectedSets.isEmpty() && (!family || sharedSets && !hasActive && !hasPurchased)
}

internal data class SheetSelection(
    val client: String,
    val revision: Long,
    val rows: List<ShoppingItemEntity>,
)

internal sealed interface NewSheetResult {
    data class ConfirmationRequired(val activeCount: Int, val selection: SheetSelection? = null) : NewSheetResult
    data class Cleared(val deleted: List<DeletedShoppingItem>, val skipped: Int = 0) : NewSheetResult
}

internal data class RestoreItemsResult(val restoredCount: Int, val firstDuplicate: ShoppingItem?)

internal class ShoppingListRepository(
    internal val database: ShoppingListDatabase,
    private val settings: CatalogSettings = CatalogSettings(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    internal var coordinator: com.vishnya.listochek.data.sync.SyncCoordinator? = null
    private val dao = database.shoppingItemDao()
    private val catalogDao = database.userCatalogDao()
    private val corrections = database.voiceCorrectionDao()
    private val sets = database.productSetDao()
    val history = database.purchaseHistoryDao()

    fun observeProductSets(): Flow<List<ProductSetTemplate>> = sets.observeAll()

    fun setNotice() = database.syncStore().observeProfile().map { it?.setsImported == true && it.setNotice }

    suspend fun consumeSetNotice() = database.syncStore().consumeSetNotice() == 1

    suspend fun deleteProductSet(id: String) = changeItems(trackSets = true) {
        corrections.deleteForSet(id)
        sets.delete(id)
    }

    suspend fun saveProductSet(draft: ProductSetDraft, original: ProductSetDraft? = null): ProductSetSaveResult {
        val name = cleanItemName(draft.name)
        val labels = listOf(name) + draft.aliases.map(::cleanItemName).filter(String::isNotEmpty)
        if (name.isEmpty() || draft.ingredients.isEmpty() || draft.ingredients.any { !it.row.valid }) {
            return ProductSetSaveResult.Invalid
        }
        initialize()
        return try {
            changeItems(trackSets = true) {
                val templates = sets.all()
                val previous = templates.find { it.set.id == draft.id }
                val family = database.syncStore().profile()?.let { it.setCursor >= 0 } == true
                if (draft.id != null && previous == null) return@changeItems ProductSetSaveResult.Deleted
                val baseline = original?.takeIf { family && it.id == draft.id && previous != null }
                val originalItems = baseline?.ingredients.orEmpty().associateBy { it.id }
                if (draft.ingredients.any { it.id in originalItems && previous?.items?.none { old -> old.id == it.id } == true })
                    return@changeItems ProductSetSaveResult.Deleted
                val others = templates.filter { it.set.id != draft.id }
                val occupied = mutableSetOf<String>()
                if (family) {
                    if (baseline?.name != draft.name && others.any { it.set.nameKey == itemNameKey(name) })
                        return@changeItems ProductSetSaveResult.NameConflict(name)
                } else {
                    for (other in others) {
                        occupied += other.set.nameKey
                        occupied += other.aliases.map(ProductSetAlias::nameKey)
                    }
                }
                val promoted = previous?.aliases?.find { it.nameKey == itemNameKey(name) }
                val checked = if (promoted == null) labels else labels.filterIndexed { index, label ->
                    index == 0 || itemNameKey(label) != promoted.nameKey
                }
                checked.firstOrNull { !occupied.add(itemNameKey(it)) }?.let {
                    return@changeItems ProductSetSaveResult.NameConflict(it)
                }
                val catalog = catalog()
                val id = draft.id ?: UUID.randomUUID().toString()
                val now = clock()
                val newProducts = mutableMapOf<String, String>()
                val newCategories = mutableMapOf<String, String>()
                val stagedAliases = mutableMapOf<String, String>()
                val items = draft.ingredients.mapIndexed { index, (row, category, ingredientId) ->
                    val addition = row.toAddition()
                    val label = cleanItemName(addition.name)
                    val key = itemNameKey(label)
                    val productId = if (addition.productId != null) {
                        val canonical = database.syncStore().redirect(addition.productId) ?: addition.productId
                        canonical.takeIf(catalog::containsProduct)
                    } else if (addition.useOwnName) null else catalog.resolve(label)
                    if (addition.productId != null && productId == null) {
                        throw PurchaseConflict(PurchaseGroupResult.Conflict(label, unavailable = true))
                    }
                    val selected = productId ?: newProducts.getOrPut(key) { newProduct(label) }
                    if (category != null) {
                        val categoryId = when (category) {
                            is CategoryChoice.Existing -> requireNotNull(catalog.category(category.id)).id
                            is CategoryChoice.New -> catalog.categoryWithName(category.name)?.id
                                ?: newCategories.getOrPut(itemNameKey(category.name)) { newCategory(category.name) }
                        }
                        catalogDao.save(catalog.preference(selected).copy(categoryId = categoryId))
                    }
                    addition.alias?.let { alias ->
                        val aliasKey = itemNameKey(alias)
                        val staged = stagedAliases[aliasKey] ?: newProducts[aliasKey]
                        if (staged != null && staged != selected) {
                            throw PurchaseConflict(PurchaseGroupResult.Conflict(alias))
                        }
                        if (staged == null) when (
                            catalog.validateAlias(alias, label, selected, emptySet(), emptySet())
                        ) {
                            AliasValidation.Existing -> Unit
                            is AliasValidation.Invalid -> throw PurchaseConflict(PurchaseGroupResult.Conflict(alias))
                            AliasValidation.New -> {
                                catalogDao.insert(UserAlias(aliasKey, selected, cleanItemName(alias)))
                                stagedAliases[aliasKey] = selected
                            }
                        }
                    }
                    addition.voiceCorrection?.let { request ->
                        val spellingKey = itemNameKey(request.spelling)
                        val existing = corrections.get(request.language, spellingKey)
                        if (catalog.inputOwners(request.spelling).isNotEmpty() ||
                            templates.any { it.set.nameKey == spellingKey || it.aliases.any { alias -> alias.nameKey == spellingKey } } ||
                            labels.any { itemNameKey(it) == spellingKey } ||
                            existing != null && (existing.isSet || existing.productId != selected)) {
                            throw PurchaseConflict(PurchaseGroupResult.CorrectionConflict(request.spelling))
                        }
                        corrections.save(VoiceCorrection(request.language, spellingKey, cleanItemName(request.spelling),
                            selected, now, UUID.randomUUID().toString()))
                    }
                    val existing = previous?.items?.find { it.id == ingredientId }
                    val old = originalItems[ingredientId]?.row?.toAddition()
                    val replace = family && existing != null && existing.productId != selected
                    val itemId = if (replace) UUID.randomUUID().toString() else ingredientId
                    val item = ProductSetItem(itemId, id, selected, label, addition.quantity, addition.unit, addition.note, index)
                    if (existing == null || old == null || replace) item else item.copy(
                        name = if (old.name == addition.name) existing.name else label,
                        quantity = if (old.quantity == addition.quantity) existing.quantity else addition.quantity,
                        unit = if (old.unit == addition.unit) existing.unit else addition.unit,
                        note = if (old.note == addition.note) existing.note else addition.note,
                    )
                }
                val aliases = checked.drop(1).map { alias ->
                    val key = itemNameKey(alias)
                    val aliasId = previous?.aliases?.find { it.nameKey == key }?.id ?: UUID.randomUUID().toString()
                    ProductSetAlias(aliasId, id, alias, key)
                }
                val template = ProductSetTemplate(
                    ProductSet(id, name, itemNameKey(name), previous?.set?.createdAt ?: now, now), items, aliases,
                )
                val editedSet = if (baseline != null && previous != null) {
                    val oldKeys = baseline.aliases.map(::itemNameKey).toSet()
                    val oldIds = originalItems.keys
                    val base = previous.copy(
                        items = baseline.ingredients.mapNotNull { row -> previous.items.find { it.id == row.id } }
                            .mapIndexed { index, item -> item.copy(position = index) },
                        aliases = previous.aliases.filter { it.nameKey in oldKeys },
                    )
                    val edited = template.copy(
                        set = if (baseline.name == draft.name) previous.set else template.set,
                        aliases = aliases.filter { it.nameKey !in oldKeys || base.aliases.any { old -> old.nameKey == it.nameKey } },
                    )
                    val change = setChange(base, edited)
                    if (change != null && baseline.ingredients.map { it.id } != edited.ingredients.map { it.id })
                        change.put("order", JSONArray(edited.ingredients.map { it.id }))
                    if (change == null) previous else previous.overlay(change)
                } else template
                val merged = if (previous == null) editedSet else
                    editedSet.withPreviousName(previous.set, UUID.randomUUID().toString())
                if (family && templates.any { it.set.id != id && it.set.nameKey == merged.set.nameKey })
                    throw PurchaseConflict(PurchaseGroupResult.Conflict(merged.set.name))
                sets.save(merged.set.copy(updatedAt = now))
                sets.clearItems(id)
                sets.clearAliases(id)
                sets.insertItems(merged.ingredients)
                sets.insertAliases(merged.aliases)
                ProductSetSaveResult.Saved
            }
        } catch (conflict: PurchaseConflict) {
            when (val result = conflict.result) {
                is PurchaseGroupResult.CorrectionConflict -> ProductSetSaveResult.CorrectionConflict(result.spelling)
                is PurchaseGroupResult.Conflict -> if (result.unavailable) ProductSetSaveResult.Unavailable
                    else ProductSetSaveResult.Invalid
                else -> ProductSetSaveResult.Invalid
            }
        }
    }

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
            "user_products", "user_categories", "user_aliases", "product_preferences", "sync_outbox",
        )
        emitAll(updates.map { database.withTransaction { catalog() } })
    }.flowOn(Dispatchers.IO)

    internal suspend fun catalog(): CatalogSnapshot {
        val store = database.syncStore()
        val family = store.profile() != null
        val aliases = catalogDao.aliases()
        return CatalogSnapshot(
            database.builtinCatalog.value, settings, catalogDao.products(), catalogDao.categories(),
            if (family) store.withPendingRenames(aliases) else aliases, catalogDao.preferences(), family,
        )
    }

    // Called inside a Room transaction. A catalog replay or an upgrade must
    // never generate a new list operation or change a purchase snapshot.
    internal suspend fun repairFamilyNames(recoverQueue: Boolean = false, snapshot: CatalogSnapshot? = null) {
        val catalog = snapshot ?: catalog()
        reconcileNames(catalog, dao.itemsToClear(false))
        if (!recoverQueue) return
        val store = database.syncStore()
        val queue = store.queue()
        // A later offline edit may already be visible in Room. Its result
        // belongs to a later list patch, after the corresponding catalog page.
        if (queue.any { it.isCatalog }) return
        for (pending in queue) {
            if (pending.awaitingAck || pending.failure != null) continue
            val operation = JSONObject(pending.payload)
            catalog.refreshListNames(operation)
            val payload = operation.toString()
            if (payload != pending.payload) store.update(pending.copy(payload = payload))
        }
    }

    private suspend fun reconcileNames(catalog: CatalogSnapshot, rows: List<ShoppingItemEntity>) =
        rows.map { row ->
            val current = catalog.currentName(row)
            if (current != row) dao.update(current)
            current
        }

    private suspend fun <T> changeItems(trackSets: Boolean = false, block: suspend () -> T): T {
        val started = com.vishnya.listochek.data.sync.SyncLog.now()
        val result = database.withTransaction {
            val store = database.syncStore()
            val profile = store.profile() ?: return@withTransaction block()
            check(database.syncScope() == profile.scope)
            val before = dao.itemsToClear(false)
            val shared = if (profile.catalogCursor >= 0) CatalogChanges.read(catalogDao) else null
            val oldSets = if (trackSets && profile.setCursor >= 0) sets.all().associateBy { it.set.id } else null
            val value = block()
            check(database.syncScope() == profile.scope)
            val after = dao.itemsToClear(false)
            if (after.size > 200 && after.size > before.size) throw FamilyListFull()
            val newSets = oldSets?.let { sets.all().associateBy { it.set.id } }
            val required = newSets?.values.orEmpty().flatMap { it.items }.map { it.productId }.toSet()
            if (shared != null) CatalogChanges.read(catalogDao).enqueue(store, profile, shared, required = required)
            if (oldSets != null && newSets != null) {
                for (id in oldSets.keys + newSets.keys) {
                    val beforeSet = oldSets[id]
                    val afterSet = newSets[id]
                    val change = setChange(beforeSet, afterSet) ?: continue
                    val aliasId = if (beforeSet != null && afterSet != null && beforeSet.set.nameKey != afterSet.set.nameKey) {
                        afterSet.aliases.firstOrNull { it.nameKey == beforeSet.set.nameKey && it !in beforeSet.aliases }?.id
                    } else null
                    store.enqueueSet(profile, change, aliasId)
                }
            }
            val catalog = catalog()
            val current = if (shared != null) reconcileNames(catalog, after) else after
            store.capture(profile, catalog, before, current)
            value
        }
        if (coordinator != null) com.vishnya.listochek.data.sync.SyncLog.event("local_commit", start = started)
        return result
    }

    internal suspend fun initialize() = initialization.withLock {
        if (initialized) return@withLock
        val profile = database.syncStore().profile()
        if (profile != null && profile.catalogCursor >= 0) {
            database.withTransaction {
                if (database.syncStore().profile()?.catalogCursor?.let { it >= 0 } == true) {
                    repairFamilyNames(recoverQueue = true)
                }
            }
            initialized = true
            return@withLock
        }
        // Наблюдение за готовым списком не требует авторизации для записи.
        if (dao.unlinkedItems().isEmpty()) {
            initialized = true
            return@withLock
        }
        if (profile != null && database.syncScope() != profile.scope) return@withLock
        changeItems {
            val unlinked = dao.unlinkedItems()
            if (unlinked.isEmpty()) return@changeItems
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

    private suspend fun historyCatalogMatches(query: String): List<String> =
        if (query.isEmpty()) emptyList() else catalog().historyMatches(query)

    fun historyDates(query: String, limit: Int, offset: Int) = flow {
        emitAll(history.dates(query, historyCatalogMatches(query), limit, offset))
    }.flowOn(Dispatchers.Default)

    fun historyGroups(query: String, sort: Int, limit: Int, offset: Int) = flow {
        emitAll(history.groups(query, historyCatalogMatches(query), sort, limit, offset))
    }.flowOn(Dispatchers.Default)

    suspend fun repeatPurchases(ids: List<String>, approvedNotes: Map<String, NoteReview> = emptyMap()): HistoryRepeatResult {
        initialize()
        return try {
            database.withTransaction {
                val byId = ids.distinct().chunked(500).flatMap { history.findAll(it) }.associateBy { it.id }
                if (ids.isEmpty() || ids.any { it !in byId }) return@withTransaction HistoryRepeatResult.Changed
                val additions = ids.distinct().map { id ->
                    val row = byId.getValue(id)
                    val source = if (row.sourceSetId != null && row.sourceIngredientId != null) {
                        SetIngredientSource(row.sourceSetId, row.sourceSetName.orEmpty(), row.sourceIngredientId, true)
                    } else null
                    PurchaseAddition(row.displayName, row.productId, row.quantity, row.unit,
                        explicitName = true, note = row.note, sourceSet = source, history = row, reviewedNote = approvedNotes[id])
                }
                when (val result = addPurchases(additions, reviewPotential = false)) {
                    is PurchaseGroupResult.Saved -> HistoryRepeatResult.Saved(result)
                    else -> HistoryRepeatResult.Changed
                }
            }
        } catch (conflict: HistoryVariantsConflict) {
            HistoryRepeatResult.Variants(conflict.purchases)
        } catch (conflict: HistoryNoteConflict) {
            HistoryRepeatResult.NoteConflict(conflict.id, conflict.note)
        }
    }

    private class HistoryNoteConflict(val id: String, val note: NoteReview) : RuntimeException()
    private class HistoryVariantsConflict(val purchases: List<PurchaseHistoryEntity>) : RuntimeException()

    // Снимок использует те же правила идентичности. Известные разные товары
    // и разные ингредиенты набора остаются самостоятельными.
    private fun PurchaseAddition.matchesHistory(
        otherId: String?, otherName: String, setId: String?, ingredientId: String?,
    ): Boolean {
        if (productId != null && otherId != null && productId != otherId) return false
        return exactMatch(otherId, otherName, setId, ingredientId)
    }

    suspend fun addPurchases(
        additions: List<PurchaseAddition>,
        keepSuggestionLabel: Boolean = false,
        reviewPotential: Boolean = true,
    ): PurchaseGroupResult {
        require(additions.isNotEmpty())
        initialize()
        return try {
            changeItems {
                val catalog = catalog()
                val templates = if (additions.any { it.sourceSet != null || it.voiceCorrection != null }) sets.all()
                    else emptyList()
                val merged = linkedMapOf<Int, PurchaseAddition>()
                val aliases = mutableMapOf<Int, MutableList<String>>()
                val voiceRequests = mutableMapOf<Int, MutableList<NewVoiceCorrection>>()
                for ((index, addition) in additions.withIndex()) {
                    val name = cleanItemName(addition.name)
                    require(name.isNotEmpty())
                    val canonical = addition.productId?.let { database.syncStore().redirect(it) ?: it }
                    val selected = canonical?.takeIf(catalog::containsProduct)
                    val owners = catalog.inputOwners(name)
                    val learned = addition.appliedCorrection
                    if (learned != null && (!learned.isSet && catalog.inputOwners(learned.spelling).isNotEmpty() ||
                            corrections.get(learned.language, learned.spellingKey) != learned)) {
                        throw PurchaseConflict(PurchaseGroupResult.Conflict(learned.spelling))
                    }
                    if (!catalog.family && addition.history == null && addition.sourceSet != null && templates.none { it.set.id == addition.sourceSet.id }) {
                        throw PurchaseConflict(PurchaseGroupResult.Conflict(addition.sourceSet.name))
                    }
                    if (addition.history == null && addition.sourceSet != null && addition.productId != null && selected == null)
                        throw PurchaseConflict(PurchaseGroupResult.Conflict(name, unavailable = true))
                    if (addition.history == null && !keepSuggestionLabel &&
                        (addition.productId != null && selected == null ||
                            addition.useOwnName && owners.size == 1 ||
                            selected == null && owners.size > 1)) {
                        throw PurchaseConflict(PurchaseGroupResult.Conflict(name))
                    }
                    val product = when {
                        addition.history != null -> selected ?: owners.singleOrNull()
                        addition.useOwnName -> null
                        else -> selected ?: catalog.resolve(name)
                    }
                    val normalized = addition.copy(name = name, productId = product,
                        previewIndex = addition.previewIndex.takeIf { it >= 0 } ?: index)
                    val key = merged.entries.firstOrNull { (_, existing) ->
                        if (addition.history != null) normalized.matchesHistory(existing.productId, existing.name,
                            existing.history?.sourceSetId, existing.history?.sourceIngredientId)
                        else normalized.exactMatch(existing.productId, existing.name,
                            existing.sourceSet?.id, existing.sourceSet?.ingredientId)
                    }?.key ?: if (addition.history == null && normalized.sourceSet == null) {
                        merged.entries.firstOrNull { (_, existing) ->
                            existing.sourceSet == null && purchaseNameKey(existing.name) == purchaseNameKey(name)
                        }?.key ?: index
                    } else index
                    val prior = merged[key]
                    val earlier = prior?.history
                    val incoming = normalized.history
                    if (earlier != null && incoming != null) {
                        if (earlier.quantity != incoming.quantity || earlier.unit != incoming.unit ||
                            earlier.note != incoming.note || earlier.displayName != incoming.displayName ||
                            earlier.categoryId != incoming.categoryId || earlier.sourceSetName != incoming.sourceSetName) {
                            throw HistoryVariantsConflict(listOf(earlier, incoming))
                        }
                    } else {
                        merged[key] = prior?.let { mergePurchases(it, normalized) } ?: normalized
                    }
                    addition.alias?.let { aliases.getOrPut(key) { mutableListOf() }.add(it) }
                    addition.voiceCorrection?.let { voiceRequests.getOrPut(key) { mutableListOf() }.add(it) }
                }
                val preferences = catalogDao.preferences().associateBy { it.productId }.toMutableMap()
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
                if (needsReview) return@changeItems PurchaseGroupResult.DuplicateReview(candidates)

                val planned = planPurchases(merged, originalRows)
                    ?: return@changeItems PurchaseGroupResult.DuplicateReview(candidates)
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
                    val snapshot = addition.history
                    val sourceSet = addition.sourceSet
                    val label = when {
                        catalog.family && selected != null -> catalog.inputLabel(selected, addition.name)!!
                        keepSuggestionLabel -> catalog.preferredUserName(selected) ?: addition.name
                        addition.explicitName -> addition.name
                        addition.voiceLabel != null -> addition.voiceLabel
                        else -> selected?.let { catalog.inputLabel(it, addition.name) } ?: addition.name
                    }
                    val labeledAddition = addition.copy(name = label)
                    val labelKey = itemNameKey(label)
                    val duplicate = replacement ?: if (snapshot != null) {
                        originalRows.filter { row ->
                            addition.matchesHistory(row.productId, row.displayName, row.sourceSetId, row.sourceIngredientId)
                        }.minByOrNull { it.isPurchased }
                    } else if (sourceSet != null) {
                        addition.existingSetPurchase(originalRows.map(ShoppingItemEntity::toItem))?.let { match ->
                            originalRows.first { it.id == match.id }
                        }
                    } else if (addition.useOwnName && catalog.inputOwners(addition.name).size > 1) {
                        null
                    } else {
                        (dao.matchingItems(selected, nameKey, sourceSet?.id) + if (labelKey != nameKey) {
                            dao.matchingItems(selected, labelKey, sourceSet?.id)
                        } else emptyList()).firstOrNull { row ->
                            addition.exactMatch(row.toItem()) || labeledAddition.exactMatch(row.toItem())
                        } ?: originalRows.filter {
                            addition.exactMatch(it.toItem()) || labeledAddition.exactMatch(it.toItem())
                        }.minByOrNull { it.isPurchased }
                    }
                    val noteCheck = NoteReview(duplicate?.note, addition.note)
                    if (snapshot == null && sourceSet == null && conflictingPurchaseNotes(noteCheck.existing, noteCheck.incoming) &&
                        addition.reviewedNote != noteCheck) {
                        throw PurchaseConflict(PurchaseGroupResult.NoteConflict(addition.previewIndex, noteCheck))
                    }
                    if (snapshot != null && duplicate?.isPurchased == false &&
                        conflictingPurchaseNotes(noteCheck.existing, noteCheck.incoming) && addition.reviewedNote != noteCheck) {
                        throw HistoryNoteConflict(snapshot.id, noteCheck)
                    }
                    val nextNote = when {
                        snapshot != null && duplicate?.isPurchased != false -> snapshot.note
                        snapshot != null -> mergePurchaseNotes(duplicate?.note, addition.note)
                        sourceSet != null -> addition.note
                        addition.note == null -> duplicate?.note
                        else -> mergePurchaseNotes(duplicate?.note, addition.note)
                    }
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
                        if (request.isSet) {
                            if (request.productId != sourceSet?.id) continue
                        } else if (request.productId != productId || !catalog.containsProduct(productId)) continue
                        val spelling = cleanItemName(request.spelling)
                        val spellingKey = itemNameKey(spelling)
                        if (catalog.inputOwners(spelling).isNotEmpty() || spellingKey in reservedNames ||
                            templates.any { it.set.nameKey == spellingKey || it.aliases.any { alias -> alias.nameKey == spellingKey } }) {
                            throw PurchaseConflict(PurchaseGroupResult.CorrectionConflict(spelling))
                        }
                        val lookup = request.language to spellingKey
                        val staged = voiceChanges[lookup]
                        val current = staged?.after ?: corrections.get(request.language, spellingKey)
                        if (current != null && (current.productId != request.productId || current.isSet != request.isSet)) {
                            throw PurchaseConflict(PurchaseGroupResult.CorrectionConflict(spelling))
                        }
                        if (staged != null) continue
                        val previous = current
                        val entry = VoiceCorrection(request.language, spellingKey, spelling, request.productId,
                            now, UUID.randomUUID().toString(), isSet = request.isSet)
                        corrections.save(entry)
                        voiceChanges[lookup] = VoiceCorrectionChange(previous, entry)
                    }
                    val placement = if (duplicate != null && database.syncStore().profile() != null) duplicate.sortKey
                    else if (planned.size == 1 && duplicate != null &&
                        (firstActive == null || firstActive.id == duplicate.id)) duplicate.sortKey else sortKey
                    sortKey++
                    val nextQuantity = if (snapshot != null || sourceSet != null) addition.quantity else addition.quantity ?: duplicate?.quantity
                    val nextUnit = if (snapshot != null || sourceSet != null) addition.unit else if (addition.quantity == null) duplicate?.unit
                        else addition.unit ?: duplicate?.unit ?: "шт.".takeIf { addition.quantity.all(Char::isDigit) }
                    val category = snapshot?.categoryId?.takeIf { catalog.category(it) != null }
                        ?: catalog.categoryId(productId)
                    val row = if (duplicate == null) {
                        ShoppingItemEntity(
                            id = UUID.randomUUID().toString(), displayName = label, nameKey = labelKey,
                            quantity = nextQuantity, unit = nextUnit, note = nextNote, isPurchased = false,
                            sortKey = placement, createdAt = now, updatedAt = now, productId = productId,
                            categoryId = category,
                            sourceSetId = snapshot?.sourceSetId ?: sourceSet?.id,
                            sourceSetName = snapshot?.sourceSetName ?: sourceSet?.name,
                            sourceIngredientId = snapshot?.sourceIngredientId ?: sourceSet?.ingredientId,
                        ).also { dao.insert(it) }
                    } else {
                        duplicate.copy(
                            isPurchased = false, currentPurchaseHistoryId = null, sortKey = placement, quantity = nextQuantity, unit = nextUnit, note = nextNote,
                            displayName = if (replacement == null && snapshot == null) duplicate.displayName else label,
                            nameKey = if (replacement == null && snapshot == null) duplicate.nameKey else labelKey,
                            categoryId = if (snapshot == null) duplicate.categoryId else category,
                            sourceSetName = if (snapshot == null) duplicate.sourceSetName else snapshot.sourceSetName,
                            productId = productId,
                            sourceIngredientId = snapshot?.sourceIngredientId ?: sourceSet?.ingredientId ?: duplicate.sourceIngredientId,
                            updatedAt = if (snapshot != null || replacement != null || duplicate.isPurchased || duplicate.quantity != nextQuantity ||
                                duplicate.unit != nextUnit || duplicate.note != nextNote) now else duplicate.updatedAt,
                        ).also { if (it != duplicate) dao.update(it) }
                    }
                    val previous = preferences[productId]
                    val preference = if (replacement == null && (duplicate == null || duplicate.isPurchased)) {
                        (previous ?: catalog.preference(productId)).let {
                            it.copy(preferredName = it.preferredName ?: label.takeIf { addition.explicitName && sourceSet == null },
                                additions = it.additions + 1, lastAddedAt = now)
                        }.also { catalogDao.save(it); preferences[productId] = it }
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
        val key: Int,
        val addition: PurchaseAddition,
        val replacement: ShoppingItemEntity? = null,
    )

    private fun planPurchases(
        merged: Map<Int, PurchaseAddition>, originalRows: List<ShoppingItemEntity>,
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
                    other !== addition && other.exactMatch(existing.toItem())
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

    suspend fun undoPurchases(saved: PurchaseGroupResult.Saved): PurchaseUndoResult = changeItems {
        check(database.syncStore().profile() == null)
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
            else if (before != change.after) dao.update(withExistingPurchaseLink(before))
        }

        var catalogConflicts = 0
        val preferences = catalogDao.preferences().associateBy { it.productId }.toMutableMap()
        val aliases = catalogDao.aliases().associateBy { it.nameKey to it.productId }
        for (change in saved.changes.asReversed()) {
            val id = requireNotNull(change.after.productId)
            val previous = change.beforePreference
            val current = preferences[id]
            val created = change.newProduct
            val catalogChanged = previous != change.afterPreference || created != null || change.aliases.isNotEmpty()
            if (!catalogChanged) continue
            val unchanged = change in eligible && current == change.afterPreference &&
                change.aliases.all { aliases[it.nameKey to it.productId] == it } &&
                (created == null || catalogDao.findProduct(id) == created &&
                    dao.itemsForProduct(id).isEmpty() && sets.usingProduct(id).isEmpty() &&
                    !corrections.hasForProduct(id) && aliases.values.none { it.productId == id && it !in change.aliases })
            if (!unchanged) {
                catalogConflicts++
                continue
            }
            for (alias in change.aliases) catalogDao.deleteAlias(id, alias.nameKey)
            if (previous != change.afterPreference) {
                if (previous == null) {
                    catalogDao.deletePreference(id)
                    preferences.remove(id)
                } else {
                    catalogDao.save(previous)
                    preferences[id] = previous
                }
            }
            if (created != null && database.syncStore().profile() == null) {
                corrections.deleteForProduct(id)
                catalogDao.deleteProduct(id)
            }
        }
        for ((before, after) in saved.corrections) {
            if (corrections.get(after.language, after.spellingKey) != after) {
                catalogConflicts++
                continue
            }
            val related = saved.changes.filter {
                if (after.isSet) it.after.sourceSetId == after.productId else it.after.productId == after.productId
            }
            if (related.any { it !in eligible }) {
                catalogConflicts++
                continue
            }
            // Запись всё ещё указывает на ту же цель: удаление цели само удаляет её исправления.
            if (before != null) corrections.save(before)
            else corrections.delete(after.language, after.spellingKey, after.revision)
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
        val requested = cleanItemName(displayName)
        require(requested.isNotEmpty())
        initialize()
        return changeItems {
            val current = dao.findById(id) ?: return@changeItems ItemWriteResult.Missing
            val catalog = catalog()
            val owner = catalog.resolve(requested)
            val rejected = catalog.family && !edits.resetBuiltin && current.productId != null &&
                owner != null && owner != current.productId && itemNameKey(requested) != current.nameKey
            val name = if (rejected) current.displayName else requested
            val key = itemNameKey(name)
            val sameName = key == current.nameKey
            val existingId = if (sameName || edits.resetBuiltin) current.productId else owner
            // Если к товару привязано голосовое исправление, сохраняем его владельца при смене имени.
            val rename = !sameName && existingId == null && current.productId?.let {
                (catalog.family && catalog.containsProduct(it)) || (catalog.isUserProduct(it) && corrections.hasForProduct(it))
            } == true
            val resolvedId = if (rename) current.productId else existingId
            val sameProduct = resolvedId != null && resolvedId == current.productId
            // Разрешаем менять детали у сохранённых миграцией строк с одинаковой идентичностью.
            if (rename || !sameProduct && !sameName) {
                dao.matchingItems(existingId, key, current.sourceSetId).firstOrNull { it.id != id }?.let {
                    return@changeItems ItemWriteResult.Duplicate(it.toItem())
                }
            }
            val promotion = if (sameProduct && !sameName && !edits.resetBuiltin) {
                catalog.aliasPromotion(resolvedId, name)
            } else null
            val removedAliases = if (promotion == null) edits.removedAliases
                else if (catalog.family) edits.removedAliases - promotion.promotedKey - promotion.previousKey
                else edits.removedAliases + promotion.promotedKey - promotion.previousKey
            val stagedKeys = mutableSetOf<String>()
            val aliases = mutableListOf<String>()
            for (rawAlias in edits.addedAliases + listOfNotNull(promotion?.previousName)) {
                val alias = cleanItemName(rawAlias)
                if (alias.isEmpty()) continue
                val validation = catalog.validateAlias(
                    alias, name, resolvedId, removedAliases, stagedKeys, promotion,
                    confirmedShared = itemNameKey(alias) in edits.confirmedSharedAliases,
                )
                when (validation) {
                    AliasValidation.Existing -> Unit
                    AliasValidation.New -> {
                        aliases.add(alias)
                        stagedKeys.add(itemNameKey(alias))
                    }
                    is AliasValidation.Invalid -> return@changeItems ItemWriteResult.InvalidAlias(alias, validation.problem)
                }
            }
            val productId = resolvedId ?: newProduct(name)
            if (edits.resetBuiltin) require(catalog.isBuiltin(productId))
            val categoryId = when (val choice = edits.category) {
                is CategoryChoice.Existing -> requireNotNull(catalog.category(choice.id)).id
                is CategoryChoice.New -> {
                    val label = cleanItemName(choice.name)
                    require(label.isNotEmpty())
                    catalog.categoryWithName(label)?.id ?: newCategory(label)
                }
                null -> if (edits.resetBuiltin) requireNotNull(catalog.builtinCategory(productId))
                    else if (sameProduct) current.categoryId else catalog.categoryId(productId)
            }
            for (aliasKey in removedAliases) catalogDao.deleteAlias(productId, aliasKey)
            if (edits.renameCategory != null) {
                val label = cleanItemName(edits.renameCategory)
                require(catalog.isUserCategory(categoryId) && label.isNotEmpty())
                require(catalog.categoryWithName(label)?.id.let { it == null || it == categoryId })
                catalogDao.renameCategory(UserCategory(categoryId, label, itemNameKey(label)))
            }
            if (catalog.isUserProduct(productId) && (rename || promotion != null)) catalogDao.renameProduct(productId, name)
            if (!catalog.family && promotion != null && catalog.aliases(productId).none {
                    it.userDefined && itemNameKey(it.name) == promotion.previousKey
                }) {
                catalogDao.insert(UserAlias(promotion.previousKey, productId, promotion.previousName))
            }
            for (alias in aliases) catalogDao.insert(UserAlias(itemNameKey(alias), productId, alias))
            val preference = catalog.preference(productId)
            val changedPreference = preference.copy(
                preferredName = when {
                    edits.resetBuiltin -> null
                    name != current.displayName -> name
                    else -> preference.preferredName
                },
                categoryId = when {
                    edits.resetBuiltin -> null
                    edits.category != null -> categoryId
                    else -> preference.categoryId
                },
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
            if (database.syncStore().profile() == null) current.currentPurchaseHistoryId?.let { history.find(it) }?.let { purchase ->
                val categoryName = if (categoryId == current.categoryId) purchase.categoryName
                    else catalog().category(categoryId)?.label
                history.update(edited.purchaseSnapshot(purchase.id, purchase.purchasedAt, categoryName).copy(
                    createdAt = purchase.createdAt, updatedAt = requireNotNull(edited.updatedAt),
                    storeId = purchase.storeId, purchasedBy = purchase.purchasedBy,
                ))
            }
            ItemWriteResult.Saved(edited.toItem(), renameRejected = rejected)
        }
    }

    internal suspend fun newProduct(name: String): String {
        val id = "user:${UUID.randomUUID()}"
        catalogDao.insert(UserProduct(id, name))
        return id
    }

    internal suspend fun newCategory(name: String): String {
        val id = "user:${UUID.randomUUID()}"
        catalogDao.insert(UserCategory(id, name, itemNameKey(name)))
        return id
    }

    suspend fun setPurchased(id: String, purchased: Boolean): Boolean {
        initialize()
        return changeItems {
            val row = dao.findById(id) ?: return@changeItems false
            if (row.isPurchased == purchased) return@changeItems false
            val now = clock()
            // Ссылка обозначает только покупку текущего цикла. Обычное повторное
            // добавление разрывает её, а снятие галочки отменяет именно эту покупку.
            val purchaseId = if (purchased) {
                UUID.randomUUID().toString().also {
                    history.insert(row.purchaseSnapshot(it, now, catalog().category(row.categoryId)?.label))
                }
            } else {
                row.currentPurchaseHistoryId?.let { history.delete(it) }
                null
            }
            dao.update(row.copy(isPurchased = purchased, updatedAt = now, currentPurchaseHistoryId = purchaseId))
            true
        }
    }

    suspend fun deletePurchase(id: String) = changeItems {
        dao.unlinkPurchase(id)
        history.delete(id)
    }

    suspend fun deletePurchasePeriod(start: Long, end: Long) = changeItems {
        dao.unlinkPurchases(start, end)
        history.deletePeriod(start, end)
    }

    private suspend fun withExistingPurchaseLink(row: ShoppingItemEntity): ShoppingItemEntity {
        val link = row.currentPurchaseHistoryId ?: return row
        return if (history.find(link)?.shoppingItemId == row.id) row else row.copy(currentPurchaseHistoryId = null)
    }

    internal fun ShoppingItemEntity.purchaseSnapshot(purchaseId: String, time: Long, category: String?) =
        PurchaseHistoryEntity(
            purchaseId, id, productId, displayName, nameKey,
            productId?.let { "product:" + it } ?: "name:" + nameKey,
            quantity, unit, note, categoryId, category, sourceSetId, sourceSetName, sourceIngredientId,
            time, null, null, time, time,
        )

    suspend fun deleteItem(id: String): DeletedShoppingItem? = database.withTransaction {
        val current = dao.findById(id) ?: return@withTransaction null
        removeRows(listOf(current)).single()
    }

    private suspend fun removeRows(
        rows: List<ShoppingItemEntity>,
        cutoff: Long? = null,
    ): List<DeletedShoppingItem> {
        if (rows.isEmpty()) return emptyList()
        val store = database.syncStore()
        val profile = store.profile()
        val deletion = if (profile != null) {
            check(database.syncScope() == profile.scope && rows.size <= 200)
            val operation = profile.operation("clear")
                .put("ids", JSONArray(rows.map { it.id }))
                .put("cutoff", cutoff ?: profile.revision)
            store.insert(profile.pending(operation))
            val head = store.head()
            val rejectedAdd = rows.size == 1 && head?.fullHash != null && head.addedId() == rows.single().id
            Deletion(profile.importId, operation.getString("operationId"), rejectedAdd)
        } else null
        for (row in rows) dao.delete(row.id)
        if (profile == null) return rows.map { captureDeletion(it) }
        check(database.syncScope() == profile.scope)
        return rows.map { DeletedShoppingItem(it, emptySet(), deletion) }
    }

    suspend fun catalogDeletion(productId: String): CatalogDeletion? {
        initialize()
        return changeItems {
            val product = catalogDao.findProduct(productId) ?: return@changeItems null
            val name = catalog().preferredUserName(productId) ?: product.name
            val linked = dao.itemsForProduct(productId)
            val profile = database.syncStore().profile()
            CatalogDeletion(productId, name, linked.any { !it.isPurchased }, linked.any { it.isPurchased },
                sets.usingProduct(productId).map { it.name }, profile != null, profile?.setsImported == true)
        }
    }

    suspend fun deleteCatalogProduct(productId: String): Boolean {
        initialize()
        return changeItems {
            if (catalogDao.findProduct(productId) == null || sets.usingProduct(productId).isNotEmpty()) {
                return@changeItems false
            }
            val store = database.syncStore()
            val profile = store.profile()
            if (profile != null) {
                if (!profile.setsImported || dao.itemsForProduct(productId).isNotEmpty()) return@changeItems false
                store.enqueueSet(profile, JSONObject().put("kind", "removeProduct").put("id", productId))
                return@changeItems true
            }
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
        return database.withTransaction { removeRows(dao.itemsToClear(purchasedOnly = true)) }
    }

    suspend fun startNewSheet(
        confirmedActiveCount: Int? = null,
        selection: SheetSelection? = null,
        carry: Boolean = false,
    ): NewSheetResult {
        initialize()
        return database.withTransaction {
            val rows = dao.itemsToClear(purchasedOnly = false)
            val profile = database.syncStore().profile()
            if (selection != null) {
                check(profile?.importId == selection.client && database.syncScope() == profile.scope)
                val original = selection.rows.associateBy { it.id }
                val targets = rows.filter { original[it.id] == it && (!carry || it.isPurchased) }
                val expected = selection.rows.count { !carry || it.isPurchased }
                return@withTransaction NewSheetResult.Cleared(
                    removeRows(targets, selection.revision), skipped = expected - targets.size,
                )
            }
            val activeCount = rows.count { !it.isPurchased }
            if (activeCount > 0 && (profile != null || activeCount != confirmedActiveCount)) {
                val frozen = profile?.let { SheetSelection(it.importId, it.revision, rows) }
                return@withTransaction NewSheetResult.ConfirmationRequired(activeCount, frozen)
            }
            if (profile != null) return@withTransaction NewSheetResult.Cleared(removeRows(rows))
            if (rows.isNotEmpty()) dao.clearItems(purchasedOnly = false)
            NewSheetResult.Cleared(rows.map { DeletedShoppingItem(it, emptySet()) })
        }
    }

    private suspend fun captureDeletion(row: ShoppingItemEntity) = DeletedShoppingItem(
        row,
        dao.matchingItems(row.productId, row.nameKey, row.sourceSetId)
            .filter { row.sourceIngredientId == null || it.sourceIngredientId == row.sourceIngredientId }
            .map { it.id }.toSet(),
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
        val store = database.syncStore()
        val profile = store.profile()
        val deletion = deleted.firstOrNull()?.deletion
        if (profile?.importId != deletion?.client || deleted.any { it.deletion != deletion } ||
            (profile != null && database.syncScope() != profile.scope)) {
            return@withTransaction RestoreItemsResult(0, null)
        }
        var firstDuplicate: ShoppingItem? = null
        // Проверяем конфликты до вставки, чтобы сохранить дубли, уже существовавшие в старой базе.
        val eligible = deleted.mapNotNull { (row, existingNamesakes) ->
            val productId = row.productId
            if (productId != null && productId.startsWith("user:") && catalogDao.findProduct(productId) == null) {
                return@mapNotNull null
            }
            val duplicate = dao.findById(row.id)
                ?: dao.matchingItems(productId, row.nameKey, row.sourceSetId).firstOrNull {
                    it.id !in existingNamesakes &&
                        (row.sourceIngredientId == null || it.sourceIngredientId == row.sourceIngredientId)
                }
            if (duplicate == null) row else {
                if (firstDuplicate == null) firstDuplicate = duplicate.toItem()
                null
            }
        }
        if (profile != null && deletion != null) {
            if (eligible.isNotEmpty() && dao.itemsToClear(false).size + eligible.size > 200) throw FamilyListFull()
            val fresh = eligible.map { UUID.randomUUID().toString() }
            val operation = profile.operation("undo").put("source", deletion.operation)
                .put("ids", JSONArray(eligible.map { it.id })).put("fresh", JSONArray(fresh))
            for ((index, row) in eligible.withIndex()) {
                dao.insert(withExistingPurchaseLink(row).copy(id = fresh[index]))
            }
            if (eligible.isNotEmpty()) {
                if (deletion.rejectedAdd) {
                    // У отклонённой строки нет серверной записи для Undo. Возвращаем её как новый товар.
                    val row = eligible.single().copy(id = fresh.single())
                    val add = profile.operation("add").put("items", JSONArray().put(catalog().encode(row)))
                    store.insert(profile.pending(add))
                } else store.insert(profile.pending(operation))
            }
            check(database.syncScope() == profile.scope)
            return@withTransaction RestoreItemsResult(eligible.size, firstDuplicate)
        }
        // Сохраняем позиции снимка. При коллизии освобождаем ключ, сохраняя порядок остальных строк.
        for ((sortKey, rows) in eligible.groupBy { it.sortKey }.toSortedMap()) {
            if (dao.hasSortKey(sortKey)) dao.shiftSortKeys(sortKey)
            for (row in rows) dao.insert(withExistingPurchaseLink(row))
        }
        RestoreItemsResult(eligible.size, firstDuplicate)
    }

    suspend fun moveItem(id: String, targetId: String): Boolean = changeItems {
        val active = dao.activeItems()
        val from = active.indexOfFirst { it.id == id }
        val to = active.indexOfFirst { it.id == targetId }
        if (from < 0 || to < 0 || from == to) return@changeItems false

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
    sourceSetId, sourceSetName, sourceIngredientId,
)
