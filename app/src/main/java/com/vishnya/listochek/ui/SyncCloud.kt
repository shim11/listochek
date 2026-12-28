package com.vishnya.listochek.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vishnya.listochek.R
import com.vishnya.listochek.data.sync.Cloud
import com.vishnya.listochek.data.sync.SyncCoordinator

@Composable
internal fun SyncCloud(coordinator: SyncCoordinator) {
    val state by coordinator.cloud.collectAsStateWithLifecycle()
    val current = state ?: return
    var details by remember { mutableStateOf(false) }
    var approval by remember { mutableStateOf<com.vishnya.listochek.data.sync.ImportConsent?>(null) }
    val dark = LocalAppearance.current.palette.dark
    val color = when (current) {
        Cloud.Synced -> if (dark) Color(0xFF87DA9A) else Color(0xFF15753C)
        Cloud.Syncing -> if (dark) Color(0xFF91CAFF) else Color(0xFF175EA5)
        Cloud.Offline -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.error
    }
    val first = coordinator.importConsent()?.let { it.previous == null } == true
    val review = if (first) R.string.sync_first_review else R.string.sync_import_review
    val label = stringResource(when (current) {
        Cloud.Synced -> R.string.sync_done
        Cloud.Syncing -> R.string.sync_busy
        Cloud.Offline -> R.string.sync_offline
        Cloud.Error -> R.string.sync_error
        Cloud.Capacity -> R.string.sync_capacity
        Cloud.Invalid -> R.string.sync_invalid
        Cloud.Isolated -> if (first) R.string.sync_first_pending else R.string.sync_isolated
    })
    IconButton(onClick = { details = true }, modifier = Modifier.semantics { contentDescription = label }) {
        Canvas(Modifier.size(24.dp)) {
            val unit = size.width / 24f
            val stroke = 1.7f * unit
            val cloud = Path().apply {
                moveTo(6f * unit, 19f * unit)
                cubicTo(-1f * unit, 19f * unit, 0f, 9f * unit, 6f * unit, 9f * unit)
                cubicTo(8f * unit, 1f * unit, 18f * unit, 2f * unit, 19f * unit, 10f * unit)
                cubicTo(25f * unit, 10f * unit, 24f * unit, 19f * unit, 19f * unit, 19f * unit)
                close()
            }
            drawPath(cloud, color, style = Stroke(stroke))
            fun line(x: Int, y: Int, toX: Int, toY: Int) {
                drawLine(color, Offset(x * unit, y * unit), Offset(toX * unit, toY * unit), stroke, StrokeCap.Round)
            }
            when (current) {
                Cloud.Synced -> {
                    line(8, 12, 11, 15)
                    line(11, 15, 16, 9)
                }
                Cloud.Syncing -> {
                    line(8, 10, 15, 10)
                    line(15, 10, 13, 8)
                    line(15, 10, 13, 12)
                    line(16, 15, 9, 15)
                    line(9, 15, 11, 13)
                    line(9, 15, 11, 17)
                }
                Cloud.Offline -> line(3, 3, 21, 21)
                else -> {
                    line(12, 8, 12, 12)
                    drawCircle(color, unit, Offset(12 * unit, 15 * unit))
                }
            }
        }
    }
    approval?.let { target ->
        AlertDialog(
            onDismissRequest = { approval = null },
            title = { Text(stringResource(review)) },
            text = { Text(stringResource(if (target.previous == null) R.string.sync_first_warning else R.string.sync_import_warning)) },
            confirmButton = {
                TextButton(onClick = { approval = null; coordinator.approveImport(target) }) {
                    Text(stringResource(R.string.sync_import_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { approval = null }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
    if (details) {
        AlertDialog(
            onDismissRequest = { details = false },
            text = {
                val name = coordinator.rejectedName()
                Text(if (current == Cloud.Capacity && name != null) stringResource(R.string.sync_full_item, name)
                    else label)
            },
            confirmButton = {
                val consent = coordinator.importConsent()
                if (current == Cloud.Isolated && consent != null) {
                    TextButton(onClick = { details = false; approval = consent }) {
                        Text(stringResource(review))
                    }
                }
                if (current != Cloud.Synced && current != Cloud.Syncing) {
                    TextButton(onClick = { details = false; coordinator.retry() }) {
                        Text(stringResource(R.string.sync_retry))
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { details = false }) { Text(stringResource(R.string.done_appearance)) }
            },
        )
    }
}
