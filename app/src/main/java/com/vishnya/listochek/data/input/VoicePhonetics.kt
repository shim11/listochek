package com.vishnya.listochek.data.input

import com.vishnya.listochek.data.itemNameKey
import kotlin.math.abs

internal data class VoiceName(val productId: String, val term: String)

internal class VoiceNameIndex(names: List<VoiceName>) {
    private data class Key(val spelling: String, val sound: String)
    private data class Entry(val name: VoiceName, val key: Key)
    private data class Rank(val entry: Entry, val distance: Int, val soundDistance: Int, val score: Int)

    private val byLength = names.mapNotNull { name ->
        key(name.term)?.let { Entry(name, it) }
    }.groupBy { it.key.spelling.count { char -> char == ' ' } to it.key.spelling.length }

    fun candidates(
        text: String, activeProducts: Set<String>, userNames: VoiceNameIndex,
        usage: (String) -> Long, owns: (VoiceName) -> Boolean, trace: ((String) -> Unit)? = null,
    ): List<String> {
        val query = key(text) ?: return emptyList()
        if (' ' !in query.spelling && adjective.containsMatchIn(query.spelling)) return emptyList()
        val length = query.spelling.length
        val wordCount = query.spelling.count { it == ' ' }
        val limit = when {
            length <= 5 -> 6
            length <= 8 -> 9
            else -> 12
        }
        val ranked = mutableMapOf<String, Rank>()
        for (size in length - 2..length + 2) {
            for (entry in byLength[wordCount to size].orEmpty().asSequence() + userNames.byLength[wordCount to size].orEmpty().asSequence()) {
                if (entry.key.spelling.first() != query.spelling.first() &&
                    entry.key.sound.first() != query.sound.first()) continue
                if (abs(entry.key.sound.length - query.sound.length) > 1) continue
                val soundDistance = distance(entry.key.sound, query.sound)
                if (soundDistance > 4 || length <= 4 && soundDistance != 0) continue
                val editDistance = distance(entry.key.spelling, query.spelling)
                val literalEdits = distance(entry.key.spelling, query.spelling, literal = true)
                val literalLimit = if (length <= 4) 4 else if (wordCount == 0) 8 else 12
                if (literalEdits > literalLimit) continue
                // Two edits in a short word need additional agreement at the end.
                if (length <= 5 && literalEdits > 4 && entry.key.spelling.last() != query.spelling.last()) continue
                if (wordCount > 0 && query.spelling.split(' ').zip(entry.key.spelling.split(' ')).any { (heard, term) ->
                        val wordLimit = when (minOf(heard.length, term.length)) {
                            in 0..3 -> 0
                            in 4..5 -> 4
                            else -> 8
                        }
                        distance(heard, term, literal = true) > wordLimit
                    }) continue
                val total = editDistance + soundDistance / 2
                if (total > limit || editDistance * 5 > length * 8 || !owns(entry.name)) continue
                val score = total * 16 - (if (entry.name.productId in activeProducts) 4 else 0) -
                    usage(entry.name.productId).coerceIn(0, 3).toInt()
                val rank = Rank(entry, editDistance, soundDistance, score)
                val previous = ranked[entry.name.productId]
                if (previous == null || rank.score < previous.score) ranked[entry.name.productId] = rank
            }
        }
        val best = ranked.values.sortedWith(compareBy<Rank> { it.score }.thenBy { it.entry.name.term }).take(5)
        if (trace != null && best.isNotEmpty()) trace("phonetics=$text candidates=" + best.joinToString {
            "${it.entry.name.term}(edit=${it.distance},sound=${it.soundDistance},rank=${it.score})"
        })
        return best.map { it.entry.name.productId }
    }

    private fun key(text: String): Key? {
        val term = itemNameKey(text).replace('ё', 'е')
        if (term.length !in 4..80 || !letters.matches(term)) return null
        val spelling = term.replace("дж", "ж").replace("тч", "ч").filterNot { it in "ьъ" }
        val sound = spelling.filterNot { it in vowels }.map {
            when (it) {
                'б' -> 'п'
                'в' -> 'ф'
                'г' -> 'к'
                'д' -> 'т'
                'з' -> 'с'
                'ж', 'ч', 'щ' -> 'ш'
                else -> it
            }
        }.joinToString("")
        if (sound.length < 2) return null
        return Key(spelling, sound)
    }

    // Взвешенное расстояние Дамерау — Левенштейна с соседней перестановкой.
    private fun distance(first: String, second: String, literal: Boolean = false): Int {
        var earlier = IntArray(second.length + 1)
        var previous = IntArray(second.length + 1) { it * 4 }
        var current = IntArray(second.length + 1)
        for (i in first.indices) {
            current[0] = (i + 1) * 4
            for (j in second.indices) {
                current[j + 1] = minOf(previous[j + 1] + 4, current[j] + 4,
                    previous[j] + if (literal && first[i] != second[j]) 4 else substitution(first[i], second[j]))
                if (i > 0 && j > 0 && first[i] == second[j - 1] && first[i - 1] == second[j]) {
                    current[j + 1] = minOf(current[j + 1], earlier[j - 1] + 3)
                }
            }
            val reusable = earlier
            earlier = previous
            previous = current
            current = reusable
        }
        return previous.last()
    }

    private fun substitution(a: Char, b: Char) = when {
        a == b -> 0
        a in vowels && b in vowels -> 1
        consonants.any { a in it && b in it } -> 2
        else -> 4
    }

    private companion object {
        val letters = Regex("[а-я]+(?: [а-я]+)*")
        val adjective = Regex("(?:ое|ее|ая|яя|ые|ие|ого|его|ному|ного|ных|ными)$")
        const val vowels = "аеёиоуыэюя"
        val consonants = listOf("бпм", "вф", "гкх", "дтн", "зсц", "жшчщ", "рл")
    }
}
