package com.vishnya.listochek.data.input

import com.vishnya.listochek.data.cleanItemName
import com.vishnya.listochek.data.itemNameKey

internal data class ParsedPurchase(
    val original: String,
    val name: String,
    val quantity: String? = null,
    val unit: String? = null,
    val needsReview: Boolean = false,
    val amountFirst: Boolean = false,
    val amountWords: Int = 0,
    val note: String? = null,
)

internal class PurchaseAnalyzer(
    languageTag: String,
    private val maxNameWords: Int,
    private val nameMatch: (String) -> Int,
    private val ignored: (fragment: String, reason: String) -> Unit = { _, _ -> },
    private val voiceEvidence: ((String) -> Boolean)? = null,
) {
    private val grammar = when (languageTag.substringBefore('-').lowercase()) {
        "ru" -> RussianPurchaseGrammar
        else -> null
    }

    fun parse(text: String): List<ParsedPurchase> {
        if (text.isBlank()) return emptyList()
        if (nameMatch(text) == EXACT_NAME) return listOf(ParsedPurchase(text, cleanItemName(text)))
        val fragments = separators.split(text).map(String::trim).filter(String::isNotEmpty)
        val hasContent = fragments.any { fragment ->
            tokenPattern.findAll(fragment).any { fillerKey(it.value) !in boundaryFillers }
        }
        return fragments.flatMap { fragment ->
            if (grammar != null && hasContent && nameMatch(fragment) == UNKNOWN_NAME &&
                tokenPattern.findAll(fragment).all { fillerKey(it.value) in boundaryFillers }) {
                ignored(fragment, "enumeration boundary")
                emptyList()
            } else segment(fragment)
        }
    }

    private fun segment(fragment: String): List<ParsedPurchase> {
        val known: (String) -> Boolean = { evidence(it) != UNKNOWN_NAME }
        val whole = grammar?.parseItem(fragment, known, voiceEvidence != null) ?: ParsedPurchase(fragment, cleanItemName(fragment))
        if (!whole.needsReview && evidence(whole.name) != UNKNOWN_NAME) return listOf(whole)
        // Preserve an explicitly quantified unknown product name if its modifiers form one noun phrase.
        if (voiceEvidence != null && !whole.needsReview && whole.quantity != null &&
            whole.unit != null && whole.name.split(' ').dropLast(1).all { descriptor.matches(fillerKey(it)) }) {
            return listOf(whole)
        }

        val tokens = tokenPattern.findAll(fragment).toList()
        val keys = tokens.map { fillerKey(it.value) }
        if (voiceEvidence != null && !whole.needsReview && whole.quantity == null && tokens.size == 2 &&
            keys.last().any(Char::isLetter) && keys.last().any(Char::isDigit) &&
            evidence(tokens.last().value) == UNKNOWN_NAME) return listOf(whole)
        if (grammar != null && keys.any { it in commandWords }) return listOf(whole.copy(needsReview = true))
        if (grammar != null && keys.all { it in allFillers }) return listOf(whole.copy(needsReview = true))
        val best = arrayOfNulls<Segment>(tokens.size + 1)
        val scores = IntArray(tokens.size + 1)
        for (start in tokens.indices.reversed()) {
            val possibleFiller = grammar != null && keys[start] in allFillers
            scores[start] = scores[start + 1] - if (possibleFiller) 1 else 9
            best[start] = Segment(start, start + 1, null)
            val limit = minOf(tokens.size, start + maxNameWords + 8)
            for (end in start + 1..limit) {
                val original = fragment.substring(tokens[start].range.first, tokens[end - 1].range.last + 1)
                val item = grammar?.parseItem(original, known, voiceEvidence != null) ?: ParsedPurchase(original, original.trimEnd('.'))
                // Целый фрагмент может явно ссылаться на сохранённое однословное имя.
                // Внутри перечисления предлог не должен забирать количество соседнего товара.
                if (grammar != null && fillerKey(item.name) in allFillers) continue
                val match = evidence(item.name)
                val bounded = grammar != null && (start > 0 || end < tokens.size) &&
                    (start == 0 || keys[start - 1] in listConnectors) &&
                    (end == tokens.size || keys[end] in listConnectors)
                val nameWords = tokenPattern.findAll(item.name).count()
                val heardCandidate = match == UNKNOWN_NAME && nameWords <= maxNameWords &&
                    voiceEvidence?.invoke(item.name) == true
                val unknownAllowed = if (voiceEvidence != null) nameWords == 1 &&
                    eligibleUnknown(item, true) && !RussianPurchaseGrammar.standaloneVoiceAmount(item.name)
                    else eligibleUnknown(item, bounded)
                if (item.needsReview || match == UNKNOWN_NAME && !heardCandidate && !unknownAllowed) continue
                val amountWords = item.amountWords
                val quality = when {
                    heardCandidate -> if (nameWords == 1) 3 else 14 * nameWords
                    match == UNKNOWN_NAME -> -7 * nameWords
                    else -> (if (voiceEvidence != null) 30 else 12) * nameWords + 4 * (nameWords - 1) + match
                }
                val score = quality + 4 * amountWords + (if (item.amountFirst) 1 else 0) + scores[end]
                if (score >= scores[start]) {
                    scores[start] = score
                    best[start] = Segment(start, end, item)
                }
            }
        }
        val segments = mutableListOf<Segment>()
        var start = 0
        while (start < tokens.size) {
            val segment = requireNotNull(best[start])
            segments += segment
            start = segment.end
        }
        val skipped = mutableMapOf<Int, String>()
        if (grammar != null) {
            var index = 0
            while (index < segments.size) {
                if (segments[index].item != null) {
                    index++
                    continue
                }
                val from = index
                while (index < segments.size && segments[index].item == null) index++
                val gap = segments.subList(from, index)
                val before = segments.getOrNull(from - 1)?.item
                val after = segments.getOrNull(index)?.item
                val atBoundary = before == null || after == null
                val beforeAmount = before != null && after?.amountFirst == true && after.unit != null &&
                    evidence(before.name) != UNKNOWN_NAME && evidence(after.name) != UNKNOWN_NAME
                val allowed = if (beforeAmount) allFillers else boundaryFillers
                if ((before != null || after != null) && gap.all { keys[it.start] in allowed }) {
                    val reason = when {
                        beforeAmount && gap.any { keys[it.start] in quantityFillers } -> "between products before quantity"
                        atBoundary -> "enumeration boundary"
                        else -> "between products"
                    }
                    gap.forEach { skipped[it.start] = reason }
                }
            }
        }
        val supportedItems = segments.count { it.item != null }
        if (voiceEvidence != null && !whole.needsReview && whole.quantity == null &&
            tokens.size >= 2 && keys.dropLast(1).all { descriptor.matches(it) } &&
            evidence(tokens.last().value) != UNKNOWN_NAME &&
            segments.dropLast(1).none { it.item?.let { item -> evidence(item.name) != UNKNOWN_NAME } == true } &&
            voiceEvidence.invoke(whole.name) == false) return listOf(whole)
        val attributed = segments.any { it.item?.quantity != null }
        val internalJoiner = segments.any { it.item == null && it.start !in skipped && keys[it.start] in phraseJoiners }
        val conflictingClause = keys.any { it in listConnectors } ||
            segments.count { it.item?.quantity != null } > 1 || supportedItems > 2
        if (supportedItems == 0 || voiceEvidence == null && supportedItems == 1 && (!attributed || whole.needsReview) && skipped.isEmpty() ||
            internalJoiner) {
            return listOf(whole.copy(needsReview = whole.needsReview ||
                internalJoiner && (keys.last() in phraseJoiners || conflictingClause || attributed && whole.quantity == null) ||
                keys.any { it == "или" }))
        }

        val items = mutableListOf<ParsedPurchase>()
        var pendingStart: Int? = null
        fun flush(end: Int) {
            val from = pendingStart ?: return
            val residual = fragment.substring(tokens[from].range.first, tokens[end - 1].range.last + 1)
            val parsed = grammar?.parseItem(residual, known, voiceEvidence != null) ?: ParsedPurchase(residual, residual)
            items += parsed.copy(needsReview = true)
            pendingStart = null
        }
        start = 0
        for (segment in segments) {
            val item = segment.item
            val reason = skipped[segment.start]
            if (item != null || reason != null) {
                flush(start)
                if (item != null) items += item
                if (reason != null) ignored(tokens[start].value, reason)
            } else if (pendingStart == null) {
                pendingStart = start
            }
            start = segment.end
        }
        flush(tokens.size)
        return items
    }

    private fun evidence(name: String): Int {
        val match = nameMatch(name)
        if (match != UNKNOWN_NAME) return match
        val base = productPercentage(name)?.base ?: return UNKNOWN_NAME
        return if (nameMatch(base) != UNKNOWN_NAME) INFLECTED_NAME else UNKNOWN_NAME
    }

    private fun fillerKey(word: String) = itemNameKey(word).trimEnd('.').replace('ё', 'е')

    private fun eligibleUnknown(item: ParsedPurchase, bounded: Boolean): Boolean {
        if (!bounded && (item.quantity == null || item.unit == null)) return false
        val words = item.name.split(' ')
        if (fillerKey(words.first()) in phraseJoiners || fillerKey(words.last()) in phraseJoiners) return false
        return words.none { word ->
            fillerKey(word) in boundaryFillers || fillerKey(word) == "или" || RussianPurchaseGrammar.startsAmount(word)
        }
    }

    private data class Segment(val start: Int, val end: Int, val item: ParsedPurchase?)

    companion object {
        const val UNKNOWN_NAME = 0
        const val INFLECTED_NAME = 1
        const val EXACT_NAME = 2
        private val tokenPattern = Regex("\\S+")
        private val descriptor = Regex("[а-я]+(?:ое|ее|ая|яя|ые|ие|ого|его|ному|ного|ных|ними|ых|их)$")
        private val listConnectors = setOf("и", "а")
        private val boundaryFillers = listConnectors + setOf("ну", "еще", "пожалуйста")
        private val quantityFillers = setOf("в", "на")
        private val allFillers = boundaryFillers + quantityFillers
        private val commandWords = setOf(
            "не", "нет", "кроме", "вместо", "убери", "удали", "замени", "увеличь", "уменьши", "прибавь", "вычти",
        )
        private val phraseJoiners = setOf("в", "во", "на", "с", "со", "к", "по", "из", "для", "без")
        private val separators = Regex("(?<!\\d),|,(?!\\d)|[;\\r\\n]+|[!?]+")
    }
}

