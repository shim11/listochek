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
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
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
import com.vishnya.listochek.family.*
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun FamilyScreen(
    provider: AuthProvider,
    repository: FamilyRepository,
    incoming: IncomingInvitation?,
    close: () -> Unit,
) {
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
                    key(session.account.uid) {
                        Membership(session.account.uid, repository, provider::signOut, incoming?.previewFor(session))
                    }
                } else {
                    Text(stringResource(if (incoming == null) R.string.family_intro else R.string.join_sign_in))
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
        if (incoming != null && incoming.token == null) {
            InvitationProblem(R.string.invite_invalid, close)
        }
    }
}

@Composable
private fun Membership(
    uid: String,
    repository: FamilyRepository,
    signOut: () -> Unit,
    incoming: FamilyAction.Preview?,
) {
    val scope = rememberCoroutineScope()
    var result by remember { mutableStateOf(FamilyResult(FamilyState.Loading)) }
    var dialog by remember { mutableStateOf<FamilyAction?>(null) }
    var paste by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<InvitationPreview?>(null) }
    var problem by remember { mutableStateOf<Int?>(null) }
    var checking by remember { mutableStateOf(false) }
    suspend fun checkInvitation(action: FamilyAction.Preview) {
        checking = true
        val reply = repository.execute(uid, action, null)
        checking = false
        when {
            reply.joined -> result = reply
            reply.preview != null && result.state is FamilyState.Empty -> preview = reply.preview
            reply.preview != null -> result = repository.execute(uid, FamilyAction.Get, null)
            else -> problem = reply.invitationProblem()
        }
    }
    fun submit(action: FamilyAction) {
        val previous = result.state
        if (previous == FamilyState.Loading || checking) return
        dialog = null
        paste = false
        if (action is FamilyAction.Preview) {
            scope.launch { checkInvitation(action) }
            return
        }
        preview = null
        result = FamilyResult(FamilyState.Loading)
        scope.launch {
            val reply = repository.execute(uid, action, (previous as? FamilyState.Active)?.family)
            if (reply.issue != null || (action is FamilyAction.Accept && !reply.joined)) {
                problem = reply.invitationProblem()
                result = FamilyResult(previous)
                if (reply.issue == InvitationIssue.AlreadyMember || reply.issue == InvitationIssue.Changed) {
                    result = repository.execute(uid, FamilyAction.Get, null)
                }
            } else {
                result = reply
            }
        }
    }
    LaunchedEffect(uid) {
        result = repository.execute(uid, FamilyAction.Get, null)
        if (incoming != null && result.state !is FamilyState.Error && result.state !is FamilyState.Offline) {
            checkInvitation(incoming)
        }
    }
    if (checking) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    if (result.stale) Text(stringResource(R.string.family_changed))
    when (val state = result.state) {
        FamilyState.Loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
        is FamilyState.Empty -> {
            Text(stringResource(R.string.family_no_membership), style = MaterialTheme.typography.titleMedium)
            Button(onClick = { submit(FamilyAction.Create(state.epoch)) }) {
                Text(stringResource(R.string.family_create))
            }
            OutlinedButton(onClick = { paste = true }) { Text(stringResource(R.string.join_family)) }
            if (paste) PasteInvitation({ paste = false }) { submit(FamilyAction.Preview(it)) }
            preview?.let { details ->
                ConfirmJoin(details, { preview = null }) { submit(FamilyAction.Accept(details, state.epoch)) }
            }
        }
        is FamilyState.Active -> {
            if (state.family.members.size < 10) {
                Button(onClick = { submit(FamilyAction.Invite) }) { Text(stringResource(R.string.invite)) }
            } else {
                Text(stringResource(R.string.invite_full))
            }
            result.invitation?.let { invitation ->
                ShareInvitation(state.family.name, invitation, { result = FamilyResult(state) }) {
                    result = FamilyResult(state)
                    dialog = FamilyAction.Revoke(state.family.me)
                }
            }
            Roster(state.family) { dialog = it }
            dialog?.let { FamilyDialog(it, state.family, { dialog = null }, ::submit) }
        }
        is FamilyState.Offline -> {
            Text(stringResource(R.string.family_offline))
            state.cached?.let {
                Text(stringResource(R.string.family_cached), style = MaterialTheme.typography.titleMedium)
                Roster(it, null)
            }
        }
        is FamilyState.Error -> Text(
            stringResource(if (state.limited) R.string.family_limited else R.string.family_error),
            color = MaterialTheme.colorScheme.error,
        )
    }
    problem?.let { InvitationProblem(it) { problem = null } }
    if (result.state != FamilyState.Loading) {
        TextButton(onClick = { submit(FamilyAction.Get) }) { Text(stringResource(R.string.family_refresh)) }
    }
    Text(stringResource(R.string.family_storage), style = MaterialTheme.typography.bodyMedium)
    OutlinedButton(onClick = signOut, enabled = result.state != FamilyState.Loading) {
        Text(stringResource(R.string.family_sign_out))
    }
}

