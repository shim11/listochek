package com.vishnya.listochek.data.input

import com.vishnya.listochek.data.catalog.BuiltinCatalog
import com.vishnya.listochek.data.catalog.CatalogSettings
import com.vishnya.listochek.data.catalog.CatalogSnapshot
import com.vishnya.listochek.data.local.UserProduct
import com.vishnya.listochek.data.local.UserAlias
import com.vishnya.listochek.data.local.VoiceCorrection
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class VoicePurchaseTest {
    private val catalog = snapshot()

    private fun parse(text: String) = PurchaseMatcher(catalog, "ru", "ru-RU").analyze(text)

    @Test fun completeControlPhraseAndRecognizerBoundariesKeepAllFourProducts() {
        val expected = listOf("Молоко 2 л", "Яйца 1 уп.", "Помидоры 1 кг", "Огурцы 0,5 кг")
        fun labels(rows: List<PurchaseDraftRow>) = rows.map { "${it.name} ${it.quantity} ${it.unit}" }
        val phrase = "Два литра молока, упаковку яиц, килограмм помидоров, полкило огурцов"
        assertEquals(expected, labels(parse(phrase)))
        assertEquals(expected, labels(parse(phrase.replace(",", ""))))
        assertEquals(listOf("Молоко 2 л", "Яйца 1 уп.", "Огурцы 1 кг"),
            labels(parse("2 л молока упаковка яиц килограмм огурцов")))
        val matcher = PurchaseMatcher(catalog, "ru", "ru-RU")
        val parts = listOf("Два литра молока упаковку яиц килограмм", "помидоров полкило", "огурцов")
        val draft = SpeechDraft(parts.joinToString("\n"), VoiceOptions(), true, parts)
        assertEquals(expected, labels(matcher.recognize(draft).rows))
        val withAlternatives = draft.copy(variants = listOf(
            SpeechVariants(2, listOf(SpeechAlternative("огурцов", .8f), SpeechAlternative("огульцов", .3f))),
        ))
        assertEquals(expected, labels(matcher.recognize(withAlternatives).rows))
    }

    @Test fun israeliProductsAndRealMisrecognitions() {
        assertEquals(listOf("Хумус", "Тхина", "Лабане", "Котедж", "Джахнун"),
            parse("Хумус, тхина, лабане, котедж, джахнун").map { it.name })
        val snacks = parse("Две упаковки бамбы и пачку бисли")
        assertEquals(listOf("2 уп.", "1 пач."), snacks.map { "${it.quantity} ${it.unit}" })
        assertTrue(snacks.all { it.productId != null })
        val separate = parse("хумус тхина лобаны котеч джахман")
        assertEquals(5, separate.size)
        assertEquals(listOf("лобаны", "котеч", "джахман"), separate.drop(2).map { it.original })
        val errors = mapOf("хобус" to "Хумус", "хубус" to "Хумус",
            "лобаны" to "Лабане", "лабине" to "Лабане", "котеч" to "Котедж", "джахман" to "Джахнун",
            "джахнум" to "Джахнун")
        assertTrue(parse("ходос").single().valid)
        assertTrue(parse("джахан").single().valid)
        for ((input, label) in errors) {
            val item = parse(input).single()
            assertTrue("$input: $item", item.needsReview)
            assertTrue("$input: ${item.options}", item.options.any { it.name == label })
            assertEquals(input, item.chooseOwnName().name.lowercase())
        }
    }

    @Test fun gluedAmountsKeepSpellingAndRespectCatalog() {
        val spoken = parse("Полкило птитима и три питы")
        assertEquals(listOf("Птитим", "Пита"), spoken.map { it.name })
        val rows = parse("полкилоптитин и трипиты")
        assertEquals(2, rows.size)
        assertEquals("полкилоптитин", rows.first().original)
        assertTrue(rows.first().options.any { it.name == "Птитим" })
        assertEquals("0,5", rows.first().quantity)
        assertEquals("Пита", rows.last().name)
        assertEquals("3", rows.last().quantity)
        for ((input, amount) in mapOf(
            "двалитрамолока" to "2 л", "полкилояблок" to "0,5 кг", "трибанана" to "3",
            "килограммпомидоров" to "1 кг", "пачкамасла" to "1 пач.",
        )) {
            val row = parse(input).single()
            assertEquals("$input: $row", amount, "${row.quantity} ${row.unit}".trim())
        }
        val family = snapshot(listOf(UserProduct("user:1", "Трипиты")))
        val exact = PurchaseMatcher(family, "ru", "ru-RU").analyze("трипиты").single()
        assertEquals("user:1", exact.productId)
        assertTrue(exact.quantity.isBlank())
    }

    @Test fun quantitiesUnitsAndPackageDetails() {
        val cases = mapOf(
            "Полкило помидоров" to "0,5 кг", "Полтора литра молока" to "1,5 л",
            "Четверть килограмма сыра" to "0,25 кг", "Три четверти килограмма яблок" to "0,75 кг",
            "Треть килограмма орехов" to "0,333 кг", "Два с половиной литра воды" to "2,5 л",
            "Полтора десятка яиц" to "15 шт.", "Килограмма два картошки" to "2 кг",
            "Литра три молока" to "3 л", "Граммов двести сыра" to "200 г",
            "Штук пять яблок" to "5 шт.", "Пачки две масла" to "2 пач.",
            "Три зубчика чеснока" to "3 зубч.", "Пучок петрушки" to "1 пуч.",
            "Две головки чеснока" to "2 гол.", "Кочан капусты" to "1 кочан",
            "Два рулона бумажных полотенец" to "2 рул.", "Тюбик зубной пасты" to "1 тюб.",
            "Три плитки шоколада" to "3 плит.", "1.5 л молока" to "1,5 л", "1,5 л молока" to "1,5 л",
        )
        for ((text, expected) in cases) {
            val rows = parse(text)
            assertEquals("$text: $rows", 1, rows.size)
            val row = rows.single()
            assertEquals(text, expected, "${row.quantity} ${row.unit}")
            assertTrue("$text: $row", row.valid)
        }
        assertEquals(listOf("1,5", "0,25"), parse("Полтора литра молока и четверть килограмма сыра").map { it.quantity })
        assertEquals(listOf("зубч.", "пуч."), parse("Три зубчика чеснока и пучок петрушки").map { it.unit })
        for ((text, expected) in mapOf(
            "Две бутылки воды по полтора литра" to "2 бут. · По 1,5 л",
            "Две пачки масла по двести грамм" to "2 пач. · По 200 г",
            "Три упаковки молока по литру" to "3 уп. · По 1 л",
            "Четыре банки тунца по 160 грамм" to "4 банк. · По 160 г",
        )) {
            val row = parse(text).single()
            assertEquals("$text: $row", expected, "${row.quantity} ${row.unit} · ${row.note}")
            assertTrue("$text: $row", row.valid)
        }
    }

    @Test fun compoundNamesCharacteristicsAndSelfCorrections() {
        val pairs = listOf(
            "Оливковое масло и сливочное масло", "Кофе без кофеина и кофе в зёрнах",
            "Тунец в собственном соку и тунец в масле", "Мука для пиццы и мука для блинов",
            "Молоко три процента и сливки пятнадцать процентов", "Красное сухое вино и белое полусладкое вино",
            "Жидкое мыло для рук и гель для душа", "Севен ап и кока-кола зеро",
        )
        for (pair in pairs) {
            val rows = parse(pair)
            assertEquals("$pair: $rows", 2, rows.size)
            assertTrue("$pair: $rows", rows.all { it.valid })
            assertNotEquals(rows[0].name, rows[1].name)
        }
        assertEquals("Витамин Б12", parse("Витамин Б12").single().name)
        assertEquals("Шоколад 75%", parse("Шоколад семьдесят пять процентов").single().name)
        assertEquals("Категория С1", parse("Десять яиц категории С1").single().note)
        assertEquals("Категория С1", parse("10 яиц категории C1").single().note)
        assertEquals("Желательно черри", parse("Помидоры, желательно черри").single().note)
        assertEquals("Желательно не очень солёный", parse("Сыр, желательно не очень солёный").single().note)
        assertEquals("Не белый", parse("Хлеб, только не белый").single().note)
        for (text in listOf("Молоко, ой, нет, кефир", "Два литра молока, хотя нет, три литра", "Хлеб, только не белый")) {
            val row = parse(text).single()
            assertTrue(row.needsReview)
            assertTrue(row.original.contains("не"))
        }
        assertEquals(3, parse("африканский фиолетовый страус").size)
    }

    @Test fun openingsAndDuplicates() {
        for (opening in listOf("Так, ну ещё нам нужно купить", "Пожалуйста, добавь", "Добавь в список",
            "Нам ещё понадобится", "Надо не забыть купить", "Запиши, пожалуйста", "Давай ещё купим")) {
            assertEquals(opening, listOf("Молоко", "Хлеб"), parse("$opening молоко и хлеб").map { it.name })
        }
        assertEquals(listOf("1", "3"), parse("Пожалуйста, добавь килограмм яблок и три груши").map { it.quantity })
        assertEquals(1, parse("Картошка, картофель").map { it.productId }.distinct().size)
        assertEquals(listOf("Молоко 1%", "Молоко 3%"), parse("Молоко один процент, молоко три процента").map { it.name })
        assertEquals(listOf("2", "3"), parse("Два литра молока, три литра молока").map { it.quantity })
        assertEquals(5, parse("Молоко, хлеб, молоко, яйца, хлеб").size)
    }

    @Test fun correctionIsVoiceOnlyAndExactOwnersTakePriority() {
        val initial = parse("Хобус").single()
        val chosen = initial.choose(initial.options.first { it.name == "Хумус" })
        assertNotNull(chosen.toAddition().voiceCorrection)
        assertNull(chosen.copy(rememberVoice = false).toAddition().voiceCorrection)
        assertNull(initial.chooseOwnName().toAddition().voiceCorrection)
        val saved = VoiceCorrection("ru-RU", "хобус", "Хобус", requireNotNull(chosen.productId), 1, "first")
        val corrections = listOf(saved)
        assertEquals("Хумус", PurchaseMatcher(catalog, "ru", "ru-RU", corrections).analyze("Хобус").single().name)
        assertNull(PurchaseMatcher(catalog, "ru", "ru-RU", corrections).analyze("Хубус").single().productId)
        assertNull(PurchaseMatcher(catalog, "ru", "en-US", corrections).analyze("Хобус").single().productId)
        assertNull(PurchaseMatcher(catalog, "ru", corrections = corrections).analyze("Хобус").single().productId)
        val withExisting = snapshot(listOf(UserProduct("user:1", "Хобус")))
        val exact = PurchaseMatcher(withExisting, "ru", "ru-RU", corrections).analyze("Хобус").single()
        assertEquals("user:1", exact.productId)
        assertTrue(exact.valid)
        assertNull(exact.voiceSpelling)
        assertTrue(exact.options.isEmpty())
    }

    @Test fun recognitionKeepsPrimaryAndProtectsQuantities() {
        val draft = SpeechDraft("хобус", VoiceOptions(), false, variants = listOf(
            SpeechVariants(0, listOf(SpeechAlternative("хобус"), SpeechAlternative("хумус", .9f))),
        ))
        val result = PurchaseMatcher(catalog, "ru", "ru-RU").recognize(draft)
        assertEquals("Хумус", result.rows.single().name)
        assertEquals("хобус", result.originalRows?.single()?.original)
        val text = "две бутылки воды по полтора литра"
        val alternative = SpeechVariants(0, listOf(SpeechAlternative(text), SpeechAlternative("вода", 1f)))
        val preserved = PurchaseMatcher(catalog, "ru", "ru-RU").recognize(draft.copy(
            text = text, parts = listOf(text), variants = listOf(alternative)))
        assertEquals("По 1,5 л", preserved.rows.single().note)
        assertNull(preserved.originalRows)
    }

    @Test fun recognitionRepairsUnknownAmountAcrossDictationParts() {
        val original = "2 литра молока упаковку яиц килограмм помидоров полкилог огурцов"
        val corrected = original.replace("полкилог", "полкило")
        val expected = listOf("Молоко 2 л", "Яйца 1 уп.", "Помидоры 1 кг", "Огурцы 0,5 кг")
        val logs = mutableListOf<String>()
        val result = recognizeAlternative(original, corrected, logs::add)
        assertEquals(corrected, result.selectedText)
        assertEquals(expected, result.rows.map { "${it.name} ${it.quantity} ${it.unit}" })
        assertTrue(result.originalRows!!.any { it.name == "Полкилог" && it.productId == null })
        assertTrue(logs.toString(), logs.any { "detailsPreserved=true reason=accepted amount repair" in it })

        val parts = listOf(original.substringBefore(" огурцов"), "огурцов")
        val draft = SpeechDraft(parts.joinToString("\n"), VoiceOptions(), true, parts, listOf(
            SpeechVariants(0, listOf(SpeechAlternative(parts.first()),
                SpeechAlternative(parts.first().replace("полкилог", "полкило")))),
        ))
        assertEquals(expected, PurchaseMatcher(catalog, "ru", "ru-RU").recognize(draft).rows
            .map { "${it.name} ${it.quantity} ${it.unit}" })
    }

    @Test fun recognitionRestoresTwoMissingLettersOfAmountInFullPhrase() {
        val original = "2 литра молока упаковку яиц килограмм помидоров полки огурцов"
        val corrected = original.replace("полки ", "полкило ")
        val logs = mutableListOf<String>()
        val result = recognizeAlternative(original, corrected, logs::add)
        assertEquals(logs.toString(), corrected, result.selectedText)
        assertEquals(listOf("Молоко", "Яйца", "Помидоры", "Огурцы"), result.rows.map { it.name })
        assertEquals("0,5", result.rows.last().quantity)
        assertEquals("кг", result.rows.last().unit)
        assertEquals("Полки", result.originalRows!![3].name)
        assertTrue(logs.toString(), logs.any {
            "quality=24 original=20 detailsPreserved=true reason=accepted amount repair" in it
        })
        val unit = recognizeAlternative("килограмв 2 огурцов", "килограммов 2 огурцов")
        assertEquals("2", unit.rows.single().quantity)
        assertEquals("кг", unit.rows.single().unit)
    }

    @Test fun recognitionKeepsUnknownNameWithoutSuitableAmountAlternative() {
        val original = "полки огурцов"
        val result = PurchaseMatcher(catalog, "ru", "ru-RU").recognize(SpeechDraft(original, VoiceOptions(), true))
        assertEquals(listOf("Полки", "Огурцы"), result.rows.map { it.name })
        assertEquals("", result.rows.last().quantity)
        assertNull(result.originalRows)
        for (alternative in listOf("огурцов", "полкина огурцов", "килограмм огурцов")) {
            assertEquals(alternative, original, recognizeAlternative(original, alternative).selectedText)
        }
        val unrelated = "зюзюка огурцов"
        assertEquals(unrelated, recognizeAlternative(unrelated, "полкило огурцов").selectedText)
        assertEquals("поки огурцов", recognizeAlternative("поки огурцов", "полкило огурцов").selectedText)
        assertEquals("полки огурцов", recognizeAlternative("полки огурцов", "полкило помидоров").selectedText)
    }

    @Test fun twoEditsDoNotApplyToProductNamesOrCatalogAliases() {
        val original = "полки огурцов"
        val product = UserProduct("user:amount", "Полкило")
        val matcher = PurchaseMatcher(snapshot(listOf(product)), "ru", "ru-RU")
        val name = SpeechDraft("полки", VoiceOptions(), true, variants = listOf(
            SpeechVariants(0, listOf(SpeechAlternative("полки"), SpeechAlternative("полкило"))),
        ))
        assertEquals("полки", matcher.recognize(name).selectedText)
        val alias = UserAlias("полки", product.id, "Полки")
        val withAlias = PurchaseMatcher(snapshot(listOf(product), listOf(alias)), "ru", "ru-RU")
        val draft = SpeechDraft(original, VoiceOptions(), true, variants = listOf(
            SpeechVariants(0, listOf(SpeechAlternative(original), SpeechAlternative("полкило огурцов"))),
        ))
        val result = withAlias.recognize(draft)
        assertEquals(original, result.selectedText)
        assertEquals(product.id, result.rows.first().productId)
    }

    @Test fun recognitionCanRepairDifferentAmountSpellingButKeepsUnknownProducts() {
        val repaired = recognizeAlternative("килограм огурцов", "килограмм огурцов")
        assertEquals("1", repaired.rows.single().quantity)
        assertEquals("кг", repaired.rows.single().unit)
        val quantityOnly = recognizeAlternative("четверт огурцов", "четверть огурцов")
        assertEquals("0,25", quantityOnly.rows.single().quantity)
        assertEquals("", quantityOnly.rows.single().unit)
        val unitOnly = recognizeAlternative("килограмов 2 огурцов", "килограммов 2 огурцов")
        assertEquals("2", unitOnly.rows.single().quantity)
        assertEquals("кг", unitOnly.rows.single().unit)
        val trailing = recognizeAlternative("огурцов полкилог", "огурцов полкило")
        assertEquals("0,5", trailing.rows.single().quantity)
        assertEquals("кг", trailing.rows.single().unit)
        val withUnknown = recognizeAlternative("зюзюка полкилог огурцов", "зюзюка полкило огурцов")
        assertEquals(listOf("Зюзюка", "Огурцы"), withUnknown.rows.map { it.name })
        assertEquals("0,5", withUnknown.rows.last().quantity)

        for (alternative in listOf("полкило огурцов", "огурцов", "полкило огурцов хлеб")) {
            val original = "зюзюка полкилог огурцов"
            val result = recognizeAlternative(original, alternative)
            assertEquals(alternative, original, result.selectedText)
            assertNull(result.originalRows)
        }
    }

    @Test fun recognitionCannotAbsorbExactCatalogNameEvenWhenItResemblesAnAmount() {
        for (name in listOf("Полкилог", "Полки")) {
            val original = "$name огурцов"
            val matcher = PurchaseMatcher(snapshot(listOf(UserProduct("user:amount", name))), "ru", "ru-RU")
            val result = matcher.recognize(SpeechDraft(original, VoiceOptions(), true, variants = listOf(
                SpeechVariants(0, listOf(SpeechAlternative(original), SpeechAlternative("полкило огурцов"))),
            )))
            assertEquals(original, result.selectedText)
            assertEquals("user:amount", result.rows.first().productId)
            assertEquals(2, result.rows.size)
        }
    }

    @Test fun recognitionReportsWhichProtectedDetailsPreventAlternative() {
        val cases = listOf(
            Triple("два литра молока, хобус", "три литра молока, хумус", "quantity changed"),
            Triple("два литра молока, хобус", "два килограмма молока, хумус", "unit changed"),
            Triple("две бутылки воды по полтора литра, хобус", "две бутылки воды по литру, хумус", "note changed"),
            Triple("молоко хобус", "кефир хумус", "known product changed"),
            Triple("зюзюка полкилог огурцов", "полкило огурцов", "unknown product changed"),
        )
        for ((original, alternative, reason) in cases) {
            val logs = mutableListOf<String>()
            val result = recognizeAlternative(original, alternative, logs::add)
            assertEquals(original, result.selectedText)
            assertTrue(logs.toString(), logs.any { "detailsPreserved=false" in it && reason in it })
        }
    }

    private fun recognizeAlternative(original: String, alternative: String, trace: ((String) -> Unit)? = null) =
        PurchaseMatcher(catalog, "ru", "ru-RU").recognize(SpeechDraft(original, VoiceOptions(), true,
            variants = listOf(SpeechVariants(0, listOf(SpeechAlternative(original), SpeechAlternative(alternative))))), trace)

    @Test fun continuousKnownAndUnknownNames() {
        assertEquals(listOf("Молоко", "Хлеб", "Сыр", "Яйца"),
            parse("Молоко хлеб сыр яйца").map { it.name })
        assertEquals(listOf("Туалетная бумага", "Яйца"),
            parse("Туалетная бумага яйца").map { it.name })
        assertEquals(listOf("Манго", "Папайя"), parse("Манго папайя").map { it.name })
        val withoutFruit = CatalogSnapshot(builtin.copy(products = builtin.products.filterNot {
            it.names["ru"] in setOf("Манго", "Папайя")
        }), CatalogSettings(), emptyList(), emptyList(), emptyList(), emptyList())
        val unknown = PurchaseMatcher(withoutFruit, "ru", "ru-RU").analyze("Манго папайя")
        assertEquals(listOf("Манго", "Папайя"), unknown.map { it.name })
        assertTrue(unknown.toString(), unknown.all { it.valid && it.status == PurchaseRowStatus.New })
        val rows = parse("Мясо яйца")
        assertEquals(listOf("Мясо", "Яйца"), rows.map { it.name })
        assertTrue(rows.toString(), rows.all { it.valid })
        assertTrue(parse("Мясо").single().options.isEmpty())
        assertTrue(parse("Семечки").single().options.isEmpty())
        assertTrue(parse("Оливкавае масло").single().options.any { it.name == "Оливковое масло" })
    }

    @Test fun immediateUserNamesAliasesAndAmbiguity() {
        val products = listOf(UserProduct("user:meat", "Мясо"), UserProduct("user:seeds", "Семечки"))
        val aliases = listOf(UserAlias("мяско", "user:meat", "Мяско"),
            UserAlias("мясо", "user:meat", "Мясо"))
        val matcher = PurchaseMatcher(snapshot(products, aliases), "ru", "ru-RU")
        val rows = matcher.analyze("мяско семечки")
        assertEquals(listOf("user:meat", "user:seeds"), rows.map { it.productId })
        assertTrue(rows.all { it.valid && it.options.isEmpty() })
        assertEquals("user:meat", matcher.analyze("МЯСО").single().productId)
        val conflict = PurchaseMatcher(snapshot(listOf(UserProduct("user:milk", "Молоко"))), "ru", "ru-RU")
            .analyze("молоко").single()
        assertTrue(conflict.needsReview)
        assertEquals(2, conflict.options.size)
    }

    @Test fun structuralEditsRepeatMatchingAndPreserveDetails() {
        val matcher = PurchaseMatcher(snapshot(
            listOf(UserProduct("user:pads", "Прокладки гигиенические")),
            listOf(UserAlias("прокладки", "user:pads", "Прокладки")),
        ), "ru", "ru-RU")
        assertEquals(listOf("Прокладки гигиенические", "Яйца"),
            matcher.analyze("Прокладки яйца").map { it.name })
        val source = matcher.matchPhrase("Прокладки яйца").copy(quantity = "2", unit = "уп.", note = "Любые")
        val split = matcher.splitRow(source, 1)
        assertEquals(listOf("Прокладки гигиенические", "Яйца"), split.map { it.name })
        assertEquals("2", split.first().quantity)
        assertEquals("уп.", split.first().unit)
        assertEquals("Любые", split.first().note)
        val merged = matcher.mergeRows(matcher.matchPhrase("Маринованные"), matcher.matchPhrase("Артишоки"))
        assertEquals("Маринованные артишоки", merged.name)
        assertTrue(merged.valid)
        val conflict = matcher.mergeRows(split.first(), split.last().copy(quantity = "3", unit = "шт."))
        assertTrue(conflict.needsReview)
        assertTrue(conflict.note.contains("3 шт."))
    }

    private fun snapshot(users: List<UserProduct> = emptyList(), aliases: List<UserAlias> = emptyList()) =
        CatalogSnapshot(builtin, CatalogSettings(), users, emptyList(), aliases, emptyList())

    companion object {
        private val builtin = BuiltinCatalog.read { File("src/main/assets/catalog", it).readLines() }
    }
}
