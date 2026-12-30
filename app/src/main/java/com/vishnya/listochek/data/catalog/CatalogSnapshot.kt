package com.vishnya.listochek.data.catalog

import com.vishnya.listochek.data.ShoppingItem
import com.vishnya.listochek.data.itemNameKey
import com.vishnya.listochek.data.input.VoiceName
import com.vishnya.listochek.data.input.VoiceNameIndex
import com.vishnya.listochek.data.local.ProductPreference
import com.vishnya.listochek.data.local.UserAlias
import com.vishnya.listochek.data.local.UserCategory
import com.vishnya.listochek.data.local.UserProduct

internal data class CategoryOption(val id: String, val label: String)
internal sealed interface CategoryChoice {
    data class Existing(val id: String) : CategoryChoice
    data class New(val name: String) : CategoryChoice
}

internal data class CatalogEdits(
    val category: CategoryChoice? = null,
    val addedAliases: List<String> = emptyList(),
    val removedAliases: Set<String> = emptySet(),
    val renameCategory: String? = null,
    val resetBuiltin: Boolean = false,
    val confirmedSharedAliases: Set<String> = emptySet(),
)

internal data class AliasOption(val name: String, val userDefined: Boolean)

internal data class AliasPromotion(val previousName: String, val promotedKey: String) {
    val previousKey = itemNameKey(previousName)
}