internal object RussianPurchaseGrammar {
    private val digit = Regex("[+-]?\\d+(?:[,.]\\d+|/\\d+)?")
    private val attachedUnit = Regex("([+-]?\\d+(?:[,.]\\d+)?)([а-яё]+)")
    private val small = listOf(
        "ноль", "один одна одно одну одного одной", "два две двух", "три трёх трех", "четыре четырёх четырех",
        "пять", "шесть", "семь", "восемь", "девять", "десять", "одиннадцать", "двенадцать", "тринадцать",
        "четырнадцать", "пятнадцать", "шестнадцать", "семнадцать", "восемнадцать", "девятнадцать",
    )
    private val tens = listOf("двадцать", "тридцать", "сорок", "пятьдесят", "шестьдесят", "семьдесят",
        "восемьдесят", "девяносто")
    private val hundreds = listOf("сто", "двести", "триста", "четыреста", "пятьсот", "шестьсот", "семьсот",
        "восемьсот", "девятьсот")
    private val numbers = buildMap {
        small.forEachIndexed { value, forms -> forms.split(' ').forEach { put(it, value) } }
        tens.forEachIndexed { index, form -> put(form, (index + 2) * 10) }
        hundreds.forEachIndexed { index, form -> put(form, (index + 1) * 100) }
    }
    private val percentageStems = buildMap {
        listOf(
            "нуль ноль нуле", "одно", "двух дву", "трех", "четырех", "пяти", "шести", "семи",
            "восьми", "девяти", "десяти", "одиннадцати", "двенадцати", "тринадцати", "четырнадцати",
            "пятнадцати", "шестнадцати", "семнадцати", "восемнадцати", "девятнадцати",
        ).forEachIndexed { value, forms -> forms.split(' ').forEach { put(it, value) } }
        listOf("двадцати", "тридцати", "сорока", "пятидесяти", "шестидесяти", "семидесяти",
            "восьмидесяти", "девяноста").forEachIndexed { index, form -> put(form, (index + 2) * 10) }
        put("сто", 100)
        put("ста", 100)
    }

