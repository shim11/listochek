package com.vishnya.listochek.data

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
)

private val nameWhitespace = Regex("[\\s\\p{Z}\\u0085]+")

internal fun cleanItemName(value: String): String = value.replace(nameWhitespace, " ").trim()

internal fun itemNameKey(displayName: String): String = cleanItemName(displayName).lowercase()

internal fun ShoppingItem.amount(): String = listOfNotNull(quantity, unit).joinToString(" ")
