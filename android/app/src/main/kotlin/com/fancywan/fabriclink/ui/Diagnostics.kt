package com.fancywan.fabriclink.ui

import android.content.res.Resources
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fancywan.fabriclink.R
import com.fancywan.fabriclink.api.AppError
import com.fancywan.fabriclink.diag.DiagPath
import com.fancywan.fabriclink.diag.Diagnostics
import com.fancywan.fabriclink.diag.DnsRequest
import com.fancywan.fabriclink.diag.DnsResponse
import com.fancywan.fabriclink.diag.DnsType
import com.fancywan.fabriclink.diag.Limits
import com.fancywan.fabriclink.diag.PathKind
import com.fancywan.fabriclink.diag.PingReply
import com.fancywan.fabriclink.diag.PingRequest
import com.fancywan.fabriclink.diag.PingSummary
import com.fancywan.fabriclink.diag.ProbeStatus
import com.fancywan.fabriclink.diag.Resolver
import com.fancywan.fabriclink.diag.ResolverChoice
import com.fancywan.fabriclink.diag.Route
import com.fancywan.fabriclink.diag.RunEvent
import com.fancywan.fabriclink.diag.RunInfo
import com.fancywan.fabriclink.diag.TraceHop
import com.fancywan.fabriclink.diag.TraceRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

// ---- state --------------------------------------------------------------------

enum class DiagTool { DNS, PING, TRACE }

enum class RunStatus { RUNNING, COMPLETED, CANCELLED, FAILED }

/** One ping or traceroute as shown: the newest [MAX_SHOWN] replies, totals over all of them. */
class RunView(val info: RunInfo) {
    var status by mutableStateOf(RunStatus.RUNNING)
    var error by mutableStateOf<UiError?>(null)
    val replies = mutableStateListOf<PingReply>()
    var summary by mutableStateOf(PingSummary())
    val hops = mutableStateListOf<TraceHop>()

    fun add(r: PingReply) {
        summary = summary.add(r)
        val at = replies.indexOfFirst { it.seq > r.seq }.let { if (it < 0) replies.size else it }
        replies.add(at, r)
        if (replies.size > MAX_SHOWN) replies.removeAt(0)
    }

    companion object {
        const val MAX_SHOWN = 500
    }
}

/** A ping or traceroute tool: starts a run, follows its events, stops it. */
class RunTool(private val scope: CoroutineScope) {
    var run by mutableStateOf<RunView?>(null)
    var error by mutableStateOf<UiError?>(null)
    var starting by mutableStateOf(false)
    private var job: Job? = null

    val running get() = run?.status == RunStatus.RUNNING

    fun start(events: Flow<RunEvent>) {
        if (starting || running) return
        starting = true
        error = null
        job = scope.launch {
            var current: RunView? = null
            try {
                events.collect { ev ->
                    when (ev) {
                        is RunEvent.Started -> {
                            current = RunView(ev.info)
                            run = current
                            starting = false
                        }
                        is RunEvent.Reply -> current?.add(ev.reply)
                        is RunEvent.Hop -> current?.hops?.add(ev.hop)
                    }
                }
                current?.status = RunStatus.COMPLETED
            } catch (e: CancellationException) {
                current?.status = RunStatus.CANCELLED
                throw e
            } catch (e: Exception) {
                val c = current
                if (c == null) {
                    error = e.ui()
                } else {
                    c.error = e.ui()
                    c.status = RunStatus.FAILED
                }
            } finally {
                starting = false
            }
        }
    }

    fun stop() {
        job?.cancel()
    }
}

/** The DNS tool's form and last result. */
class DnsTool(private val scope: CoroutineScope, private val diagnostics: Diagnostics) {
    var target by mutableStateOf("")
    var type by mutableStateOf<DnsType?>(null)
    var resolver by mutableStateOf(ResolverChoice.SYSTEM)
    var server by mutableStateOf("")
    var route by mutableStateOf(Route.AUTO)
    var busy by mutableStateOf(false)
    var result by mutableStateOf<DnsResponse?>(null)
    var error by mutableStateOf<UiError?>(null)

