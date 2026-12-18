package com.vishnya.listochek.data.catalog

import android.content.res.AssetManager
import com.vishnya.listochek.data.input.VoiceName
import com.vishnya.listochek.data.input.VoiceNameIndex

internal const val OTHER_CATEGORY = "other"

internal data class CatalogSettings(
    val interfaceLanguage: String = "ru",
    val regions: Set<String> = setOf("IL"),
    val voiceLanguage: String? = null,
    val searchLanguages: Set<String> = setOf("ru", "he", "en"),
)

internal data class CatalogCategory(val id: String, val names: Map<String, String>) {
    fun label(language: String) = names[language] ?: names.getValue("ru")
}

internal data class CatalogProduct(
    val id: String,
    val categoryId: String,
    val popularity: Int,
    val region: String?,
    val names: Map<String, String>,
    val aliases: Map<String, List<String>> = emptyMap(),
    val israeliRussianAliases: List<String> = emptyList(),
) {
    fun label(language: String) = names[language] ?: names.getValue("ru")
}

internal fun CatalogProduct.searchAliases(settings: CatalogSettings): List<String> =
    aliases.filterKeys { it in settings.searchLanguages }.values.flatten() +
        israeliRussianAliases.takeIf { "IL" in settings.regions && "ru" in settings.searchLanguages }.orEmpty()

internal data class BuiltinCatalog(
    val version: Int,
    val categories: List<CatalogCategory>,
    val products: List<CatalogProduct>,
) {
    private val voiceIndexes = mutableMapOf<Pair<Set<String>, Set<String>>, VoiceNameIndex>()

    fun voiceIndex(settings: CatalogSettings): VoiceNameIndex = synchronized(voiceIndexes) {
        voiceIndexes.getOrPut(settings.regions to settings.searchLanguages) {
            VoiceNameIndex(products.flatMap { product ->
                if (product.region != null && product.region !in settings.regions) emptyList()
                else {
                    val terms = product.names.filterKeys { it in settings.searchLanguages }.values +
                        product.searchAliases(settings)
                    terms.map { VoiceName(product.id, it) }
                }
            })
        }
    }

    companion object {
        fun load(assets: AssetManager): BuiltinCatalog = read { path ->
            assets.open("catalog/$path").bufferedReader().use { it.readLines() }
        }

        fun read(lines: (String) -> List<String>): BuiltinCatalog {
            val index = lines("index.tsv")
            val categories = readRows(lines("categories.tsv")).map { cells ->
                val (id, ru, he, en) = cells
                CatalogCategory(id, mapOf("ru" to ru, "he" to he, "en" to en))
            }
            val products = readRows(index.drop(1)).flatMap { (scope, file) ->
                readRows(lines(file)).map { cells ->
                    val (id, categoryId, popularity, ru) = cells
                    val names = buildMap {
                        put("ru", ru)
                        cells.getOrNull(4)?.takeIf(String::isNotEmpty)?.let { put("he", it) }
                        cells.getOrNull(5)?.takeIf(String::isNotEmpty)?.let { put("en", it) }
                    }
                    val aliases = listOf("ru", "he", "en").mapIndexed { i, language ->
                        language to cells.getOrNull(6 + i).orEmpty().split('|').filter(String::isNotBlank)
                    }.toMap()
                    val israeliAliases = cells.getOrNull(9).orEmpty().split('|').filter(String::isNotBlank)
                    CatalogProduct(id, categoryId, popularity.toInt(), scope.takeUnless { it == "base" },
                        names, aliases, israeliAliases)
                }
            }
            val version = index.first().toInt()
            require(version > 0)
            val categoryIds = categories.map { it.id }.toSet()
            require(categoryIds.size == categories.size && OTHER_CATEGORY in categoryIds)
            require(products.map { it.id }.toSet().size == products.size)
            require(products.all { it.categoryId in categoryIds && it.popularity in 0..100 })
            return BuiltinCatalog(version, categories, products)
        }

        private fun readRows(lines: List<String>) = lines.filter { it.isNotBlank() && !it.startsWith('#') }
            .map { it.split('\t') }
    }
}
