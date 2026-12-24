package dev.pocketvm.runtime

import android.net.LocalSocket
import android.net.LocalSocketAddress
import dev.pocketvm.core.model.BootHint
import dev.pocketvm.core.model.BootStage
import dev.pocketvm.diagnostics.AgentFeed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 串口监听与 UEFI Shell 自动救援。
 *
 * QEMU 的 serial chardev 是 Unix socket 服务端，App 作为客户端接入后读原始
 * 字节。除了把串口写进日志，这个 watcher 还负责四件用户在手机上来不及做
 * 的事：Windows 安装盘「按任意键从 CD 启动」的定时回车（提示只画在画面上、
 * 不进串口，见 [CdBootPrompt]）、启动设备菜单自动确认、掉进 UEFI Shell 后
 * 自动输入 `fsN:\EFI\BOOT\BOOTAA64.EFI`，以及把串口文本里认得出的提示补一次
 * 回车。
 *
 * 从 VmSession 拆出来后只依赖：进程存活、socket 路径、日志文件、阶段回调，
 * 以及一个「往客户机键盘发一个键」的回调（QMP `send-key`）。
 * 串口输入/连接状态也由本类持有，VM 生命周期结束调用 [stop]。
 */
class SerialRescueWatcher(
    private val scope: CoroutineScope,
    private val publishStage: (BootStage) -> Unit,
    private val onBootHint: (BootHint) -> Unit = {},
    // 往客户机敲一个键（QMP `send-key` 的 qcode）；返回是否发送成功。
    private val sendKey: (String) -> Boolean = { false },
) {

    private var job: Job? = null

    /** 安装盘提示的定时回车（独立协程：不能挡住串口读循环）。 */
    private var rescueJob: Job? = null
    private val generation = AtomicInteger(0)

    @Volatile
    private var serialOut: OutputStream? = null

    /** 串口尾部快照：给独立协程里的救援判定读（String 不可变，无锁）。 */
    @Volatile
    private var tailSnapshot: String = ""

    /**
     * 虚拟盘此刻是否还空着（≤ 4 GiB，与 [CdBootPrompt.looksInstalled] 同口径）。
     * 每出现一条新的 `starting Boot…<CD>` 行（新一轮 CD 引导）问一次：还空才再救
     * 一轮；已经写进内容就收手，让那 5 秒超时把固件放回硬盘上的系统。
     */
    @Volatile
    private var diskStillEmpty: () -> Boolean = { false }

    private val live = AtomicBoolean(false)

    /** 串口终端是否已连上。 */
    fun isConnected(): Boolean = serialOut != null

    /** 串口 watcher 是否已进入“已连接”状态（给 QMP 回车兜底判断用）。 */
    fun isLive(): Boolean = live.get()

    /** 控制台串口输入：直接写进客户机串口。返回 false 表示未连接。 */
    fun send(text: String): Boolean {
        val out = serialOut ?: return false
        return runCatching {
            out.write(text.toByteArray(Charsets.US_ASCII))
            out.flush()
        }.isSuccess
    }

    /**
     * 取消上一个 watcher，并为本次启动接入新的串口。
     * [cdPromptAuto] 为 true 时启用安装盘「按任意键」提示的定时回车（见 [CdBootPrompt]）。
     * [diskStillEmpty] 在每轮新的 CD 启动行出现时调用：返回 false（盘里已经有内容）就不按。
     */
    fun start(
        process: Process,
        socketPath: String?,
        serialLog: File?,
        qemuLog: File?,
        cdPromptAuto: Boolean = false,
        diskStillEmpty: () -> Boolean = { false },
    ) {
        job?.cancel()
        job = null
        rescueJob?.cancel()
        rescueJob = null
        tailSnapshot = ""
        serialOut = null
        live.set(false)
        this.diskStillEmpty = diskStillEmpty
        val path = socketPath ?: return
        val logFile = serialLog ?: return
        val token = generation.incrementAndGet()
        job = scope.launch(Dispatchers.IO) {
            run(process, path, logFile, qemuLog, token, cdPromptAuto)
        }
    }

    /** 停止 watcher 并立即清空连接状态；旧的 finally 不会碰新一代的连接。 */
    fun stop() {
        generation.incrementAndGet()
        job?.cancel()
        job = null
        rescueJob?.cancel()
        rescueJob = null
        tailSnapshot = ""
        serialOut = null
        live.set(false)
        diskStillEmpty = { false }
    }

    private suspend fun run(
        process: Process,
        path: String,
        logFile: File,
        qemuLog: File?,
        token: Int,
        cdPromptAuto: Boolean,
    ) {
        // The chardev may not be open the instant QMP reports ready: retry.
        val socket = runCatching {
            var s: LocalSocket? = null
            for (attempt in 0 until 20) {
                if (!process.isAlive) return@runCatching null
                s = try {
                    LocalSocket().apply {
                        connect(LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM))
                    }
                } catch (t: Throwable) {
                    delay(500)
                    null
                }
                if (s != null) break
            }
            s
        }.getOrNull() ?: return

        val input = socket.inputStream
        val output = socket.outputStream
        // 旧 watcher 可能在新一次 start 之后才连上；不能让它的输出流覆盖新会话。
        if (generation.get() != token) {
            runCatching { socket.close() }
            return
        }
        serialOut = output
        live.set(true)
        AgentFeed.event("serial.connected", "path" to path)
        runCatching { socket.soTimeout = 1500 }
        val log = runCatching {
            logFile.bufferedWriter().also {
                it.write("=== PocketVM serial console capture ===\n")
                it.flush()
            }
        }.getOrNull()
        val serial = StringBuilder(8192)
        // Measured on the Xiaomi 14 Pro: this QEMU_EFI.fd has no AHCI driver,
        // so the install CD on ich9-ahci is invisible to the firmware and
        // `fs0:\EFI\BOOT\BOOTAA64.EFI` reports "not recognized". What the
        // Shell does offer is the extracted El Torito boot image on
        // virtio-blk, and that loader still needs the CD. The candidates stay
        // as a last resort for devices that do mount a filesystem here.
        val candidates = listOf("fs0", "fs1", "fs2", "fs3")
        // 0 = nothing typed yet, 1 = `map` sent, n>1 = candidate n-2 sent.
        var shellStep = 0
        var bootPromptSeen = false
        var bootMenuSeen = false
        // 已经处理过的 `starting Boot…<CD>` 行条数：每多一条 = 固件又点了一次安装盘。
        var cdStartsHandled = 0
        var bootHintKey: String? = null
        var lastCommandAt = 0L
        var lastCdKeyAt = 0L
        var totalBytes = 0L
        val bytes = ByteArray(256)
        var consecutiveReadFailures = 0
        try {
            while (process.isAlive) {
                // Anything thrown by this read means only "no data yet".
                // LocalSocket reports a read timeout as IOException("Try
                // again") (EAGAIN), not as SocketTimeoutException, so catching
                // only SocketTimeoutException let it escape the coroutine and
                // killed the whole app. 读超时是常态（客户机可以几分钟不写串口），
                // 归 SerialReadErrors.isIdleTimeout；只有别的读异常才计数，200 次
                // 封顶，免得一个坏掉的 socket 在这里空转。
                val n = try {
                    input.read(bytes)
                } catch (t: Throwable) {
                    if (SerialReadErrors.isIdleTimeout(t)) continue
                    if (++consecutiveReadFailures > 200) break
                    delay(50)
                    continue
                }
                consecutiveReadFailures = 0
                if (n < 0) break
                val chunk = String(bytes, 0, n, Charsets.US_ASCII)
                val firstBytes = totalBytes == 0L
                totalBytes += n
                serial.append(chunk)
                log?.write(chunk)
                log?.flush()
                // Keep only the recent tail; "Shell>" survives well within it.
                if (serial.length > 8192) serial.delete(0, serial.length - 8192)
                tailSnapshot = serial.toString()
                // Anything at all on the console means firmware is executing,
                // which is strictly more than "QEMU is up".
                if (firstBytes) publishStage(BootStage.LOADING)

                // 固件挨个试启动项全失败时，会在串口上说死话（No bootable option /
                // 停在 Boot Manager）。那是「起不来」唯一的客观证据：QEMU 活着、
                // 看门狗判 HEALTHY、VNC 却黑屏，从外面看和「正在慢加载」没差别。
                // 只认终态句，过程句交给 BootDiagnosis 做归因。
                val hint = BootDiagnosis.classify(serial)
                if (hint != null && hint.key != bootHintKey) {
                    bootHintKey = hint.key
                    onBootHint(hint)
                    AgentFeed.event("serial.boot_hint", "path" to path, "key" to hint.key)
                    qemuLog?.let { appendLogMarker(it, "固件没有可引导设备：${hint.label}") }
                }

                val now = System.currentTimeMillis()

                // Windows 安装盘「Press any key to boot from CD or DVD」只画在 ramfb
                // 画面上、不进串口（下面的 CD_BOOT_PROMPT 文本兜底等不到它）。真机实测：
                // 固件串口打出 `BdsDxe: starting Boot0002 "…USB HARDDRIVE…"` 之后只剩
                // 几秒就 Time out（运行 15 秒的截图里已落到 No bootable option）。所以
                // 改由这行里程碑触发定时回车（QMP send-key，USB 键盘），节奏见 CdBootPrompt。
                // cdPromptAuto 只对「还没装好系统」的盘为 true：装好之后要让固件超时回落
                // 到硬盘，不能把安装盘再点起来。
                // 每多一条新的 `starting Boot…<CD>` 行 = 固件又点了一次安装盘（首次引导、
                // 安装程序退出/重启后的第二轮……）。每一轮都重新问 diskStillEmpty()：
                // 还空才救；已经写进内容（> 4 GiB）就不按——安装第一阶段跑完重启后固件
                // 会再试一次 CD，那一次没人按键 → 5 秒超时 → 回落到硬盘上的 Windows。
                if (cdPromptAuto) {
                    val cdStarts = CdBootPrompt.cdLoaderStartCount(serial)
                    if (cdStarts > cdStartsHandled) {
                        cdStartsHandled = cdStarts
                        if (diskStillEmpty()) {
                            rescueJob?.cancel()
                            rescueJob = scope.launch(Dispatchers.IO) { runCdPromptRescue(token, qemuLog) }
                        }
                    } else if (cdStarts < cdStartsHandled) {
                        // 串口 8 KB 尾巴把旧行挤掉了：计数跟着回落，免得同一行被算两次。
                        cdStartsHandled = cdStarts
                    }
                }

                // Windows 安装盘从 CD 引导前会先问 "Press any key to boot from
                // CD or DVD"，5 秒内没人按键就放弃、回落下一个启动项 —— 手机上
                // 用户根本来不及切到 VNC 去按，于是永远停在 UEFI Shell。串口输入
                // 是能到达 ConIn 的（我们在 Shell 里打的命令确实被执行了），所以
                // 这里替他回车。冷却 3 秒：一次提示只按一次，多按的键会漏进后面
                // 已经接管控制台的客户机。
                if (!bootPromptSeen && serial.contains(CD_BOOT_PROMPT) && now - lastCdKeyAt > 3_000) {
                    lastCdKeyAt = now
                    bootPromptSeen = true
                    publishStage(BootStage.BOOT_PROMPT)
                    AgentFeed.event("serial.boot_prompt", "path" to path, "bytes" to totalBytes)
                    sendSerial(output, "\r")
                    qemuLog?.let { appendLogMarker(it, "客户机等待“按任意键从 CD 启动”，已自动回车") }
                }

                // 固件找不到可启动项时会停在 "Please select boot device:" 菜单，
                // 默认高亮第一项（CD-ROM）。手机上既没有方向键也很难切回 VNC，
                // 这里替用户回车一次；菜单文本同样会镜像到串口。
                if (!bootMenuSeen && serial.contains("Please select boot device") &&
                    now - lastCommandAt > 2_500
                ) {
                    bootMenuSeen = true
                    lastCommandAt = now
                    publishStage(BootStage.BOOT_PROMPT)
                    AgentFeed.event("serial.boot_menu", "path" to path)
                    sendSerial(output, "\r")
                }

                // 兜底：固件没选中启动项、掉进 UEFI Shell 时，替用户敲一条 EFI
                // 引导命令。一次只发一条，并等上一条的结论（Shell 报错也要几秒），
                // 否则盲打出来的字符会掺进下一阶段的客户机 —— 实测就是这样把
                // BOOTAA64.EFI 打成了 BOOTA.EFI。
                if (!bootPromptSeen && shellStep <= candidates.size &&
                    serial.contains("Shell>") && now - lastCommandAt > 2_500
                ) {
                    lastCommandAt = now
                    if (shellStep == 0) {
                        // List the volumes first so the diagnostics zip records
                        // which one actually holds \EFI\BOOT\BOOTAA64.EFI.
                        sendSerial(output, "map\r")
                    } else {
                        val fs = candidates[shellStep - 1]
                        publishStage(BootStage.SHELL_RESCUE)
                        AgentFeed.event("serial.shell", "path" to path, "typed" to fs)
                        sendSerial(output, "$fs:\\EFI\\BOOT\\BOOTAA64.EFI\r")
                        qemuLog?.let {
                            appendLogMarker(it, "检测到 UEFI Shell，已自动输入 $fs:\\EFI\\BOOT\\BOOTAA64.EFI")
                        }
                    }
                    shellStep++
                }
            }
        } catch (t: Throwable) {
            // Nothing may escape this coroutine: an unhandled exception here is
            // a FATAL EXCEPTION that takes the app down with it.
            AgentFeed.event("serial.error", "path" to path, "error" to t.toString())
        } finally {
            if (generation.get() == token) {
                serialOut = null
                live.set(false)
                // 串口读循环自己结束了（QEMU 退出 / EOF）：剩下的回车拍子不该再敲。
                rescueJob?.cancel()
                rescueJob = null
            }
            // 0 bytes means the guest never wrote a single character to the
            // console — the signature of a launch that died before firmware ran.
            AgentFeed.event(
                "serial.closed",
                "path" to path,
                "bytes" to totalBytes,
                "bootPrompt" to bootPromptSeen,
                "shellCommands" to shellStep,
            )
            runCatching { log?.close() }
            runCatching { socket.close() }
        }
    }

    /**
     * 安装盘提示的定时回车（见 [CdBootPrompt]）。
     *
     * 时刻表以「串口读到 CD 加载器启动行」的那一刻为起点。每一拍先看串口有没有
     * 出现 `: Time out`——出现了说明提示已经过去，再敲的键只会落进固件菜单或
     * 下一个启动项，立刻收手。时刻表跑完后再等 [CdBootPrompt.VERDICT_DELAY_MS]：
     * 仍没有超时句就当作提示被应答了（[BootStage.BOOT_PROMPT]），有就是没赶上。
     *
     * 起在独立协程里：sendKey / delay 会阻塞，不能挡住串口读循环（否则读不到
     * 超时句，也收不到后面的输出）。
     */
    private suspend fun runCdPromptRescue(token: Int, qemuLog: File?) {
        val startedAt = System.currentTimeMillis()
        var sent = 0
        try {
            for (offset in CdBootPrompt.PRESS_OFFSETS_MS) {
                val wait = startedAt + offset - System.currentTimeMillis()
                if (wait > 0) delay(wait)
                if (generation.get() != token) return
                if (CdBootPrompt.timeoutSeen(tailSnapshot)) break
                if (sendKey(CdBootPrompt.ENTER_QCODE)) sent++
            }
            delay(CdBootPrompt.VERDICT_DELAY_MS)
            if (generation.get() != token) return
            val missed = CdBootPrompt.timeoutSeen(tailSnapshot)
            AgentFeed.event(
                "serial.cd_prompt_rescue",
                "presses" to sent,
                "outcome" to if (missed) "missed" else "answered",
            )
            if (!missed && sent > 0) {
                publishStage(BootStage.BOOT_PROMPT)
                qemuLog?.let {
                    appendLogMarker(it, "检测到安装盘「按任意键从 CD 启动」提示，已自动回车（$sent 次）")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            // 同 run()：任何异常都不能逃出协程把 App 带走。
            AgentFeed.event("serial.cd_rescue_error", "error" to t.toString())
        }
    }

    /** Writes [text] to the guest's serial input as keystrokes. */
    private fun sendSerial(out: OutputStream, text: String) = runCatching {
        out.write(text.toByteArray(Charsets.US_ASCII))
        out.flush()
    }

    /** Appends a one-line marker to the QEMU log so the live console shows recovery. */
    private fun appendLogMarker(logFile: File, line: String) = runCatching {
        File(logFile.absolutePath).appendText("[PocketVM] $line\n")
    }

    private companion object {
        /** Windows Setup's CD prompt; the loader gives up after ~5 s. */
        const val CD_BOOT_PROMPT = "Press any key to boot from CD"
    }
}
