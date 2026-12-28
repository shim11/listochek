package com.vishnya.listochek.family

internal data class Member(
    val uid: String,
    val name: String,
    val membershipId: String,
    val owner: Boolean,
    val invitationId: String? = null,
)

internal data class Family(
    val name: String,
    val revision: Long,
    val members: List<Member>,
    val me: Member,
    val id: String = "",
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
    data object Leave : FamilyAction
    data object Invite : FamilyAction
    data class Revoke(val target: Member) : FamilyAction
    data class Preview(val token: String) : FamilyAction
    data class Accept(val preview: InvitationPreview, val epoch: String) : FamilyAction
}

internal data class InvitationPreview(val token: String, val name: String, val inviter: String, val count: Int)
internal data class Invitation(val link: String, val deadline: Long)
internal enum class InvitationIssue { Expired, Used, Invalid, Full, AlreadyMember, Changed }

internal data class FamilyResult(
    val state: FamilyState,
    val stale: Boolean = false,
    val invitation: Invitation? = null,
    val preview: InvitationPreview? = null,
    val issue: InvitationIssue? = null,
    val joined: Boolean = false,
)

internal interface FamilyRepository {
    suspend fun execute(uid: String, action: FamilyAction, current: Family?): FamilyResult
}
