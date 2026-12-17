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
    if (draft.variants.isEmpty()) return VoiceRecognition(analyze(draft.text, ignored), draft.text)
    val sourceRows = draft.parts.map { analyze(it, ignored) }
    val rows = sourceRows.toMutableList()
    val chosen = draft.parts.toMutableList()
    var budget = 8
    for ((index, alternatives) in draft.variants) {
        if (index !in rows.indices || alternatives.isEmpty()) continue
        if (trace != null) trace("recognizer part=$index alternatives=" + alternatives.joinToString {
            "${it.text} confidence=${it.confidence}"
        })
        val original = sourceRows[index]
        val before = alternativeScore(original, alternatives.first().confidence)
        var score = before
        for ((text, confidence) in alternatives.drop(1).take(minOf(budget, MAX_SPEECH_RESULTS - 1))) {
            budget--
            val parsed = analyze(text, ignored)
            val preserved = preservesProducts(original, parsed)
            val quality = alternativeScore(parsed, confidence)
            if (preserved && quality >= before + 3 && quality > score) {
                score = quality
                rows[index] = parsed
                chosen[index] = text
            }
            trace?.invoke("alternative part=$index quality=$quality original=$before detailsPreserved=$preserved")
        }
    }
    val text = chosen.joinToString("\n")
    val changed = chosen != draft.parts
    if (trace != null) trace("recognizer selected=$text reason=" +
        if (changed) "better structured parse; original available in preview" else "original retained")
    return VoiceRecognition(rows.flatten(), text, sourceRows.flatten().takeIf { changed })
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

private fun preservesProducts(original: List<PurchaseDraftRow>, alternative: List<PurchaseDraftRow>): Boolean {
    if (original.size != alternative.size || original.isEmpty()) return false
    return original.zip(alternative).all { (before, after) ->
        before.quantity == after.quantity && before.unit == after.unit &&
            itemNameKey(before.note) == itemNameKey(after.note) &&
            before.name.split(' ').size == after.name.split(' ').size &&
            (before.productId == null || before.productId == after.productId) &&
            (before.setMatch == null || before.setMatch.template.set.id == after.setMatch?.template?.set?.id) &&
            (before.options.isEmpty() || before.options.any { it.productId == after.productId }) &&
            samePercentVariant(before.name, after.name) &&
            // Отрицание и неизвестное многословное название остаются доступны в исходном виде.
            !negation.containsMatchIn(before.original) &&
            (' ' !in before.enteredName || itemNameKey(before.enteredName) == itemNameKey(after.enteredName))
    }
}

private val negation = Regex("(?<![а-яё])(?:не|нет|вместо|или|кроме|убери|удали|замени)(?![а-яё])", RegexOption.IGNORE_CASE)
