package com.vishnya.listochek.data

import java.text.Normalizer
import java.util.Locale

internal data class ShoppingItem(
    val id: String,
    val displayName: String,
    val quantity: String?,
    val unit: String?,
    val note: String?,
    val isPurchased: Boolean,
    val sortKey: Long,
    val createdAt: Long?,
    val updatedAt: Long?,
    val productId: String? = null,
    val categoryId: String = "other",
    val sourceSetId: String? = null,
    val sourceSetName: String? = null,
    val sourceIngredientId: String? = null,
)

private val nameWhitespace = Regex("[\\s\\p{Z}\\u0085]+")

internal fun cleanItemName(value: String): String = value.replace(nameWhitespace, " ").trim()

internal fun itemNameKey(displayName: String): String = Normalizer.normalize(
    cleanItemName(Normalizer.normalize(displayName, Normalizer.Form.NFC)).lowercase(Locale.ROOT),
    Normalizer.Form.NFC,
)

internal fun ShoppingItem.amount(): String = listOfNotNull(quantity, unit).joinToString(" ")
