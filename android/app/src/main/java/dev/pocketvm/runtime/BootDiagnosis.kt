package dev.pocketvm.runtime

import dev.pocketvm.core.model.BootHint

/**
 * 从固件串口尾部读出「引导失败」的原因。
 *
 * 只认固件自己给出的**终态句**，不认过程句：
 *
 * - `BdsDxe: No bootable option or device was found.` —— EDK2 已经把每个启动项
 *   都试过一遍，这是它放弃的那一刻。
 * - `Press any key to enter the Boot Manager Menu.` —— 放弃之后等按键，客户机
 *   不会再自己前进。
 *
 * 为什么不认 `failed to load BootXXXX: Not Found`：正常引导也会先试几个空启动项
 * （网络、Shell、别的硬盘）再成功，只凭过程句会误报「没有可引导设备」。过程句
 * 只在终态成立后用来**归因**（是安装盘超时，还是虚拟盘本来就空）。
 *
 * 纯函数，不碰 IO，真机串口原文见 `BootDiagnosisTest` 的夹具。
 */
object BootDiagnosis {

    /** EDK2 放弃引导的终态句。 */
    private const val GAVE_UP = "No bootable option or device was found"

    /** 放弃之后停在 Boot Manager 等按键。 */
    private const val BOOT_MANAGER_WAIT = "Press any key to enter the Boot Manager Menu"

    /** `BdsDxe: failed to start Boot0002 ...: Time out` 的尾缀。 */
    private const val TIMEOUT = ": Time out"

    /** `BdsDxe: failed to load Boot0003 ...: Not Found` 的尾缀。 */
    private const val NOT_FOUND = ": Not Found"

    /**
     * [tail] 是串口最近的输出（调用方保留约 8 KiB）。返回 null 表示固件还没
     * 说出结论句——这时候任何猜测都是把「还在加载」误报成「起不来」。
     */
    fun classify(tail: CharSequence): BootHint? {
        val gaveUp = tail.contains(GAVE_UP)
        val waiting = tail.contains(BOOT_MANAGER_WAIT)
        if (!gaveUp && !waiting) return null

        // 归因：先看是不是安装盘启动超时，那是最常见也最好修的一种。
        if (tail.contains(TIMEOUT)) {
            return BootHint(
                key = "no_boot_media_timeout",
                label = "没有可引导设备：安装盘启动超时",
                // 实测：这句提示只画在图形帧缓冲里，**不进串口**，所以串口文本兜底
                // 等不到它。现在改由「starting Boot…」那一行触发定时回车（CdBootPrompt，
                // 空盘才开）；仍超时就说明没赶上节拍，或盘里已有系统、这里刻意不拦。
                detail = "固件的「按任意键从 CD 启动」只出现在 VNC 画面、不经串口，5 秒内没按键就超时。" +
                    "空盘启动时 App 会自动按节拍回车；仍超时就切到「画面」按 Enter 进 Boot Manager 挑启动设备，" +
                    "或在提示刚出现时点「发送 Enter」。",
            )
        }
        if (tail.contains(NOT_FOUND)) {
            return BootHint(
                key = "no_boot_media_empty",
                label = "没有可引导设备：虚拟盘还是空的",
                detail = "启动项都指向空盘，安装介质也没能起来。先把系统装进虚拟盘，" +
                    "或用「导入磁盘镜像」写入现成镜像。",
            )
        }
        return BootHint(
            key = "no_boot_media",
            label = "没有可引导设备",
            detail = "固件试遍启动项都没成功，已停在引导菜单。发送 Enter 可进 Boot Manager 手动选择。",
        )
    }
}