@Composable
private fun Roster(family: Family, edit: ((FamilyAction) -> Unit)?) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(family.name, style = MaterialTheme.typography.titleLarge)
        Text(stringResource(R.string.family_count, family.members.size))
        if (edit != null && family.me.owner) {
            TextButton(onClick = { edit(FamilyAction.Rename(family.name)) }) {
                Text(stringResource(R.string.family_rename))
            }
        }
        for (member in family.members.sortedByDescending { it.owner }) {
            HorizontalDivider()
            val self = member == family.me
            Text(member.name, style = MaterialTheme.typography.titleMedium)
            if (member.owner) Text(stringResource(R.string.family_owner), color = MaterialTheme.colorScheme.primary)
            if (self) Text(stringResource(R.string.family_you))
            if (edit == null) continue
            if (member.invitationId != null && (family.me.owner || self && family.members.size == 10)) {
                TextButton(onClick = { edit(FamilyAction.Revoke(member)) }) {
                    Text(stringResource(R.string.invite_revoke))
                }
            }
            if (self) {
                TextButton(onClick = { edit(FamilyAction.Profile(member.name)) }) {
                    Text(stringResource(R.string.family_profile))
                }
            } else if (family.me.owner) {
                TextButton(onClick = { edit(FamilyAction.Transfer(member)) }) {
                    Text(stringResource(R.string.family_transfer))
                }
                TextButton(onClick = { edit(FamilyAction.Remove(member)) }) {
                    Text(stringResource(R.string.family_remove))
                }
            }
        }
        if (edit != null && !family.me.owner) {
            TextButton(onClick = { edit(FamilyAction.Leave) }) { Text(stringResource(R.string.family_leave)) }
        }
        if (edit != null && family.me.owner) {
            TextButton(onClick = { edit(FamilyAction.Delete) }) {
                Text(stringResource(R.string.family_delete), color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun FamilyDialog(action: FamilyAction, family: Family, dismiss: () -> Unit, submit: (FamilyAction) -> Unit) {
    val title = when (action) {
        is FamilyAction.Rename -> stringResource(R.string.family_rename)
        is FamilyAction.Profile -> stringResource(R.string.family_profile)
        is FamilyAction.Remove -> stringResource(R.string.family_remove_title, action.target.name)
        is FamilyAction.Transfer -> stringResource(R.string.family_transfer_title, action.target.name)
        FamilyAction.Delete -> stringResource(R.string.family_delete_title, family.name)
        FamilyAction.Leave -> stringResource(R.string.family_leave)
        is FamilyAction.Revoke -> stringResource(R.string.invite_revoke_title, action.target.name)
        else -> return
    }
    val initial = when (action) {
        is FamilyAction.Rename -> action.name
        is FamilyAction.Profile -> action.name
        else -> null
    }
    var name by remember(action) { mutableStateOf(initial.orEmpty()) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = {
            if (initial != null) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    singleLine = true,
                    isError = name.length > 60,
                    supportingText = { Text(stringResource(R.string.family_name_limit)) },
                )
            } else if (action == FamilyAction.Leave) {
                Text(stringResource(R.string.family_leave_message))
            } else if (action == FamilyAction.Delete) {
                Text(stringResource(R.string.family_delete_message))
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            TextButton(
                enabled = initial == null || (name.isNotBlank() && name.length <= 60),
                onClick = {
                    submit(when (action) {
                        is FamilyAction.Rename -> FamilyAction.Rename(name.trim())
                        is FamilyAction.Profile -> FamilyAction.Profile(name.trim())
                        else -> action
                    })
                },
            ) {
                Text(stringResource(when (action) {
                    is FamilyAction.Transfer -> R.string.family_transfer
                    is FamilyAction.Remove -> R.string.family_remove
                    FamilyAction.Delete -> R.string.delete_confirm
                    FamilyAction.Leave -> R.string.family_leave
                    is FamilyAction.Revoke -> R.string.invite_revoke
                    else -> R.string.save_item
                }))
            }
        },
    )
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
        if (!com.vishnya.listochek.BuildConfig.DEMO) Image(painterResource(R.drawable.google_g), contentDescription = null, Modifier.size(20.dp))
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
