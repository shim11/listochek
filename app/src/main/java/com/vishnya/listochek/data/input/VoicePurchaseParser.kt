package com.vishnya.listochek.data.input

import com.vishnya.listochek.data.cleanItemName
import com.vishnya.listochek.data.itemNameKey

internal class VoicePurchaseParser(
    private val analyzer: PurchaseAnalyzer,
    private val matchName: (String) -> Int,
    private val candidate: (String) -> Boolean,
    private val trace: ((String) -> Unit)?,
    private val maxNameWords: Int,
) {
    fun parse(text: String): List<ParsedPurchase> = boundaries.split(text)
        .filter(String::isNotBlank).flatMap { utterance ->
            val clean = cleanItemName(utterance)
            if (matchName(clean) == PurchaseAnalyzer.EXACT_NAME) return@flatMap analyzer.parse(clean)
            val opening = introduction.find(clean)?.value
            if (opening != null) trace?.invoke("introduction=$opening")
            val remainder = clean.removePrefix(opening.orEmpty()).trim()
            if (remainder.isEmpty()) return@flatMap listOf(ParsedPurchase(clean, clean, needsReview = true))
            if (repair.containsMatchIn(remainder)) {
                trace?.invoke("review=self correction")
                return@flatMap listOf(ParsedPurchase(remainder, remainder, needsReview = true))
            }
            val clauses = clauses(remainder)
            clauses.flatMap { clause ->
                val rows = parseClause(clause)
                if (clauses.size > 1 && !commas.containsMatchIn(clause) && rows.size > 1 && rows.all {
                        it.quantity == null && !it.needsReview && matchName(it.name) == PurchaseAnalyzer.UNKNOWN_NAME &&
                            !candidate(it.name)
                    }) listOf(ParsedPurchase(clause.trim(), clause.trim()))
                else rows
            }
        }

    private fun clauses(text: String): List<String> {
        // Явное «и» помогает отличить две разновидности, если обе стороны содержат названия.
        // Внутреннее «и» в точном имени проверяется до разбиения.
        val separated = connector.split(text)
        if (separated.size < 2 || separated.any { !plausibleClause(it) }) return listOf(text)
        if (separated.zipWithNext().any { (left, right) ->
            joiner.containsMatchIn(left) && ' ' !in right.trim() &&
                matchName(left) == PurchaseAnalyzer.UNKNOWN_NAME &&
                matchName(right) != PurchaseAnalyzer.EXACT_NAME
        }) return listOf(text)
        val parts = mutableListOf<String>()
        var index = 0
        while (index < separated.size) {
            val pair = separated.getOrNull(index + 1)?.let { separated[index] + " и " + it }
            if (pair != null && matchName(pair) == PurchaseAnalyzer.EXACT_NAME) {
                parts += pair
                index += 2
            } else {
                parts += separated[index]
                index++
            }
        }
        return parts
    }

    private fun plausibleClause(text: String): Boolean {
        val words = text.trim().split(' ')
        return words.any { it.any(Char::isLetter) } && words.last().trimEnd('.', ',').lowercase() !in joiners &&
            RussianPurchaseGrammar.voiceAmount(text) == null
    }

    private fun parseClause(text: String): List<ParsedPurchase> {
        if (matchName(text) == PurchaseAnalyzer.EXACT_NAME) return analyzer.parse(text)
        if (command.containsMatchIn(text) && !packageSize.containsMatchIn(text) &&
            !qualification.containsMatchIn(text)) return analyzer.parse(text)
        val parsed = commas.split(text).map { it.trim() }.filter(String::isNotEmpty)
        val chunks = mutableListOf<String>()
        for (part in parsed) {
            if (chunks.isNotEmpty() && (noteAtStart.containsMatchIn(part) || perPackAtStart.containsMatchIn(part))) {
                chunks[chunks.lastIndex] += " $part"
            } else chunks += part
        }
        return chunks.flatMap { original ->
            val perPack = packageSize.find(original)
            if (perPack != null) {
                val size = RussianPurchaseGrammar.voiceAmount(perPack.groupValues[1])
                val base = original.substring(0, perPack.range.first).trim()
                val products = splitAndParse(base)
                val last = products.lastOrNull()
                if (size != null && size.second in sizeUnits && last?.unit in containerUnits) {
                    val note = "По ${size.first} ${size.second}"
                    trace?.invoke("packaging=$note product=${last?.name}")
                    return@flatMap products.dropLast(1) + requireNotNull(last).copy(
                        original = last.original + perPack.value, note = note,
                    )
                }
                return@flatMap listOf(ParsedPurchase(original, original, needsReview = true))
            }
            val detail = qualification.find(original)
            if (detail != null) {
                val base = original.substring(0, detail.range.first).trim()
                val products = splitAndParse(base)
                val last = products.lastOrNull()
                if (last != null) {
                    var note = detail.groupValues[1].replaceFirstChar(Char::titlecase)
                    if (itemNameKey(last.name) in eggNames) {
                        note = category.matchEntire(note)?.let { "Категория " + it.groupValues[1].uppercase().replace('C', 'С') }
                            ?: note
                    }
                    return@flatMap products.dropLast(1) + last.copy(
                        original = last.original + detail.value, note = note,
                        needsReview = last.needsReview || note.startsWith("Не ", true),
                    )
                }
            }
            splitAndParse(original)
        }
    }

    private fun splitAndParse(original: String): List<ParsedPurchase> {
        val expanded = linkedMapOf<String, String>()
        val tokens = original.split(' ')
        // Не разбираем слово внутри точного многословного имени.
        val splitCandidates = tokens.map(RussianPurchaseGrammar::gluedPrefixes)
        val protected = mutableSetOf<Int>()
        if (splitCandidates.any { it.isNotEmpty() }) {
            for (index in tokens.indices) {
                for (end in index + 2..minOf(tokens.size, index + maxNameWords)) {
                    if ((index until end).none { splitCandidates[it].isNotEmpty() }) continue
                    if (matchName(tokens.subList(index, end).joinToString(" ")) == PurchaseAnalyzer.EXACT_NAME) {
                        protected.addAll(index until end)
                    }
                }
            }
        }
        val text = tokens.mapIndexed { index, word ->
            val prefixes = splitCandidates[index]
            if (prefixes.isEmpty() || index in protected ||
                matchName(word) != PurchaseAnalyzer.UNKNOWN_NAME) return@mapIndexed word
            val splits = prefixes.filter { (_, name) ->
                matchName(name) != PurchaseAnalyzer.UNKNOWN_NAME || candidate(name)
            }
            if (splits.isEmpty()) return@mapIndexed word
            trace?.invoke("glued=$word splits=" + splits.joinToString { (prefix, name) -> "$prefix $name" })
            val (prefix, name) = splits.firstOrNull { (_, name) -> matchName(name) != PurchaseAnalyzer.UNKNOWN_NAME }
                ?: splits.first()
            expanded[name] = word
            "$prefix $name"
        }.joinToString(" ")
        val parsed = analyzer.parse(text)
        // Для разновидностей с предлогом сохраняем полное название при отсутствии точной записи.
        val items = if (parsed.size == 1 && parsed[0].name.contains(' ') &&
            joiner.containsMatchIn(parsed[0].name) && !repair.containsMatchIn(original) &&
            !connector.containsMatchIn(original) && !command.containsMatchIn(original) &&
            parsed[0].name.split(' ').last() !in joiners) {
            listOf(parsed[0].copy(needsReview = false))
        } else parsed
        if (expanded.isEmpty()) return items
        return items.map { item ->
            val raw = expanded[item.name] ?: return@map item
            item.copy(original = raw, needsReview = item.needsReview || matchName(item.name) == PurchaseAnalyzer.UNKNOWN_NAME)
        }
    }

    private companion object {
        val boundaries = Regex("[;\\r\\n!?]+")
        val commas = Regex("(?<!\\d),|,(?!\\d)")
        val connector = Regex("\\s+и\\s+", RegexOption.IGNORE_CASE)
        val introduction = Regex(
            "^(?:(?:так|ну)[ ,]+)*(?:(?:ещ[её] )?нам нужно купить|нам ещ[её] понадобится|" +
                "пожалуйста[ ,]+добавь(?: в список)?|добавь в список|надо не забыть купить|" +
                "запиши[ ,]+пожалуйста|давай ещ[её] купим)[ ,]+", RegexOption.IGNORE_CASE,
        )
        val repair = Regex("(?<![а-яё])(?:(?:ой|хотя)[ ,]+нет|лучше)(?![а-яё])", RegexOption.IGNORE_CASE)
        val command = Regex("(?<![а-яё])(?:не|нет|убери|удали|вместо|замени|или|по)(?![а-яё])", RegexOption.IGNORE_CASE)
        val perPackAtStart = Regex("^по\\s", RegexOption.IGNORE_CASE)
        val packageSize = Regex("\\s+по\\s+(.+)$", RegexOption.IGNORE_CASE)
        val noteAtStart = Regex("^(?:только не|желательно|категори(?:я|и)\\s+[сc]\\s*\\d+)(?:\\s|$)", RegexOption.IGNORE_CASE)
        val qualification = Regex("\\s+(?:(?:только\\s+)?(не .+|желательно .+|категори(?:я|и) [сc]\\s*\\d+))$",
            RegexOption.IGNORE_CASE)
        val category = Regex("категори(?:я|и)\\s+([сc]\\s*\\d+)", RegexOption.IGNORE_CASE)
        val eggNames = setOf("яйца", "яиц", "яйцо")
        val joiners = setOf("в", "на", "с", "для", "без", "по", "из")
        val joiner = Regex("\\s+(?:в|на|с|для|без|из)\\s+", RegexOption.IGNORE_CASE)
        val sizeUnits = setOf("кг", "г", "л", "мл")
        val containerUnits = setOf("бут.", "пач.", "банк.", "бан.", "уп.", "кор.", "пак.", "тюб.")
    }
}