    val canRun get() = !busy && target.isNotBlank() && (resolver != ResolverChoice.CUSTOM || server.isNotBlank())

    fun run() {
        if (!canRun) return
        busy = true
        error = null
        val req = DnsRequest(target.trim(), type, resolver, server.trim(), route)
        scope.launch {
            try {
                result = diagnostics.dns(req)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.ui()
                result = null
            } finally {
                busy = false
            }
        }
    }
}

/** The Diagnostics page's state; it lives with the main screen so a running test survives switching pages. */
class DiagnosticsState(val diagnostics: Diagnostics, scope: CoroutineScope) {
    var tool by mutableStateOf(DiagTool.DNS)
    val dns = DnsTool(scope, diagnostics)

    var pingTarget by mutableStateOf("")
    var pingCount by mutableStateOf(Limits.PING_DEFAULT_COUNT.toString())
    var pingContinuous by mutableStateOf(false)
    var pingInterval by mutableStateOf(Limits.PING_DEFAULT_INTERVAL_MS.toString())
    var pingSize by mutableStateOf(Limits.PING_DEFAULT_SIZE.toString())
    var pingTimeout by mutableStateOf(Limits.PING_DEFAULT_TIMEOUT_MS.toString())
    var pingRoute by mutableStateOf(Route.AUTO)
    val ping = RunTool(scope)

    var traceTarget by mutableStateOf("")
    var traceHops by mutableStateOf(Limits.TRACE_DEFAULT_HOPS.toString())
    var traceResolve by mutableStateOf(false)
    var traceRoute by mutableStateOf(Route.AUTO)
    val trace = RunTool(scope)
}

private fun String.intIn(range: IntRange): Int? = trim().toIntOrNull()?.takeIf { it in range }

// ---- page -----------------------------------------------------------------------

@Composable
fun DiagnosticsScreen(state: DiagnosticsState, modifier: Modifier = Modifier) {
    Page(R.string.nav_diagnostics, modifier) {
        val tools = listOf(DiagTool.DNS to R.string.dx_tool_dns, DiagTool.PING to R.string.dx_tool_ping, DiagTool.TRACE to R.string.dx_tool_trace)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            tools.forEachIndexed { i, (tool, label) ->
                SegmentedButton(
                    selected = state.tool == tool,
                    onClick = { state.tool = tool },
                    shape = SegmentedButtonDefaults.itemShape(i, tools.size),
                    icon = {},
                    modifier = Modifier.testTag("tool-${tool.name.lowercase()}"),
                ) { Text(stringResource(label), maxLines = 1) }
            }
        }
        when (state.tool) {
            DiagTool.DNS -> DnsToolView(state.dns)
            DiagTool.PING -> PingToolView(state)
            DiagTool.TRACE -> TraceToolView(state)
        }
    }
}

// ---- shared pieces ------------------------------------------------------------

fun pathText(res: Resources, p: DiagPath?): String = when {
    p == null || p.kind == PathKind.UNKNOWN -> res.getString(R.string.dx_path_unknown)
    p.kind == PathKind.TUNNEL -> res.getString(R.string.dx_path_tunnel)
    p.iface != null -> res.getString(R.string.dx_path_local, p.iface)
    else -> res.getString(R.string.dx_path_local_no_iface)
}

