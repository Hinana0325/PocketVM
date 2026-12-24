package dev.pocketvm.runtime

/**
 * Windows 11 安装盘「这台电脑当前不能满足 Windows 11 系统要求」的自动绕过（纯逻辑）。
 *
 * 真机证据（小米 14 Pro，2026-12-24，`b6db7ad` 包，`run-e3f7fe64`）：自动回车生效后
 * WinPE 起来了、800x600 的「Windows 11 安装程序」也画出来了，但停在兼容性检查：
 *   「该电脑必须支持 TPM 2.0。 该电脑必须支持安全启动。」
 * 这台 ARM virt 机器没跑 swtpm（虚拟 TPM 2.0 开关默认关），固件也不是 Secure Boot
 * 构建 → 两项都过不了，安装没法继续，点「关闭」退出后机器重启回固件。
 *
 * 走微软留的 LabConfig 注册表口子（与 troubleshooting 里 Shift+F10 手敲的是同一组值）：
 * 把 `autounattend.xml` 放进一张很小的 FAT12 镜像、挂成 USB 盘（第二块 usb-storage）。
 * Windows 安装程序启动时会自动读可移动介质根目录下的答案文件，windowsPE 阶段的
 * RunSynchronous 命令在兼容性检查**之前**执行 → `reg add HKLM\SYSTEM\Setup\LabConfig`
 * 写进三个 DWORD。除这三条注册表命令之外不带任何别的无人值守设置：选版本、分区、
 * OOBE 等界面照旧交互。
 */
object WindowsUnattend {

    /** 安装程序在可移动介质根目录找的答案文件名。 */
    const val FILE_NAME = "autounattend.xml"

    /**
     * 是否真的把应答盘挂给安装程序。**2026-12-24 深夜第二轮真机复验后默认关**：
     * ① 挂上应答盘（含 `<DynamicUpdate><Enable>false</Enable>`，`run-197fcd18`）：安装程序
     *    不再报 TPM / 安全启动，但停在**空白转圈页**（上一步/下一步置灰；14 分钟无进展、
     *    vCPU ≈ 107%、串口停在 277 字节无新输出）。
     * ② 把应答盘整个摘掉再跑（`run-e0810c8e`）：**没有应答盘也停在同一张空白转圈页**
     *    （16 分钟后用户停止，vCPU ≈ 93%、串口同为 277 字节）。
     *
     * 所以「应答盘让 24H2 改走 ConX 安装体验（`SetupPrep.exe /boot`）才转圈」的假设已被
     * 证伪——转圈与应答盘无关，根因还没查清。代码与单测保留（应答盘确实把报错页挡掉了），
     * 默认先不挂，等转圈根因查清再启用。
     */
    const val ATTACH_ENABLED = false

    /** FAT12 1.44 MB 软盘的几何：2880 扇区 × 512 字节（无分区表的 superfloppy，Windows 认）。 */
    const val IMAGE_BYTES = 2880 * 512

    private const val SECTOR = 512
    private const val FAT_SECTORS = 9
    private const val ROOT_ENTRIES = 224
    private const val TOTAL_SECTORS = 2880
    private const val ROOT_DIR_SECTORS = ROOT_ENTRIES * 32 / SECTOR
    private const val FIRST_CLUSTER = 2

    /** FAT 目录项时间戳：固定写 2026-01-01 00:00:00，保证镜像内容逐字节可复现。 */
    private const val DOS_DATE = ((2026 - 1980) shl 9) or (1 shl 5) or 1
    private const val VOLUME_ID = 0x50564D31 // "PVM1"

    /** 8.3 短名 `AUTOUN~1.XML`：长名 `autounattend.xml` 放不下 8.3，靠 LFN 项带完整名字。 */
    private const val SHORT_NAME = "AUTOUN~1XML"

    /** 文件名或路径里带 win 就按 Windows 安装盘处理（与 MediaHints.looksLikeWindows 同口径）。 */
    fun looksLikeWindowsIso(isoNameOrPath: String?): Boolean {
        val name = isoNameOrPath?.substringAfterLast('/')?.substringAfterLast('\\')?.lowercase().orEmpty()
        return "win" in name
    }

    /**
     * 这次启动要不要挂自动应答盘：从 ISO 启动、ISO 是 Windows 安装盘、且 USB 总线没被
     * 整个禁用（应答盘挂在 xHCI 上，usbDisabled 时没有总线可挂）。
     */
    fun shouldAttach(
        bootFromCd: Boolean,
        isoPresent: Boolean,
        isoNameOrPath: String?,
        usbDisabled: Boolean,
    ): Boolean = bootFromCd && isoPresent && !usbDisabled && looksLikeWindowsIso(isoNameOrPath)

