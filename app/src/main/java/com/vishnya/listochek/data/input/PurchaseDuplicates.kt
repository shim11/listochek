package com.vishnya.listochek.data.input

import com.vishnya.listochek.data.ShoppingItem
import com.vishnya.listochek.data.itemNameKey

internal data class PossibleDuplicate(
    val existingId: String?,
    val draftIndex: Int?,
    val name: String,
    val quantity: String?,
    val unit: String?,
) {
    val amount get() = listOfNotNull(quantity, unit).joinToString(" ")
}

internal sealed interface DuplicateDecision {
    data object Separate : DuplicateDecision
    data class Merge(val target: PossibleDuplicate) : DuplicateDecision
}

internal fun possiblePurchaseDuplicates(
    additions: List<PurchaseAddition>, items: List<ShoppingItem>,
): Map<Int, List<PossibleDuplicate>> = buildMap {
    val unique = mutableListOf<PurchaseAddition>()
    for (addition in additions) {
        val repeated = unique.indexOfFirst { addition.exactMatch(it.productId, it.name, it.sourceSet?.id, it.sourceSet?.ingredientId) }
        if (repeated < 0) unique += addition else unique[repeated] = mergePurchases(unique[repeated], addition)
    }
    val earlier = mutableListOf<PurchaseAddition>()
    for (addition in unique) {
        if (addition.sourceSet != null) continue
        if (items.any { addition.exactMatch(it) } ||
            earlier.any { addition.exactMatch(it.productId, it.name) }) continue

        val candidates = items.filter { it.sourceSetId == null && relatedNames(addition.name, it.displayName) }.map {
            PossibleDuplicate(it.id, null, it.displayName, it.quantity, it.unit)
        } + earlier.filter { relatedNames(addition.name, it.name) }.map {
            PossibleDuplicate(null, it.previewIndex, it.name, it.quantity, it.unit)
        }
        if (candidates.isNotEmpty()) put(addition.previewIndex, candidates)
        earlier += addition
    }
}

internal fun PurchaseAddition.exactMatch(item: ShoppingItem): Boolean =
    exactMatch(item.productId, item.displayName, item.sourceSetId, item.sourceIngredientId)

internal fun PurchaseAddition.exactMatch(
    otherId: String?, otherName: String, otherSetId: String? = null, otherIngredientId: String? = null,
): Boolean {
    if (sourceSet?.id != otherSetId) return false
    // Один шаблон может содержать один товар с двумя разными требованиями.
    if (sourceSet != null && otherIngredientId != null && sourceSet.ingredientId != otherIngredientId) return false
    if (productId != null && otherId != null && productId != otherId) return false
    if (sourceSet != null && productId != null && otherId != null) return productId == otherId
    if (purchaseNameKey(name) == purchaseNameKey(otherName)) return true
    if (productId == null || productId != otherId) return false
    val first = productPercentage(name)
    val second = productPercentage(otherName)
    return first == null || second == null || first.value == second.value
}

internal fun samePercentVariant(first: String, second: String): Boolean =
    productPercentage(first)?.value == productPercentage(second)?.value

private fun relatedNames(first: String, second: String): Boolean {
    val left = productPercentage(first)
    val right = productPercentage(second)
    return when {
        left != null && right == null -> itemNameKey(left.base) == itemNameKey(second)
        left == null && right != null -> itemNameKey(right.base) == itemNameKey(first)
        else -> false
    }
}
