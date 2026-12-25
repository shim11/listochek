package com.vishnya.listochek.family

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import com.vishnya.listochek.auth.AuthState

internal const val JOIN_PREFIX = "https://vishnya.com/listochek/join/"
private val tokenFormat = Regex("[a-f0-9]{64}")

internal fun invitationToken(link: String): String? {
    val address = link.trim().substringBefore('#').substringBefore('?')
    if (!address.startsWith(JOIN_PREFIX)) return null
    return address.removePrefix(JOIN_PREFIX).takeIf(tokenFormat::matches)
}

internal class IncomingInvitation(val token: String?) {
    fun previewFor(session: AuthState): FamilyAction.Preview? =
        if (session is AuthState.SignedIn) token?.let { FamilyAction.Preview(it) } else null
}

// Сохраняем только в памяти, включая время выбора аккаунта.
internal class InvitationInbox : ViewModel() {
    var pending by mutableStateOf<IncomingInvitation?>(null)
        private set

    fun receive(action: String?, address: String?) {
        if (action != android.content.Intent.ACTION_VIEW || address?.startsWith(JOIN_PREFIX) != true) return
        pending = IncomingInvitation(invitationToken(address))
    }

    fun clear() {
        pending = null
    }
}
