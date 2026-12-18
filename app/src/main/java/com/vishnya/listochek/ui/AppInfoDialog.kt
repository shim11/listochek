package com.vishnya.listochek.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.pm.PackageInfoCompat
import com.vishnya.listochek.R

internal enum class AppInfoPage { News, About }

internal data class InstalledVersion(val name: String, val code: Long) {
    companion object {
        @Suppress("DEPRECATION")
        fun read(context: Context): InstalledVersion {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            return InstalledVersion(info.versionName.orEmpty(), PackageInfoCompat.getLongVersionCode(info))
        }
    }
}

@Composable
internal fun AppInfoDialog(page: AppInfoPage, version: InstalledVersion, close: () -> Unit) {
    val context = LocalContext.current
    val appName = stringResource(R.string.app_name)
    val versionLine = stringResource(R.string.app_info_version, version.name)
    val buildLine = stringResource(R.string.app_info_build, version.code)
    val versionDetails = listOf(appName, versionLine, buildLine).joinToString("\n")
    AlertDialog(
        onDismissRequest = close,
        title = {
            Text(if (page == AppInfoPage.News) stringResource(R.string.app_info_news, version.name)
                else stringResource(R.string.app_info_about))
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (page == AppInfoPage.News) {
                    ReleaseNotes(R.array.release_latest)
                    Text(stringResource(R.string.release_history_title), style = MaterialTheme.typography.titleMedium)
                    ReleaseNotes(R.array.release_history)
                } else {
                    Image(painterResource(R.drawable.ic_listochek), contentDescription = null, Modifier.size(56.dp))
                    Text(appName, style = MaterialTheme.typography.titleMedium)
                    Text(versionLine)
                    Text(buildLine)
                    Text(stringResource(R.string.app_info_motto))
                }
            }
        },
        dismissButton = if (page == AppInfoPage.About) {
            {
                TextButton(onClick = {
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    clipboard.setPrimaryClip(ClipData.newPlainText(appName, versionDetails))
                    if (Build.VERSION.SDK_INT < 33) {
                        android.widget.Toast.makeText(context, R.string.app_info_copied, android.widget.Toast.LENGTH_SHORT).show()
                    }
                }) { Text(stringResource(R.string.app_info_copy)) }
            }
        } else null,
        confirmButton = {
            TextButton(onClick = close) { Text(stringResource(R.string.done_appearance)) }
        },
    )
}

@Composable
private fun ReleaseNotes(notes: Int) {
    stringArrayResource(notes).forEach { note ->
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("•")
            Text(note)
        }
    }
}