    fun percentageStem(stem: String): String? {
        val parts = stem.split("споловиной", limit = 2)
        if (parts.size == 2 && parts.last().isNotEmpty()) return null
        val compact = parts.first().replace("-", "")
        val value = percentageStems[compact] ?: percentageStems.entries.firstNotNullOfOrNull { (ten, value) ->
            if (value !in 20..90 || !compact.startsWith(ten)) return@firstNotNullOfOrNull null
            percentageStems[compact.removePrefix(ten)]?.takeIf { it in 1..9 }?.plus(value)
        } ?: return null
        return value.toString() + if (parts.size == 2) ",5" else ""
    }

    fun percentageNumber(words: List<String>): String? {
        if (words.size == 1) {
            val word = words.single()
            decimalPercentage(word)?.let { return it }
            val inflected = percentageStems[word]
            if (inflected != null) return inflected.toString()
        }
        val reading = readAmount(words) ?: return null
        if (reading.words != words.size || reading.value.unit != null) return null
        return decimalPercentage(reading.value.quantity)
    }
    private val units = buildMap {
        fun forms(unit: String, values: String) = values.split(' ').forEach { put(it, unit) }
        forms("кг", "кг кило килограмм килограмма килограммов килограммы килограммчик")
        forms("г", "г гр грамм грамма граммов граммы")
        forms("л", "л литр литра литров литры")
        forms("мл", "мл миллилитр миллилитра миллилитров")
        forms("шт.", "шт штука штуку штуки штук")
        forms("пач.", "пач пачка пачку пачки пачек")
        forms("уп.", "уп упак упаковка упаковку упаковки упаковок пакет пакета пакетов")
        forms("бут.", "бут бутылка бутылку бутылки бутылок бутылочка бутылочки бутылочек")
        forms("бан.", "бан банка банку банки банок баночка баночки баночек")
        forms("пуч.", "пуч пучок пучка пучков")
    }
    private val singularUnits = setOf(
        "кг", "кило", "килограмм", "килограммчик", "г", "гр", "грамм", "л", "литр", "мл", "миллилитр",
        "шт", "штука", "штуку", "пач", "пачка", "пачку", "уп", "упак", "упаковка", "упаковку", "пакет",
        "бут", "бутылка", "бутылку", "бутылочка", "бан", "банка", "банку", "баночка", "пуч", "пучок",
    )
    private val special = mapOf(
        "полтора" to Amount("1,5"), "полторы" to Amount("1,5"),
        "полкило" to Amount("0,5", "кг"), "полкилограмма" to Amount("0,5", "кг"),
        "пол-литра" to Amount("0,5", "л"), "поллитра" to Amount("0,5", "л"),
        "полдюжины" to Amount("6", "шт."), "дюжина" to Amount("12", "шт."),
        "дюжину" to Amount("12", "шт."), "десяток" to Amount("10", "шт."),
    )

