package dev.pocketvm.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.core.content.FileProvider
import android.content.Intent
import dev.pocketvm.debug.DebugApi
import dev.pocketvm.debug.DebugServerState
import dev.pocketvm.runtime.AccelerationVerdict
import dev.pocketvm.core.model.RunManifest
import dev.pocketvm.core.model.VmConfig
import dev.pocketvm.core.model.VmRuntimeState
import dev.pocketvm.diagnostics.DiagSnapshot
import dev.pocketvm.diagnostics.SessionReport
import dev.pocketvm.navigation.DiagnosticType
import dev.pocketvm.ui.theme.PocketTokens

/**
 * 诊断中心（P1）：入口 + 5 个子页。
 *
 * 入口（VmDiagnostics）只做两件事：健康判定摘要 + 5 个子页入口。
 * 详细内容全在子页里（DiagnosticDetail），每个子页复用 DiagnosticsTab.kt
 * 拆出来的小卡（HealthVerdictCard / AttributionCard / KeySignalsCard /
 * ThreadDistributionCard / EventsCard / SessionReportCard / RecentRunPanel）。
 * 子页的状态分发与旧诊断 Tab 完全一致（运行中看快照、退出看最近一次运行、
 * 准备中/停止中/采样中各有面板、未运行是空态），只是内容按分类切片。
 * 控制台的「诊断」Tab 已删：诊断只能从详情页 → 诊断中心进。
 */

// ---- 诊断入口：健康摘要 + 5 个子页入口 ----

