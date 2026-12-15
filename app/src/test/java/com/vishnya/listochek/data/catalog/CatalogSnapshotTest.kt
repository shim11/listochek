package com.vishnya.listochek.data.catalog

import com.vishnya.listochek.data.local.ProductPreference
import org.junit.Assert.assertEquals
import org.junit.Test

class CatalogSnapshotTest {
    private val catalog = CatalogSnapshot(
        builtin = BuiltinCatalog(
            version = 1,
            categories = listOf(
                CatalogCategory("deli", mapOf("ru" to "Деликатесы", "en" to "Deli")),
                CatalogCategory("drinks", mapOf("ru" to "Напитки", "en" to "Drinks")),
                CatalogCategory("dairy", mapOf("ru" to "Молочные продукты", "en" to "Dairy")),
            ),
            products = listOf(
                CatalogProduct("milk", "dairy", 0, null, mapOf("ru" to "Молоко")),
            ),
        ),
        settings = CatalogSettings(),
        users = emptyList(),
        userCategories = emptyList(),
        aliases = emptyList(),
        preferences = listOf(ProductPreference("milk", additions = 3L)),
    )

    @Test
    fun querySortsMatchingCategoriesWithAndWithoutHistory() {
        assertEquals(listOf("dairy", "deli", "drinks"), catalog.findCategories("d").map { it.id })
    }

    @Test
    fun emptyQueryShowsPopularCategoriesBeforeCategoriesWithoutHistory() {
        assertEquals("dairy", catalog.findCategories("").first().id)
    }
}