    fun startsAmount(word: String) = readAmount(listOf(key(word))) != null

    fun parseItem(original: String, known: (String) -> Boolean, voice: Boolean = false): ParsedPurchase {
        val name = cleanItemName(original).trimEnd('.')
        val plain = ParsedPurchase(original, name)
        if (known(name)) return plain
        val percentage = productPercentage(name)
        val words = name.split(' ')
        val keys = words.map(::key)
        val prefix = readAmount(keys, voice)
        val prefixItem = prefix?.takeIf { it.words < words.size }?.let {
            extracted(plain, it, words.drop(it.words).joinToString(" "), known, percentage)?.copy(amountFirst = true)
        }
        val suffixItem = (1 until words.size).firstNotNullOfOrNull { index ->
            readAmount(keys.drop(index), voice)?.takeIf { it.words == words.size - index }?.let {
                extracted(plain, it, words.take(index).joinToString(" "), known, percentage)
            }
        }
        if (prefixItem != null && suffixItem != null) {
            if (prefixItem.needsReview || suffixItem.needsReview || known(prefixItem.name) == known(suffixItem.name)) {
                return plain.copy(needsReview = true)
            }
            return if (known(prefixItem.name)) prefixItem else suffixItem
        }
        return prefixItem ?: suffixItem ?: if (percentage != null) plain else plain.copy(needsReview =
            prefix?.let { it.words == words.size || it.invalid } == true ||
                keys.firstOrNull() in units || keys.lastOrNull() in units ||
                words.none { token -> token.any(Char::isLetter) })
    }

