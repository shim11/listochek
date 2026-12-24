package com.vishnya.listochek.family

internal data class Member(
    val uid: String,
    val name: String,
    val membershipId: String,
    val owner: Boolean,
)

internal data class Family(
    val name: String,
    val revision: Long,
    val members: List<Member>,
    val me: Member,
)

internal sealed interface FamilyState {
    data object Loading : FamilyState
    data class Empty(val epoch: String) : FamilyState
    data class Active(val family: Family) : FamilyState
    data class Offline(val cached: Family?) : FamilyState
    data class Error(val limited: Boolean) : FamilyState
}

internal sealed interface FamilyAction {
    data object Get : FamilyAction
    data class Create(val epoch: String) : FamilyAction
    data class Rename(val name: String) : FamilyAction
    data class Profile(val name: String) : FamilyAction
    data class Remove(val target: Member) : FamilyAction
    data class Transfer(val target: Member) : FamilyAction
    data object Delete : FamilyAction
}

internal data class FamilyResult(val state: FamilyState, val stale: Boolean = false)

internal interface FamilyRepository {
    suspend fun execute(uid: String, action: FamilyAction, current: Family?): FamilyResult
}
