package com.vishnya.listochek.data.input

import com.vishnya.listochek.data.catalog.BuiltinCatalog
import com.vishnya.listochek.data.catalog.CatalogSettings
import com.vishnya.listochek.data.catalog.CatalogSnapshot
import com.vishnya.listochek.data.local.ProductPreference
import com.vishnya.listochek.data.local.UserAlias
import com.vishnya.listochek.data.local.UserProduct
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PurchaseAnalyzerTest {
    private val snapshot = CatalogSnapshot(
        BuiltinCatalog.read { File("src/main/assets/catalog", it).readLines() }, CatalogSettings(),
        listOf(UserProduct("butter", "Мазло"), UserProduct("legacy-filler", "в")), emptyList(),
        listOf(UserAlias("намазка жены", "butter", "Намазка жены")),
        listOf(ProductPreference("butter", preferredName = "Мазло")),
    )
    private val russian = PurchaseMatcher(snapshot, "ru-RU")

    @Test fun sharedAliasesRequireClarificationInBothInputModes() {
        val catalog = CatalogSnapshot(
            BuiltinCatalog.read { File("src/main/assets/catalog", it).readLines() }, CatalogSettings(),
            listOf(UserProduct("a", "Масло первое"), UserProduct("b", "Масло второе")), emptyList(),
            listOf(UserAlias("маслице", "a", "Маслице"), UserAlias("маслице", "b", "Маслице"),
                UserAlias("масло первое", "b", "Масло первое")), emptyList(),
        )
        for (language in listOf(null, "ru-RU")) {
            val matcher = PurchaseMatcher(catalog, "ru-RU", language)
            val row = matcher.analyze("Маслице").single()
            assertTrue(row.needsReview)
            assertEquals(null, row.productId)
            assertEquals(setOf("a", "b"), row.options.map { it.productId }.toSet())
            assertEquals("a", matcher.analyze("Масло первое").single().productId)
        }
    }

    @Test fun examplesFromSpecification() {
        expect("Молоко", "Молоко")
        expect("Два литра молока", "Молоко|2|л")
        expect("Молоко два литра", "Молоко|2|л")
        expect("2 литра молока", "Молоко|2|л")
        expect("Полкило помидоров", "Помидоры|0,5|кг")
        expect("Полтора килограмма картошки", "Картофель|1,5|кг")
        expect("Десяток яиц", "Яйца|10|шт.")
        expect("Три котеджа", "Котедж|3|шт.")
        expect("500 граммов сыра", "Сыр|500|г")
        expect("1,5 литра молока", "Молоко|1,5|л")
        expect("Молоко, хлеб и мазло", "Молоко", "Хлеб", "Мазло")
        expect("Красное сухое вино", "Красное сухое вино")
        expect("Два литра молока, десять яиц, килограмм помидоров", "Молоко|2|л", "Яйца|10|шт.", "Помидоры|1|кг")
    }

    @Test fun segmentsKnownProductsWithAndWithoutExplicitAmounts() {
        val expected = arrayOf("Молоко|2|л", "Яйца|10|шт.", "Помидоры|1|кг")
        expect("2 л молока 10 яиц кг помидоров", *expected)
        expect("2 л молока, 10 яиц, кг помидоров", *expected)
        expect("2 л молока 10 яиц 1 кг помидоров", *expected)
        expect("молоко яйца помидоры огурцы красное сухое вино",
            "Молоко", "Яйца", "Помидоры", "Огурцы", "Красное сухое вино")
        expect("помидоры огурцы кило лука", "Помидоры", "Огурцы", "Лук|1|кг")
        expect("Масло сливочное Оливковое масло Пшеничная мука Зелёный лук Молоко 3% 7 Up",
            "Сливочное масло", "Оливковое масло", "Пшеничная мука", "Зелёный лук", "Молоко 3%", "7 Up")
        expect("Молоко Намазка жены Яйца", "Молоко", "Мазло", "Яйца")
        assertTrue(russian.analyze("молоко яйца").all { it.quantity.isEmpty() && it.productId != null })
    }

    @Test fun implicitUnitsAndInflectedNames() {
        expect("двести грамм масла", "Масло|200|г")
        expect("килограмм лука", "Лук|1|кг")
        expect("пачку масла", "Масло|1|пач.")
        expect("пачка масла", "Масло|1|пач.")
        expect("одну упаковку яиц", "Яйца|1|уп.")
        expect("упаковку яиц", "Яйца|1|уп.")
        expect("кг огурцов; литр молока; бутылку воды", "Огурцы|1|кг", "Молоко|1|л", "Питьевая вода|1|бут.")
        expect("Молоко 3,2% Яйца", "Молоко 3,2%", "Яйца")
        assertTrue(russian.analyze("килограммов помидоров").all { it.quantity.isEmpty() })
        val butter = russian.analyze("масла").single()
        assertEquals("Масло", butter.name)
        assertFalse(butter.offerAlias)
        assertFalse(butter.name.contains("сливочное", ignoreCase = true))
    }

    @Test fun skipsOnlyContextualSpeechNoiseAndRetainsOtherLines() {
        val expected = arrayOf("Орешки|200|г", "Помидоры|1|кг", "Молоко|2|л", "Масло|1|пач.", "Яйца|1|уп.")
        expect("Двести грамм орешков, килограмм помидоров, два литра молока, пачку масла, упаковку яиц", *expected)
        expect("200 грамм орешков килограмм помидоров 2 литра молока пачку масла упаковку яиц", *expected)
        val phrase = "200 г орешков в килограмм помидоров 2 л молока пачку масла в упаковку яиц"
        expect(phrase, *expected)
        val ignored = mutableListOf<Pair<String, String>>()
        russian.analyze(phrase) { fragment, reason -> ignored += fragment to reason }
        assertEquals(List(2) { "в" to "between products before quantity" }, ignored)
        assertEquals("legacy-filler", russian.analyze("в").single().productId)
        expect("Два литра молока\nсемейский тархун\n7 Up", "Молоко|2|л", "Семейский тархун", "7 Up")
        val alternatives = russian.analyze("Молоко или Яйца")
        assertEquals(listOf("Молоко", "или", "Яйца"), alternatives.map { it.name })
        assertTrue(alternatives[1].needsReview)
        val custom = russian.analyze("Молоко Яйца необычная намазка выходного дня Помидоры")
        assertEquals(listOf("Молоко", "Яйца", "необычная намазка выходного дня", "Помидоры"), custom.map { it.name })
        assertTrue(custom[2].needsReview)
    }

    @Test fun contextPreservesModifiersAndRequestsReviewForCommands() {
        expect("Орешки в килограмм помидоров", "Орешки", "Помидоры|1|кг")
        expect("Пачку масла в упаковку яиц", "Масло|1|пач.", "Яйца|1|уп.")
        expect("Ну и ещё молоко", "Молоко")
        expect("Молоко и яйца", "Молоко", "Яйца")
        expect("Зубная паста и люфа и шампунь", "Зубная паста", "Люфа", "Шампунь")
        expect("Молоко пожалуйста", "Молоко")
        for (name in listOf("Тунец в собственном соку", "Кофе в зёрнах", "Сыр с плесенью",
            "Масло для жарки", "Курица на гриле", "Чай с лимоном")) {
            expect(name, name)
        }
        expect("Вода без газа", "Питьевая вода")
        val negative = russian.analyze("молоко не надо").single()
        assertEquals("молоко не надо", negative.original)
        assertFalse(negative.valid)
        assertFalse(russian.analyze("убери молоко").single().valid)
        assertFalse(russian.analyze("молоко в").single().valid)
    }

    @Test fun amountsAndSeparators() {
        expect("Молоко 1/2 л; 0.75кг помидоров\nдвадцать пять яиц", "Молоко|0,5|л", "Помидоры|0,75|кг", "Яйца|25|шт.")
        expect("Две целых три десятых литра молока", "Молоко|2,3|л")
        expect("Двести пятьдесят граммов сыра", "Сыр|250|г")
        expect("половина литра молока", "Молоко|0,5|л")
        expect("Два с половиной литра молока", "Молоко|2,5|л")
        expect("два литра молока десять яиц", "Молоко|2|л", "Яйца|10|шт.")
        assertEquals("1/3", normalizeQuantity("1/3"))
        assertEquals(null, normalizeQuantity("1/0"))
    }

    @Test fun namesKeepNumbersVariantsAndUnrecognizedWords() {
        expect("Молоко 3%; Сливки 15%; 7 Up; Красное сухое вино",
            "Молоко 3%", "Сливки 15%", "7 Up", "Красное сухое вино")
        expect("Молоко без лактозы; молоко", "Молоко без лактозы", "Молоко")
        assertEquals(2, russian.analyze("Молоко без лактозы; молоко").map { it.productId }.distinct().size)
        assertEquals("Чай с лимоном и свежим имбирём",
            russian.analyze("Чай с лимоном и свежим имбирём").single().original)
        assertTrue(russian.analyze("Чай с лимоном и свежим имбирём").single().needsReview)
        expect("семейский тархун", "Семейский тархун")
        val foreign = PurchaseMatcher(snapshot, "en-US").analyze("2 bottles of milk; red wine")
        assertEquals(listOf("2 bottles of milk", "Red wine"), foreign.map { it.name })
        assertTrue(foreign.all { it.quantity.isEmpty() })
    }

    @Test fun percentageFormsAreNamesAndShareSearchAndDuplicateIdentity() {
        val milk = listOf("Молоко 3%", "Молоко 3 процента", "Молоко три процента", "Молоко трёхпроцентное",
            "Молоко трехпроцентное", "Трёхпроцентное молоко", "3-процентное молоко", "Молоко 3,00 %")
        for (name in milk) {
            expect(name, "Молоко 3%")
            assertEquals("b0728", snapshot.resolve(name))
            assertTrue(PurchaseAddition(name).exactMatch(null, "Молоко 3%"))
            assertFalse(PurchaseAddition(name).exactMatch(null, "Молоко 1%"))
        }
        expect("Двухпроцентный творог", "Творог 2%")
        expect("Сметана двадцатипроцентная", "Сметана 20%")
        expect("Молоко три с половиной процента, Молоко 3.5%", "Молоко 3,5%", "Молоко 3,5%")
        expect("3,5% молоко, молоко три целых пять десятых процента", "Молоко 3,5%", "Молоко 3,5%")
        expect("Два литра трёхпроцентного молока", "Молоко 3%|2|л")
        expect("200 грамм пятипроцентного творога", "Творог 5%|200|г")
        expect("Раствор двадцатипятипроцентный", "Раствор 25%")
        expect("нулепроцентное молоко", "Молоко 0%")
        expect("7 Up", "7 Up")
    }

    @Test fun distinguishesNewAndAmbiguousAndKeepsSpelling() {
        val rows = russian.analyze("зубная паста, люфа, шампунь, две пачки салфеток для оптики")
        assertEquals(listOf(PurchaseRowStatus.Catalog, PurchaseRowStatus.New, PurchaseRowStatus.Catalog,
            PurchaseRowStatus.New), rows.map { it.status })
        assertEquals(listOf("Зубная паста", "Люфа", "Шампунь", "Салфеток для оптики"), rows.map { it.name })
        assertEquals("2", rows.last().quantity)
        assertTrue(rows.all { it.valid })
        assertEquals(PurchaseRowStatus.Ambiguous, russian.analyze("Котедш").single().status)
        assertEquals("b0732", russian.analyze("мочалка").single().productId)
        expect("iPhone; 7 Up; Coca-Cola; pH-нейтральное мыло; סמרטוט",
            "iPhone", "7 Up", "Coca-Cola", "pH-нейтральное мыло", "סמרטוט")
        val row = russian.editName(rows[1], "мояЛюфа")
        assertEquals("мояЛюфа", row.toAddition().name)
        assertTrue(row.toAddition().explicitName)
    }

    @Test fun aliasesAndFuzzySuggestionsRequireDifferentActions() {
        val conventional = russian.analyze("Намазка жены").single()
        assertEquals("butter", conventional.productId)
        assertEquals("Мазло", conventional.name)
        assertEquals(null, conventional.alias)
        val exactBuiltinAlias = russian.analyze("Коттедж").single()
        assertEquals("i0001", exactBuiltinAlias.productId)
        val uncertain = russian.analyze("Котедш").single()
        assertEquals(null, uncertain.productId)
        assertTrue(uncertain.needsReview)
        val matched = uncertain.choose(uncertain.options.first { it.productId == "i0001" })
        assertEquals("Котедш", matched.alias)
        assertEquals(null, matched.toAddition().alias)
        assertEquals("Котедш", matched.copy(rememberAlias = true).toAddition().alias)
        assertEquals("Котедш", uncertain.chooseOwnName().name)
    }

    @Test fun modesAndIncorrectPhrases() {
        val group = russian.analyze("Молоко, яйца")
        val single = russian.analyze("Молоко")
        assertTrue(russian.analyze("0 литров молока").single().needsReview)
        assertTrue(russian.analyze("2 литра молока 3 литра").single().needsReview)
        assertTrue(russian.analyze("2 литра").single().needsReview)
        assertTrue(russian.analyze(" ; , ? ").isEmpty())
        assertFalse(AdditionMode.Immediate.requiresPreview(group, false))
        assertTrue(AdditionMode.Hybrid.requiresPreview(group, false))
        assertFalse(AdditionMode.Hybrid.requiresPreview(single, false))
        assertTrue(AdditionMode.Preview.requiresPreview(single, false))
        assertTrue(AdditionMode.Immediate.requiresPreview(single, true))
        assertTrue(AdditionMode.Immediate.requiresPreview(russian.analyze("Котедш"), false))
    }

    @Test fun laterExplicitAmountsWinAndMissingValuesStayMissing() {
        val first = PurchaseAddition("Молоко", "milk", "2", "л")
        val second = PurchaseAddition("молока", "milk", "3")
        assertEquals(first.copy(quantity = "3"), mergePurchases(first, second))
        assertEquals(first, mergePurchases(first, PurchaseAddition("Молоко", "milk")))
        val explicitUnit = PurchaseAddition("Молоко", "milk", "1", "уп.")
        assertEquals(explicitUnit, mergePurchases(first, explicitUnit))
    }

    private fun expect(text: String, vararg expected: String) {
        val rows = russian.analyze(text)
        assertEquals(text, expected.toList(), rows.map { row ->
            if (row.quantity.isEmpty()) row.name else listOf(row.name, row.quantity, row.unit.ifBlank { "шт." }).joinToString("|")
        })
        assertTrue(text, rows.all { it.valid })
    }
}