    private fun extracted(
        plain: ParsedPurchase, amount: Reading, name: String, known: (String) -> Boolean,
        percentage: ProductPercentage?,
    ): ParsedPurchase? {
        if (name.none(Char::isLetter)) return null
        if (percentage != null && productPercentage(name)?.value != percentage.value) return null
        if (amount.invalid) return plain.copy(needsReview = true)
        // Для цифры без единицы нужен известный остаток. Иначе цифра может входить в название.
        if (amount.numeric && amount.value.unit == null && !known(name)) {
            return null
        }
        return plain.copy(name = name, quantity = amount.value.quantity, unit = amount.value.unit, amountWords = amount.words)
    }

    private data class Amount(val quantity: String, val unit: String? = null)
    private data class Reading(val value: Amount, val words: Int, val numeric: Boolean = false, val invalid: Boolean = false)

    private fun readAmount(words: List<String>, voice: Boolean = false): Reading? {
        val reading = if (voice) readVoiceAmount(words) else null
        return reading ?: readAmountCore(words, voice)
    }

    private fun readAmountCore(words: List<String>, voice: Boolean): Reading? {
        val first = words.firstOrNull() ?: return null
        val availableUnits = if (voice) voiceUnits else units
        val attached = attachedUnit.matchEntire(first)
        if (attached != null) {
            val unit = availableUnits[attached.groupValues[2]] ?: return null
            return numeric(attached.groupValues[1], unit, 1)
        }
        if (digit.matches(first)) {
            val unit = availableUnits[words.getOrNull(1)]
            return numeric(first, unit, if (unit == null) 1 else 2)
        }
        if (first in setOf("половина", "половину", "пол")) {
            val unit = availableUnits[words.getOrNull(1)] ?: return null
            return Reading(Amount("0,5", unit), 2)
        }
        special[first]?.let {
            val unit = if (it.unit == null) availableUnits[words.getOrNull(1)] else null
            return Reading(it.copy(unit = unit ?: it.unit), if (unit == null) 1 else 2)
        }
        cardinal(words)?.let { (integer, size) ->
            if (words.drop(size).take(2) == listOf("с", "половиной")) {
                val unit = availableUnits[words.getOrNull(size + 2)]
                return Reading(Amount("$integer,5", unit), size + 2 + if (unit == null) 0 else 1)
            }
            val fraction = if (words.getOrNull(size) in setOf("целых", "целая")) cardinal(words.drop(size + 1)) else null
            if (fraction != null) {
                val (value, length) = fraction
                val end = size + length + 1
                val places = when (words.getOrNull(end)) {
                    "десятая", "десятых" -> 1
                    "сотая", "сотых" -> 2
                    "тысячная", "тысячных" -> 3
                    else -> 0
                }
                if (places > 0 && value.toString().length <= places) {
                    val unit = availableUnits[words.getOrNull(end + 1)]
                    val amount = "$integer,${value.toString().padStart(places, '0')}"
                    return Reading(Amount(amount, unit), end + 1 + if (unit == null) 0 else 1)
                }
            }
            val unit = availableUnits[words.getOrNull(size)]
            return Reading(Amount(integer.toString(), unit), size + if (unit == null) 0 else 1, invalid = integer == 0)
        }
        val unit = availableUnits[first]
        return if (unit != null && (first in singularUnits || voice && first in voiceSingular)) {
            Reading(Amount("1", unit), 1)
        } else null
    }

