package dev.pocketvm.runtime

/**
 * Windows 安装盘「Press any key to boot from CD or DVD」提示的自动应答（纯逻辑）。
 *
 * 真机证据（小米 14 Pro / SM8650 / Android 17，TCG，2026-12-23）：
 *
 * - 这句提示只画在 ramfb 画面（VNC 输出）上、**不进串口**，所以串口文本兜底
 *   （`Press any key to boot from CD`）永远等不到它；
 * - 固件串口打出 `BdsDxe: starting Boot0002 "UEFI QEMU QEMU USB HARDDRIVE …"`
 *   之后只剩几秒就超时：运行 15 秒的截图里已经落到 `No bootable option`
 *   + `Press any key to enter the Boot Manager Menu`。人在手机上先切到「画面」
 *   再掐秒按键，不可能稳定赶上 —— 于是每次开机都停在「安装盘启动超时」。
 *
 * 所以改由**串口里程碑触发**：一看到 CD 加载器被固件接手，就按 [PRESS_OFFSETS_MS]
 * 的节奏用 QMP `send-key ret`（USB 键盘）敲回车。bootmgr 的「按任意键」窗口约
 * 5 秒、步长 1.5 秒，提示无论早/晚出现都至少有一次回车落在窗口内；多按的键只
 * 落在 bootmgr 装载 WinPE 的阶段，随 `ExitBootServices` 一起丢，不会漏进安装界面。
 *
 * 只在「还没装好系统」的虚拟盘上启用（[autoAnswerEnabled]）：装好之后要让固件
 * 按超时自然回落到硬盘（或直接由 NVRAM 里的 Windows Boot Manager 启动），不能
 * 再把安装盘点着 —— 否则每次开机都回到安装程序。
 */
object CdBootPrompt {

    /** QMP `send-key` 的 Enter qcode。 */
    const val ENTER_QCODE = "ret"

    /**
     * 虚拟盘写入超过这个量就算「系统已经装好」。与概览页「安装完成了吗？」
     * 卡片同一口径（4 GiB），两处别各写各的。
     */
    const val INSTALLED_DISK_BYTES: Long = 4L * 1024 * 1024 * 1024

    /**
     * 从串口出现 CD 加载器启动行起的回车时刻表（毫秒，相对时刻表起点）。
     *
     * 步长 1.5 秒 < 提示窗口约 5 秒 ⇒ 提示无论早/晚出现都至少踩中一次；
     * 真机上从 `starting Boot0002` 到 `…: Time out` 不足 8 秒，所以最后一次定在 8 秒。
     */
    val PRESS_OFFSETS_MS: List<Long> = listOf(500L, 2_000L, 3_500L, 5_000L, 6_500L, 8_000L)

    /** 最后一次回车后等这么久再下结论（超时句这时该出现了）。 */
    const val VERDICT_DELAY_MS: Long = 2_500L

    /** 固件把控制权交给某个启动项那一行的前缀（EDK2 BdsDxe）。 */
    private const val STARTING = "BdsDxe: starting Boot"

    /**
     * 安装介质在固件启动项描述里的关键字：USB 光驱在 edk2 里被叫作
     * `USB HARDDRIVE`（真实串口原文），scsi / ide 光驱叫 `CD-ROM` / `DVD`。
     */
    private val CD_DEVICE_HINTS = listOf("USB HARDDRIVE", "CD-ROM", "CDROM", "DVD")

    /** `BdsDxe: failed to start …: Time out` 的尾缀：CD 启动项超时（提示没人按）。 */
    const val TIMEOUT_MARK = ": Time out"

    /** 虚拟盘是否已经装了系统（按写入量粗判）。 */
    fun looksInstalled(diskUsedBytes: Long): Boolean = diskUsedBytes > INSTALLED_DISK_BYTES

    /**
     * 这次启动是否该启用「安装盘提示自动应答」：
     * 从 ISO 启动、ISO 在、且虚拟盘还没装好系统。
     */
    fun autoAnswerEnabled(bootFromCd: Boolean, isoPresent: Boolean, diskUsedBytes: Long): Boolean =
        bootFromCd && isoPresent && !looksInstalled(diskUsedBytes)

    /**
     * 串口尾部里「固件正在启动 CD 加载器」那一行出现了几次。
     *
     * 只认 `BdsDxe: starting BootXXXX "<描述>"` 且描述里带 CD 设备关键字：
     * NVMe 上的磁盘启动项（`UEFI QEMU NVMe Ctrl PVMDISK0 1`）与只有 `loading`
     * 的行都不算。
     *
     * 次数而不是布尔：每一行新的 `starting Boot…<CD>` 都是固件又去点了一次安装盘
     * （首轮引导、安装程序退出/重启后的第二轮……），watcher 据此对每一轮重新判断
     * 虚拟盘是否还空着（见 SerialRescueWatcher.run）。
     */
    fun cdLoaderStartCount(tail: CharSequence): Int {
        var count = 0
        var from = 0
        while (from < tail.length) {
            val at = tail.indexOf(STARTING, from)
            if (at < 0) break
            var end = at
            while (end < tail.length && tail[end] != '\n' && tail[end] != '\r') end++
            val line = tail.subSequence(at, end)
            if (CD_DEVICE_HINTS.any { line.contains(it) }) count++
            from = end + 1
        }
        return count
    }

    /** 串口尾部里是否出现了「固件正在启动 CD 加载器」那一行。 */
    fun isCdLoaderStarting(tail: CharSequence): Boolean = cdLoaderStartCount(tail) > 0

    /** 串口尾部是否已经有 CD 启动项超时句（时刻表没赶上提示，或没人按键）。 */
    fun timeoutSeen(tail: CharSequence): Boolean = tail.contains(TIMEOUT_MARK)
}