@Composable
private fun Badge(text: String, container: Color, content: Color, icon: ImageVector? = null, modifier: Modifier = Modifier) {
    Surface(shape = RoundedCornerShape(8.dp), color = container, contentColor = content, modifier = modifier.semantics(mergeDescendants = true) {}) {
        Row(Modifier.padding(horizontal = 8.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
            }
            Text(text, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun PathLabel(path: DiagPath?) {
    val res = LocalContext.current.resources
    val extra = LocalExtraColors.current
    val colors = MaterialTheme.colorScheme
    val (icon, tone) = when (path?.kind) {
        PathKind.TUNNEL -> FabricIcons.Shield to (extra.successContainer to extra.onSuccessContainer)
        PathKind.LOCAL -> FabricIcons.Lan to (colors.primaryContainer to colors.onPrimaryContainer)
        else -> FabricIcons.Help to (colors.surfaceContainerHighest to colors.onSurfaceVariant)
    }
    Badge(pathText(res, path), tone.first, tone.second, icon, Modifier.testTag("path-label"))
    if (path?.forced == true) {
        Badge(stringResource(R.string.dx_path_forced), colors.surfaceContainerHighest, colors.onSurfaceVariant, modifier = Modifier.testTag("path-forced"))
    }
}

@Composable
private fun RunStatusBadge(status: RunStatus) {
    val extra = LocalExtraColors.current
    val colors = MaterialTheme.colorScheme
    val (label, tone) = when (status) {
        RunStatus.RUNNING -> R.string.dx_status_running to (extra.warningContainer to extra.onWarningContainer)
        RunStatus.COMPLETED -> R.string.dx_status_completed to (extra.successContainer to extra.onSuccessContainer)
        RunStatus.CANCELLED -> R.string.dx_status_cancelled to (colors.surfaceContainerHighest to colors.onSurfaceVariant)
        RunStatus.FAILED -> R.string.dx_status_failed to (colors.errorContainer to colors.onErrorContainer)
    }
    Badge(stringResource(label), tone.first, tone.second, modifier = Modifier.testTag("run-status"))
}

/** "Copy result" with a short confirmation. */
@Composable
private fun CopyButton(text: () -> String) {
    val context = LocalContext.current
    var copied by remember { mutableStateOf(0) }
    LaunchedEffect(copied) {
        if (copied > 0) {
            delay(2500)
            copied = 0
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (copied > 0) {
            Text(stringResource(R.string.dx_copied), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        TextButton(
            onClick = { if (copyToClipboard(context, context.getString(R.string.nav_diagnostics), text())) copied++ },
            modifier = Modifier.testTag("copy-result"),
        ) {
            Icon(FabricIcons.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.dx_copy))
        }
    }
}

@Composable
private fun TargetField(label: Int, value: String, onChange: (String) -> Unit, enabled: Boolean, tag: String) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(stringResource(label)) },
        singleLine = true,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth().testTag(tag),
    )
}

@Composable
private fun NumberField(label: Int, value: String, onChange: (String) -> Unit, valid: Boolean, enabled: Boolean, tag: String, modifier: Modifier, unit: String? = null) {
    OutlinedTextField(
        value = value,
        onValueChange = { v -> onChange(v.filter { it.isDigit() }.take(6)) },
        label = { Text(stringResource(label), maxLines = 1, overflow = TextOverflow.Ellipsis) },
        singleLine = true,
        enabled = enabled,
        isError = !valid,
        suffix = unit?.let { { Text(it) } },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = modifier.testTag(tag),
    )
}

/** A read-only field that opens a menu of [options]. */
@Composable
private fun <T> ChoiceField(label: Int, options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit, enabled: Boolean, tag: String, modifier: Modifier = Modifier) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        OutlinedTextField(
            value = options.firstOrNull { it.first == selected }?.second.orEmpty(),
            onValueChange = {},
            readOnly = true,
            singleLine = true,
            enabled = enabled,
            label = { Text(stringResource(label), maxLines = 1) },
            trailingIcon = { Icon(Icons.Filled.ArrowDropDown, contentDescription = null) },
            modifier = Modifier.fillMaxWidth(),
        )
        // The field only shows the value; the whole area opens the menu.
        Box(Modifier.matchParentSize().clickable(enabled = enabled, role = Role.DropdownList) { open = true }.testTag(tag))
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for ((value, text) in options) {
                DropdownMenuItem(
                    text = { Text(text) },
                    onClick = {
                        onSelect(value)
                        open = false
                    },
                    modifier = Modifier.testTag("$tag-${value.toString().lowercase()}"),
                )
            }
        }
    }
}

