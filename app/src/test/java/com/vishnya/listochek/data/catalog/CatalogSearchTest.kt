package com.vishnya.listochek.data.catalog

import com.vishnya.listochek.data.itemNameKey
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogSearchTest {
    private val now = 2_000_000_000_000L

    @Test
    fun normalizesCaseCanonicalUnicodeAndWhitespace() {
        assertEquals("майонез домашний", itemNameKey("  МАИ\u0306ОНЕЗ\u00a0\u0085домашний  "))
        assertEquals("קוטג׳", itemNameKey("  קוטג׳  "))
        assertNotEquals(itemNameKey("масло"), itemNameKey("маслo"))
        assertNotEquals(itemNameKey("е"), itemNameKey("ё"))
    }

    @Test
    fun startsWithFirstLetterAndSearchesTheWholeCatalogAfterBackspace() = runBlocking {
        val search = CatalogSearch(listOf(
            product("milk", "Молоко", popularity = 100),
            product("carrot", "Морковь", popularity = 80),
            product("raspberry", "Малина"),
            product("beverage", "Морс"),
        ))
        assertEquals(listOf("milk", "carrot", "beverage", "raspberry"), search.suggest("м", now).map { it.productId })
        assertEquals(listOf("milk", "carrot", "beverage"), search.suggest("мо", now).map { it.productId })
        assertEquals(listOf("carrot", "beverage"), search.suggest("мор", now).map { it.productId })
        assertEquals("milk", search.suggest("мо", now).first().productId)
        assertTrue(search.suggest("  ", now).isEmpty())
    }

    @Test
    fun exactSynonymsAndHebrewNamesReturnOnlyOneSuggestionPerProduct() = runBlocking {
        val search = CatalogSearch(listOf(
            product("potato", "Картофель", "Картошка", "Картошечка"),
            product("cottage", "Котедж", "Коттедж", "קוטג׳", "קוטג", "Cottage cheese"),
            product("quark", "Творог"),
        ))
        assertEquals("potato", search.exact("картошка"))
        assertEquals(listOf("potato"), search.suggest("карт", now).map { it.productId })
        assertEquals("cottage", search.exact("קוטג׳"))
        assertEquals("cottage", search.suggest("קו", now).first().productId)
        assertEquals("cottage", search.suggest("кот", now).first().productId)
        assertEquals("quark", search.exact("Творог"))
    }

    @Test
    fun matchTypeWinsOverAnyPopularityAndUsage() = runBlocking {
        val search = CatalogSearch(listOf(
            product("exact", "Крем"),
            product("prefix", "Крем-сыр", additions = 500),
            product("word", "Сливочный крем", additions = 1_000),
            product("substring", "Масляный микрокрем", additions = 1_500),
            product("typo", "Крен", additions = 2_000),
        ))
        assertEquals(CatalogMatch.entries, search.suggest("крем", now).map { it.match })
    }

    @Test
    fun frequencyRecencyPopularityAndIdMakeStableRanksWithinAMatchGroup() = runBlocking {
        val search = CatalogSearch(listOf(
            product("recent", "Морс", additions = 6, last = now),
            product("old", "Морковь", additions = 6, last = now - 60L * 86_400_000),
            product("few", "Морепродукты", additions = 1, last = now),
            product("popular", "Мороженое", popularity = 100),
            product("z", "Морошка", popularity = 25),
            product("a", "Морская соль", popularity = 25),
        ))
        assertEquals(listOf("recent", "old", "few", "popular", "a", "z"),
            search.suggest("мор", now, limit = 6).map { it.productId })
        assertEquals(5, search.suggest("мор", now).size)
    }

    @Test
    fun typosFindSuggestionsButNeverResolveAnIdentity() = runBlocking {
        val search = CatalogSearch(listOf(
            product("milk", "Молоко"),
            product("potato", "Картофель", "Картошка"),
            product("tomato", "Помидоры"),
            product("cream", "Сметана"),
            product("mayo", "Майонез"),
        ))
        val cases = mapOf(
            "Малоко" to "milk", "Картошкка" to "potato", "Памидоры" to "tomato",
            "Сметна" to "cream", "Маёнез" to "mayo", "Молкоо" to "milk",
        )
        for ((query, id) in cases) {
            val first = search.suggest(query, now).first()
            assertEquals(id, first.productId)
            assertEquals(CatalogMatch.TYPO, first.match)
            assertNull(search.exact(query))
        }
        assertTrue(search.suggest("млк", now).isEmpty())
        assertTrue(search.suggest("жзхщъэ", now).isEmpty())
    }

    @Test
    fun sameAliasOnDifferentProductsIsAmbiguous() = runBlocking {
        val search = CatalogSearch(listOf(
            product("butter", "Масло сливочное", "Масло"),
            product("oil", "Масло подсолнечное", "Масло"),
        ))
        assertNull(search.exact("масло"))
        assertEquals(setOf("butter", "oil"), search.suggest("масло", now).map { it.productId }.toSet())
        assertEquals("oil", search.exact("масло подсолнечное"))
    }

    private fun product(
        id: String, name: String, vararg aliases: String,
        popularity: Int = 0, additions: Long = 0, last: Long? = null,
    ) = SearchProduct(id, name, "other", (listOf(name) + aliases).map(::itemNameKey).toSet(),
        popularity, additions, last)
}
