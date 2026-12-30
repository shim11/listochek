package com.vishnya.listochek.data.input

import com.vishnya.listochek.data.catalog.CatalogSnapshot
import com.vishnya.listochek.data.cleanItemName
import com.vishnya.listochek.data.itemNameKey
import com.vishnya.listochek.data.local.VoiceCorrection
import com.vishnya.listochek.data.local.ProductSetTemplate
import java.util.Locale

internal enum class AdditionMode { Immediate, Preview, Hybrid }
internal enum class SpeechMethod { Automatic, Local, System }

internal data class VoiceOptions(
    val language: String = "ru-RU",
    val addition: AdditionMode = AdditionMode.Hybrid,
    val method: SpeechMethod = SpeechMethod.Automatic,
    val diagnostics: Boolean = false,
)

internal data class PurchaseChoice(val productId: String, val name: String)

internal data class PurchaseDraftRow(
    val original: String,
    val name: String,
    val quantity: String = "",
    val unit: String = "",
    val productId: String? = null,
    val options: List<PurchaseChoice> = emptyList(),
    val needsReview: Boolean = false,
    val included: Boolean = true,
    val enteredName: String = name,
    val useOwnName: Boolean = false,
    val rememberAlias: Boolean = false,
    val offerAlias: Boolean = false,
    val aliasAllowed: Boolean = false,
    val explicitName: Boolean = false,
    val note: String = "",
    val voiceSpelling: String? = null,
    val voiceLanguage: String? = null,
    val rememberVoice: Boolean = false,
    val appliedCorrection: VoiceCorrection? = null,
    val voiceLabel: String? = null,
    val setMatch: SetMatch? = null,
    val setOptions: List<SetMatch> = emptyList(),
    val sourceSet: SetIngredientSource? = null,
    val templateIngredient: Boolean = false,
) {
    val status get() = when {
        needsReview -> PurchaseRowStatus.Ambiguous
        productId != null -> PurchaseRowStatus.Catalog
        else -> PurchaseRowStatus.New
    }
    val alias: String? get() = enteredName.takeIf { offerAlias && productId != null && itemNameKey(it) != itemNameKey(name) }
    val valid: Boolean get() = !needsReview && setMatch == null && (productId != null || name.any(Char::isLetter)) &&
        (quantity.isBlank() || normalizeQuantity(quantity) != null) &&
        (unit.isBlank() || quantity.isNotBlank() || templateIngredient || sourceSet != null)

    fun choose(choice: PurchaseChoice) = copy(
        name = choice.name, productId = choice.productId, needsReview = false,
        useOwnName = false, rememberAlias = false, offerAlias = aliasAllowed, explicitName = false,
        rememberVoice = voiceSpelling != null, appliedCorrection = null, voiceLabel = null,
        setOptions = emptyList(),
    )

    fun chooseOwnName() = copy(
        name = if (explicitName) enteredName else ordinaryName(enteredName),
        productId = null, needsReview = false, useOwnName = true, rememberAlias = false, offerAlias = false,
        rememberVoice = false, appliedCorrection = null, voiceLabel = null,
        setOptions = emptyList(),
    )

    fun toAddition() = PurchaseAddition(
        name, productId, normalizeQuantity(quantity), unit.trim().ifEmpty { null },
        alias?.takeIf { rememberAlias }, useOwnName, explicitName = explicitName,
        note = note.trim().ifEmpty { null },
        voiceLabel = voiceLabel,
        voiceCorrection = if (rememberVoice && voiceLanguage != null && voiceSpelling != null) {
            (sourceSet?.id ?: productId)?.let {
                NewVoiceCorrection(voiceLanguage, voiceSpelling, it, isSet = sourceSet != null)
            }
        } else null,
        appliedCorrection = appliedCorrection,
        sourceSet = sourceSet,
    )
}

internal enum class PurchaseRowStatus { Catalog, New, Ambiguous }

