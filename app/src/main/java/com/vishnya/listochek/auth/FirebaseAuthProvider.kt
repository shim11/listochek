package com.vishnya.listochek.auth

import androidx.activity.ComponentActivity
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialProviderConfigurationException
import androidx.credentials.exceptions.GetCredentialUnsupportedException
import androidx.credentials.exceptions.NoCredentialException
import androidx.lifecycle.lifecycleScope
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.vishnya.listochek.R
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class FirebaseAuthProvider(
    private val activity: ComponentActivity,
    private val auth: FirebaseAuth = FirebaseAuth.getInstance(),
) : AuthProvider(activity.lifecycleScope, auth.currentUser?.account()) {
    private val credentials = CredentialManager.create(activity.applicationContext)

    override suspend fun requestAccount(): Account? {
        if (com.vishnya.listochek.BuildConfig.DEMO) return demoAccount()
        val option = GetSignInWithGoogleOption.Builder(activity.getString(R.string.default_web_client_id)).build()
        val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
        val credential = try {
            credentials.getCredential(activity, request).credential
        } catch (_: GetCredentialCancellationException) {
            return null
        }
        check(credential is CustomCredential &&
            credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL)
        val token = GoogleIdTokenCredential.createFrom(credential.data).idToken
        val google = GoogleAuthProvider.getCredential(token, null)
        return suspendCancellableCoroutine { continuation ->
            auth.signInWithCredential(google).addOnCompleteListener { result ->
                val user = if (result.isSuccessful) result.result.user else null
                if (user != null) continuation.resume(user.account())
                else continuation.resumeWithException(result.exception ?: IllegalStateException())
            }
        }
    }

    private suspend fun demoAccount(): Account = suspendCancellableCoroutine { continuation ->
        auth.signInAnonymously().addOnCompleteListener { result ->
            if (result.isSuccessful) continuation.resume(requireNotNull(result.result.user).account())
            else continuation.resumeWithException(result.exception ?: IllegalStateException())
        }
    }

    override fun signInError(failure: Exception) = when (failure) {
        is FirebaseNetworkException -> AuthError.Network
        is NoCredentialException -> AuthError.NoAccount
        is GetCredentialProviderConfigurationException, is GetCredentialUnsupportedException -> AuthError.Unavailable
        else -> AuthError.SignIn
    }

    override fun endSession() = auth.signOut()

    override suspend fun clearCredentials() {
        if (com.vishnya.listochek.BuildConfig.DEMO) return
        credentials.clearCredentialState(ClearCredentialStateRequest())
    }
}

private fun FirebaseUser.account() = Account(uid, displayName, email, photoUrl?.toString())
