package com.vishnya.listochek.ui

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vishnya.listochek.R
import com.vishnya.listochek.auth.Account
import com.vishnya.listochek.auth.AuthError
import com.vishnya.listochek.auth.AuthProvider
import com.vishnya.listochek.auth.AuthState
import java.io.IOException
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun FamilyScreen(provider: AuthProvider, close: () -> Unit) {
    BackHandler(onBack = close)
    val state by provider.state.collectAsStateWithLifecycle()
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding().padding(horizontal = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.family), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                TextButton(onClick = close) { Text(stringResource(R.string.done_appearance)) }
            }
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                val session = state
                if (session is AuthState.SignedIn) {
                    AccountSummary(session.account)
                    Text(stringResource(R.string.family_no_membership), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.family_storage))
                    OutlinedButton(onClick = provider::signOut) { Text(stringResource(R.string.family_sign_out)) }
                } else {
                    Text(stringResource(R.string.family_intro))
                    val busy = session == AuthState.SigningIn || session == AuthState.SigningOut
                    GoogleButton(enabled = !busy, onClick = provider::signIn)
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (session is AuthState.Error) {
                        Text(stringResource(session.reason.message()), color = MaterialTheme.colorScheme.error)
                    }
                    Text(stringResource(R.string.family_local), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

private fun AuthError.message() = when (this) {
    AuthError.Network -> R.string.family_network_error
    AuthError.NoAccount -> R.string.family_no_account
    AuthError.Unavailable -> R.string.family_unavailable
    AuthError.SignIn -> R.string.family_sign_in_error
    AuthError.ClearCredentials -> R.string.family_clear_error
}

@Composable
private fun GoogleButton(enabled: Boolean, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.heightIn(min = 48.dp),
        shape = RoundedCornerShape(4.dp),
        colors = ButtonDefaults.outlinedButtonColors(containerColor = Color.White, contentColor = Color(0xFF1F1F1F)),
        border = BorderStroke(1.dp, Color(0xFF747775)),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Image(painterResource(R.drawable.google_g), contentDescription = null, Modifier.size(20.dp))
        Spacer(Modifier.width(10.dp))
        Text(stringResource(R.string.family_sign_in), fontSize = 14.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun AccountSummary(account: Account) {
    val name = account.displayName?.takeIf { it.isNotBlank() } ?: stringResource(R.string.family_account)
    val photo by produceState<ImageBitmap?>(null, account.photoUrl) {
        value = account.photoUrl?.let { loadPhoto(it) }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        val image = photo
        if (image != null) {
            Image(image, null, Modifier.size(48.dp).clip(CircleShape), contentScale = ContentScale.Crop)
        } else {
            val initials = name.trim().split(Regex("\\s+")).take(2).joinToString("") { it.take(1) }.uppercase()
            Surface(Modifier.size(48.dp), shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer) {
                Box(contentAlignment = Alignment.Center) { Text(initials, style = MaterialTheme.typography.titleMedium) }
            }
        }
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.titleMedium)
            account.email?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

private suspend fun loadPhoto(address: String): ImageBitmap? = withContext(Dispatchers.IO) {
    try {
        val url = URL(address)
        if (url.protocol != "https" || !url.host.endsWith(".googleusercontent.com")) return@withContext null
        val connection = url.openConnection() as HttpsURLConnection
        connection.connectTimeout = 5000
        connection.readTimeout = 5000
        connection.instanceFollowRedirects = false
        try {
            connection.inputStream.use { BitmapFactory.decodeStream(it)?.asImageBitmap() }
        } finally {
            connection.disconnect()
        }
    } catch (_: IOException) {
        null
    }
}
