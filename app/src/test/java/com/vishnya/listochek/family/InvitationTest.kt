package com.vishnya.listochek.family

import com.google.zxing.qrcode.decoder.Decoder
import com.vishnya.listochek.R
import com.vishnya.listochek.auth.Account
import com.vishnya.listochek.auth.AuthState
import com.vishnya.listochek.ui.invitationMatrix
import com.vishnya.listochek.ui.invitationProblem
import org.junit.Assert.*
import org.junit.Test

class InvitationTest {
    private val token = "a1".repeat(32)
    private val link = JOIN_PREFIX + token
    private val view = "android.intent.action.VIEW"

    @Test fun strictLinksAndExplicitPaste() {
        assertEquals(token, invitationToken("  $link\n"))
        for (bad in listOf(token, link.dropLast(1), link + "/", link + "/?utm_source=mail",
            link.dropLast(1) + "?token=$token", JOIN_PREFIX + "#$token", link + "0#details",
            "https://example.com/?url=$link", "https://vishnya.com/listochek/other/$token#details",
            link.replace("https:", "http:"), link.replace("vishnya.com", "vishnya.com.evil"),
            link.replace("vishnya.com", "user@vishnya.com"), JOIN_PREFIX + "A".repeat(64),
            JOIN_PREFIX + "%61" + token.drop(1), JOIN_PREFIX + "../" + token)) {
            assertNull(invitationToken(bad))
        }
    }

    @Test fun queryAndFragmentAreIgnoredForPasteAndIntents() {
        val inbox = InvitationInbox()
        val signedIn = AuthState.SignedIn(Account("uid", "Анна", null, null))
        for (suffix in listOf("?utm_source=mail", "#details", "?a=1&b=2#details", "#part?x=1", "?#")) {
            val address = link + suffix
            assertEquals(token, invitationToken("  $address\n"))
            inbox.receive(view, address)
            assertEquals(FamilyAction.Preview(token), inbox.pending?.previewFor(signedIn))
        }
    }

    @Test fun coldAndWarmIntentsWaitForSignInAndNeverAcceptAutomatically() {
        val inbox = InvitationInbox()
        inbox.receive("android.intent.action.MAIN", link)
        assertNull(inbox.pending)
        inbox.receive(view, link)
        val incoming = requireNotNull(inbox.pending)
        assertNull(incoming.previewFor(AuthState.SignedOut))
        assertNull(incoming.previewFor(AuthState.SigningIn))
        assertNull(incoming.previewFor(AuthState.SignedOut))
        val signedIn = AuthState.SignedIn(Account("uid", "Анна", null, null))
        assertEquals(FamilyAction.Preview(token), incoming.previewFor(signedIn))
        inbox.receive(view, "https://other.example/")
        assertSame(incoming, inbox.pending)
        inbox.receive(view, link)
        assertNotSame(incoming, inbox.pending)
        val next = "fe".repeat(32)
        inbox.receive(view, JOIN_PREFIX + next)
        assertEquals(FamilyAction.Preview(next), inbox.pending?.previewFor(signedIn))
        inbox.receive(view, JOIN_PREFIX + "bad")
        assertNull(inbox.pending?.previewFor(signedIn))
        inbox.clear()
        assertNull(inbox.pending)
    }

    @Test fun statusesAndNetworkErrors() {
        val messages = mapOf(
            InvitationIssue.Used to R.string.invite_used,
            InvitationIssue.Expired to R.string.invite_expired,
            InvitationIssue.Invalid to R.string.invite_invalid,
            InvitationIssue.Full to R.string.invite_full,
            InvitationIssue.AlreadyMember to R.string.invite_member,
            InvitationIssue.Changed to R.string.family_changed,
        )
        for ((issue, message) in messages) {
            assertEquals(message, FamilyResult(FamilyState.Error(false), issue = issue).invitationProblem())
        }
        assertEquals(R.string.family_network_error, FamilyResult(FamilyState.Offline(null)).invitationProblem())
        assertEquals(R.string.invite_error, FamilyResult(FamilyState.Error(false)).invitationProblem())
        assertEquals(R.string.family_limited, FamilyResult(FamilyState.Error(true)).invitationProblem())
    }

    @Test fun qrEncodesOriginalLink() {
        val matrix = invitationMatrix(link)
        val bounds = matrix.enclosingRectangle
        val size = bounds[2]
        val bits = Array(size) { y -> BooleanArray(size) { x -> matrix[x + bounds[0], y + bounds[1]] } }
        assertEquals(link, Decoder().decode(bits).text)
    }
}
