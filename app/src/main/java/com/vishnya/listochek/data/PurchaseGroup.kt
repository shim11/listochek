package com.vishnya.listochek.data

import com.vishnya.listochek.data.catalog.AliasProblem
import com.vishnya.listochek.data.input.PossibleDuplicate
import com.vishnya.listochek.data.input.NoteReview
import com.vishnya.listochek.data.local.VoiceCorrection
import com.vishnya.listochek.data.local.ProductPreference
import com.vishnya.listochek.data.local.ShoppingItemEntity
import com.vishnya.listochek.data.local.UserAlias
import com.vishnya.listochek.data.local.UserProduct

internal sealed interface PurchaseGroupResult {
    data class Saved(
        val changes: List<PurchaseChange>,
        val corrections: List<VoiceCorrectionChange> = emptyList(),
    ) : PurchaseGroupResult {
        val items get() = changes.map { it.after.toItem() }
        val added get() = changes.count { it.before == null }
        val updated get() = changes.size - added
        val showUndo get() = changes.size > 1 || changes.any { it.after.sourceSetId != null } || changes.any {
            it.before != null && (it.before.quantity != it.after.quantity || it.before.unit != it.after.unit ||
                it.before.displayName != it.after.displayName || it.before.productId != it.after.productId ||
                it.before.note != it.after.note)
        } || changes.any { it.aliases.isNotEmpty() } || corrections.isNotEmpty()
    }
    data class DuplicateReview(val candidates: Map<Int, List<PossibleDuplicate>>) : PurchaseGroupResult
    data class Conflict(val name: String, val aliasProblem: AliasProblem? = null, val unavailable: Boolean = false) : PurchaseGroupResult
    data class CorrectionConflict(val spelling: String) : PurchaseGroupResult
    data class NoteConflict(val index: Int, val note: NoteReview) : PurchaseGroupResult
}

internal data class PurchaseChange(
    val before: ShoppingItemEntity?,
    val after: ShoppingItemEntity,
    val newProduct: UserProduct?,
    val beforePreference: ProductPreference?,
    val afterPreference: ProductPreference?,
    val aliases: List<UserAlias>,
    val originalSortPeers: Set<String>,
)

internal data class PurchaseUndoResult(val listConflicts: Int, val catalogConflicts: Int)

internal data class VoiceCorrectionChange(val before: VoiceCorrection?, val after: VoiceCorrection)

internal class PurchaseConflict(val result: PurchaseGroupResult) : RuntimeException()
