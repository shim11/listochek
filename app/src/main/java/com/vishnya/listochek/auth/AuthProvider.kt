package com.vishnya.listochek.auth

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal data class Account(
    val uid: String,
    val displayName: String?,
    val email: String?,
    val photoUrl: String?,
)

internal enum class AuthError { Network, NoAccount, Unavailable, SignIn, ClearCredentials }

internal sealed interface AuthState {
    data object SignedOut : AuthState
    data object SigningIn : AuthState
    data object SigningOut : AuthState
    data class SignedIn(val account: Account) : AuthState
    data class Error(val reason: AuthError) : AuthState
}

internal abstract class AuthProvider(
    private val scope: CoroutineScope,
    restored: Account?,
) {
    private val mutableState = MutableStateFlow<AuthState>(
        restored?.let { AuthState.SignedIn(it) } ?: AuthState.SignedOut,
    )
    val state = mutableState.asStateFlow()

    fun signIn() {
        val previous = state.value
        if (previous != AuthState.SignedOut && previous !is AuthState.Error) return
        if (!mutableState.compareAndSet(previous, AuthState.SigningIn)) return
        scope.launch {
            mutableState.value = try {
                requestAccount()?.let { AuthState.SignedIn(it) } ?: AuthState.SignedOut
            } catch (cancelled: CancellationException) {
                mutableState.value = AuthState.SignedOut
                throw cancelled
            } catch (failure: Exception) {
                AuthState.Error(signInError(failure))
            }
        }
    }

    fun signOut() {
        val previous = state.value
        if (previous !is AuthState.SignedIn || !mutableState.compareAndSet(previous, AuthState.SigningOut)) return
        endSession()
        scope.launch {
            mutableState.value = try {
                clearCredentials()
                AuthState.SignedOut
            } catch (cancelled: CancellationException) {
                mutableState.value = AuthState.SignedOut
                throw cancelled
            } catch (_: Exception) {
                AuthState.Error(AuthError.ClearCredentials)
            }
        }
    }

    protected abstract suspend fun requestAccount(): Account?
    protected abstract fun signInError(failure: Exception): AuthError
    protected abstract fun endSession()
    protected abstract suspend fun clearCredentials()
}