    /**
     * windowsPE 阶段在兼容性检查前写 LabConfig 的三个 DWORD。
     * 与 docs/troubleshooting.md「安装程序停在『这台电脑无法运行 Windows 11』」里的
     * 手敲命令同一组值；BypassSecureBoot 是部分教程用的别名，多写一个值无害。
     *
     * `<DynamicUpdate><Enable>false</Enable>`：跳过安装程序的「检查更新」。2026-12-24
     * 真机：应答盘生效后安装程序窗口一直停在空白转圈页 18 分钟（没有 I/O、约 110% CPU），
     * 与网上「正在获取更新/正在检查更新 卡住」的界面同型；WinPE 阶段这台机器没有网卡
     * 驱动、连不上 Windows Update，所以把动态更新关掉。它只是跳过联网检查，不改变
     * 任何安装选项。
     */
    fun bypassXml(): String = """
        <?xml version="1.0" encoding="utf-8"?>
        <unattend xmlns="urn:schemas-microsoft-com:unattend">
          <settings pass="windowsPE">
            <component name="Microsoft-Windows-Setup" processorArchitecture="arm64" publicKeyToken="31bf3856ad364e35" language="neutral" versionScope="nonSxS" xmlns:wcm="http://schemas.microsoft.com/WMIConfig/2002/State" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">
              <DynamicUpdate>
                <Enable>false</Enable>
                <WillShowUI>Never</WillShowUI>
              </DynamicUpdate>
              <RunSynchronous>
                <RunSynchronousCommand wcm:action="add">
                  <Order>1</Order>
                  <Path>reg add HKLM\SYSTEM\Setup\LabConfig /v BypassTPMCheck /t REG_DWORD /d 1 /f</Path>
                </RunSynchronousCommand>
                <RunSynchronousCommand wcm:action="add">
                  <Order>2</Order>
                  <Path>reg add HKLM\SYSTEM\Setup\LabConfig /v BypassSecureBootCheck /t REG_DWORD /d 1 /f</Path>
                </RunSynchronousCommand>
                <RunSynchronousCommand wcm:action="add">
                  <Order>3</Order>
                  <Path>reg add HKLM\SYSTEM\Setup\LabConfig /v BypassSecureBoot /t REG_DWORD /d 1 /f</Path>
                </RunSynchronousCommand>
              </RunSynchronous>
            </component>
          </settings>
        </unattend>
    """.trimIndent() + "\n"

    /**
     * 把 [xml] 装进一张 1.44 MB 的 FAT12 镜像：根目录下一个 `autounattend.xml`
     * （LFN 长文件名项 + 8.3 短名 `AUTOUN~1.XML`），数据从 cluster 2 起串成簇链。
     * 纯字节拼装、无 Android 依赖，JVM 单测里直接逐字段校验。
     */
    fun buildFloppyImage(xml: String = bypassXml()): ByteArray {
        val content = xml.toByteArray(Charsets.UTF_8)
        require(content.isNotEmpty()) { "autounattend.xml 不能为空" }
        val clusters = (content.size + SECTOR - 1) / SECTOR
        require(clusters <= 4084 - FIRST_CLUSTER) { "autounattend.xml 太长：${content.size} 字节" }

        val img = ByteArray(IMAGE_BYTES)

        // ---- 引导扇区 / BPB（偏移 0）----
        img[0] = 0xEB.toByte()
        img[1] = 0x3C
        img[2] = 0x90.toByte()
        putAscii(img, 3, "MSWIN4.1")
        putLe16(img, 11, SECTOR) // 每扇区字节数
        img[13] = 1 // 每簇扇区数
        putLe16(img, 14, 1) // 保留扇区
        img[16] = 2 // FAT 份数
        putLe16(img, 17, ROOT_ENTRIES) // 根目录项数 224
        putLe16(img, 19, TOTAL_SECTORS) // 总扇区数 2880
        img[21] = 0xF0.toByte() // 介质描述符：软盘
        putLe16(img, 22, FAT_SECTORS) // 每份 FAT 9 扇区
        putLe16(img, 24, 18) // 每道扇区数
        putLe16(img, 26, 2) // 磁头数
        putLe32(img, 28, 0) // 隐藏扇区
        putLe32(img, 32, 0) // 32 位总扇区数（16 位字段够用）
        img[36] = 0x00 // 驱动器号
        img[38] = 0x29 // 扩展引导签名
        putLe32(img, 39, VOLUME_ID)
        putAscii(img, 43, "POCKETVM   ")
        putAscii(img, 54, "FAT12   ")
        img[510] = 0x55
        img[511] = 0xAA.toByte()

        // ---- FAT：0/1 号保留项，cluster 2 起装文件 ----
        val fat = ByteArray(FAT_SECTORS * SECTOR)
        setFat12(fat, 0, 0xFF0)
        setFat12(fat, 1, 0xFFF)
        for (i in 0 until clusters) {
            val c = FIRST_CLUSTER + i
            setFat12(fat, c, if (i == clusters - 1) 0xFFF else c + 1)
        }
        System.arraycopy(fat, 0, img, SECTOR, fat.size)
        System.arraycopy(fat, 0, img, SECTOR * (1 + FAT_SECTORS), fat.size)

        // ---- 根目录（扇区 19 起 14 个扇区）：两条 LFN + 一条短目录项 ----
        val rootOffset = SECTOR * (1 + 2 * FAT_SECTORS)
        val shortName = SHORT_NAME.toByteArray(Charsets.US_ASCII)
        val checksum = lfnChecksum(shortName)
        val units = FILE_NAME.map { it.code }
        var p = rootOffset
        // LFN 项在盘上倒序：最后一段在前（带 0x40 尾标志），第一段在后。
        writeLfnEntry(img, p, seq = 0x40 or 2, chars = units.drop(13), checksum = checksum)
        p += 32
        writeLfnEntry(img, p, seq = 1, chars = units.take(13), checksum = checksum)
        p += 32
        System.arraycopy(shortName, 0, img, p, 11)
        img[p + 11] = 0x20 // 属性：归档
        putLe16(img, p + 14, 0) // 创建时间
        putLe16(img, p + 16, DOS_DATE) // 创建日期
        putLe16(img, p + 18, DOS_DATE) // 最后访问日期
        putLe16(img, p + 20, 0) // 簇号高 16 位（FAT12 恒 0）
        putLe16(img, p + 22, 0) // 修改时间
        putLe16(img, p + 24, DOS_DATE) // 修改日期
        putLe16(img, p + 26, FIRST_CLUSTER)
        putLe32(img, p + 28, content.size)

        // ---- 数据区（扇区 33 起）----
        val dataOffset = SECTOR * (1 + 2 * FAT_SECTORS + ROOT_DIR_SECTORS)
        System.arraycopy(content, 0, img, dataOffset, content.size)
        return img
    }