@Composable
private fun RouteField(selected: Route, onSelect: (Route) -> Unit, enabled: Boolean, tag: String) {
    ChoiceField(
        R.string.dx_route,
        listOf(
            Route.AUTO to stringResource(R.string.dx_route_auto),
            Route.TUNNEL to stringResource(R.string.dx_route_tunnel),
            Route.LOCAL to stringResource(R.string.dx_route_local),
        ),
        selected, onSelect, enabled, tag, Modifier.fillMaxWidth(),
    )
}

@Composable
private fun CheckRow(label: Int, checked: Boolean, onChange: (Boolean) -> Unit, enabled: Boolean, tag: String) {
    Row(
        Modifier.toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = onChange).testTag(tag).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        Spacer(Modifier.width(8.dp))
        Text(stringResource(label), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun RunButtons(running: Boolean, starting: Boolean, canRun: Boolean, onRun: () -> Unit, onStop: () -> Unit, tag: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        if (running) {
            FilledTonalButton(onClick = onStop, modifier = Modifier.testTag("$tag-stop")) {
                Icon(FabricIcons.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.dx_stop))
            }
        } else {
            BusyButton(label = stringResource(R.string.dx_run), busy = starting, enabled = canRun, onClick = onRun, modifier = Modifier.testTag("$tag-run"))
        }
    }
}

private val mono = FontFamily.Monospace

@Composable
private fun ResultHeader(title: String, copy: () -> String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, fontFamily = mono, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        CopyButton(copy)
    }
}

// ---- DNS -----------------------------------------------------------------------

private fun resolverLabel(r: Resolver) = when (r) {
    Resolver.SYSTEM -> R.string.dx_resolver_system
    Resolver.TUNNEL -> R.string.dx_resolver_tunnel
    Resolver.CUSTOM -> R.string.dx_resolver_custom
}

fun dnsReport(res: Resources, r: DnsResponse): String {
    val lines = mutableListOf(res.getString(R.string.dx_dns_query, r.name, r.type.name))
    for (x in r.results) {
        lines += ""
        lines += "${res.getString(resolverLabel(x.resolver))} ${x.server} · ${pathText(res, x.path)} · ${x.rcode ?: "-"} · ${formatMs(x.durationMs)}"
        val err = x.error
        when {
            err != null -> lines += describeError(res, err.ui())
            x.answers.isEmpty() -> lines += res.getString(R.string.dx_dns_no_answers)
        }
        for (a in x.answers) lines += "${a.name}\t${a.ttl}\t${a.type}\t${a.value}"
    }
    return lines.joinToString("\n")
}

