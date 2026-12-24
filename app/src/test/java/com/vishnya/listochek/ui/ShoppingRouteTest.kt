package com.vishnya.listochek.ui

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.vishnya.listochek.data.ShoppingItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ShoppingRouteTest {
    @get:Rule val folder = TemporaryFolder()

    private fun item(id: String, category: String) =
        ShoppingItem(id, id, "10", "кг", null, false, 0, null, null, categoryId = category)

    @Test fun allDepartmentsFollowRouteRegardlessOfLabels() {
        val ids = listOf(
            "vegetables", "fruit", "dairy", "eggs", "meat", "fish", "deli", "bread",
            "grains", "canned", "spices", "sauces", "nuts", "sweets", "snacks", "prepared",
            "tea", "drinks", "alcohol", "cleaning", "hygiene", "paper", "home", "pets",
            "frozen", "custom-a", "custom-b", "other",
        )
        val rows = ids.reversed().map { item(it, it) }
        val groups = shoppingDepartments(rows, "Другое") { "Название" }
        assertEquals(ids, groups.map { it.id })
        assertEquals(rows, groups.flatMap { it.items }.reversed())
    }

    @Test fun onlyOccupiedGroupsAndStableManualOrder() {
        val home = listOf(item("a", "bread"), item("b", "missing"), item("c", "fruit"),
            item("d", "bread"), item("e", "other"), item("f", "bread"))
        fun groups(rows: List<ShoppingItem>) = shoppingDepartments(rows, "Другое") {
            if (it == "missing") null else it
        }
        val result = groups(home)
        assertEquals(listOf("fruit", "bread", "other"), result.map { it.id })
        assertEquals(listOf("a", "d", "f"), result[1].items.map { it.id })
        assertEquals(listOf("b", "e"), result.last().items.map { it.id })
        assertEquals(listOf("a", "f"), groups(home - home[3])[1].items.map { it.id })
        assertEquals(listOf("bread", "other"), groups(home - home[2]).map { it.id })
        assertEquals(emptyList<ShoppingDepartment>(), groups(emptyList()))
        assertEquals(listOf("a", "b", "c", "d", "e", "f"), home.map { it.id })
    }

    @Test fun progressCountsRowsAndDisappearsOnClear() {
        assertNull(shoppingProgress(0, 0))
        assertEquals(ShoppingProgress(0, 2), shoppingProgress(2, 0))
        assertEquals(0.5f, shoppingProgress(1, 1)!!.fraction)
        assertEquals(1f, shoppingProgress(0, 2)!!.fraction)
        assertEquals(ShoppingProgress(1, 3), shoppingProgress(2, 1))
        assertEquals(ShoppingProgress(0, 1), shoppingProgress(1, 0))
        assertNull(shoppingProgress(0, 0))
    }

    @Test fun settingsSurviveReopeningDataStore() = runBlocking {
        val file = folder.root.resolve("appearance.preferences_pb")
        suspend fun withSettings(block: suspend (AppearanceSettings) -> Unit) {
            val job = Job()
            val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(job)) { file }
            try {
                block(AppearanceSettings(store))
            } finally {
                job.cancelAndJoin()
            }
        }
        withSettings {
            assertEquals(Appearance(), it.values.first())
            it.select(Palette.Dark)
            it.select(ListSize.Large)
        }
        withSettings {
            assertEquals(Appearance(Palette.Dark, ListSize.Large), it.values.first())
            it.selectShoppingMode(true)
            it.setKeepScreenOn(false)
        }
        withSettings {
            assertEquals(Appearance(Palette.Dark, ListSize.Large, shopping = true, keepScreenOn = false), it.values.first())
            it.selectShoppingMode(false)
            it.setKeepScreenOn(true)
        }
        withSettings { assertEquals(Appearance(Palette.Dark, ListSize.Large), it.values.first()) }
    }
}
