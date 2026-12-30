package com.vishnya.listochek.data.input

import com.vishnya.listochek.data.catalog.BuiltinCatalog
import com.vishnya.listochek.data.catalog.CatalogSettings
import com.vishnya.listochek.data.catalog.CatalogSnapshot
import com.vishnya.listochek.data.itemNameKey
import com.vishnya.listochek.data.local.ProductSet
import com.vishnya.listochek.data.local.ProductSetAlias
import com.vishnya.listochek.data.local.ProductSetTemplate
import com.vishnya.listochek.data.local.UserProduct
import com.vishnya.listochek.data.local.VoiceCorrection
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ProductSetInputTest {
    private val catalog = CatalogSnapshot(
        BuiltinCatalog.read { File("src/main/assets/catalog/$it").readLines() }, CatalogSettings(),
        listOf(UserProduct("user:bbq", "Шашлык")), emptyList(), emptyList(), emptyList(),
    )
    private val sets = listOf(
        template("zh", "Жужка", "Томаты на ужин"),
        template("bbq", "Шашлык", "Мангал"),
        template("picnic", "Пикник"),
        template("borscht", "Борщ"),
    )

    @Test fun mixedInputKeepsSetAndProductOrder() {
        val matcher = PurchaseMatcher(catalog, "ru", sets = sets)
        val rows = matcher.analyze("Жужка, два литра молока и десяток яиц")
        assertEquals(listOf("zh", null, null), rows.map { it.setMatch?.template?.set?.id })
        assertEquals(listOf("", "2", "10"), rows.map { it.quantity })
        val second = matcher.analyze("Жужка, борщ и два литра молока")
        assertEquals(listOf("zh", "borscht", null), second.map { it.setMatch?.template?.set?.id })
        val picnic = matcher.analyze("Пикник и Шашлык")
        assertEquals("picnic", picnic.first().setMatch?.template?.set?.id)
        assertEquals("bbq", picnic.last().setOptions.single().template.set.id)
        assertEquals("user:bbq", picnic.last().options.single().productId)
        assertTrue(picnic.last().needsReview)
        assertEquals("zh", matcher.analyze("Томаты на ужин").single().setMatch?.template?.set?.id)
        assertEquals(listOf("zh"), ProductSetIndex(sets).suggest("Томаты на").map { it.set.id })
        assertTrue(ProductSetIndex(sets).suggest("").isEmpty())
    }

    @Test fun setCorrectionsAreLanguageScopedAndExactProductRemainsSelectable() {
        val fuzzy = PurchaseMatcher(catalog, "ru", voiceLanguage = "ru-RU", sets = sets).analyze("Жучка").single()
        assertEquals("zh", fuzzy.setOptions.single().template.set.id)
        assertEquals("Жучка", fuzzy.voiceSpelling)
        val corrections = listOf(
            VoiceCorrection("ru-RU", "жучка", "Жучка", "zh", 0, "one", isSet = true),
            VoiceCorrection("ru-RU", "шашлык", "Шашлык", "zh", 0, "two", isSet = true),
        )
        fun match(text: String, language: String?) =
            PurchaseMatcher(catalog, "ru", language, corrections, sets = sets).analyze(text).single()

        assertEquals("zh", match("Жучка", "ru-RU").setMatch?.template?.set?.id)
        assertNull(match("Жучка", null).setMatch)
        assertNull(match("Жучка", "he-IL").setMatch)
        val ambiguous = match("Шашлык", "ru-RU")
        assertEquals(setOf("zh", "bbq"), ambiguous.setOptions.map { it.template.set.id }.toSet())
        assertEquals("user:bbq", ambiguous.options.single().productId)
        assertTrue(ambiguous.needsReview)
    }

    @Test fun sharedAliasRequiresChoiceForTextAndSpeech() {
        val templates = sets + template("party", "Праздник", "Шашлык")
        for (language in listOf(null, "ru-RU")) {
            val row = PurchaseMatcher(catalog, "ru", language, sets = templates).analyze("Шашлык").single()
            assertTrue(row.needsReview)
            assertNull(row.setMatch)
            assertEquals(setOf("bbq", "party"), row.setOptions.map { it.template.set.id }.toSet())
            assertEquals("user:bbq", row.options.single().productId)
        }
    }

    @Test fun ingredientOnlyParserHandlesFiveSpokenQuantities() {
        val rows = PurchaseMatcher(catalog, "ru", "ru-RU").analyze(
            "Килограмм помидоров, две луковицы, три зубчика чеснока, пучок петрушки и пучок кинзы",
        )
        assertEquals(listOf("1", "2", "3", "1", "1"), rows.map { it.quantity })
        assertEquals(listOf("кг", "", "зубч.", "пуч.", "пуч."), rows.map { it.unit })
        assertTrue(rows.all { it.setMatch == null })
    }

    private fun template(id: String, name: String, alias: String? = null) = ProductSetTemplate(
        ProductSet(id, name, itemNameKey(name), 0L, 0L), emptyList(),
        listOfNotNull(alias?.let { ProductSetAlias("$id-alias", id, it, itemNameKey(it)) }),
    )
}