    private fun writeLfnEntry(img: ByteArray, off: Int, seq: Int, chars: List<Int>, checksum: Int) {
        val units = IntArray(13) { i ->
            when {
                i < chars.size -> chars[i]
                i == chars.size -> 0x0000 // 名字结束符
                else -> 0xFFFF // 其余填空
            }
        }
        img[off] = seq.toByte()
        for (i in 0 until 5) putLe16(img, off + 1 + 2 * i, units[i])
        img[off + 11] = 0x0F // 属性：LFN
        img[off + 12] = 0x00
        img[off + 13] = checksum.toByte()
        for (i in 5 until 11) putLe16(img, off + 14 + 2 * (i - 5), units[i])
        putLe16(img, off + 26, 0)
        putLe16(img, off + 28, units[11])
        putLe16(img, off + 30, units[12])
    }

    /** 8.3 短名的 LFN 校验和：循环右移 + 累加（FAT LFN 规范）。 */
    private fun lfnChecksum(shortName: ByteArray): Int {
        var sum = 0
        for (b in shortName) {
            sum = (((sum and 1) shl 7) + (sum ushr 1) + (b.toInt() and 0xFF)) and 0xFF
        }
        return sum
    }

    /** 写一个 FAT12 表项（12 位、两字节交错打包）。 */
    private fun setFat12(fat: ByteArray, cluster: Int, value: Int) {
        val off = cluster + cluster / 2
        if (cluster % 2 == 0) {
            fat[off] = (value and 0xFF).toByte()
            fat[off + 1] = ((fat[off + 1].toInt() and 0xF0) or ((value ushr 8) and 0x0F)).toByte()
        } else {
            fat[off] = ((fat[off].toInt() and 0x0F) or ((value shl 4) and 0xF0)).toByte()
            fat[off + 1] = ((value ushr 4) and 0xFF).toByte()
        }
    }

    private fun putLe16(buf: ByteArray, off: Int, v: Int) {
        buf[off] = (v and 0xFF).toByte()
        buf[off + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    private fun putLe32(buf: ByteArray, off: Int, v: Int) {
        buf[off] = (v and 0xFF).toByte()
        buf[off + 1] = ((v ushr 8) and 0xFF).toByte()
        buf[off + 2] = ((v ushr 16) and 0xFF).toByte()
        buf[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    private fun putAscii(buf: ByteArray, off: Int, text: String) {
        val bytes = text.toByteArray(Charsets.US_ASCII)
        System.arraycopy(bytes, 0, buf, off, bytes.size)
    }
}