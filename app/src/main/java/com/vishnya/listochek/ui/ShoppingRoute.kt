package com.vishnya.listochek.ui

import com.vishnya.listochek.data.ShoppingItem
import com.vishnya.listochek.data.catalog.OTHER_CATEGORY

private val route = listOf(
    "vegetables", "fruit",
    "dairy", "eggs",
    "meat", "fish", "deli",
    "bread",
    "grains", "canned", "spices", "sauces", "nuts", "sweets", "snacks", "prepared",
    "tea", "drinks", "alcohol",
    "cleaning", "hygiene", "paper", "home", "pets",
    "frozen",
).withIndex().associate { it.value to it.index }

internal data class ShoppingDepartment(val id: String, val label: String, val items: List<ShoppingItem>)

internal fun shoppingDepartments(
    active: List<ShoppingItem>,
    otherLabel: String,
    categoryLabel: (String) -> String?,
): List<ShoppingDepartment> {
    val labels = active.map { it.categoryId }.distinct().associateWith(categoryLabel)
    return active.groupBy { if (labels[it.categoryId] == null) OTHER_CATEGORY else it.categoryId }
        .map { (id, rows) -> ShoppingDepartment(id, labels[id] ?: otherLabel, rows) }
        .sortedWith(compareBy<ShoppingDepartment> {
            if (it.id == OTHER_CATEGORY) route.size + 1 else route[it.id] ?: route.size
        }.thenBy { it.id })
}

internal data class ShoppingProgress(val bought: Int, val total: Int) {
    val fraction get() = bought.toFloat() / total
}

internal fun shoppingProgress(active: Int, purchased: Int): ShoppingProgress? =
    if (active + purchased == 0) null else ShoppingProgress(purchased, active + purchased)
