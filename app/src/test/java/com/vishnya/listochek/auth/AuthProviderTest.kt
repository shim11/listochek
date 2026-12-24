package com.vishnya.listochek.auth

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test

class AuthProviderTest {
    private val account = Account("uid-1", "Анна", "anna@example.org", null)

    @Test
    fun explicitSignInIgnoresRepeatedRequestsAndReturnsAccount() = runBlocking {
        val provider = FakeAuthProvider(this)
        assertEquals(AuthState.SignedOut, provider.state.value)
        assertEquals(0, provider.requests)
        provider.signIn()
        provider.signIn()
        assertEquals(AuthState.SigningIn, provider.state.value)
        yield()
        assertEquals(1, provider.requests)
        provider.result.complete(account)
        yield()
        assertEquals(AuthState.SignedIn(account), provider.state.value)
    }

    @Test
    fun cancellationReturnsToSignedOutWithoutError() = runBlocking {
        val provider = FakeAuthProvider(this)
        provider.result.complete(null)
        provider.signIn()
        yield()
        assertEquals(AuthState.SignedOut, provider.state.value)
    }

    @Test
    fun failureAllowsRetry() = runBlocking {
        val provider = FakeAuthProvider(this)
        provider.result.completeExceptionally(IllegalStateException())
        provider.signIn()
        yield()
        assertEquals(AuthState.Error(AuthError.Network), provider.state.value)
        provider.result = CompletableDeferred(account)
        provider.signIn()
        yield()
        assertEquals(AuthState.SignedIn(account), provider.state.value)
    }

    @Test
    fun restoredSessionRequiresNoRequestAndLogoutAllowsAnotherAccount() = runBlocking {
        val provider = FakeAuthProvider(this, account)
        assertEquals(AuthState.SignedIn(account), provider.state.value)
        provider.signOut()
        provider.signIn()
        assertEquals(AuthState.SigningOut, provider.state.value)
        yield()
        assertEquals(AuthState.SignedOut, provider.state.value)
        assertEquals(0, provider.requests)
        assertEquals(listOf("signOut", "clear"), provider.actions)
        val other = account.copy(uid = "uid-2", email = "other@example.org")
        provider.result.complete(other)
        provider.signIn()
        yield()
        assertEquals(AuthState.SignedIn(other), provider.state.value)
    }

    @Test
    fun cleanupFailureDoesNotRestoreAccount() = runBlocking {
        val provider = FakeAuthProvider(this, account)
        provider.failCleanup = true
        provider.signOut()
        yield()
        assertEquals(AuthState.Error(AuthError.ClearCredentials), provider.state.value)
    }
}

private class FakeAuthProvider(scope: CoroutineScope, restored: Account? = null) : AuthProvider(scope, restored) {
    var result = CompletableDeferred<Account?>()
    var requests = 0
    val actions = mutableListOf<String>()
    var failCleanup = false

    override suspend fun requestAccount(): Account? {
        requests++
        return result.await()
    }

    override fun signInError(failure: Exception) = AuthError.Network

    override fun endSession() {
        actions += "signOut"
    }

    override suspend fun clearCredentials() {
        actions += "clear"
        check(!failCleanup)
    }
}
