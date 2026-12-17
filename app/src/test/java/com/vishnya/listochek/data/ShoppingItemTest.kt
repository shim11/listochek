package com.vishnya.listochek.data

import com.vishnya.listochek.ui.shoppingListText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ShoppingItemTest {
    @Test
    fun nameNormalizationTrimsAndCollapsesUnicodeWhitespace() {
        assertEquals("Козье МОЛОКО", cleanItemName("\tКозье\u00a0\u2002МОЛОКО \n"))
        assertEquals("козье молоко", itemNameKey("  Козье \t МОЛОКО "))
        assertEquals("", cleanItemName(" \t\u00a0 "))
    }

    @Test
    fun distinctVarietiesRemainDistinct() {
        assertNotEquals(itemNameKey("Оливковое масло"), itemNameKey("Сливочное масло"))
    }

    @Test
    fun sharingIncludesActiveItemsAndTheirDetailsInListOrder() {
        fun item(name: String, quantity: String? = null, unit: String? = null, note: String? = null) =
            ShoppingItem(name, name, quantity, unit, note, false, 0, null, null)
        val items = listOf(
            item("Мука", "0,5", "кг", "для пирога"),
            item("Хлеб").copy(isPurchased = true),
            item("Чай").copy(sourceSetId = "set-id", sourceSetName = "Завтрак"),
            item("Молоко", unit = "бутылка"),
        )
        assertEquals(
            "• Мука — 0,5 кг (для пирога)\n• Чай — для Завтрак\n• Молоко — бутылка",
            shoppingListText(items) { " — для $it" },
        )
    }
}