internal data class PurchaseAddition(
    val name: String,
    val productId: String? = null,
    val quantity: String? = null,
    val unit: String? = null,
    val alias: String? = null,
    val useOwnName: Boolean = false,
    val previewIndex: Int = -1,
    val duplicateDecision: DuplicateDecision? = null,
    val explicitName: Boolean = false,
    val note: String? = null,
    val voiceCorrection: NewVoiceCorrection? = null,
    val appliedCorrection: VoiceCorrection? = null,
    val reviewedNote: NoteReview? = null,
    val voiceLabel: String? = null,
    val sourceSet: SetIngredientSource? = null,
    val history: com.vishnya.listochek.data.local.PurchaseHistoryEntity? = null,
)

internal data class NewVoiceCorrection(
    val language: String, val spelling: String, val productId: String, val isSet: Boolean = false,
)
internal data class NoteReview(val existing: String?, val incoming: String?)

internal class PurchaseMatcher(
    private val catalog: CatalogSnapshot,
    languageTag: String,
    private val voiceLanguage: String? = null,
    corrections: List<VoiceCorrection> = emptyList(),
    private val activeProducts: Set<String> = emptySet(),
    private val trace: ((String) -> Unit)? = null,
    private val checkCancelled: () -> Unit = {},
    sets: List<ProductSetTemplate> = emptyList(),
) {
    private val russian = languageTag.substringBefore('-').equals("ru", ignoreCase = true)
    private val forms = mutableMapOf<String, List<PurchaseChoice>>()

    private val exactMatches = mutableMapOf<String, List<PurchaseChoice>>()
    private val phonetics = mutableMapOf<String, List<PurchaseChoice>>()
    private val correctionBySpelling = corrections.filter { it.language == voiceLanguage }.associateBy { it.spellingKey }
    private val setIndex = ProductSetIndex(sets)
    private val maxNameWords = maxOf(catalog.maxInputNameWords, setIndex.maxNameWords)

    fun analyze(text: String, ignored: (String, String) -> Unit = { _, _ -> }): List<PurchaseDraftRow> {
        val voice = voiceLanguage != null && russian
        val candidate: ((String) -> Boolean)? = if (voice) ({
            alternatives(it).isNotEmpty() || setIndex.phonetic(it).isNotEmpty()
        }) else null
        val analyzer = PurchaseAnalyzer(if (russian) "ru" else "", maxNameWords, ::nameMatch, ignored, candidate)
        val start = if (trace != null) System.nanoTime() else 0L
        val parsed = if (candidate != null) VoicePurchaseParser(analyzer, ::nameMatch, candidate, trace, maxNameWords).parse(text)
            else analyzer.parse(text)
        if (trace != null) trace("segmentationUs=${(System.nanoTime() - start) / 1_000}")
        val matchStart = if (trace != null) System.nanoTime() else 0L
        val rows = parsed.map { matchSet(it, match(it)) }
        if (trace != null) trace("matchingUs=${(System.nanoTime() - matchStart) / 1_000}")
        return rows
    }

    // Structural edits match the selected phrase as a single name, without re-segmenting it.
    fun matchPhrase(name: String): PurchaseDraftRow = match(ParsedPurchase(name, cleanItemName(name)))

    fun splitRow(row: PurchaseDraftRow, afterWord: Int): List<PurchaseDraftRow> {
        val words = cleanItemName(row.name).split(' ')
        require(afterWord in 1 until words.size)
        return listOf(
            matchPhrase(words.take(afterWord).joinToString(" ")).copy(
                quantity = row.quantity, unit = row.unit, note = row.note,
                included = row.included, templateIngredient = row.templateIngredient,
            ),
            matchPhrase(words.drop(afterWord).joinToString(" ")).copy(
                included = row.included, templateIngredient = row.templateIngredient,
            ),
        )
    }

    fun mergeRows(first: PurchaseDraftRow, second: PurchaseDraftRow): PurchaseDraftRow {
        val firstHasAmount = first.quantity.isNotBlank() || first.unit.isNotBlank()
        val bothAmounts = firstHasAmount && (second.quantity.isNotBlank() || second.unit.isNotBlank())
        val amountNote = if (bothAmounts) {
            "${second.name}: ${second.quantity} ${second.unit}".trim()
        } else ""
        val nextName = second.name.let { if (it.drop(1).none(Char::isUpperCase)) it.replaceFirstChar(Char::lowercase) else it }
        return matchPhrase(first.name + " " + nextName).copy(
            quantity = if (firstHasAmount) first.quantity else second.quantity,
            unit = if (firstHasAmount) first.unit else second.unit,
            note = listOf(first.note, second.note, amountNote).filter(String::isNotBlank).joinToString("; "),
            included = first.included || second.included,
            templateIngredient = first.templateIngredient,
        ).let { if (bothAmounts) it.copy(needsReview = true) else it }
    }

    fun editName(row: PurchaseDraftRow, value: String): PurchaseDraftRow {
        val match = match(ParsedPurchase(row.original, cleanItemName(value)))
        return row.copy(
            name = value, enteredName = value, productId = match.productId, options = match.options,
            needsReview = match.needsReview, useOwnName = false, rememberAlias = false, offerAlias = false,
            aliasAllowed = match.aliasAllowed, explicitName = true,
            voiceSpelling = null, rememberVoice = false, appliedCorrection = null, voiceLabel = null,
            setOptions = emptyList(),
        )
    }

    private fun nameMatch(name: String): Int {
        checkCancelled()
        return when {
            exact(name).isNotEmpty() || learned(name) != null || setIndex.exact(name).isNotEmpty() ||
                setCorrection(name) != null -> PurchaseAnalyzer.EXACT_NAME
            grammatical(name).isNotEmpty() -> PurchaseAnalyzer.INFLECTED_NAME
            else -> PurchaseAnalyzer.UNKNOWN_NAME
        }
    }

    private fun learned(name: String) = correctionBySpelling[itemNameKey(name)]
        ?.takeIf { !it.isSet && catalog.containsProduct(it.productId) && exact(name).isEmpty() }

    private fun setCorrection(name: String) = correctionBySpelling[itemNameKey(name)]
        ?.takeIf { it.isSet && setIndex.contains(it.productId) }

    private fun matchSet(item: ParsedPurchase, row: PurchaseDraftRow): PurchaseDraftRow {
        if (item.needsReview) return row
        val exactSet = setIndex.exact(item.name)
        val exactProducts = exact(item.name)
        val correction = setCorrection(item.name)
        val productCorrection = learned(item.name)
        val correctedSet = correction?.let { setIndex.byId(it.productId, it) }
        val direct = (exactSet + listOfNotNull(correctedSet)).distinctBy { it.template.set.id }
        val phonetic = if (voiceLanguage != null && direct.isEmpty() && exactProducts.isEmpty() &&
            row.productId == null) setIndex.phonetic(item.name) else emptyList()
        val candidates = direct.ifEmpty { phonetic }
        if (candidates.isEmpty()) return row
        val productChoices = exactProducts.ifEmpty {
            if (productCorrection != null || phonetic.isNotEmpty()) {
                listOfNotNull(row.productId?.let { PurchaseChoice(it, row.name) }).ifEmpty { row.options }
            } else emptyList()
        }
        if (direct.size == 1 && productChoices.isEmpty()) return row.copy(setMatch = direct.single())
        return row.copy(
            productId = null, needsReview = true, options = productChoices, setOptions = candidates,
            voiceSpelling = item.name.takeIf { phonetic.isNotEmpty() },
        )
    }

    private fun alternatives(name: String) = phonetics.getOrPut(itemNameKey(name)) {
        if (voiceLanguage == null) emptyList() else catalog.voiceCandidates(name, activeProducts, trace)
            .mapNotNull { id -> catalog.inputLabel(id)?.let { PurchaseChoice(id, it) } }
    }

    private fun match(item: ParsedPurchase): PurchaseDraftRow {
        val expected = if (voiceLanguage != null && item.quantity != null &&
            item.unit == "банк." && itemNameKey(item.name) == "тунца" && exact(item.name).isEmpty()) {
            item.copy(name = "тунец")
        } else item
        return matchNameAndDetails(expected)
    }

    private fun matchNameAndDetails(item: ParsedPurchase): PurchaseDraftRow {
        val exact = exact(item.name)
        val learned = learned(item.name)
        val learnedChoice = learned?.let { entry ->
            catalog.inputLabel(entry.productId)?.let { PurchaseChoice(entry.productId, it) }
        }
        if (learnedChoice != null) trace?.invoke("correction=${item.name} product=${learnedChoice.productId}")
        val matches = exact.ifEmpty { listOfNotNull(learnedChoice).ifEmpty { grammatical(item.name) } }
        val product = matches.singleOrNull()
        val phonetic = if (voiceLanguage != null && matches.isEmpty()) {
            alternatives(item.name)
        } else emptyList()
        val percentage = productPercentage(item.name)
        val base = percentage?.base?.let { rawBase ->
            exact(rawBase).ifEmpty { grammatical(rawBase) }.singleOrNull()?.name
        }
        val label = product?.name?.let { known ->
            if (item.note?.startsWith("По ") == true && itemNameKey(item.name) in setOf("вода", "воды") &&
                known == "Питьевая вода") "Вода" else known
        }
        val name = label ?: percentage?.copy(base = base ?: percentage.base)?.name ?: item.name
        val options = if (product == null) (matches + phonetic).ifEmpty {
            if (voiceLanguage != null) emptyList()
            else catalog.closeInputNames(item.name).mapNotNull { id ->
                catalog.inputLabel(id)?.takeIf { samePercentVariant(item.name, it) }?.let { PurchaseChoice(id, it) }
            }
        } else emptyList()
        val needsReview = item.needsReview || options.isNotEmpty()
        return PurchaseDraftRow(
            original = item.original,
            name = if (product != null || item.needsReview) name else ordinaryName(name),
            quantity = item.quantity.orEmpty(),
            unit = item.unit.orEmpty(),
            productId = product?.productId,
            options = options,
            needsReview = needsReview,
            enteredName = item.name,
            aliasAllowed = voiceLanguage == null && matches.isEmpty() && !item.needsReview && percentage == null,
            note = item.note.orEmpty(),
            voiceLanguage = voiceLanguage,
            voiceSpelling = item.name.takeIf { voiceLanguage != null && matches.isEmpty() && options.isNotEmpty() },
            appliedCorrection = learned,
            voiceLabel = label?.takeIf { it != product?.name },
        )
    }

    private fun exact(name: String) = exactMatches.getOrPut(name) {
        catalog.inputOwners(name).map { id -> PurchaseChoice(id, catalog.inputLabel(id, name) ?: name) }
    }

    private fun grammatical(name: String): List<PurchaseChoice> {
        if (!russian) return emptyList()
        return forms.getOrPut(itemNameKey(name)) {
            val percentage = productPercentage(name)
            val ranked = RussianPurchaseGrammar.nameForms(percentage?.base ?: name).flatMap { (form, cost) ->
                val candidate = percentage?.copy(base = form)?.name ?: form
                catalog.inputOwners(candidate).map { id ->
                    PurchaseChoice(id, catalog.inputLabel(id, candidate) ?: candidate) to cost
                }
            }
            val best = ranked.minOfOrNull { it.second }
            ranked.filter { it.second == best }.map { it.first }.distinctBy { it.productId }
        }
    }
}

private fun ordinaryName(name: String): String = if (name.firstOrNull()?.isLowerCase() == true &&
    name.none(Char::isUpperCase)) name.replaceFirstChar { it.titlecase(Locale.ROOT) } else name

internal fun AdditionMode.requiresPreview(
    rows: List<PurchaseDraftRow>, continuous: Boolean,
): Boolean = continuous || this == AdditionMode.Preview || rows.any { !it.valid } ||
    rows.any { it.sourceSet != null } || this == AdditionMode.Hybrid && rows.size > 1

internal fun mergePurchases(first: PurchaseAddition, next: PurchaseAddition) = first.copy(
    quantity = next.quantity ?: first.quantity,
    unit = next.unit ?: first.unit,
    note = mergePurchaseNotes(first.note, next.note),
)
