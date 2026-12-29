package com.vishnya.listochek.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.PersistableBundle
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.vishnya.listochek.R
import com.vishnya.listochek.family.*
import kotlinx.coroutines.delay

internal fun FamilyResult.invitationProblem(): Int = when (issue) {
    InvitationIssue.Expired -> R.string.invite_expired
    InvitationIssue.Used -> R.string.invite_used
    InvitationIssue.Invalid -> R.string.invite_invalid
    InvitationIssue.Full -> R.string.invite_full
    InvitationIssue.AlreadyMember -> R.string.invite_member
    InvitationIssue.Changed -> R.string.family_changed
    null -> when (state) {
        is FamilyState.Offline -> R.string.family_network_error
        is FamilyState.Error -> if (state.limited) R.string.family_limited else R.string.invite_error
        else -> R.string.invite_error
    }
}

@Composable
internal fun InvitationProblem(message: Int, close: () -> Unit) {
    AlertDialog(
        onDismissRequest = close,
        text = { Text(stringResource(message)) },
        confirmButton = { TextButton(onClick = close) { Text(stringResource(R.string.done_appearance)) } },
    )
}

@Composable
internal fun PasteInvitation(close: () -> Unit, check: (String) -> Unit) {
    val context = LocalContext.current
    var link by remember { mutableStateOf("") }
    val token = invitationToken(link)
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.join_family)) },
        text = {
            Column {
                OutlinedTextField(
                    value = link,
                    onValueChange = { link = it.take(512) },
                    label = { Text(stringResource(R.string.invite_link)) },
                    maxLines = 3,
                    isError = link.isNotBlank() && token == null,
                    supportingText = {
                        if (link.isNotBlank() && token == null) Text(stringResource(R.string.invite_invalid))
                    },
                )
                TextButton(onClick = {
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    link = clipboard.primaryClip?.takeIf { it.itemCount > 0 }
                        ?.getItemAt(0)?.text?.take(512)?.toString().orEmpty()
                }) { Text(stringResource(R.string.invite_paste)) }
            }
        },
        dismissButton = { TextButton(onClick = close) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            TextButton(enabled = token != null, onClick = { token?.let(check) }) {
                Text(stringResource(R.string.invite_check))
            }
        },
    )
}

@Composable
internal fun ConfirmJoin(details: InvitationPreview, close: () -> Unit, confirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = close,
        title = { Text(details.name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.invite_from, details.inviter))
                Text(stringResource(R.string.family_count, details.count))
                Text(stringResource(R.string.join_local))
            }
        },
        dismissButton = { TextButton(onClick = close) { Text(stringResource(R.string.cancel)) } },
        confirmButton = { TextButton(onClick = confirm) { Text(stringResource(R.string.join_family)) } },
    )
}

internal fun invitationMatrix(link: String) = QRCodeWriter().encode(link, BarcodeFormat.QR_CODE, 0, 0)

private fun qrCode(link: String): ImageBitmap {
    val matrix = invitationMatrix(link)
    val pixels = IntArray(matrix.width * matrix.height) { index ->
        if (matrix[index % matrix.width, index / matrix.width]) android.graphics.Color.BLACK
        else android.graphics.Color.WHITE
    }
    return android.graphics.Bitmap.createBitmap(
        pixels, matrix.width, matrix.height, android.graphics.Bitmap.Config.ARGB_8888,
    ).asImageBitmap()
}

@Composable
internal fun ShareInvitation(name: String, invite: Invitation, close: () -> Unit, revoke: () -> Unit) {
    val context = LocalContext.current
    var remaining by remember(invite) { mutableLongStateOf(invite.deadline - SystemClock.elapsedRealtime()) }
    LaunchedEffect(invite) {
        while (remaining > 0) {
            delay(minOf(remaining, 1000L))
            remaining = invite.deadline - SystemClock.elapsedRealtime()
        }
    }
    if (remaining <= 0) {
        InvitationProblem(R.string.invite_expired, close)
        return
    }
    val minutes = (remaining + 59_999) / 60_000
    val share = stringResource(R.string.invite_share)
    val linkLabel = stringResource(R.string.invite_link)
    AlertDialog(
        onDismissRequest = close,
        title = { Text(name) },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Image(
                    bitmap = remember(invite) { qrCode(invite.link) },
                    contentDescription = stringResource(R.string.invite_qr),
                    modifier = Modifier.size(208.dp),
                    filterQuality = FilterQuality.None,
                )
                Text(stringResource(R.string.invite_remaining, minutes / 60, minutes % 60))
                Button(onClick = {
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, invite.link)
                    context.startActivity(Intent.createChooser(send, share))
                }) { Text(share) }
                TextButton(onClick = {
                    val clip = ClipData.newPlainText(linkLabel, invite.link)
                    if (Build.VERSION.SDK_INT >= 24) {
                        clip.description.extras = PersistableBundle().apply {
                            putBoolean("android.content.extra.IS_SENSITIVE", true)
                        }
                    }
                    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                    if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, R.string.invite_copied, Toast.LENGTH_SHORT).show()
                }) { Text(stringResource(R.string.invite_copy)) }
                TextButton(onClick = revoke) { Text(stringResource(R.string.invite_revoke)) }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text(stringResource(R.string.done_appearance)) } },
    )
}