@Composable
private fun DnsToolView(t: DnsTool) {
    val res = LocalContext.current.resources
    SectionCard {
        TargetField(R.string.dx_target_dns, t.target, { t.target = it }, !t.busy, "dns-target")
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ChoiceField(
                R.string.dx_dns_type,
                listOf<Pair<DnsType?, String>>(null to stringResource(R.string.dx_dns_type_auto)) + DnsType.entries.map { it to it.name },
                t.type, { t.type = it }, !t.busy, "dns-type", Modifier.weight(1f),
            )
            ChoiceField(
                R.string.dx_dns_resolver,
                listOf(
                    ResolverChoice.SYSTEM to stringResource(R.string.dx_resolver_system),
                    ResolverChoice.TUNNEL to stringResource(R.string.dx_resolver_tunnel),
                    ResolverChoice.CUSTOM to stringResource(R.string.dx_resolver_custom),
                    ResolverChoice.COMPARE to stringResource(R.string.dx_resolver_compare),
                ),
                t.resolver, { t.resolver = it }, !t.busy, "dns-resolver", Modifier.weight(1.3f),
            )
        }
        if (t.resolver == ResolverChoice.CUSTOM) {
            OutlinedTextField(
                value = t.server,
                onValueChange = { t.server = it },
                label = { Text(stringResource(R.string.dx_dns_server)) },
                singleLine = true,
                enabled = !t.busy,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth().testTag("dns-server"),
            )
        }
        RouteField(t.route, { t.route = it }, !t.busy, "dns-route")
        ErrorText(t.error)
        RunButtons(running = false, starting = t.busy, canRun = t.canRun, onRun = t::run, onStop = {}, tag = "dns")
    }
    val r = t.result ?: return
    SectionCard(Modifier.testTag("dns-result")) {
        ResultHeader(stringResource(R.string.dx_dns_query, r.name, r.type.name)) { dnsReport(res, r) }
        r.results.forEachIndexed { i, x ->
            if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.testTag("dns-result-${x.resolver.name.lowercase()}")) {
                Text(
                    stringResource(resolverLabel(x.resolver)) + if (x.server.isNotEmpty()) " · ${x.server}" else "",
                    style = MaterialTheme.typography.titleSmall,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    PathLabel(x.path)
                    val extra = LocalExtraColors.current
                    x.rcode?.let {
                        if (it == "NOERROR") Badge(it, extra.successContainer, extra.onSuccessContainer)
                        else Badge(it, MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
                    }
                    if (x.error == null) {
                        Text(formatMs(x.durationMs), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.CenterVertically))
                    }
                }
                when {
                    x.error != null -> ErrorText(x.error.ui())
                    x.answers.isEmpty() -> Text(stringResource(R.string.dx_dns_no_answers), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else -> Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(12.dp)) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
                            x.answers.forEachIndexed { j, a ->
                                if (j > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                Column(Modifier.semantics(mergeDescendants = true) {}.padding(vertical = 6.dp).testTag("dns-answer")) {
                                    Text("${a.type}  ${a.value}", fontFamily = mono, style = MaterialTheme.typography.bodyMedium)
                                    Text("${a.name} · TTL ${a.ttl}", fontFamily = mono, style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---- ping ----------------------------------------------------------------------

@Composable
private fun probeText(s: ProbeStatus) = stringResource(probeLabel(s))

private fun probeLabel(s: ProbeStatus) = when (s) {
    ProbeStatus.REPLY -> R.string.dx_probe_reply
    ProbeStatus.TIMEOUT -> R.string.dx_probe_timeout
    ProbeStatus.TTL_EXCEEDED -> R.string.dx_probe_ttl_exceeded
    ProbeStatus.UNREACHABLE -> R.string.dx_probe_unreachable
    ProbeStatus.ERROR -> R.string.dx_probe_error
}

private fun statusLabel(s: RunStatus) = when (s) {
    RunStatus.RUNNING -> R.string.dx_status_running
    RunStatus.COMPLETED -> R.string.dx_status_completed
    RunStatus.CANCELLED -> R.string.dx_status_cancelled
    RunStatus.FAILED -> R.string.dx_status_failed
}

private fun runTitle(info: RunInfo) = if (info.address != info.target) "${info.target} (${info.address})" else info.target

fun pingReport(res: Resources, run: RunView): String {
    val s = run.summary
    val lines = mutableListOf("ping ${run.info.target} (${run.info.address}) · ${pathText(res, run.info.path)} · ${res.getString(statusLabel(run.status))}")
    for (r in run.replies) {
        lines += listOf(r.seq.toString(), res.getString(probeLabel(r.status)), r.from.orEmpty(), r.rttMs?.let(::formatMs).orEmpty(), r.ttl?.let { "ttl=$it" }.orEmpty())
            .joinToString("\t").trimEnd()
    }
    lines += res.getString(R.string.dx_ping_report_summary, s.sent, s.received, formatLoss(s.lossPercent), formatMs(s.minMs), formatMs(s.avgMs), formatMs(s.maxMs))
    run.error?.let { lines += describeError(res, it) }
    return lines.joinToString("\n")
}

@Composable
private fun PingToolView(st: DiagnosticsState) {
    val res = LocalContext.current.resources
    val tool = st.ping
    val locked = tool.running || tool.starting
    val count = st.pingCount.intIn(1..Limits.PING_MAX_COUNT)
    val interval = st.pingInterval.intIn(Limits.PING_MIN_INTERVAL_MS..Limits.PING_MAX_INTERVAL_MS)
    val size = st.pingSize.intIn(0..Limits.PING_MAX_SIZE)
    val timeout = st.pingTimeout.intIn(Limits.PING_MIN_TIMEOUT_MS..Limits.PING_MAX_TIMEOUT_MS)
    val canRun = st.pingTarget.isNotBlank() && (st.pingContinuous || count != null) && interval != null && size != null && timeout != null
    SectionCard {
        TargetField(R.string.dx_target_host, st.pingTarget, { st.pingTarget = it }, !locked, "ping-target")
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            NumberField(R.string.dx_ping_count, st.pingCount, { st.pingCount = it }, st.pingContinuous || count != null,
                !locked && !st.pingContinuous, "ping-count", Modifier.weight(1f))
            Box(Modifier.weight(1f)) {
                CheckRow(R.string.dx_ping_continuous, st.pingContinuous, { st.pingContinuous = it }, !locked, "ping-continuous")
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            NumberField(R.string.dx_ping_interval, st.pingInterval, { st.pingInterval = it }, interval != null, !locked, "ping-interval", Modifier.weight(1f), "ms")
            NumberField(R.string.dx_ping_size, st.pingSize, { st.pingSize = it }, size != null, !locked, "ping-size", Modifier.weight(1f), "B")
            NumberField(R.string.dx_ping_timeout, st.pingTimeout, { st.pingTimeout = it }, timeout != null, !locked, "ping-timeout", Modifier.weight(1f), "ms")
        }
        RouteField(st.pingRoute, { st.pingRoute = it }, !locked, "ping-route")
        ErrorText(tool.error)
        RunButtons(tool.running, tool.starting, canRun, onRun = {
            if (canRun) {
                tool.start(
                    st.diagnostics.ping(
                        PingRequest(st.pingTarget.trim(), count ?: Limits.PING_DEFAULT_COUNT, st.pingContinuous, interval!!, size!!, timeout!!, st.pingRoute),
                    ),
                )
            }
        }, onStop = tool::stop, tag = "ping")
    }
    val run = tool.run ?: return
    SectionCard(Modifier.testTag("ping-result")) {
        ResultHeader(runTitle(run.info)) { pingReport(res, run) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            PathLabel(run.info.path)
            RunStatusBadge(run.status)
        }
        val s = run.summary
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Stat(R.string.dx_ping_sent_received, "${s.sent} / ${s.received}", Modifier.weight(1f).testTag("ping-sent-received"))
            Stat(R.string.dx_ping_loss, "${formatLoss(s.lossPercent)}%", Modifier.weight(1f))
        }
        Stat(R.string.dx_ping_min_avg_max, if (s.received > 0) "${formatMs(s.minMs)} / ${formatMs(s.avgMs)} / ${formatMs(s.maxMs)}" else "–",
            Modifier.fillMaxWidth().testTag("ping-min-avg-max"))
        run.error?.let { ErrorText(it) }
        if (run.replies.isNotEmpty()) {
            val scroll = rememberScrollState()
            LaunchedEffect(run.replies.size, run.replies.lastOrNull()?.seq) { scroll.scrollTo(scroll.maxValue) }
            LaunchedEffect(scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
            Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(12.dp)) {
                Column(Modifier.fillMaxWidth().heightIn(max = 260.dp).verticalScroll(scroll).padding(horizontal = 12.dp, vertical = 6.dp)) {
                    for (r in run.replies) {
                        Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.padding(vertical = 3.dp).testTag("ping-reply"), verticalAlignment = Alignment.CenterVertically) {
                            Text("${r.seq}", fontFamily = mono, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.width(32.dp))
                            Text(
                                probeText(r.status) + (r.from?.let { " · $it" } ?: ""),
                                fontFamily = mono, style = MaterialTheme.typography.bodySmall,
                                color = if (r.status == ProbeStatus.REPLY) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                            )
                            Text(formatMs(r.rttMs), fontFamily = mono, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 8.dp))
                            Text(r.ttl?.let { "ttl=$it" } ?: "", fontFamily = mono, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, modifier = Modifier.width(72.dp).padding(start = 8.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Stat(label: Int, value: String, modifier: Modifier) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(12.dp), modifier = modifier.semantics(mergeDescendants = true) {}) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Text(stringResource(label), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        }
    }
}

// ---- traceroute ----------------------------------------------------------------

private fun probesText(res: Resources, h: TraceHop) = h.probes.joinToString("  ") { p ->
    when {
        p.status == ProbeStatus.TIMEOUT -> "*"
        p.rttMs != null -> formatMs(p.rttMs)
        else -> res.getString(probeLabel(p.status))
    }
}

private fun hopHost(res: Resources, h: TraceHop) = when {
    // Before Android 13 the router's address of an ICMP error cannot be read.
    h.address == null && h.probes.any { it.status != ProbeStatus.TIMEOUT } -> res.getString(R.string.dx_trace_unknown_address)
    h.address == null -> res.getString(R.string.dx_trace_no_reply)
    h.hostname != null -> "${h.hostname} (${h.address})"
    else -> h.address
}

fun traceReport(res: Resources, run: RunView): String {
    val lines = mutableListOf("traceroute ${run.info.target} (${run.info.address}) · ${pathText(res, run.info.path)} · ${res.getString(statusLabel(run.status))}")
    for (h in run.hops) lines += "${h.hop}\t${hopHost(res, h)}\t${probesText(res, h)}"
    if (run.status != RunStatus.RUNNING) lines += traceSummary(res, run)
    run.error?.let { lines += describeError(res, it) }
    return lines.joinToString("\n")
}

private fun traceSummary(res: Resources, run: RunView): String {
    val n = run.hops.size
    val reached = run.hops.lastOrNull()?.reached == true
    return res.getQuantityString(if (reached) R.plurals.dx_trace_reached else R.plurals.dx_trace_not_reached, n, n)
}

@Composable
private fun TraceToolView(st: DiagnosticsState) {
    val res = LocalContext.current.resources
    val tool = st.trace
    val locked = tool.running || tool.starting
    val hops = st.traceHops.intIn(1..Limits.TRACE_MAX_HOPS)
    val canRun = st.traceTarget.isNotBlank() && hops != null
    SectionCard {
        TargetField(R.string.dx_target_host, st.traceTarget, { st.traceTarget = it }, !locked, "trace-target")
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            NumberField(R.string.dx_trace_max_hops, st.traceHops, { st.traceHops = it }, hops != null, !locked, "trace-hops", Modifier.weight(1f))
            Box(Modifier.weight(1.3f)) {
                CheckRow(R.string.dx_trace_resolve, st.traceResolve, { st.traceResolve = it }, !locked, "trace-resolve")
            }
        }
        RouteField(st.traceRoute, { st.traceRoute = it }, !locked, "trace-route")
        ErrorText(tool.error)
        RunButtons(tool.running, tool.starting, canRun, onRun = {
            if (canRun) tool.start(st.diagnostics.trace(TraceRequest(st.traceTarget.trim(), hops!!, st.traceResolve, st.traceRoute)))
        }, onStop = tool::stop, tag = "trace")
    }
    val run = tool.run ?: return
    SectionCard(Modifier.testTag("trace-result")) {
        ResultHeader(runTitle(run.info)) { traceReport(res, run) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            PathLabel(run.info.path)
            RunStatusBadge(run.status)
        }
        Text(
            if (run.status == RunStatus.RUNNING) stringResource(R.string.dx_trace_progress, run.hops.size + 1)
            else traceSummary(res, run),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("trace-summary"),
        )
        run.error?.let { ErrorText(it) }
        if (run.hops.isNotEmpty()) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(12.dp)) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
                    run.hops.forEachIndexed { i, h ->
                        if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.padding(vertical = 6.dp).testTag("trace-hop"), verticalAlignment = Alignment.CenterVertically) {
                            Text("${h.hop}", fontFamily = mono, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(28.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    hopHost(res, h), fontFamily = mono, style = MaterialTheme.typography.bodySmall,
                                    color = if (h.address == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                                )
                                Text(probesText(res, h), fontFamily = mono, style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}