@Composable
fun VmDiagnosticsScreen(
    state: UiState,
    vm: VmConfig,
    contentPadding: PaddingValues,
    onOpenDetail: (DiagnosticType) -> Unit,
    onBack: () -> Unit,
) {
    val diag = state.diagnostics
    val snapshot = diag.snapshot
    val vmRuntime = state.runtimes[vm.id] ?: VmRuntimeState.Idle
    val nowMs = rememberNowMs(active = vmRuntime is VmRuntimeState.Running)
    val report = state.sessionReports[vm.id]

    Column(modifier = Modifier.fillMaxSize().padding(contentPadding)) {
        PocketTopBar(
            title = "诊断中心",
            subtitle = vm.name,
            showBack = true,
            onBack = onBack,
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(PocketTokens.Spacing.lg),
            verticalArrangement = Arrangement.spacedBy(PocketTokens.Spacing.md),
        ) {
            SectionCard(title = "健康判定", subtitle = "每 5 秒采样一次") {
                if (snapshot == null) {
                    Text(
                        when (vmRuntime) {
                            is VmRuntimeState.Running -> "正在等待第一个采样窗口，暂不下结论。"
                            is VmRuntimeState.Preparing -> "启动中，QMP 握手后开始采样。"
                            is VmRuntimeState.Stopping -> "正在关机，诊断信号已停止更新。"
                            else -> "虚拟机未运行：诊断看板在运行后开始采样；进程退出后仍保留最近一次运行的事件与日志。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    val displayed = DiagnosticsFormat.displayVerdict(snapshot, nowMs)
                    val verdict = DiagnosticsFormat.verdictUi(displayed)
                    StatusChip(text = verdict.label, tone = verdict.tone.toTone())
                    Text(
                        DiagnosticsFormat.staleNote(snapshot, nowMs) ?: verdict.conclusion,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        "最近采样 ${DiagnosticsFormat.formatClock(snapshot.sampledAtEpochMs)}" +
                            "（${DiagnosticsFormat.relativeAge(nowMs, snapshot.sampledAtEpochMs)}）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            SectionCard(title = "诊断分类", subtitle = "点进分类看详细数据") {
                DiagnosticType.entries.forEach { type ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenDetail(type) }
                            .padding(vertical = PocketTokens.Spacing.md),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(type.label, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                diagnosticEntrySummary(type, snapshot, diag, report),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Icon(
                            Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            AccelerationCard()

            DeveloperDebugSection()
        }
    }
}

/** 入口列表里每个分类的一行摘要。 */
private fun diagnosticEntrySummary(
    type: DiagnosticType,
    snapshot: DiagSnapshot?,
    diag: WatchdogUiState,
    report: SessionReport?,
): String {
    if (snapshot == null) return "暂无采样数据"
    return when (type) {
        DiagnosticType.WATCHDOG -> DiagnosticsFormat.verdictUi(
            DiagnosticsFormat.displayVerdict(snapshot, System.currentTimeMillis()),
        ).label
        DiagnosticType.PERFORMANCE ->
            "进程 CPU ${DiagnosticsFormat.formatPercent(snapshot.processCpuPercent, 0)}" +
                " · 主线程 ${DiagnosticsFormat.formatPercent(snapshot.mainThreadCpuPercent, 1)}"
        DiagnosticType.STUTTER -> if (diag.events.isEmpty()) {
            "本次运行没有记录到异常窗口"
        } else {
            "${diag.events.size} 条异常窗口"
        }
        DiagnosticType.THERMAL -> listOfNotNull(
            thermalStatusLabel(snapshot.thermalStatusCode),
            snapshot.affinityMode,
        ).joinToString(" · ").ifBlank { "温控与绑核未启用" }
        DiagnosticType.REPORT -> if (report == null || report.sessions.isEmpty()) {
            "暂无启动记录"
        } else {
            "${report.totals.sessionCount} 次启动 / ${report.totals.attemptCount} 次尝试"
        }
    }
}

/** PowerManager 温控状态码 → 中文（THERMAL_STATUS_*，见 android.os.PowerManager）。 */
internal fun thermalStatusLabel(code: Int?): String? = when (code) {
    null -> null
    0 -> "温控正常"
    1 -> "温控轻微"
    2 -> "温控中等"
    3 -> "温控严重"
    4 -> "温控危急"
    5 -> "温控紧急"
    6 -> "温控关机"
    else -> "温控未知（$code）"
}

// ---- 诊断子页：按分类切片 ----

@Composable
fun DiagnosticDetailScreen(
    state: UiState,
    vm: VmConfig,
    type: DiagnosticType,
    contentPadding: PaddingValues,
    onBack: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onExport: () -> Unit,
    onOpenLogs: () -> Unit,
    onRequestBatteryWhitelist: () -> Unit,
) {
    val runtime = state.runtimes[vm.id] ?: VmRuntimeState.Idle
    val otherRunning = state.runtimes.entries
        .firstOrNull { it.key != vm.id && it.value is VmRuntimeState.Running }
        ?.value as? VmRuntimeState.Running
    val lastManifest = state.lastRuns[vm.id]
    val report = state.sessionReports[vm.id]
    val diag = state.diagnostics
    val canStart = !state.busy &&
        (runtime is VmRuntimeState.Idle ||
            runtime is VmRuntimeState.Exited ||
            runtime is VmRuntimeState.Failed)
    val nowMs = rememberNowMs(active = runtime is VmRuntimeState.Running)
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    val copySummary: (String) -> Unit = { text ->
        clipboard.setText(AnnotatedString(text))
        copied = true
    }

    Column(modifier = Modifier.fillMaxSize().padding(contentPadding)) {
        PocketTopBar(
            title = type.label,
            subtitle = vm.name,
            showBack = true,
            onBack = onBack,
        )
        DiagnosticSubPage(
            vm = vm,
            runtime = runtime,
            otherRunning = otherRunning,
            lastManifest = lastManifest,
            report = report,
            diag = diag,
            canStart = canStart,
            onStart = onStart,
            onStop = onStop,
            onExport = onExport,
            onOpenLogs = onOpenLogs,
            batteryWhitelisted = state.batteryWhitelisted,
            onRequestBatteryWhitelist = onRequestBatteryWhitelist,
            nowMs = nowMs,
            copied = copied,
            onCopySummary = copySummary,
        ) { snapshot ->
            val stale = DiagnosticsFormat.isStale(snapshot, nowMs)
            when (type) {
                DiagnosticType.WATCHDOG -> {
                    item {
                        HealthVerdictCard(
                            vm = vm,
                            diag = diag,
                            snapshot = snapshot,
                            nowMs = nowMs,
                            copied = copied,
                            onCopySummary = copySummary,
                            onExport = onExport,
                            onOpenLogs = onOpenLogs,
                            onStop = onStop,
                            batteryWhitelisted = state.batteryWhitelisted,
                            onRequestBatteryWhitelist = onRequestBatteryWhitelist,
                        )
                    }
                    item { KeySignalsCard(snapshot = snapshot, stale = stale) }
                    item { DiagnosticsNotesCard() }
                }
                DiagnosticType.PERFORMANCE -> {
                    item { ThreadDistributionCard(snapshot = snapshot, stale = stale) }
                    item { KeySignalsCard(snapshot = snapshot, stale = stale) }
                }
                DiagnosticType.STUTTER -> {
                    item { AttributionCard(snapshot = snapshot) }
                    item { EventsCard(events = diag.events, emptyText = "本次运行没有记录到异常窗口。") }
                }
                DiagnosticType.THERMAL -> {
                    item {
                        ThermalCard(
                            snapshot = snapshot,
                            batteryWhitelisted = state.batteryWhitelisted,
                            onRequestBatteryWhitelist = onRequestBatteryWhitelist,
                        )
                    }
                    item { KeySignalsCard(snapshot = snapshot, stale = stale) }
                }
                DiagnosticType.REPORT -> {
                    if (report != null && report.sessions.isNotEmpty()) {
                        item { SessionReportCard(report) }
                    } else {
                        item {
                            Text(
                                "暂无启动记录：启动一次虚拟机后，这里会按会话聚合启动报表。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(PocketTokens.Spacing.lg),
                            )
                        }
                    }
                    item { RawSnapshotCard(snapshot = snapshot) }
                }
            }
        }
    }
}

/**
 * 子页的状态分发：与旧 DiagnosticsTab 的 when 完全一致。
 * 运行中有快照 → 各子页自己的内容；退出/失败 → 最近一次运行；
 * 准备中/停止中/采样中 → 对应面板；未运行 → 空态。
 */
@Composable
private fun DiagnosticSubPage(
    vm: VmConfig,
    runtime: VmRuntimeState?,
    otherRunning: VmRuntimeState.Running?,
    lastManifest: RunManifest?,
    report: SessionReport?,
    diag: WatchdogUiState,
    canStart: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onExport: () -> Unit,
    onOpenLogs: () -> Unit,
    batteryWhitelisted: Boolean?,
    onRequestBatteryWhitelist: () -> Unit,
    nowMs: Long,
    copied: Boolean,
    onCopySummary: (String) -> Unit,
    /** 运行中有快照时各子页的内容：以 LazyListScope 方式逐项加入（每张卡一个 item）。 */
    runningContent: androidx.compose.foundation.lazy.LazyListScope.(snapshot: DiagSnapshot) -> Unit,
) {
    val snapshot = diag.snapshot
    when {
        !diag.enabled -> WatchdogDisabledPanel(onExport = onExport)
        runtime is VmRuntimeState.Preparing -> PreparingPanel()
        runtime is VmRuntimeState.Stopping -> StoppingPanel(diag = diag)
        runtime is VmRuntimeState.Running -> {
            if (snapshot != null) {
                androidx.compose.foundation.lazy.LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(PocketTokens.Spacing.pageHorizontal),
                    verticalArrangement = Arrangement.spacedBy(PocketTokens.Spacing.md),
                ) {
                    runningContent(snapshot)
                }
            } else {
                WaitingFirstSamplePanel(diag = diag, onExport = onExport)
            }
        }
        runtime is VmRuntimeState.Exited || runtime is VmRuntimeState.Failed -> RecentRunPanel(
            vm = vm,
            runtime = runtime,
            manifest = lastManifest,
            snapshot = snapshot,
            events = if (snapshot != null) diag.events else emptyList(),
            report = report,
            copied = copied,
            onCopySummary = onCopySummary,
            onExport = onExport,
            onOpenLogs = onOpenLogs,
        )
        lastManifest != null -> RecentRunPanel(
            vm = vm,
            runtime = null,
            manifest = lastManifest,
            snapshot = null,
            events = emptyList(),
            report = report,
            copied = copied,
            onCopySummary = onCopySummary,
            onExport = onExport,
            onOpenLogs = onOpenLogs,
        )
        otherRunning != null -> EmptyPanel(
            title = "当前虚拟机未运行",
            subtitle = "其他虚拟机在运行；这台启动后即可看到它自己的诊断数据（多机同跑受内存预算约束）。",
            actionLabel = if (canStart) "启动虚拟机" else null,
            onAction = if (canStart) onStart else null,
        )
        else -> EmptyPanel(
            title = "还没有可诊断的运行",
            subtitle = "诊断看板在虚拟机运行后开始每 5 秒采样；进程退出后仍保留最近一次运行的事件与日志。",
            actionLabel = if (canStart) "启动虚拟机" else null,
            onAction = if (canStart) onStart else null,
        )
    }
}

/** 温控与绑核卡：PowerManager 温控状态 + vCPU 亲和性档位与掩码 + 电池提示。 */
@Composable
private fun ThermalCard(
    snapshot: DiagSnapshot,
    batteryWhitelisted: Boolean?,
    onRequestBatteryWhitelist: () -> Unit,
) {
    SectionCard(title = "温控与绑核", subtitle = "温控降档会自动把 vCPU 切到能效核，降温后恢复") {
        KeyValueRow("温控状态", thermalStatusLabel(snapshot.thermalStatusCode) ?: "未启用（调度器未采样）")
        KeyValueRow("绑核档位", snapshot.affinityMode ?: "未绑核")
        snapshot.affinityMaskHex?.let {
            KeyValueRow("taskset 掩码", "0x$it")
        }
        Text(
            "MODERATE 及以上把 vCPU 切到能效核、优先级回 0，降温后恢复；" +
                "SEVERE 及以上发警告。绝不自动暂停 VM（中途停 Windows 有损坏磁盘的风险，" +
                "停不停由用户决定）。没有可区分的能效核时降无可降，只警告。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (batteryWhitelisted == false) {
            Text(
                "电池优化未关闭：系统可能在后台冻结虚拟机（H4），建议设为「无限制」。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            androidx.compose.material3.OutlinedButton(
                onClick = onRequestBatteryWhitelist,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("去设置电池无限制") }
        }
    }
}

// ---- 开发者调试（docs/debug-api.md）：开关、token、快照导出 ----

@Composable
private fun DeveloperDebugSection(vm: DebugSettingsViewModel = hiltViewModel()) {
    val st by vm.state.collectAsState()
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current

    LaunchedEffect(st.shareFile) {
        val file = st.shareFile ?: return@LaunchedEffect
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/json"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "分享调试快照"))
        vm.consumeShare()
    }

    SectionCard(title = "开发者调试", subtitle = "本机 HTTP 接口；只回环，需要 token") {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("调试接口", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "开启后监听 ${DebugApi.HOST}:${DebugApi.PORT}；关闭时不占端口",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = st.enabled, onCheckedChange = vm::setEnabled)
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("允许远程控制", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "允许 start/stop/restart；接口关着时不可开",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = st.allowControl && st.enabled,
                onCheckedChange = vm::setAllowControl,
                enabled = st.enabled,
            )
        }

        Text(
            "状态：" + when (val s = st.server) {
                DebugServerState.Stopped -> "未运行"
                DebugServerState.Starting -> "启动中…"
                is DebugServerState.Running -> "监听 ${DebugApi.HOST}:${s.port}"
                is DebugServerState.Failed -> "启动失败：${s.message}"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (st.token.isNotBlank()) {
            Text("Token（请求头 ${DebugApi.TOKEN_HEADER}）", style = MaterialTheme.typography.bodySmall)
            Text(
                st.token,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(PocketTokens.Spacing.sm)) {
                TextButton(onClick = {
                    clipboard.setText(AnnotatedString(st.token))
                }) { Text("复制") }
                TextButton(onClick = vm::regenerateToken) { Text("重新生成") }
            }
        }

        OutlinedButton(onClick = vm::exportSnapshot, enabled = !st.exporting) {
            Text(if (st.exporting) "正在导出…" else "导出调试快照")
        }
        st.notice?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }
        Text(
            "用法：adb forward tcp:${DebugApi.PORT} tcp:${DebugApi.PORT} 后请求 " +
                "${DebugApi.HOST}:${DebugApi.PORT}${DebugApi.PREFIX}/health（其余端点带 token）。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// ---- 硬件加速（roadmap §5）：只读探测，不改执行方式 ----

@Composable
private fun AccelerationCard(vm: AccelerationViewModel = hiltViewModel()) {
    val st by vm.state.collectAsState()
    SectionCard(title = "硬件加速", subtitle = "只读探测 · 不改变执行方式") {
        val facts = st.facts
        if (facts == null) {
            Text("正在探测…", style = MaterialTheme.typography.bodySmall)
        } else {
            val label = when (st.verdict) {
                AccelerationVerdict.AVAILABLE -> "KVM 可用（仍需重建执行层才能接入）"
                AccelerationVerdict.PRESENT_BUT_DENIED -> "有 /dev/kvm 但权限受限"
                else -> "无 KVM，继续 TCG"
            }
            StatusChip(
                text = label,
                tone = when (st.verdict) {
                    AccelerationVerdict.AVAILABLE -> DiagTone.OK
                    AccelerationVerdict.PRESENT_BUT_DENIED -> DiagTone.ERROR
                    else -> DiagTone.IDLE
                }.toTone(),
            )
            Text(st.summary, style = MaterialTheme.typography.bodySmall)
            Text(
                "/dev/kvm：${if (facts.kvmExists) "存在" else "不存在"}" +
                    (if (facts.kvmExists) "（可读 ${facts.kvmReadable} / 可写 ${facts.kvmWritable}）" else "") +
                    (facts.openError?.let { "；打开错误：$it" } ?: ""),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "内核：${facts.kernelRelease.ifBlank { "未知" }}" +
                    " · 当前运行于虚拟机内：${if (facts.runningUnderHypervisor) "是" else "否"}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
