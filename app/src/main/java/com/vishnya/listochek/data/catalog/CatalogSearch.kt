package com.vishnya.listochek.data.catalog

import com.vishnya.listochek.data.itemNameKey
import com.vishnya.listochek.data.input.purchaseNameKey
import kotlin.math.abs
import kotlin.math.ln1p
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class SearchProduct(
    val id: String,
    val label: String,
    val categoryId: String,
    val terms: Set<String>,
    val popularity: Int = 0,
    val additions: Long = 0,
    val lastAddedAt: Long? = null,
)

internal enum class CatalogMatch { EXACT, PREFIX, WORD_PREFIX, SUBSTRING, TYPO }

internal enum class SuggestionState { NEW, ACTIVE, PURCHASED }

internal data class ProductSuggestion(
    val productId: String,
    val label: String,
    val match: CatalogMatch,
    val state: SuggestionState,
)

internal class CatalogSearch(private val products: List<SearchProduct>) {
    private val exactNames = buildMap<String, List<String>> {
        products.forEach { product ->
            product.terms.forEach { term -> put(term, get(term).orEmpty() + product.id) }
        }
    }
    private val percentageNames = buildMap<String, Set<String>> {
        for ((term, ids) in exactNames) {
            val normalized = purchaseNameKey(term)
            if (normalized != term || term.endsWith('%')) put(normalized, get(normalized).orEmpty() + ids)
        }
    }

    fun historyMatches(query: String): List<String> =
        products.asSequence().filter { query in itemNameKey(it.label) || it.terms.any { term -> query in term } }
            .map { it.id }.take(900).toList()

    fun exact(name: String): String? = owners(name).singleOrNull()

    fun owners(name: String): List<String> =
        (exactNames[itemNameKey(name)] ?: percentageNames[purchaseNameKey(name)].orEmpty().toList()).distinct()

    fun closeInputNames(name: String): List<String> {
        val key = itemNameKey(name)
        if (key.length !in 4..80 || key.any(Char::isDigit)) return emptyList()
        val words = key.count { it == ' ' }
        return products.asSequence().filter { product ->
            product.terms.any { it.count { char -> char == ' ' } == words && withinDistance(key, it, 1) }
        }.take(5).map { it.id }.toList()
    }

    suspend fun suggest(
        input: String,
        now: Long,
        states: Map<String, SuggestionState> = emptyMap(),
        limit: Int = 5,
    ): List<ProductSuggestion> {
        val query = itemNameKey(input)
        if (query.isEmpty()) return emptyList()
        val equivalent = owners(input).toSet()
        val context = currentCoroutineContext()
        return products.mapNotNull { product ->
            context.ensureActive()
            val match = if (product.id in equivalent) CatalogMatch.EXACT
                else match(product.terms, query) ?: return@mapNotNull null
            RankedProduct(product, match, score(product, now))
        }.sortedWith(compareBy<RankedProduct> { it.match }
            .thenByDescending { it.score }
            .thenBy { it.product.id })
            .take(limit)
            .map {
                ProductSuggestion(it.product.id, it.product.label, it.match, states[it.product.id] ?: SuggestionState.NEW)
            }
    }

    private fun match(terms: Set<String>, query: String): CatalogMatch? = when {
        query in terms -> CatalogMatch.EXACT
        terms.any { it.startsWith(query) } -> CatalogMatch.PREFIX
        terms.any { term -> words.split(term).any { it.startsWith(query) } } -> CatalogMatch.WORD_PREFIX
        terms.any { query in it } -> CatalogMatch.SUBSTRING
        query.length >= 4 && terms.any { term ->
            val maxEdits = if (query.length >= 6) 2 else 1
            withinDistance(query, term, maxEdits) ||
                words.split(term).any { withinDistance(query, it, maxEdits) }
        } -> CatalogMatch.TYPO
        else -> null
    }

    private fun score(product: SearchProduct, now: Long): Double {
        if (product.additions == 0L) return product.popularity / 100.0
        // Логарифм смягчает влияние давней привычки. Недавний выбор даёт до 2 баллов,
        // его вклад уменьшается вдвое за 14 дней. Популярность остаётся слабым довеском.
        val days = product.lastAddedAt?.let { (now - it).coerceAtLeast(0) / 86_400_000.0 }
        val recency = if (days == null) 0.0 else 2.0 / (1.0 + days / 14.0)
        return 1.0 + 3.0 * ln1p(product.additions.toDouble()) + recency + product.popularity / 1000.0
    }

    private data class RankedProduct(val product: SearchProduct, val match: CatalogMatch, val score: Double)

    private companion object {
        val words = Regex("[\\s\\p{Pd}]+")
    }
}

private fun withinDistance(a: String, b: String, limit: Int): Boolean {
    if (abs(a.length - b.length) > limit) return false
    var beforePrevious = IntArray(b.length + 1)
    var previous = IntArray(b.length + 1) { it }
    var current = IntArray(b.length + 1)
    // Ограниченный Дамерау — Левенштейн (OSA): три строки матрицы хранят
    // стоимость вставки, удаления, замены и перестановки соседних символов.
    for (i in 1..a.length) {
        current[0] = i
        for (j in 1..b.length) {
            val cost = if (a[i - 1] == b[j - 1]) 0 else 1
            current[j] = minOf(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + cost)
            if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) {
                current[j] = minOf(current[j], beforePrevious[j - 2] + 1)
            }
        }
        val reuse = beforePrevious
        beforePrevious = previous
        previous = current
        current = reuse
    }
    return previous[b.length] <= limit
}