    private val extraUnits = mapOf(
        "зубч." to "зубч зубчик зубчика зубчиков зубчики зубчику зубчиком зубчиками зубчиках",
        "гол." to "гол головка головку головки головок головке головкой головками головок",
        "кор." to "кор коробка коробку коробки коробок коробке коробкой коробками",
        "пак." to "пак пакет пакета пакетов пакеты пакету пакетом пакетами",
        "кочан" to "кочан кочана кочанов кочаны кочану кочаном кочанами",
        "рул." to "рул рулон рулона рулонов рулоны рулону рулоном рулонами",
        "тюб." to "тюб тюбик тюбика тюбиков тюбики тюбику тюбиком тюбиками",
        "плит." to "плит плитка плитку плитки плиток плитке плиткой плитками",
        "банк." to "бан банк банка банку банки банок банке банкой банками баночка баночки баночек",
        "бут." to "бутылке бутылкой бутылками",
        "пач." to "пачке пачкой пачками",
        "уп." to "упаковке упаковкой упаковками",
        "пуч." to "пучку пучком пучки пучками",
        "кг" to "килограмму килограммом килограммами",
        "г" to "грамму граммом граммами",
        "л" to "литру литром литрами",
        "мл" to "миллилитру миллилитры миллилитрами",
        "шт." to "штуке штукой штуками",
    )
    private val voiceUnits = units + extraUnits.flatMap { (unit, forms) -> forms.split(' ').map { it to unit } }
    fun canonicalUnit(value: String): String = voiceUnits[value.removeSuffix(".")] ?: value
    private val voiceSingular = ("зубч зубчик гол головка головку кор коробка коробку пак кочан " +
        "рул рулон тюб тюбик плит плитка плитку банк литру килограмму грамму").split(' ').toSet()
    private val dozen = setOf("десяток", "десятка", "десятков", "десятки", "десятку")
    private val fractions = mapOf("четверть" to "0,25", "четверти" to "0,25", "треть" to "0,333", "трети" to "0,333")
    private val reverseUnits = setOf("килограмма", "килограммов", "литра", "литров", "граммов", "грамма",
        "миллилитров", "миллилитра", "штук", "пачки", "пачек", "бутылки", "бутылок", "упаковки", "упаковок")

    private fun readVoiceAmount(words: List<String>): Reading? {
        val first = words.firstOrNull() ?: return null
        val second = words.getOrNull(1)
        val third = words.getOrNull(2)
        if (first in reverseUnits) {
            val count = readAmountCore(words.drop(1), true)
            if (count != null && count.value.unit == null) {
                return count.copy(value = count.value.copy(unit = voiceUnits.getValue(first)), words = count.words + 1)
            }
        }
        if (second in dozen) {
            val count = readAmountCore(words.take(1), true)?.value?.quantity?.replace(',', '.')?.toBigDecimalOrNull()
            if (count != null && count.signum() > 0) {
                return Reading(Amount(count.multiply(java.math.BigDecimal.TEN).stripTrailingZeros().toPlainString()
                    .replace('.', ','), "шт."), 2)
            }
        }
        val fractionWords = if (first == "три" && second == "четверти") 2 else 1
        val fraction = if (fractionWords == 2) "0,75" else fractions[first] ?: return null
        val unit = voiceUnits[if (fractionWords == 2) third else second]
        return Reading(Amount(fraction, unit), fractionWords + if (unit == null) 0 else 1)
    }

    fun voiceAmount(text: String): Pair<String, String>? {
        val words = cleanItemName(text).split(' ').map(::key)
        val reading = readAmount(words, true) ?: return null
        val unit = reading.value.unit ?: return null
        return (reading.value.quantity to unit).takeIf { !reading.invalid && reading.words == words.size }
    }

    fun standaloneVoiceAmount(word: String) =
        key(word) in voiceUnits || readAmount(listOf(key(word)), true) != null

    fun gluedPrefixes(word: String): List<Pair<String, String>> {
        val text = key(word)
        if (text.length < 6 || text.any { !it.isLetter() } || standaloneVoiceAmount(text)) return emptyList()
        return buildList {
            for (split in 2..text.length - 3) {
                val prefix = text.take(split)
                val name = word.drop(split)
                if (startsAmount(prefix) || prefix in voiceSingular || prefix in fractions) add(prefix to name)
                for (boundary in 2..split - 2) {
                    val count = prefix.take(boundary)
                    val unit = prefix.drop(boundary)
                    if ((count in numbers || count in special || count in fractions) && unit in voiceUnits) {
                        add("$count $unit" to name)
                    }
                }
            }
        }.asReversed()
    }

