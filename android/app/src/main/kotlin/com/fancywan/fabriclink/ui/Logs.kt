package com.fancywan.fabriclink.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fancywan.fabriclink.R
import com.fancywan.fabriclink.tunnel.LogBuffer
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/** The whole log as copied: one "14:03:27 line" per entry. */
fun logText(entries: List<LogBuffer.Entry>): String = entries.joinToString("\n") { "${formatClock(it.time)} ${it.line}" }

/** The connection log: follows new lines while at the bottom, filters, copies. */
@Composable
fun LogsScreen(logs: LogBuffer, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lastSeq by logs.lastSeq.collectAsState()
    val entries = remember { mutableStateListOf<LogBuffer.Entry>() }
    LaunchedEffect(lastSeq) {
        val fresh = logs.after(entries.lastOrNull()?.seq ?: 0)
        if (fresh.isNotEmpty()) {
            entries.addAll(fresh)
            if (entries.size > MAX_LINES) entries.removeRange(0, entries.size - MAX_LINES)
        }
    }
    var query by rememberSaveable { mutableStateOf("") }
    val filtered by remember {
        derivedStateOf {
            val q = query.trim()
            if (q.isEmpty()) entries.toList() else entries.filter { it.line.contains(q, ignoreCase = true) }
        }
    }

    val list = rememberLazyListState()
    var follow by rememberSaveable { mutableStateOf(true) }
    // Scrolling away from the bottom pauses following; scrolling back to it resumes. Read after
    // layout, and only when the scroll position moved (new lines alone do not pause).
    LaunchedEffect(list) {
        snapshotFlow {
            val info = list.layoutInfo
            val first = info.visibleItemsInfo.firstOrNull()
            val last = info.visibleItemsInfo.lastOrNull()
            val atBottom = last == null || (last.index == info.totalItemsCount - 1 && last.offset + last.size <= info.viewportEndOffset)
            Triple(first?.index ?: 0, first?.offset ?: 0, atBottom)
        }
            .distinctUntilChangedBy { it.first to it.second }
            .drop(1)
            .collect { follow = it.third }
    }
    LaunchedEffect(filtered.size, follow) {
        if (follow && filtered.isNotEmpty()) list.scrollToItem(filtered.size - 1)
    }

    var copied by remember { mutableIntStateOf(0) }
    LaunchedEffect(copied) {
        if (copied > 0) {
            delay(2500)
            copied = 0
        }
    }

    Column(modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.logv_title),
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.weight(1f).padding(vertical = 4.dp).semantics { heading() },
            )
            FilledTonalButton(
                onClick = { if (copyToClipboard(context, context.getString(R.string.logv_title), logText(entries))) copied++ },
                enabled = entries.isNotEmpty(),
                modifier = Modifier.testTag("log-copy"),
            ) {
                Icon(FabricIcons.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.logv_copy_all))
            }
        }
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text(stringResource(R.string.logv_search)) },
            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
            singleLine = true,
            shape = RoundedCornerShape(28.dp),
            modifier = Modifier.fillMaxWidth().testTag("log-search"),
        )
        Box(Modifier.weight(1f).fillMaxWidth()) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxSize()) {
                val empty = when {
                    entries.isEmpty() -> R.string.logv_empty
                    filtered.isEmpty() -> R.string.logv_no_match
                    else -> null
                }
                if (empty != null) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            stringResource(empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("log-empty"),
                        )
                    }
                } else {
                    LazyColumn(state = list, modifier = Modifier.fillMaxSize().testTag("log-list"), contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp)) {
                        items(filtered, key = { it.seq }) { e ->
                            Row(Modifier.fillMaxWidth().padding(vertical = 1.dp).testTag("log-line")) {
                                Text(
                                    formatClock(e.time),
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    lineHeight = 18.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(e.line, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 18.sp)
                            }
                        }
                    }
                }
            }
            if (!follow && filtered.isNotEmpty()) {
                Button(
                    onClick = {
                        follow = true
                        scope.launch { list.scrollToItem(filtered.size - 1) }
                    },
                    modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp).testTag("log-jump"),
                ) {
                    Icon(Icons.Filled.KeyboardArrowDown, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.logv_jump_latest))
                }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.logv_line_count, filtered.size, entries.size) + " · " +
                    stringResource(if (follow) R.string.logv_following else R.string.logv_paused),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f).testTag("log-count"),
            )
            if (copied > 0) {
                Text(stringResource(R.string.logv_copied), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private const val MAX_LINES = 2000
