package com.vishnya.listochek.data.input

import com.vishnya.listochek.data.catalog.BuiltinCatalog
import com.vishnya.listochek.data.catalog.CatalogSettings
import com.vishnya.listochek.data.catalog.CatalogSnapshot
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class PurchaseBenchmarkTest {
    @Test fun diagnosticCorpus() {
        val builtin = BuiltinCatalog.read { File("src/main/assets/catalog", it).readLines() }
        val catalog = CatalogSnapshot(builtin, CatalogSettings(), emptyList(), emptyList(), emptyList(), emptyList())
        val corpus = listOf(
            "хумус тхина лобаны котеч джахман", "полкилоптитин и трипиты",
            "1,5 л молока и четверть килограмма сыра", "две бутылки воды по полтора литра",
            "три зубчика чеснока и пучок петрушки", "две пачки масла по 200 г",
            "килограмма два картошки", "тунец в собственном соку и туна в масле",
            "мука для пиццы и мука для блинов", "Так ну ещё нам нужно купить молоко и хлеб",
            "10 яиц категории C1", "шоколад 75%", "молоко ой нет кефир",
        )
        fun run(text: String) = PurchaseMatcher(catalog, "ru-RU", "ru-RU").analyze(text)
        repeat(8) { corpus.forEach { assertTrue(run(it).isNotEmpty()) } }
        val samples = List(30) {
            corpus.map { text ->
                val start = System.nanoTime()
                assertTrue(run(text).isNotEmpty())
                (System.nanoTime() - start) / 1_000.0
            }
        }.flatten().sorted()
        println("corpus=${corpus.size} samples=${samples.size} medianUs=${samples[samples.size / 2]} " +
            "p95Us=${samples[(samples.size * .95).toInt()]}")
    }
}