internal class CatalogSnapshot(
    private val builtin: BuiltinCatalog,
    private val settings: CatalogSettings,
    users: List<UserProduct>,
    userCategories: List<UserCategory>,
    aliases: List<UserAlias>,
    preferences: List<ProductPreference>,
    val family: Boolean = false,
) {
    private val builtins = builtin.products.associateBy { it.id }
    fun isBuiltin(id: String) = id in builtins
    fun builtinLabel(id: String?) = builtins[id]?.label(settings.interfaceLanguage)
    fun builtinCategory(id: String?) = builtins[id]?.categoryId
    fun isUserCategory(id: String?) = id in categoriesById && id !in categoryTerms
    private val usersById = users.associateBy { it.id }
    private val usersByName = users.associateBy { itemNameKey(it.name) }
    fun userProducts() = usersById.keys.map { id -> id to requireNotNull(inputLabel(id)) }
        .sortedBy { itemNameKey(it.second) }

    fun exactUser(name: String) = usersByName[itemNameKey(name)]?.id
    private val aliasesByProduct = aliases.groupBy { it.productId }
    private val aliasesByName = aliases.groupBy { it.nameKey }
    private val primaryNames = buildMap<String, Set<String>> {
        fun add(id: String, name: String) {
            val key = itemNameKey(name)
            put(key, get(key).orEmpty() + id)
        }
        users.forEach { add(it.id, it.name) }
        builtin.products.filter { it.region == null || it.region in settings.regions }.forEach { product ->
            product.names.filterKeys { it in settings.searchLanguages }.values.forEach { add(product.id, it) }
        }
        preferences.forEach { preference ->
            preference.preferredName?.let { add(preference.productId, it) }
        }
    }
    private val preferencesById = preferences.associateBy { it.productId }
    private val categories = builtin.categories.map { CategoryOption(it.id, it.label(settings.interfaceLanguage)) } +
        userCategories.map { CategoryOption(it.id, it.name) }
    private val categoriesById = categories.associateBy { it.id }
    private val categoryTerms = builtin.categories.associate { category ->
        category.id to category.names.values.map(::itemNameKey)
    }
    private val categoryFrequency = preferences.groupingBy { categoryId(it.productId) }
        .fold(0L) { total, preference -> total + preference.additions }
    private val search = CatalogSearch(
        builtin.products.filter { it.region == null || it.region in settings.regions }
            .map { product ->
                val names = product.names.filterKeys { it in settings.searchLanguages }.values
                val terms = names + listOfNotNull(preference(product.id).preferredName) + product.searchAliases(settings) +
                    aliasesByProduct[product.id].orEmpty().map { it.name }
                val preference = preference(product.id)
                val label = preference.preferredName ?: product.label(settings.interfaceLanguage)
                SearchProduct(product.id, label, categoryId(product.id), terms.map(::itemNameKey).toSet(),
                    product.popularity, preference.additions, preference.lastAddedAt)
            } + users.map { product ->
            val preference = preference(product.id)
            val terms = listOfNotNull(product.name, preference.preferredName) + aliasesByProduct[product.id].orEmpty().map { it.name }
            SearchProduct(product.id, preference.preferredName ?: product.name, categoryId(product.id),
                terms.map(::itemNameKey).toSet(), additions = preference.additions, lastAddedAt = preference.lastAddedAt)
        },
    )
    private val allNameOwners = buildMap<String, Set<String>> {
        fun record(id: String, labels: Iterable<String>) {
            for (label in labels) {
                val key = itemNameKey(label)
                put(key, get(key).orEmpty() + id)
            }
        }
        builtin.products.forEach { record(it.id, it.names.values + it.aliases.values.flatten() + it.searchAliases(settings)) }
        users.forEach { record(it.id, listOf(it.name)) }
        aliases.forEach { record(it.productId, listOf(it.name)) }
    }

    fun historyMatches(query: String): List<String> = search.historyMatches(query)

    fun resolve(name: String): String? {
        val key = itemNameKey(name)
        usersByName[key]?.let { return it.id }
        val users = aliasesByName[key].orEmpty()
        if (!family && users.size == 1 && primaryNames[key].orEmpty().isEmpty()) return users.single().productId
        return inputOwners(name).singleOrNull()
    }

    fun inputOwners(name: String): List<String> {
        val key = itemNameKey(name)
        val primary = primaryNames[key].orEmpty()
        if (primary.size == 1) return primary.toList()
        return (primary + aliasesByName[key].orEmpty().map { it.productId } + search.owners(name)).toList()
    }

    val maxInputNameWords = allNameOwners.keys.maxOfOrNull { name -> name.count { it == ' ' } + 1 } ?: 1

    fun closeInputNames(name: String): List<String> = search.closeInputNames(name)

    // Встроенный индекс общий для снимков. Частота и список учитываются только при ранжировании.
    private val userVoiceNames by lazy {
        VoiceNameIndex(usersById.values.map { VoiceName(it.id, it.name) } +
            aliasesByName.values.flatten().map { VoiceName(it.productId, it.name) })
    }

    fun voiceCandidates(name: String, active: Set<String>, trace: ((String) -> Unit)?): List<String> =
        builtin.voiceIndex(settings).candidates(name, active, userVoiceNames,
            usage = { preferencesById[it]?.additions ?: 0L },
            owns = { candidate -> candidate.productId in inputOwners(candidate.term) }, trace = trace)

    fun inputLabel(productId: String, fallback: String? = null): String? =
        preference(productId).preferredName ?: usersById[productId]?.name
            ?: builtins[productId]?.label(settings.interfaceLanguage) ?: fallback

    fun containsProduct(id: String) = id in builtins || id in usersById

    fun isUserProduct(id: String?) = id in usersById

    fun preference(productId: String) = preferencesById[productId] ?: ProductPreference(productId)

    fun preferredUserName(productId: String?): String? =
        usersById[productId]?.let { preference(it.id).preferredName ?: it.name }

    fun aliasPromotion(productId: String?, newName: String): AliasPromotion? {
        val previous = usersById[productId]?.name
            ?: productId?.takeIf { family && isBuiltin(it) }?.let { preference(it).preferredName }
            ?: return null
        val key = itemNameKey(newName)
        if (key == itemNameKey(previous)) return null
        if (!family && aliasesByName[key].orEmpty().none { it.productId == productId }) return null
        return AliasPromotion(previous, key)
    }

    fun categoryId(productId: String?) =
        preferencesById[productId]?.categoryId ?: builtins[productId]?.categoryId ?: OTHER_CATEGORY

    fun category(id: String?): CategoryOption? = categoriesById[id]

    fun categoryWithName(name: String): CategoryOption? {
        val key = itemNameKey(name)
        return categories.firstOrNull { key == itemNameKey(it.label) || key in categoryTerms[it.id].orEmpty() }
    }

    fun findCategories(query: String): List<CategoryOption> {
        val key = itemNameKey(query)
        if (key.isEmpty()) {
            return categories.sortedByDescending { categoryFrequency[it.id] ?: 0L }.take(5)
        }
        fun terms(category: CategoryOption) = categoryTerms[category.id].orEmpty() + itemNameKey(category.label)
        return categories.filter { category -> terms(category).any { key in it } }
            .sortedWith(compareBy<CategoryOption> { category ->
                when {
                    key in terms(category) -> 0
                    terms(category).any { it.startsWith(key) } -> 1
                    else -> 2
                }
            }.thenByDescending { categoryFrequency[it.id] ?: 0L }.thenBy { itemNameKey(it.label) })
    }

    fun aliases(productId: String?): List<AliasOption> {
        val product = builtins[productId]
        val names = product?.let { it.names.values.filter { name -> name != it.names["ru"] } }.orEmpty()
        return (names + (product?.aliases?.values.orEmpty().flatten() + product?.searchAliases(settings).orEmpty()).distinct()).map { AliasOption(it, false) } +
            aliasesByProduct[productId].orEmpty().sortedBy { it.nameKey }.map { AliasOption(it.name, true) }
    }

    fun validateAlias(
        name: String,
        displayName: String,
        productId: String?,
        removed: Set<String>,
        staged: Set<String>,
        promotion: AliasPromotion? = null,
        confirmedShared: Boolean = false,
    ): AliasValidation {
        val key = itemNameKey(name)
        if (key == promotion?.promotedKey) return AliasValidation.Existing
        if (key == promotion?.previousKey) {
            return AliasValidation.Existing
        }
        if (key in staged || aliases(productId).any {
                itemNameKey(it.name) == key && (!it.userDefined || key !in removed)
            }) return AliasValidation.Existing

        val owners = allNameOwners[key].orEmpty()
        if (!family && owners.any { it != productId }) return AliasValidation.Invalid(AliasProblem.CONFLICT)
        val userAliasRemoved = key in removed && aliasesByProduct[productId].orEmpty().any { it.nameKey == key }
        if (key == itemNameKey(displayName) || (productId in owners && !userAliasRemoved)) {
            return AliasValidation.Invalid(AliasProblem.DUPLICATE)
        }
        if (family && primaryNames[key].orEmpty().singleOrNull()?.let { it != productId } == true) {
            return AliasValidation.Invalid(AliasProblem.CONFLICT)
        }
        if (family && !confirmedShared && inputOwners(name).any { it != productId }) {
            return AliasValidation.Invalid(AliasProblem.SHARED)
        }
        return AliasValidation.New
    }

    suspend fun suggest(query: String, items: List<ShoppingItem>, now: Long): List<ProductSuggestion> {
        val states = buildMap {
            for (item in items) {
                val id = item.productId ?: continue
                if (!item.isPurchased) put(id, SuggestionState.ACTIVE)
                else if (id !in this) put(id, SuggestionState.PURCHASED)
            }
        }
        return search.suggest(query, now, states)
    }
}

internal enum class AliasProblem { DUPLICATE, CONFLICT, SHARED }

internal sealed interface AliasValidation {
    data object New : AliasValidation
    data object Existing : AliasValidation
    data class Invalid(val problem: AliasProblem) : AliasValidation
}
