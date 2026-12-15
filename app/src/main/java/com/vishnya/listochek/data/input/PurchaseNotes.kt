package com.vishnya.listochek.data.input

import com.vishnya.listochek.data.itemNameKey

private const val noteSeparator = " · "

internal fun mergePurchaseNotes(existing: String?, incoming: String?): String? =
    (noteParts(existing) + noteParts(incoming)).distinctBy(::itemNameKey)
        .joinToString(noteSeparator).ifBlank { null }

internal fun conflictingPurchaseNotes(existing: String?, incoming: String?): Boolean {
    val before = noteParts(existing)
    val after = noteParts(incoming)
    return after.any { note ->
        val key = itemNameKey(note)
        val type = characteristic(key)
        type != null && (before + after).any { previous ->
            val previousKey = itemNameKey(previous)
            previousKey != key && characteristic(previousKey) == type
        }
    }
}

private fun noteParts(value: String?) = value.orEmpty().split(noteSeparator).map(String::trim).filter(String::isNotEmpty)

private fun characteristic(key: String) = listOf("по ", "категория ", "желательно ", "не ")
    .firstOrNull(key::startsWith)