    private fun cardinal(words: List<String>): Pair<Int, Int>? {
        var value = numbers[words.firstOrNull()] ?: return null
        var size = 1
        val next = numbers[words.getOrNull(size)]
        if (value >= 100 && next != null && next in 1..99) {
            value += next
            size++
        }
        val last = numbers[words.getOrNull(size)]
        if (value % 100 in 20..90 && value % 10 == 0 && last != null && last in 1..9) {
            value += last
            size++
        }
        return value to size
    }

    private fun numeric(raw: String, unit: String?, size: Int): Reading {
        val quantity = normalizeQuantity(raw)
        return Reading(Amount(quantity ?: raw, unit), size, numeric = true, invalid = quantity == null)
    }

    private fun key(token: String) = itemNameKey(token).trimEnd('.')

    fun nameForms(name: String): List<Pair<String, Int>> {
        val words = itemNameKey(name).split(' ')
        if (words.size > 5 || words.any { !cyrillic.matches(it) }) return emptyList()
        var forms = listOf("" to 0)
        for (token in words) {
            val alternatives = buildMap {
                put(token, 0)
                nounForms[token].orEmpty().forEach { put(it, 1) }
                for ((ending, replacements) in endings) {
                    if (token.length >= ending.length + 2 && token.endsWith(ending)) {
                        for (replacement in replacements) {
                            val form = token.dropLast(ending.length) + replacement
                            if (form !in this) put(form, 2)
                        }
                    }
                }
            }
            forms = forms.flatMap { (prefix, cost) ->
                alternatives.map { (form, extra) -> (prefix + " " + form).trimStart() to cost + extra }
            }.sortedBy { it.second }.take(384)
        }
        return forms.filter { it.second > 0 }
    }

    private val cyrillic = Regex("[а-яё-]+")
    private val nounForms = mapOf(
        "молока" to listOf("молоко"), "пива" to listOf("пиво"), "вина" to listOf("вино"),
        "яиц" to listOf("яйца", "яйцо"), "кур" to listOf("курица"),
        "перца" to listOf("перец"), "перцев" to listOf("перец", "перцы"),
        "огурцов" to listOf("огурцы", "огурец"), "огурца" to listOf("огурец", "огурцы"),
        "помидора" to listOf("помидоры", "помидор"),
        "яблок" to listOf("яблоки", "яблоко"), "яблока" to listOf("яблоки", "яблоко"),
        "моркови" to listOf("морковь"), "картошки" to listOf("картошка"),
        "масла" to listOf("масло"), "полотенец" to listOf("полотенца"),
    )
    private val endings = listOf(
        "ого" to listOf("ый", "ой", "ое"), "его" to listOf("ий", "ее"),
        "ому" to listOf("ый", "ой", "ое"), "ему" to listOf("ий", "ее"),
        "ую" to listOf("ая"), "юю" to listOf("яя"),
        "ой" to listOf("ая"), "ей" to listOf("я", "и", "яя"),
        "ных" to listOf("ные", "ный"), "ых" to listOf("ые", "ый"), "их" to listOf("ие", "ий"),
        "ов" to listOf("ы", "и", ""), "ев" to listOf("и", "й", ""),
        "ами" to listOf("ы", "и", "а", "о"), "ями" to listOf("и", "я", "ь", "е"),
        "ок" to listOf("ки", "ка"), "а" to listOf("", "ы", "о"),
        "я" to listOf("ь", "й", "е", "и"), "ы" to listOf("а"), "и" to listOf("а", "я", "ь"),
        "у" to listOf("а"), "ю" to listOf("я"),
    )
}

internal fun normalizeQuantity(text: String): String? {
    val input = text.trim().replace(',', '.')
    if (input.length > 32 || !Regex("\\+?\\d+(?:\\.\\d+|/\\d+)?").matches(input)) return null
    val parts = input.split('/')
    val numerator = parts.first().toBigDecimalOrNull() ?: return null
    if (numerator.signum() <= 0) return null
    val denominator = parts.getOrNull(1)?.toBigDecimalOrNull()
    if (denominator == null) return numerator.stripTrailingZeros().toPlainString().replace('.', ',')
    if (denominator.signum() <= 0) return null
    return try {
        numerator.divide(denominator).stripTrailingZeros().toPlainString().replace('.', ',')
    } catch (_: ArithmeticException) {
        "${numerator.toPlainString()}/${denominator.toPlainString()}"
    }
}
