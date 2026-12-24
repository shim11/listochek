package com.vishnya.listochek.data.input

import com.vishnya.listochek.data.itemNameKey

internal data class VoiceRecognition(
    val rows: List<PurchaseDraftRow>,
    val selectedText: String,
    val originalRows: List<PurchaseDraftRow>? = null,
)

internal fun PurchaseMatcher.recognize(
    draft: SpeechDraft, trace: ((String) -> Unit)? = null,
): VoiceRecognition {
    val ignored: (String, String) -> Unit = { fragment, reason -> trace?.invoke("ignored=$fragment reason=$reason") }
    // A recognizer can end a segment between the amount and the product name.
    // Feed its parts to the existing matcher as one spoken phrase.
    val sourceText = draft.parts.joinToString(" ")
    val sourceRows = analyze(sourceText, ignored)
    if (draft.variants.isEmpty()) return VoiceRecognition(sourceRows, sourceText)
    var rows = sourceRows
    val chosen = draft.parts.toMutableList()
    var budget = 8
    for ((index, alternatives) in draft.variants) {
        if (index !in chosen.indices || alternatives.isEmpty()) continue
        if (trace != null) trace("recognizer part=$index alternatives=" + alternatives.joinToString {
            "${it.text} confidence=${it.confidence}"
        })
        val original = rows
        val before = alternativeScore(original, alternatives.first().confidence)
        var score = before
        for ((text, confidence) in alternatives.drop(1).take(minOf(budget, MAX_SPEECH_RESULTS - 1))) {
            budget--
            val candidate = chosen.toMutableList().apply { this[index] = text }
            val parsed = analyze(candidate.joinToString(" "), ignored)
            val rejection = preservationFailure(original, parsed)
            val preserved = rejection == null
            val quality = alternativeScore(parsed, confidence)
            // Recovering only a missing unit removes one unknown row (+1) and adds the unit (+1).
            val minimumGain = if (parsed.size < original.size && preserved) 2 else 3
            val accepted = preserved && quality >= before + minimumGain && quality > score
            val reason = when {
                rejection != null -> rejection
                quality < before + minimumGain -> "insufficient quality improvement (required=$minimumGain)"
                quality <= score -> "better alternative already selected"
                parsed.size < original.size -> "accepted amount repair"
                else -> "accepted"
            }
            if (accepted) {
                score = quality
                rows = parsed
                chosen[index] = text
            }
            trace?.invoke("alternative part=$index quality=$quality original=$before detailsPreserved=$preserved reason=$reason")
        }
    }
    val text = chosen.joinToString(" ")
    val changed = chosen != draft.parts
    if (trace != null) trace("recognizer selected=$text reason=" +
        if (changed) "better structured parse; original available in preview" else "original retained")
    return VoiceRecognition(rows, text, sourceRows.takeIf { changed })
}

private fun alternativeScore(rows: List<PurchaseDraftRow>, confidence: Float?): Int =
    rows.sumOf { row ->
        (if (row.productId != null || row.setMatch != null) 3
            else if (row.options.isNotEmpty() || row.setOptions.isNotEmpty()) 1 else -1) +
            (if (row.needsReview) -3 else 0) +
            (if (row.quantity.isNotEmpty()) 2 else 0) +
            (if (row.unit.isNotEmpty()) 1 else 0) +
            (if (row.note.isNotEmpty()) 1 else 0)
    } + if ((confidence ?: 0f) >= 0.8f) 1 else 0

private fun preservationFailure(original: List<PurchaseDraftRow>, alternative: List<PurchaseDraftRow>): String? {
    if (original.isEmpty()) return "empty original"
    var index = 0
    for (after in alternative) {
        val before = original.getOrNull(index) ?: return "additional product=${after.name}"
        val failure = rowFailure(before, after)
        if (failure == null) {
            index++
            continue
        }
        val next = original.getOrNull(index + 1)
        if (next != null && (repairsAmount(before, next, after, prefix = true) ||
                repairsAmount(next, before, after, prefix = false))) {
            index += 2
            continue
        }
        return "row=${index + 1} ${before.name}: $failure"
    }
    return original.getOrNull(index)?.let { "missing product=${it.name}" }
}

