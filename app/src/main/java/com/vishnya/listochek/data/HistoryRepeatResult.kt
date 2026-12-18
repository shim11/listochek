package com.vishnya.listochek.data

import com.vishnya.listochek.data.local.PurchaseHistoryEntity
import com.vishnya.listochek.data.input.NoteReview

internal sealed interface HistoryRepeatResult {
    data class Variants(val purchases: List<PurchaseHistoryEntity>) : HistoryRepeatResult
    data class NoteConflict(val id: String, val note: NoteReview) : HistoryRepeatResult
    data class Saved(val group: PurchaseGroupResult.Saved) : HistoryRepeatResult
    data object Changed : HistoryRepeatResult
}
