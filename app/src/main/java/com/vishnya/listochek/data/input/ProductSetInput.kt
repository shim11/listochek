package com.vishnya.listochek.data.input

import com.vishnya.listochek.data.ShoppingItem
import com.vishnya.listochek.data.itemNameKey
import com.vishnya.listochek.data.local.ProductSetTemplate
import com.vishnya.listochek.data.local.VoiceCorrection

internal data class SetIngredientSource(
    val id: String, val name: String, val ingredientId: String, val hasOtherRequirements: Boolean,
)
internal data class SetMatch(val template: ProductSetTemplate, val correction: VoiceCorrection? = null)

internal class ProductSetIndex(sets: List<ProductSetTemplate>) {
    private val templates = sets.associateBy { it.set.id }
    private val names = sets.flatMap { set ->
        (listOf(set.set.name) + set.aliases.map { it.name }).map { VoiceName(set.set.id, it) }
    }
    private val keys = names.groupBy { itemNameKey(it.term) }
    private val voiceIndex by lazy { VoiceNameIndex(names) }
    val maxNameWords = keys.keys.maxOfOrNull { it.count { char -> char == ' ' } + 1 } ?: 1

    fun contains(id: String) = id in templates
    fun byId(id: String, correction: VoiceCorrection? = null) = templates[id]?.let { SetMatch(it, correction) }
    fun exact(text: String) = keys[itemNameKey(text)].orEmpty().mapNotNull { byId(it.productId) }
        .distinctBy { it.template.set.id }
    fun suggest(text: String, limit: Int = 5): List<ProductSetTemplate> {
        val query = itemNameKey(text)
        if (query.isEmpty()) return emptyList()
        return keys.entries.asSequence().filter { it.key.startsWith(query) }
            .sortedBy { if (it.key == query) 0 else 1 }.flatMap { it.value.asSequence().map(VoiceName::productId) }
            .distinct().take(limit).map(templates::getValue).toList()
    }

    fun phonetic(text: String): List<SetMatch> = voiceIndex.candidates(
        text, emptySet(), emptyVoiceIndex, { 0 }, { true },
    ).mapNotNull { byId(it) }

    private companion object {
        val emptyVoiceIndex = VoiceNameIndex(emptyList())
    }
}

internal fun SetMatch.ingredientRows(
    current: List<ShoppingItem>, spelling: String? = null, language: String? = null,
): List<PurchaseDraftRow> {
    val requirements = template.items.groupingBy { it.productId }.eachCount()
    return template.ingredients.map { ingredient ->
        val source = SetIngredientSource(template.set.id, template.set.name, ingredient.id,
            requirements.getValue(ingredient.productId) > 1)
        val draft = PurchaseDraftRow(
            original = ingredient.name, name = ingredient.name, productId = ingredient.productId,
            quantity = ingredient.quantity.orEmpty(), unit = ingredient.unit.orEmpty(), note = ingredient.note.orEmpty(),
            explicitName = true, voiceSpelling = spelling, voiceLanguage = language, rememberVoice = spelling != null,
            appliedCorrection = correction, sourceSet = source,
        )
        draft.copy(included = draft.toAddition().existingSetPurchase(current) == null)
    }
}

internal fun PurchaseAddition.existingSetPurchase(items: List<ShoppingItem>): ShoppingItem? {
    val source = sourceSet ?: return null
    val matches = items.filter { item ->
        item.sourceSetId == source.id && if (item.productId != null && productId != null) item.productId == productId
            else purchaseNameKey(item.displayName) == purchaseNameKey(name)
    }
    // Сначала ищем исходный ингредиент. Если в шаблоне заменили его запись, один
    // однозначный товар того же набора всё ещё соответствует покупке.
    return matches.filter { it.sourceIngredientId == source.ingredientId }.minByOrNull { it.isPurchased }
        ?: matches.singleOrNull()?.takeUnless { source.hasOtherRequirements && it.sourceIngredientId != null }
}