private fun rowFailure(before: PurchaseDraftRow, after: PurchaseDraftRow): String? = when {
    before.productId != null && before.productId != after.productId -> "known product changed to ${after.name}"
    before.setMatch != null && before.setMatch.template.set.id != after.setMatch?.template?.set?.id -> "set changed"
    before.options.isNotEmpty() && before.options.none { it.productId == after.productId } && before != after ->
        "product outside original choices"
    before.setOptions.isNotEmpty() && before != after -> "set choices changed"
    before.productId == null && before.setMatch == null && before.options.isEmpty() &&
        before.setOptions.isEmpty() && itemNameKey(before.enteredName) != itemNameKey(after.enteredName) &&
        (after.productId == null || !closeWord(itemNameKey(before.enteredName), itemNameKey(after.enteredName))) ->
        "unknown product changed to ${after.name}"
    before.quantity != after.quantity -> "quantity changed (${before.quantity} -> ${after.quantity})"
    before.unit != after.unit -> "unit changed (${before.unit} -> ${after.unit})"
    itemNameKey(before.note) != itemNameKey(after.note) -> "note changed"
    before.name.split(' ').size != after.name.split(' ').size -> "product word count changed"
    !samePercentVariant(before.name, after.name) -> "percentage changed"
    negation.containsMatchIn(before.original) -> "negation or self correction"
    ' ' in before.enteredName && itemNameKey(before.enteredName) != itemNameKey(after.enteredName) ->
        "multiword name changed"
    else -> null
}

// A removed row must correspond to words that actually became an amount of its neighbouring product.
private fun repairsAmount(
    fragment: PurchaseDraftRow, product: PurchaseDraftRow, after: PurchaseDraftRow, prefix: Boolean,
): Boolean {
    if (fragment.productId != null || fragment.setMatch != null || fragment.options.isNotEmpty() ||
        fragment.setOptions.isNotEmpty() || fragment.needsReview || fragment.quantity.isNotEmpty() ||
        fragment.unit.isNotEmpty() || fragment.note.isNotEmpty() || negation.containsMatchIn(fragment.original) ||
        itemNameKey(fragment.original) != itemNameKey(fragment.enteredName)) return false
    if (product.productId == null || after.productId != product.productId || after.needsReview ||
        product.quantity.isNotEmpty() && product.quantity != after.quantity ||
        product.unit.isNotEmpty() && product.unit != after.unit ||
        product.quantity == after.quantity && product.unit == after.unit ||
        rowFailure(product, after.copy(quantity = product.quantity, unit = product.unit)) != null) return false
    val name = itemNameKey(product.original)
    val corrected = itemNameKey(after.original)
    val amount = if (prefix) {
        corrected.takeIf { it.endsWith(" $name") }?.removeSuffix(" $name")
    } else {
        corrected.takeIf { it.startsWith("$name ") }?.removePrefix("$name ")
    } ?: return false
    val originalWords = itemNameKey(fragment.original).split(' ')
    val amountWords = amount.split(' ')
    if (originalWords.size != amountWords.size) return false
    var remaining = 2
    for (index in originalWords.indices) {
        val heard = originalWords[index]
        val fixed = amountWords[index]
        if (heard == fixed) continue
        if (remaining == 0 || !closeWord(heard, fixed, remaining)) return false
        remaining -= if (closeWord(heard, fixed)) 1 else 2
    }
    return true
}

private fun closeWord(first: String, second: String, limit: Int = 1): Boolean {
    if (minOf(first.length, second.length) < 4 || !first.all(Char::isLetter) || !second.all(Char::isLetter)) return false
    return withinEdits(first, second, 0, 0, limit)
}

// Skip equal letters together. Only a mismatch consumes an edit and branches.
private fun withinEdits(first: String, second: String, start: Int, otherStart: Int, limit: Int): Boolean {
    var i = start
    var j = otherStart
    while (i < first.length && j < second.length && first[i] == second[j]) {
        i++
        j++
    }
    if (i == first.length || j == second.length) return first.length - i + second.length - j <= limit
    if (limit == 0) return false
    return withinEdits(first, second, i + 1, j + 1, limit - 1) ||
        withinEdits(first, second, i + 1, j, limit - 1) ||
        withinEdits(first, second, i, j + 1, limit - 1)
}

private val negation = Regex("(?<![а-яё])(?:не|нет|вместо|или|кроме|убери|удали|замени)(?![а-яё])", RegexOption.IGNORE_CASE)
