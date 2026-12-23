package dev.pocketvm.runtime

import android.net.LocalSocket
import android.net.LocalSocketAddress
import dev.pocketvm.core.model.BootHint
import dev.pocketvm.core.model.BootStage
import dev.pocketvm.diagnostics.AgentFeed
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
 * 字节。除了把串口写进日志，这个 watcher 还负责三件用户在手机上来不及做
 * 的事：CD 启动提示自动回车、启动设备菜单自动确认、掉进 UEFI Shell 后自动
 * 输入 `fsN:\EFI\BOOT\BOOTAA64.EFI`。
 *
 * 从 VmSession 拆出来后只依赖：进程存活、socket 路径、日志文件、阶段回调。
 * 串口输入/连接状态也由本类持有，VM 生命周期结束调用 [stop]。
 */
class SerialRescueWatcher(
    private val scope: CoroutineScope,
    private val publishStage: (BootStage) -> Unit,
    private val onBootHint: (BootHint) -> Unit = {},
) {

    private var job: Job? = null
    private val generation = AtomicInteger(0)

    @Volatile
    private var serialOut: OutputStream? = null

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

    /** 取消上一个 watcher，并为本次启动接入新的串口。 */
    fun start(
        process: Process,
        socketPath: String?,
        serialLog: File?,
        qemuLog: File?,
    ) {
        job?.cancel()
        job = null
        serialOut = null
        live.set(false)
        val path = socketPath ?: return
        val logFile = serialLog ?: return
        val token = generation.incrementAndGet()
        job = scope.launch(Dispatchers.IO) {
            run(process, path, logFile, qemuLog, token)
        }
    }

    /** 停止 watcher 并立即清空连接状态；旧的 finally 不会碰新一代的连接。 */
    fun stop() {
        generation.incrementAndGet()
        job?.cancel()
        job = null
        serialOut = null
        live.set(false)
    }

    private suspend fun run(
        process: Process,
        path: String,
        logFile: File,
        qemuLog: File?,
        token: Int,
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
                // killed the whole app. Bounded, so a permanently broken
                // socket cannot spin here forever.
                val n = try {
                    input.read(bytes)
                } catch (t: Throwable) {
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
