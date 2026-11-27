package dev.pocketvm.runtime

import dev.pocketvm.diagnostics.AgentFeed
import dev.pocketvm.diagnostics.DiagContract
import dev.pocketvm.diagnostics.DiagEvent
import dev.pocketvm.diagnostics.DiagSnapshot
import dev.pocketvm.diagnostics.QmpProbe
import dev.pocketvm.diagnostics.RuntimeWatchdog
import dev.pocketvm.diagnostics.RuntimeWatchdogSampler
import dev.pocketvm.diagnostics.ThreadRole
import dev.pocketvm.diagnostics.VmMetrics
import dev.pocketvm.diagnostics.VncBannerProbe
import dev.pocketvm.diagnostics.WatchdogDetector
import dev.pocketvm.diagnostics.WatchdogLog
import dev.pocketvm.storage.VmStorageLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 运行期看门狗：每 5 秒采一拍 QMP / VNC / 串口 / 线程 CPU 分布。
 *
 * 只观测，不重启、不改状态、不碰 argv。真机上的停摆形态是「进程活着、
 * 5900 仍在 LISTEN、TCP 能握手，但主循环不再 accept」——ProcessHealth
 * 只看整个进程的 CPU tick，分不清「vCPU 在跑」与「主循环还活着」。这里把
 * 四条独立信号写成 `run-<runId>.watchdog.jsonl`，随诊断包发布；异常窗口
 * 另发 AgentFeed 事件，外部工具不需要读 zip 也能看到。
 *
 * 从 VmSession 拆出后只依赖：采样器、日志目录、性能/指标只读快照与诊断回调。
 */
class VmWatchdogController(
    private val scope: CoroutineScope,
    private val layout: VmStorageLayout,
    private val metricsProvider: () -> VmMetrics?,
    private val perfStateProvider: () -> PerfState?,
    private val stopRequestedProvider: () -> Boolean,
    private val onSample: (DiagSnapshot, List<DiagEvent>) -> Unit,
) {

    private var job: Job? = null

    fun start(
        process: Process,
        client: QmpClient,
        vncPort: Int,
        vmId: String,
        runId: String,
        pid: Int,
    ) {
        job?.cancel()
        if (pid <= 0) return
        job = scope.launch(Dispatchers.IO) {
            try {
                // vCPU 线程号一次运行内不变，取一次即可；取不到时看门狗退化为
                // 「只有主线程」的分布，仍然能记录控制面失联。
                val vcpuTids = runCatching { client.cpuThreadIds() }.getOrDefault(emptyList())
                val sampler = RuntimeWatchdogSampler(
                    pid = pid,
                    vcpuTids = vcpuTids,
                    serialLog = layout.serialLogFile(vmId, runId),
                    qmpStatus = {
                        val started = System.nanoTime()
                        val status = client.queryStatus(timeoutMs = WATCHDOG_QMP_TIMEOUT_MS)
                        QmpProbe(
                            responded = status != null,
                            rttMs = status?.let { (System.nanoTime() - started) / 1_000_000 },
                            status = status,
                            error = if (status == null) {
                                "query-status timeout after ${WATCHDOG_QMP_TIMEOUT_MS} ms"
                            } else {
                                null
                            },
                        )
                    },
                    vncProbe = { VncBannerProbe.probe(vncPort) },
                )
                RuntimeWatchdog(
                    sampler = sampler,
                    detector = WatchdogDetector(),
                    log = WatchdogLog(layout.watchdogLogFile(vmId, runId)),
                    vmId = vmId,
                    runId = runId,
                    pid = pid,
                ).run(
                    // 用户点停止后 VNC/QMP 会随关机有序失联，那不是停摆。
                    isAlive = { process.isAlive && !stopRequestedProvider() },
                    onSample = { sample, verdict ->
                        // 采样期间进程可能刚好退出：快照里的存活状态以此刻为准，
                        // 避免 awaitExit 把 processAlive 置 false 后又被最后一拍覆盖。
                        // 进程级 CPU/运行时长复用性能仪表（1 Hz），看门狗不重复采样。
                        val metrics = metricsProvider()
                        val perf = perfStateProvider()
                        val snapshot = DiagContract.snapshot(
                            vmId = vmId,
                            runId = runId,
                            sample = sample,
                            verdict = verdict,
                            processAlive = process.isAlive,
                            processUptimeMs = metrics?.uptimeMs,
                            processCpuPercent = metrics?.cpuPercent,
                            thermalStatusCode = perf?.thermalStatus,
                            affinityMode = perf?.let { ThermalPolicy.modeLabel(it.mode) },
                            affinityMaskHex = perf?.appliedMaskHex,
                        )
                        onSample(snapshot, DiagContract.eventsOnSample(sample, verdict))
                    },
                    onWindowOpen = { verdict, sample ->
                        AgentFeed.event(
                            "watchdog.window_open",
                            "run" to runId,
                            "window" to verdict.windowId,
                            "signals" to verdict.signals,
                            "qmpRttMs" to sample.qmp.rttMs,
                            "mainCpu" to sample.threads?.mainCpuPercent,
                            "vcpuSum" to sample.threads?.vcpuSumPercent,
                            "stallProfile" to verdict.stallProfile,
                            // 停摆归因第一手量：主线程 D=同步 I/O，S+futex=锁；
                            // vcpuStates 里若有 D 则是持 BQL 者卡在 FUSE。
                            "mainState" to sample.threads?.mainState,
                            "mainSyscall" to sample.threads?.mainSyscall,
                            "vcpuStates" to sample.threads?.threads
                                ?.filter { it.role == ThreadRole.VCPU }?.map { it.state },
                        )
                    },
                    onWindowClose = { verdict, _ ->
                        AgentFeed.event(
                            "watchdog.window_close",
                            "run" to runId,
                            "window" to verdict.closedWindowId,
                            "samples" to verdict.closedWindowSamples,
                        )
                    },
                )
            } catch (t: Throwable) {
                // 与串口/健康探针同一条规矩：监控失败不能变成 FATAL EXCEPTION。
                AgentFeed.event("watchdog.error", "pid" to pid, "error" to t.toString())
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    private companion object {
        const val WATCHDOG_QMP_TIMEOUT_MS = 1_500
    }
}
