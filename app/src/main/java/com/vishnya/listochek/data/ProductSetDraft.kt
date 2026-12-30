package com.vishnya.listochek.data

import com.vishnya.listochek.data.catalog.CategoryChoice
import com.vishnya.listochek.data.input.PurchaseDraftRow
import com.vishnya.listochek.data.local.ProductSetTemplate
import java.util.UUID

internal data class IngredientDraft(
    val row: PurchaseDraftRow,
    val category: CategoryChoice? = null,
    val id: String = UUID.randomUUID().toString(),
)

internal data class ProductSetDraft(
    val id: String? = null,
    val name: String = "",
    val ingredients: List<IngredientDraft> = emptyList(),
    val aliases: List<String> = emptyList(),
) {
    constructor(template: ProductSetTemplate) : this(
        template.set.id, template.set.name,
        template.ingredients.map {
            IngredientDraft(
                PurchaseDraftRow(
                    it.name, it.name, it.quantity.orEmpty(), it.unit.orEmpty(), it.productId,
                    note = it.note.orEmpty(), explicitName = true, templateIngredient = true,
                ),
                id = it.id,
            )
        },
        template.aliases.map { it.name },
    )
}

internal sealed interface ProductSetSaveResult {
    data object Saved : ProductSetSaveResult
    data object Invalid : ProductSetSaveResult
    data object Deleted : ProductSetSaveResult
    data object Unavailable : ProductSetSaveResult
    data class NameConflict(val name: String) : ProductSetSaveResult
    data class CorrectionConflict(val spelling: String) : ProductSetSaveResult
}
