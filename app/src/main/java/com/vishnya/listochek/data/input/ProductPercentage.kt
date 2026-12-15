package com.vishnya.listochek.data.input

import com.vishnya.listochek.data.cleanItemName
import com.vishnya.listochek.data.itemNameKey

internal data class ProductPercentage(val base: String, val value: String) {
    val name get() = "$base $value%"
}

private val percentageWords = Regex("процент(?:а|ов|у|ом|е|ы|ам|ами|ах)?")
private val percentageAdjective = Regex(
    "(.+?)процентн(?:ый|ая|ое|ые|ого|ой|ому|ым|ую|ом|ых|ыми|ою|а|о|ы)",
)
private val decimal = Regex("\\d+(?:[,.]\\d+)?")
private val digitsWithPercent = Regex("$decimal\\s*%")

internal fun productPercentage(name: String): ProductPercentage? {
    if ('%' !in name && !name.contains("процент", ignoreCase = true)) return null
    val words = cleanItemName(name).split(' ')
    if (words.size < 2) return null

    // Характеристика стоит на краю названия. Остальные слова сохраняют свой порядок и написание.
    for (size in minOf(8, words.lastIndex) downTo 1) {
        val prefix = percentageValue(words.take(size))
        if (prefix != null) return percentageName(words.drop(size), prefix)
        val suffix = percentageValue(words.takeLast(size))
        if (suffix != null) return percentageName(words.dropLast(size), suffix)
    }
    return null
}

private fun percentageName(base: List<String>, value: String): ProductPercentage? {
    val name = base.joinToString(" ")
    if (name.none(Char::isLetter) || '%' in name) return null
    return ProductPercentage(name, value)
}

private fun percentageValue(words: List<String>): String? {
    val keys = words.map { itemNameKey(it).replace('ё', 'е') }
    val number = keys.joinToString(" ")
    if (digitsWithPercent.matches(number)) return decimalPercentage(number.substringBefore('%').trimEnd())
    if (keys.size > 1 && percentageWords.matches(keys.last())) {
        return RussianPurchaseGrammar.percentageNumber(keys.dropLast(1))
    }
    if (keys.size != 1) return null
    val stem = percentageAdjective.matchEntire(number)?.groupValues?.get(1)?.trimEnd('-') ?: return null
    return decimalPercentage(stem) ?: RussianPurchaseGrammar.percentageStem(stem)
}

internal fun decimalPercentage(number: String): String? =
    number.takeIf { it.length <= 32 && decimal.matches(it) }?.replace(',', '.')?.toBigDecimalOrNull()
        ?.stripTrailingZeros()?.toPlainString()?.replace('.', ',')

internal fun purchaseNameKey(name: String): String = itemNameKey(productPercentage(name)?.name ?: name)
