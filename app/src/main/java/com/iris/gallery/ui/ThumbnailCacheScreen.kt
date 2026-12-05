package com.iris.gallery.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.iris.gallery.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private val LIMIT_OPTIONS_MB = listOf(128, 256, 384, 512, 1024)

private data class CacheStats(val bytes: Long, val files: Int, val limit: Long, val quarantined: Int)

private fun formatSize(bytes: Long): String {
    val mb = bytes / 1048576.0
    return if (mb >= 1024) String.format(Locale.getDefault(), "%.1f GB", mb / 1024)
    else String.format(Locale.getDefault(), "%.0f MB", mb)
}

/** Library section for the thumbnail disk cache: usage, size limit, preloading and clearing. */
@Composable
fun ThumbnailCacheScreen(padding: PaddingValues) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val progress by ThumbnailPreloader.progress.collectAsState()
    val running = progress.state == ThumbnailPreloader.State.RUNNING
    var refresh by remember { mutableIntStateOf(0) }

    val stats by produceState(CacheStats(0L, 0, ThumbnailDiskCache.maxBytes, 0), refresh, running) {
        while (true) {
            value = withContext(Dispatchers.IO) {
                // The bytes are read first: that is what loads the saved size limit.
                val bytes = ThumbnailDiskCache.totalBytes(context)
                CacheStats(
                    bytes,
                    ThumbnailDiskCache.fileCount(context),
                    ThumbnailDiskCache.maxBytes,
                    ThumbnailQuarantine.count(context),
                )
            }
            delay(if (running) 1000 else 5000)
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .padding(padding)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                stringResource(R.string.thumb_cache_usage, formatSize(stats.bytes), formatSize(stats.limit), stats.files),
                style = MaterialTheme.typography.titleMedium,
            )
            LinearProgressIndicator(
                progress = { (stats.bytes.toFloat() / stats.limit.coerceAtLeast(1L)).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.thumb_cache_limit_label), style = MaterialTheme.typography.titleSmall)
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                LIMIT_OPTIONS_MB.forEach { mb ->
                    val bytes = mb * 1048576L
                    FilterChip(
                        selected = stats.limit == bytes,
                        onClick = {
                            ThumbnailDiskCache.setMaxBytes(context, bytes)
                            refresh++
                        },
                        label = { Text(formatSize(bytes)) },
                    )
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                stringResource(R.string.thumb_cache_preload_desc),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (running) {
                if (progress.total > 0) {
                    LinearProgressIndicator(
                        progress = { progress.processed / progress.total.toFloat() },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                Text(
                    stringResource(R.string.thumb_cache_progress, progress.processed, progress.total),
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedButton(onClick = { ThumbnailPreloadService.cancel(context) }) {
                    Text(stringResource(R.string.thumb_cache_cancel))
                }
            } else {
                Button(onClick = {
                    if (ThumbnailPlan.entries.isEmpty()) ThumbnailPreloader.reportNoPlan()
                    else ThumbnailPreloadService.start(context)
                }) {
                    Text(stringResource(R.string.thumb_cache_preload_button))
                }
                val message = when (progress.state) {
                    ThumbnailPreloader.State.DONE -> R.string.thumb_cache_done
                    ThumbnailPreloader.State.LIMIT_REACHED -> R.string.thumb_cache_limit_reached
                    ThumbnailPreloader.State.CANCELLED -> R.string.thumb_cache_cancelled
                    ThumbnailPreloader.State.NO_PLAN -> R.string.thumb_cache_no_plan
                    else -> null
                }
                if (message != null) {
                    Text(stringResource(message), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }

        OutlinedButton(
            onClick = {
                scope.launch {
                    withContext(Dispatchers.IO) {
                        ThumbnailDiskCache.clear(context)
                        ThumbnailQuarantine.clear(context)
                    }
                    refresh++
                }
            },
            enabled = !running && (stats.files > 0 || stats.quarantined > 0),
        ) {
            Text(stringResource(R.string.thumb_cache_clear))
        }
    }
}
