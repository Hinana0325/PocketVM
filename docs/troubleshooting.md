# 排障

校验器与日志归因共用同一套错误码。界面显示的是中文原因，这里给的是「怎么修」。

## 校验错误（启动前就被拦住）

| 代码 | 原因 | 处理 |
| --- | --- | --- |
| `QEMU_MISSING` | `nativeLibraryDir` 里没有 `libqemu-system-*.so` | 跑 `scripts/install-qemu.sh`，确认 APK 内含 `lib/arm64-v8a/libqemu-system-aarch64.so` |
| `CPU_RANGE` | 核心数不在 1–8 | 改为 4 左右；TCG 不吃多核 |
| `MEM_TOO_SMALL` | < 1024 MB | Windows 装不上，至少 2048 |
| `MEM_EXCEEDS_DEVICE` | > 设备内存 75% | 12 GB 机型建议 4096–6144 |
| `DISK_TOO_SMALL` | < 20 GB | Windows 11 ARM64 展开后约 20 GB |
| `DISK_NOT_WRITABLE` | 虚拟机目录不可写 | 检查 `Android/data/dev.pocketvm/files` 是否被清理工具锁定 |
| `FIRMWARE_MISSING` | `firmware/` 为空 | 导入 `QEMU_EFI.fd`（edk2 aarch64 pflash） |
| `FIRMWARE_IMPLAUSIBLE` | 文件 < 256 KB | 多半是把 `QEMU_EFI.fd` 的 git-lfs 指针文件下下来了 |
| `FIRMWARE_VARS_SIZE_MISMATCH` | vars 与 code 不等长 | 删除 `vms/<id>/vars.fd` 让其按 code 大小重建（会丢启动项） |
| `ISO_NOT_FOUND` | 路径失效（重装/移动） | 重新导入 ISO |
| `VNC_LAN_UNAVAILABLE` | 选了局域网模式；当前 QEMU 构建缺少 DES 加密后端，VNC 密码认证无法启动 | 改回「仅本机」，用 `adb forward` 查看画面；恢复局域网需重建 QEMU 时编入支持 DES 的加密后端 |
| `DISK_FREE_LOW`（警告） | 剩余 < 2 GB | qcow2 精简置备但写时增长 |

## 启动后失败（QEMU 日志归因）

`FailureHints` 用日志正则匹配，按优先级取第一条：

| 日志特征 | 含义 |
| --- | --- |
| `Permission denied` | 从可写目录执行被 SELinux 拒绝；必须以 `lib*.so` 打进 APK |
| `Exec format error` | 打包了 x86_64 或 armv7 版本 |
| `No such file or directory` | 缺动态库或路径错；查 `LD_LIBRARY_PATH` |
| `Failed to get "write" lock` | 上次 QEMU 未退出，残留进程占用磁盘 |
| `Address already in use` | VNC 端口冲突，换 5901+ |
| `Cannot allocate memory` | 内存 + TCG 翻译缓存超限 |
| `No space left on device` | 存储满 |
| `pflash` / `invalid size` | 固件与 vars 不等长 |
| `empty/misaligned PT_LOAD` / `not aligned to page size` | 原生库 ELF 段没按 16 KB 对齐（旧 `.so`，或重建后漏跑对齐脚本）；见「16 KB 页设备（Android 15+）」 |

退出码：`137` 说明被系统 SIGKILL（内存压力、子进程上限或省电策略——见下节专章），
`139` 是段错误，`132` 是 SIGILL（USB 存储栈，或 0.10.10 之前的 PAC 缺陷——见下）。

## 卡在引导阶段（QEMU 活着、VNC 不刷、停在那里不动）

这时 QEMU 没崩，是固件自己停住了。两种查法：App 的概览页会直接把结论打在
「引导阶段」下面（`runtime/BootDiagnosis.kt` 从串口尾部认固件的终态句，命中就
把阶段改成「引导已停住」并给出原因），或者在 `vm/runs/run-*.serial.log`（串口
捕获，诊断包里自带）里对原文：

| serial.log 里的行 | 含义 | 处置 |
| --- | --- | --- |
| `failed to start Boot0002 ...: Time out` | 从 USB CD 引导超时：固件等「Press any key to boot from CD」只有约 5 秒，TCG 下按不到 | **这句提示只画在 VNC 画面、不进串口**：空盘从 ISO 启动时 App 会自动按节拍回车（见下），仍超时再切到「画面」按 Enter 进 Boot Manager 挑设备，或在提示刚出现的 5 秒内点「发送 Enter」 |
| `failed to load Boot0003 ...: Not Found` | 虚拟盘里还没有可引导系统 | 先完成安装，或把镜像写入 `disk.qcow2` |
| `No bootable option or device was found` | 上面两条的总结果：一个能引导的都没有 | 同上 |
| `Press any key to enter the Boot Manager Menu` | 固件在等按键，不会再自己前进 | 发送 Enter，或在「画面」里点一下 |

真机实例（小米 14 Pro，TCG 8 vCPU）：Windows 11 arm64 ISO 挂在 USB 存储上，
`serial.log` 依次记到 `Time out` → `Not Found` → `No bootable option`，同时看门狗
每 5 秒报 `qmp_ok=true`、`vnc_connect_ok=true`、`serial_delta_bytes=0`、
`verdict=HEALTHY`——即「进程健康，只是没东西可引导」，跟崩溃无关。同一台机器上
概览页显示「引导已停住 / 没有可引导设备：安装盘启动超时」，按提示发 Enter 后
确实进了 `Please select boot device:` 菜单（USB HARDDRIVE / NVMe / Firmware Setup /
Internal Shell / PXEv4），所以这条处置是真有效的，不是安慰文案。

**「按任意键从 CD 启动」的自动应答（2026-12-24）**：这句提示不进串口，只能按
**时序**救。真机时序（20:21:44 启动的那一轮，截图带运行计时）：`startedAt` +6.5 s
串口出第一批字（`loading/starting Boot0002 "…USB HARDDRIVE…"`），+15 s 的「画面」里
已经画完 `Press any key to boot from CD or DVD……` + `No bootable option` +
`Press any key to enter the Boot Manager Menu`——提示窗口只有 `starting` 之后几秒、
约 5 秒宽。所以 `SerialRescueWatcher` 一读到 `BdsDxe: starting Boot…<CD 设备>`
（`CdBootPrompt.isCdLoaderStarting`：USB 光驱在 edk2 里叫 `USB HARDDRIVE`，scsi/ide
叫 `CD-ROM`；NVMe 的 `…NVMe Ctrl PVMDISK0…` 不算）就按
`CdBootPrompt.PRESS_OFFSETS_MS`（0.5 / 2 / 3.5 / 5 / 6.5 / 8 s，步长 1.5 s < 5 s 窗口）
用 QMP `send-key ret` 敲回车（独立协程，不挡串口读循环）；每一拍前先看串口有没有
`: Time out`（有就收手），时刻表跑完再等 2.5 s：仍无超时句记
`serial.cd_prompt_rescue outcome=answered` 并把阶段推到「已应答安装介质提示」，
有就记 `missed`。多按的键只落在 bootmgr 装载 WinPE 的阶段，随 `ExitBootServices`
一起丢，不会漏进安装界面。

**只在空盘开**（预检事件 `cd_prompt_auto` 的 `enabled`：`bootFromCd && iso != null &&
虚拟盘写入 ≤ 4 GiB`，与概览页「安装完成了吗？」同一个常量 `CdBootPrompt.INSTALLED_DISK_BYTES`）。
盘里装了系统就不按键：那 5 秒超时正好让固件回落到硬盘（NVRAM 里的 Windows Boot
Manager / NVMe 上的 `\EFI\Boot\bootaa64.efi`）。**每一轮**新的 `starting Boot…<CD>`
行都会重新问一次虚拟盘（`CdBootPrompt.cdLoaderStartCount` 计数 + watcher 的
`diskStillEmpty` 回调，现查 `disk.qcow2` 长度）：还 ≤ 4 GiB 才再救一轮——安装程序
退出/崩溃重启后还能重新进安装盘；安装第一阶段写完（> 4 GiB）重启后固件再试 CD 时
不再有人按键 → 5 秒超时 → 回落到硬盘上的 Windows。串口没接上（关了串口恢复）时的
退化路径 `boot.qmp_fallback`（7 s / 12 s 盲敲两次）共用同一开关。

串口读超时（`soTimeout=1500` 抛的 `IOException("Try again")`，EAGAIN）**不算读失败**：
客户机（Windows）可以几分钟不写串口，旧逻辑把它数进「连续读失败 200 次」→ 启动约
5 分钟就 `serial.closed bytes=237` 整个 watcher 退出（2026-12-24 `run-e3f7fe64` 22:15:00
复现，之后串口日志断流也不再救援）。现在只有真正的 socket 错误才计数
（`SerialReadErrors.isIdleTimeout`），watcher 一直活到 QEMU 退出。

排查时对 `debug/agent.jsonl`：有 `cd_prompt_auto enabled=true` 但只有
`outcome=missed` → 节拍没赶上（把该轮 `run-*.serial.log` 与时间线发出来，改
`PRESS_OFFSETS_MS`）；根本没有 `serial.cd_prompt_rescue` 事件 → 串口没读到
`starting Boot…` 那一行（看 `serial.connected` / `bytes`）。

**2026-12-24 真机复验（`b6db7ad`，小米 14 Pro 无线调试，`run-e3f7fe64`）**：`answered`
生效——`serial.cd_prompt_rescue presses=6 outcome=answered` → `BootStage.BOOT_PROMPT`，
App「画面」（内置 VNC，800x600）画出 Windows 11 安装程序。**下一道坎是兼容性检查**
（见下节「Windows 11 安装程序提示 TPM 2.0 / 安全启动」）。

## 点「画面」立刻闪退（NetworkOnMainThreadException）

现象：虚拟机跑起来后切到控制台「画面」，**第一下触摸 App 直接消失**，没有对话框、
没有「应用无响应」，最近任务里也没了。

原因：Compose 的 `pointerInput` 跑在主线程，触摸要被翻译成 VNC 指针事件、直接写 RFB
socket。Android 的 StrictMode 把主线程 socket 写变成 `android.os.NetworkOnMainThreadException`。
崩溃栈是 `RfbClient.writeQuietly` ← `RfbClient.sendPointer` ← `VncSession.sendPointer`
← `VncConsoleTab` 的手势分发。`adb logcat -b crash` 里能直接看到
`FATAL EXCEPTION: main` 与 `Process: dev.pocketvm.debug`。

> 2026-12-23 真机实测暴露（小米 14 Pro / Android 17）。0.11.5 的「画面」手势/键盘面板
> 此前从未真机验证过，所以这个必现崩溃一直没被发现——不是 16 KB 对齐引起的，两件事
> 只是同一轮验证里一起撞上。

已修：`VncSession` 把**所有**事件发送（指针 / 按键 / 滚轮 / 文本 / 剪贴板 / `close()`）
投到单线程执行器 `pocketvm-vnc-<port>-events`，UI 线程只入队；`close()` 也在该线程上
先补发按键抬起再关连接，避免主线程写 socket。排查这一类「一碰就没了」先看 crash buffer，
不要按 SIGILL/SIGSEGV 的老经验去翻 tombstone。

## exit=137：宿主把 QEMU 杀了（归因专章）

137 是 `128 + SIGKILL`，**QEMU 自己不会留下任何错误行**——它没机会写。所以从
0.11.6 起，退出那一刻现场取四类旁证再下结论（`runtime/ExitEvidence.kt`），
并按证据分支给下一步；证据不全就明说「证据不足」并给排查顺序。

判定顺序（前一条命中就停）：

| 顺序 | 条件 | 归因 | 上屏给的下一步 |
| --- | --- | --- | --- |
| 1 | 不是 137 | 不下结论 | 交回日志正则规则 |
| 2 | 子进程上限监控开 且 退出时幸存子进程数 16–32 | 子进程上限（phantom） | 少同时跑几台；或电脑上跑三段 `adb` 命令放宽 |
| 3 | `lowMemory=true` 或 可用内存 ≤ 总量 8% | 内存压力（LMKD） | 调低虚拟机内存、关后台大应用、先停其它 VM |
| 4 | 温控 ≥ SEVERE（3） | 热保护/省电（**推断**） | 降温、电池策略设「无限制」 |
| 5 | 都没有 | 证据不足 | 按 ①电池白名单 ②子进程上限标志位 ③清理类应用 逐项排查 |

几条容易读错的细节：

- **为什么子进程数不是 33 个以上**：QEMU 已经被杀，数到的是「剩下的同伴」
  （swtpm、另一台 VM 的 QEMU）。数量只会偏小，所以判定区间取 16–32，宁可漏判。
- **子进程上限的标志位按 `FeatureFlagUtils` 口径解析**：`settings get global
  settings_enable_monitor_phantom_procs` 返回空 = 开，只有明确非 `true`（含 `0`）
  才是关。很多教程写 `0`，那是关；写 `true` 等于没关。
- **「我用 ADB 提过上限」只是自述**：ADB 改的是 `device_config`，普通 App 读不到。
  App 里勾了这项之后，一旦真怀疑被子进程上限杀掉，标记会自动作废，需要重新确认。
- **温控命中要谨慎**：Android 的热保护主要降频、`MODERATE` 起就限频，直接 SIGKILL
  少见。所以这条文案明说是推断，并提示先按 H4 冻结排查。
- **诊断包里的对应事实**：`device.txt` 的 `childProcessLimit=`（sdk/状态/标志位原值）、
  `network=` / `dns=` / `privateDns=` / `vpn=`、`sourceRevision=`（构建时的短 SHA，
  用来对齐「哪次提交编的 APK」）与 `logcat=未采集`（App 没有 READ_LOGS 权限，
  不要以为「包里没有 logcat 就是没出问题」）。AgentFeed 的 `run.exit` 事件另带
  `killSuspect` 与 `childProcesses` 两个字段。

**「跑着跑着画面卡住、VNC 连不上、过一会儿又好了」** 不是 137，是 cgroup 冻结（H4），
见本文末的冻结专章——那种情况下 QEMU 一个线程都没退出。

### App 自己被系统杀掉（不是 VM 退出，用户口述「闪退」）

QEMU 被杀还有 exit=137 与上面的旁证；**App 进程被杀时进程里没有任何东西能写日志**，
所以只能靠系统记录。从 0.11.6 起每次启动会回读
`ActivityManager.getHistoricalProcessExitReasons`（API 30），判定归类后写：

- AgentFeed 的 `app.exit_prev` 事件（`signal` / `reason` / `rssMb` / `desc` / `hint`）；
- `device.txt` 的 `lastAppExit=`（没有异常记录写 `none`，读不到写 `unknown`）。

归类口径：描述里含 `MemoryLimiter` / `AnonSwap` → **App 内存上限**（Android 17 按设备内存
给每个 App 设上限，QEMU 子进程与 App 同 UID，最容易撞）；`REASON_LOW_MEMORY` → LMK；
`REASON_EXCESSIVE_RESOURCE_USAGE` → 也归内存上限；`REASON_CRASH*` → App 崩溃；
`REASON_ANR` → 无响应被杀。自退 / 用户结束 / 安装更新**不算闪退**，不播报。

判读顺序：先看 `lastAppExit` 是不是 `MEMORY_LIMIT`（是 → 降虚拟机内存、少同时跑几台，
`adb shell am memory-limiter status` 复核）；是 `CRASH` 才去找 App 崩溃点；是 `none`
说明 App 没被杀过，问题在 VM 或画面（回去看 137 与冻结两章）。

## 常见现象

**「虚拟机跑了几十秒到几分钟后自己关闭」**
QEMU 被 SIGILL 杀死（exit=132），App 侧只有 `EXITED_ERROR` + `failureHint`。两个来源：

1. **USB 存储栈**：本机（骁龙 8 Gen3）上 `usb-storage` 起步即崩。把「光驱总线」改成
   `virtio-scsi+AHCI`，或打开编辑页的「USB 总线 → 禁用」（后者连 xHCI 都不创建）。
2. **ARMv9 PAC**（0.10.10 之前的执行层）：bionic 的 `sigsetjmp/siglongjmp` 用**每线程**
   APIA 密钥给 SP/LR 签名，QEMU sigaltstack 协程跨线程首次 enter 时 `autiasp` 校验失败，
   FEAT_FPAC 直接 SIGILL。tombstone 停在 `libc longjmp+460`，`x0=x1=3`（`COROUTINE_ENTER`）。
   0.10.10 起执行层内置无签名协程切换补丁；构建前 `verifyQemuPacPatch` 会按 SHA256 校验，
   重建 QEMU 后忘记补丁会直接构建失败。

**界面显示「QEMU 启动后立即退出」但日志为空**
fork 成功但 QEMU 在打开日志前就死了，常见于 `libqemu-system-aarch64.so` 依赖缺失。
用 `readelf -d` 看 `NEEDED`，或换成静态链接的构建。

**卡在黑屏、QMP 已连接**
UEFI 在跑但没找到可启动设备。检查 ISO 是否被识别为 CD-ROM（控制台里看 argv 是否有
`scsi-cd,drive=cd0`），以及 `-boot order=d`。

**安装程序提示「找不到磁盘」**
选了 virtio 控制器，而安装程序没有 viostor 驱动。改回 NVMe（默认），或先用
virtio-win ISO 加载驱动。

**安装程序停在「这台电脑无法运行 Windows 11」/「这台电脑当前不能满足 Windows 11 系统要求」**

缺 TPM 2.0 / Secure Boot。真机（小米 14 Pro，2026-12-24）的原文是「该电脑必须支持 TPM 2.0。
该电脑必须支持安全启动。」——这台 ARM virt 机默认没跑 swtpm、固件也不是 Secure Boot 构建，
两项都过不了；点「关闭」退出后机器重启回固件，表现为「开机后 10 分钟自己重启、随后卡死」。

**自动绕过应答盘（当前默认不挂）**：预检为 Windows 安装盘（`bootFromCd && ISO 文件名带 win && !usbDisabled`）
时可以生成一张 1.44 MB 的 FAT12 镜像 `files/internal/unattend.img`（`runtime/WindowsUnattend.kt`：
根目录 `autounattend.xml`；windowsPE 阶段 `RunSynchronous` 三条 `reg add
HKLM\SYSTEM\Setup\LabConfig …`：`BypassTPMCheck` / `BypassSecureBootCheck` /
`BypassSecureBoot`；另有 `<DynamicUpdate><Enable>false</Enable></DynamicUpdate>`），启动后挂成
第二块 usb-storage（`id=aa0`，无 bootindex，不参与启动顺序）。安装程序自己会读可移动介质
根目录的答案文件，在兼容性检查之前就把注册表写好——不需要键盘、不抢焦点。

**2026-12-24 深夜第二轮真机复验后默认不挂**（`WindowsUnattend.ATTACH_ENABLED = false`）：
挂着应答盘那轮（`run-197fcd18`）TPM / 安全启动报错页确实没有再出现，但安装程序停在
**空白转圈页**（上一步/下一步置灰，14 分钟无进展）；把应答盘整个摘掉再跑一轮
（`run-e0810c8e`）——**同一张空白转圈页照样出现**（16 分钟后用户停止）。所以「应答盘让
24H2 改走 ConX 安装体验才转圈」的假设被证伪：转圈与应答盘无关，根因还没查清。应答盘
代码与单测保留，等根因解决后再启用。

要临时打开挂盘路径：把 `ATTACH_ENABLED` 改回 `true` 重新打包，看 `win_compat_bypass`
事件（`enabled` / `bytes`；默认关时不会记）与该轮 `attempt.start` 的 argv 里有没有
`id=aa0` 的盘（`dropMedia` 或没有 xHCI 时不挂）。仍要手动绕的话：编辑页打开「虚拟 TPM 2.0」开关
（0.11.3 起，swtpm 随包——只解决 TPM 一项，Secure Boot 仍差），或 Shift+F10 打开命令行：

```
reg add HKLM\SYSTEM\Setup\LabConfig /v BypassTPMCheck /t REG_DWORD /d 1 /f
reg add HKLM\SYSTEM\Setup\LabConfig /v BypassSecureBootCheck /t REG_DWORD /d 1 /f
```

关掉窗口返回上一步再继续。注意手动办法需要键盘输入能力（P1）。

**虚拟磁盘占满了手机存储**
确认 `disk.qcow2` 是 qcow2 而不是 raw（控制台里看「虚拟盘已用」是否远小于配置容量）。
qcow2 删掉文件即完全回收；guest 内删除文件不会自动缩小镜像，需要 `qemu-img convert`
或 discard/TRIM。

**Windows 安装到一半重启后回到安装界面**
安装第一阶段结束重启后，固件会按 QEMU 的启动顺序再试一次 CD（`starting Boot0002 … USB HARDDRIVE`），
Windows 安装盘又会画「Press any key to boot from CD or DVD」。安装盘提示自动应答**每轮都现查
虚拟盘**（`diskStillEmpty`：≤ 4 GiB 才算空）：第一阶段已把内容写进盘（> 4 GiB），这一次
没人按键 → 5 秒超时 → 固件回落到硬盘上的 Windows。若第一阶段没写完（盘仍 ≤ 4 GiB，例如
安装程序提前退出重启）会再敲一轮，重新进安装盘。
若真回了安装界面：先看该次启动的 `cd_prompt_auto` 事件——`diskUsedBytes` 还没超过 4 GiB 或
`diskInstalled=false` 说明第一阶段没写完（重装）；若是盘里已有系统、又刻意想从 CD 重装，就在提示
出现前点「发送 Enter」或切到「画面」按 Enter。安装完成后在概览页「安装完成了吗？」点
「卸载安装介质」（清掉 ISO 并关掉「从 ISO 启动」），之后冷启动直接走 NVMe。

**客户端连不上 VNC**
先确认 VM 处于「运行中」——VNC 端口只在 QEMU 进程活着时存在。仅本机模式必须
`adb forward`。局域网模式暂不可用：选了它会在启动前被校验器以 `VNC_LAN_UNAVAILABLE` 拦下。

**VNC 键盘吞字 / 错位，输密码登不进去（issue #4）**
输入链路是：VNC 客户端发 keysym → QEMU 用 `-L` 数据目录下的
`keymaps/en-us` 映射成键码 → USB 键盘进客户机。逐项排查：

1. 先看 QEMU 日志（控制台日志页 / 诊断包）里有没有
   `Could not read keymap file`。有就是 keymap 没解压到位：旧版本解压完整性
   只查 ROM 文件，keymaps 子树漏解压时标记照样写入、之后永不重试，表现为
   键盘持续吞字。已修复（完整性同时查 `keymaps/en-us` 并强制重解压），
   升级后首次启动会自动补齐；旧版本可清 App 数据后重开（会重新解压，
   VM 磁盘在外部目录，不受影响）。
2. 客户端侧关掉中文输入法组词，换纯英文键盘再输。VNC 客户端里输入法组词
   发出的是组合后的 keysym 序列，密码框不回显，错位了自己看不见，
   表现为「密码一直不对」；先在可见的输入框（如用户名）里打一遍确认无吞字、
   无错位，再输密码。
3. 客户机键盘布局与 en-us 不一致时符号键会错位。Alpine 里跑
   `setup-keymap` 选 `us` / `us-altgr-intl` 与 QEMU 的 en-us 对齐，
   或按客户机布局预期符号位置。

**「虚拟机卡死几分钟又自己恢复」（系统冻结，2026-11-08 真机证实）**
形态：VNC/QMP 失联、画面定格，但 QEMU 进程活着；过一会儿不操作也自行恢复。
这不是 QEMU 主循环停摆，而是 **MIUI/HyperOS 的 cgroup freezer 把 App 与 QEMU
所在进程组整体冻结**（`cgroup.freeze=1`）。冻结期间所有线程 parked（`main_state=S`、
`syscall=-1`），App 自己的看门狗也同窗停采；解冻即恢复。屏幕亮着、App 有前台
服务（FGS）也可能被冻——PowerKeeper 的省电策略不看这些。

- **App 内检测**：App 的 SELinux 域读不到 `cgroup.freeze`（实测 Permission denied），
  所以看板用**采样间隙**推断：`dt_ms > 3×interval_ms` 记 `process_suspended=true`，
  归因卡显示「H4 · 系统冻结进程」并提示去电池设置设「无限制」。间隙本身不开
  QEMU 异常窗口（冻结不是 QEMU 故障）。
- **shell 侧确认**（adb shell 可读 cgroup，但跨 UID 读不了 `/proc/.../syscall`）：
  `cat /sys/fs/cgroup/apps/uid_<uid>/pid_<appPid>/cgroup.freeze`，`1`=冻结中；
  `cgroup.events` 里 `frozen 1` 同义。uid 看 `ps -A -o UID` 或 `dumpsys package`。
- **修复**：设置 → 应用设置 → 电池 → 把 PocketVM 设为「无限制」（MIUI/HyperOS）。
  实测设完后 `cgroup.freeze` 持续为 0、VNC 常活、看门狗连续增长。`adb shell` 侧
  的 doze/appops 调整拦不住 PowerKeeper 反复冻结，只有 per-app 电池白名单有效。
  诊断页健康卡里有「去设置电池无限制」按钮，一键打开系统白名单申请页（仍需
  在弹窗里点一下「允许」）。

**性能调度：绑核 / 温控降档 / 持续性能模式（2026-11-12，未验证）**
启动时 taskset 把整个 QEMU 进程绑到性能核（`CpuTopology`：`cpu_capacity`
优先、`cpuinfo_max_freq` 兜底；没有大小核或 taskset 不可用时不绑核）。
启动后 `VmPerformanceScheduler` 再按 QMP `query-cpus-fast` 的 vCPU 线程号
逐个绑核（`taskset -p`）并把优先级提到 -4；QEMU 主线程不动。温控
（PowerManager 监听）中度发热及以上时 vCPU 自动切到能效核、优先级回 0，
降温后恢复；严重发热及以上在诊断页警告。VM 运行时 Activity 开持续性能
模式（仅系统声明支持时），峰值可能略降、换长时间稳定。诊断页「关键信号」
里有「温控」「绑核」两行，可直接看到当前档位与掩码。
- 验证：`adb shell ps -A | grep pocketvm` 取 pid，`adb shell taskset -p <tid>`
  看 vCPU 线程掩码是否为性能核；`cat /proc/<pid>/task/<tid>/status` 的
  `Cpus_allowed_list` 对照；`awk '{print $19}' /proc/<pid>/task/<tid>/stat`
  看 nice 值应为 -4；`adb logcat -s PocketVM:*` 搜 `perf.armed` /
  `perf.mode_changed` / `perf.thermal_warning`；重负载下看诊断页温控行是否
  从「正常」变「中度发热」且绑核切到能效核。
- 不做、也做不到的事：实时调度（要 CAP_SYS_NICE）、Kotlin 直接调
  sched_setaffinity（`android.system.Os` 没有这个公开 API）、改 cgroup /
  cpuset（要 root）、运行时改 vCPU 数与 TCG 线程数（QEMU 不支持，需重启）、
  自动暂停 VM（中途停 Windows 有损坏磁盘的风险，过热时请手动停止）。

**「虚拟机跑着跑着 App 直接没了」（Android 17 内存上限，未验证）**
形态：App 进程直接消失（不是冻结后恢复），QEMU 跟着死；`ApplicationExitInfo`
里 `reason=REASON_OTHER`、描述含 `MemoryLimiter:AnonSwap`。Android 17 对所有
App 按设备内存设上限，QEMU 子进程（与 App 同 UID）占几个 GB 客户机内存可能
触发上限。与 cgroup 冻结（H4）是两回事：冻结是暂停后自愈，内存上限是直接杀掉。
确认：`adb shell am memory-limiter status` 看当前上限；`dumpsys` 查退出原因。
截至 2026-11-12 尚未在 Android 17 真机上验证，先跑满内存的 VM 观察。

**VNC 连上但黑屏**
固件还没初始化显卡（启动前 10–30 秒正常），或 `virtio-gpu` 未被 edk2 驱动。
日志里出现 `Display output` 相关字样前不要判断为故障。

**内置画面连不上 / 黑屏**
先确认 VM 处于「运行中」且 QEMU 的 VNC 端口在监听；控制台「画面」Tab 会自动连接内置 RFB 客户端。也可 `adb forward tcp:5900 tcp:5900` 后用桌面 VNC 客户端连 `127.0.0.1:5900`（外部客户端为高级选项）。局域网模式暂不可用，不要切到「局域网」。

## 运行期看门狗（run-*.watchdog.jsonl）

主循环停摆的形态：QEMU 进程活着、VNC 端口仍在 LISTEN、TCP 握手能完成，但主循环
不再 accept，VNC/QMP 一个字节都不回，vCPU 线程继续满核转。`run-*.log` 这时是空的，
App 也可能还显示「运行中」。看门狗每 5 秒采一拍，把这一过程写成时间线。

**位置与打包**

- 设备上：`vms/<vmId>/logs/run-<runId>.watchdog.jsonl`（每次运行独立文件；超过 1 MiB
  轮转一代 `.1`）。
- 诊断包 zip 内：`vm/runs/run-<runId>.watchdog.jsonl`，总是随包导出（不只在异常时）。
- App 内不轮询文件：`VmSession.diag`（快照）与 `VmSession.diagEvents`（最近 20 条事件，
  新→旧）由同一拍数据映射，供「控制台 → 诊断」Tab 使用。

**JSONL 字段（合并门禁以 T4 §6.2 为准）**

| 字段 | 含义 |
| --- | --- |
| `ts_utc` | ISO-8601 UTC 时间戳，对齐主机/设备时钟 |
| `vm_id` / `run_id` / `qemu_pid` | 归属与进程号 |
| `qmp_rtt_ms` / `qmp_ok` / `qmp_status` | `query-status` 往返耗时与结果；超时为 null/false |
| `qmp_error` | QMP 探测失败的显式原因（如 `query-status timeout after 1500 ms`） |
| `vnc_connect_ok` / `vnc_banner` / `vnc_rtt_ms` / `vnc_error` | TCP 是否连上、是否收到 `RFB 003.008` |
| `serial_total_bytes` / `serial_delta_bytes` | 串口日志字节数与本窗口增量；无串口捕获时为 null |
| `main_thread_dticks` / `vcpu_dticks[]` | `/proc/<pid>/task/<tid>/stat` 的 utime+stime 增量（100 Hz 下满核≈500 tick/5 s 窗口）；读不到为 null |
| `main_cpu` / `vcpu_cpu[]` / `vcpu_sum` | 每线程 CPU 占比（单核=100）；优先 schedstat，stat 回退 |
| `main_state` / `vcpu_states[]` | 主线程与各 vCPU 的 stat 第 3 字段状态字符（`R` 运行 / `S` 可中断睡眠 / `D` 不可中断 I/O 睡眠 / `Z` 僵尸）；读不到为 null |
| `main_syscall` / `vcpu_syscalls[]` | `/proc/<pid>/task/<tid>/syscall` 原始行（syscall 号 + 参数 + sp + pc，或 `running`）；SELinux 拒绝时为 null |
| `proc_readable` / `proc_error` | 主线程 /proc 是否可读及失败原因 |
| `dt_ms` / `interval_ms` | 与上一拍的实际间隔 / 期望采样间隔；首拍 `dt_ms=null` |
| `process_suspended` | `dt_ms > 3×interval_ms` 时为 true：进程曾被系统整体挂起（冻结的间接证据，见「系统冻结」条目） |
| `window_anomaly` / `window_id` / `window_samples` | 是否处于异常窗口、第几个窗口、窗口内第几拍 |
| `signals` | 本拍硬信号：`qmp_timeout` / `vnc_no_banner` / `proc_unreadable` / `qmp_status_<状态>` |
| `stall_profile` | `main_idle_vcpu_busy` 表示主线程空闲而 vCPU 仍繁忙（归因线索，不是单独异常） |
| `verdict` | `SAMPLING` / `HEALTHY` / `WATCH` / `SUSPECTED_STALL` / `STALLED` / `UNKNOWN` |

**阈值与判定（代码常量：`WatchdogDetector` companion）**

- 采样间隔 `5000 ms`；以下硬信号**连续 2 拍（约 10 秒）**才开窗：
  `qmp_timeout`、`vnc_no_banner`、`proc_unreadable`、`qmp_status_<非 running>`。
- 主线程 `< 5%` 且 vCPU 合计 `≥ 25%` 记为 `main_idle_vcpu_busy`；
  **它单独不是异常**——健康的 QEMU 主线程本来就常驻 `poll()` 睡眠，guest 计算时
  vCPU 满核是常态。
- `SUSPECTED_STALL`：窗口内 QMP 或 VNC 失联；`STALLED`：失联且同时出现
  `main_idle_vcpu_busy`。

**判读方法**

1. 先找 `window_anomaly=true` 的行，看 `window_id` 起止与 `signals`。
2. 典型停摆：`qmp_timeout` + `vnc_no_banner` + `main_cpu` 接近 0 + `vcpu_sum` 高
   + `vcpu_dticks` 仍有大数值 —— 控制面已死、vCPU 还在空转。
3. QMP/VNC 正常、只是 `main_cpu` 低 + `vcpu_sum` 高：**正常** guest 计算。
4. `serial_delta_bytes` 连续为 0 不等于停摆：UEFI/桌面空闲期串口本来就可能不输出；
   必须结合 QMP/VNC。
5. `main_thread_dticks`/`vcpu_dticks` 在部分 Android 16 设备上可能读到线程组聚合值
   （同一数值）；此时以 `main_cpu`/`vcpu_cpu`（schedstat）为准。
6. 采样故障一律是显式字段（`qmp_error` / `vnc_error` / `proc_error`）或 null，
   不会写成 0。
7. **先排除系统冻结**：`process_suspended=true`（或 `dt_ms` 远超 `interval_ms`）
   说明 App 进程自己都被挂起过，该窗口的 VNC/QMP 失联是冻结的结果——直接按
   「系统冻结」条目处理，不要往 QEMU 内部阻塞归因。
8. **阻塞类型判别（停摆归因第一手量）**：确认停摆后看 `main_state` 与 `main_syscall`——
   - `main_state=D`（不可中断 I/O 睡眠）⇒ 主线程卡在同步块 I/O，多半是 FUSE 上的
     qcow2 写/flush；`main_syscall` 通常以 `68`（pwrite64）/`82`（fsync）开头（arm64 号）。
   - `main_state=S` 且 `main_syscall` 以 `98`（futex）开头 ⇒ 卡在锁（MTTCG 的 BQL）；
     再看 `vcpu_states[]` 里是否恰有一个 vCPU 是 `D`——那就是持 BQL 却卡在 FUSE I/O
     的线程，主线程抢不到 BQL 因而永不 accept。
   - `main_state=S` 且 `main_syscall` 是 `73`（ppoll）/`22`（epoll_pwait）⇒ 主线程其实
     在正常 poll，需另查监听 fd 是否还在 poll 集（不是经典停摆）。
   - `main_syscall=null` 表示该设备 SELinux 不放行 `/proc/.../syscall`；此时仅凭
     `main_state` 的 `D`/`S` 也能粗分「I/O 阻塞」与「锁/poll 阻塞」两类。
   异常窗口打开时，`mainState` / `mainSyscall` / `vcpuStates` 也会进 `agent.jsonl`
   的 `watchdog.window_open` 事件，外部不读 zip 即可看到。

**停摆归因结论（App 自动判读，只读）**

确认停摆（`SUSPECTED_STALL` / `STALLED`）后，App 把上面第 8 条的人工判读固化成
`StallAttributor`（`diagnostics/StallAttribution.kt`）的纯函数结论，显示在「控制台 →
诊断」的「停摆归因」卡，并写进「复制判读摘要」。它**只解释已采集的证据**，不重算
窗口阈值、不替代真机复现；建议一律是只读对照或后续实验方向，不在 App 内执行动作。
采样间隙触发的 H4 不要求停摆判定——解冻后信号常已恢复 HEALTHY，看板仍会显示
「系统冻结归因」卡。

| 结论标签 | 触发证据 | 含义 / 只读建议 |
| --- | --- | --- |
| `H1 · vCPU 持锁卡 I/O` | 主线程 `S`+futex(98)，且某 vCPU=`D` | vCPU 持 BQL 后卡在 FUSE 同步 I/O，主线程抢不到锁；结论会点名该 vCPU 的 syscall（pwrite64/fsync）。Track B 用 `thread=single` 复现对照 |
| `H2 · 主线程卡 I/O` | 主线程=`D` | 主线程自身阻塞在同步块 I/O（FUSE 上的 qcow2 写/flush）；对照磁盘位置（内部 ext4 vs 外部 FUSE）与 cache 模式 |
| `H3 · 主线程等锁` | 主线程 `S`+futex(98)，无 vCPU=`D` | MTTCG/BQL 锁等待，PAC 协程 shim 也可能 park 主循环；`thread=single` 对照区分锁反转，仍停摆则需 QEMU backtrace（Track C） |
| `H4 · 系统冻结进程` | `process_suspended=true`（采样间隙 >3×窗口），优先于线程证据 | MIUI/HyperOS cgroup freezer 把 App 与 QEMU 同组冻结，非 QEMU 故障（2026-11-08 真机证实）；电池设置设「无限制」，shell 侧查 `cgroup.freeze` 确认 |
| `正常 poll 等待` | 主线程 `S`+ppoll(73)/epoll_pwait(22) | 本拍主线程在正常等事件，未捕获阻塞点；对照异常窗口连续多拍 |
| `主线程在 CPU 上` | 主线程=`R` 或 syscall=`running` | 非阻塞型停摆，可能主循环死循环；需 QEMU 内部 backtrace |
| `主线程其他睡眠` | 主线程 `S`+其他 syscall | 非典型阻塞点；对照完整时间线 |
| `证据不足` | `main_state=null`（SELinux 拒绝）或非常规态 | 无法归因；在能读 /proc 的环境复现 |

`H1`/`H2`/`H3` 是假设编号，不是已证实的根因——收敛仍要在真机复现停摆时读到这些
证据，并按建议做 Track B/C 对照。`H4` 已在真机证实（见「系统冻结」条目）。
syscall 号是 arm64 通用号（`StallAttributor.syscallName`
解码：98=futex、73=ppoll、22=epoll_pwait、68=pwrite64、82=fsync…）。

**停摆时点「停止」**

`VmSession.stop()` 为 `NonCancellable`，QMP 调用均有超时（powerdown/quit 各 3 s），
随后按 25 s 关机等待 → destroy → SIGKILL 逐级降级，最坏约 42 秒，阻塞段全部在
IO 线程，不占主线程。用户停止前会先取消看门狗，关机过程中的 VNC/QMP 失联不会被
记成异常窗口。

## AVF（Linux（AVF 加速））

AVF 平台（pKVM + crosvm）不走 QEMU，先看控制台「控制台」Tab 的串口终端，再看启动失败提示与环境页「能力检查」的 AVF 项。

| 现象 / 提示 | 原因与处理 |
| --- | --- |
| `AVF 不可用：这台设备没有声明 AVF（android.software.virtualization_framework）` | 设备没有启用 pKVM（或系统被厂商裁剪）。AVF 只适用于支持它的机型（多数 Pixel 6 及之后、部分 Android 15+ 新芯片）；这台设备请用 QEMU 平台。 |
| `AVF 不可用：缺少 AVF 开发态权限` | 在电脑上执行 `adb shell pm grant <包名> android.permission.MANAGE_VIRTUAL_MACHINE` 与 `... USE_CUSTOM_VIRTUAL_MACHINE`；没有电脑用 Shizuku 的 rish。卸载重装后要重新授权。 |
| `AVF 不可用：系统里没有可用的 VirtualMachineManager` | Android 版本低于 14（API 33 及以下直接拦截）或系统裁剪了 AVF 服务；需 Android 14+ 且系统启用 AVF。 |
| `设备只支持受保护虚拟机（protected VM）` | 自定义 Linux 内核只能以非保护型 VM 启动（保护型要求 pvmfw 验签的 payload）。此设备请用 QEMU。 |
| `还没有导入 Linux 内核` / `导入的内核不是 ARM64 Linux 内核` | 在编辑页「AVF 启动资源」导入 ARM64 的 raw `Image` 或 gzip 压缩的 `vmlinuz` / `Image.gz`；x86 内核、压缩包（zip）或多架构镜像都不行。 |
| `AVF 创建虚拟机失败` / `AVF 启动失败` | 厂商 AVF 版本可能缺少自定义镜像、网络或 GPU 配置 API，或 `getOrCreate/setConfig/run` 被系统拒绝；看 `run-<id>.log` 里的错误与日志末尾的 `AVF onError` 原因码。 |
| 客户机已启动但没有串口输出 | 内核命令行需带 `console=hvc0`（默认已自动附加）；若自行覆盖了命令行，加回 `console=hvc0 earlycon keep_bootcon`。 |
| 反复出现「客户机在启动/运行中重启」 | 多见于 MATCH_HOST 克隆宿主大小核拓扑时部分 SoC 早启动复位；先把 vCPU 调到 1（ONE_CPU）或用命令行 `nr_cpus=1` 试，再逐步加核。 |
| 刚启动就停 / 提示「设备未启用 AVF 网络特性」 | 该设备 `isFeatureEnabled("com.android.kvm.NETWORK")` 为 false，启动器会自动按无网络启动；关闭「给客户机挂 virtio-net」可避免困惑。 |
| 状态「运行中」但性能页暂无数据 | AVF 客户机由系统 virtualizationservice 托管，不是本 App 的子进程，没有 `/proc/<pid>` 可采样；性能页暂无数据属正常。 |

AVF 是在没有可用 AVF 真机的条件下实现的，以上排障条目基于 AOSP API 与代码路径整理，**真机验证待做**。2026-12-23 实测小米 14 Pro（SM8650 / Android 17）**不支持**：无 `android.software.virtualization_framework`、无 `/dev/kvm`、`protected_vm.supported=false`，EL2 被高通 Gunyah 占用——所以在这台机器上不应该把「AVF 起不来」当 bug 查。证据表见 `docs/platforms.md` 的「真机探测结论」。

## iOS / Inferno（t8030）

iOS 的失败几乎都写在**串口内核日志**里，QEMU 自己常常还活着或以 0 退出。
控制台「日志」页看 QEMU 输出，按下面第一列定位：

| 日志特征 | 判读 | 处置 |
| --- | --- | --- |
| `boot task failure: data-protection` / `Boot task failed: data-protection` / `exited due to exit(2)` | 数据卷打不开：**旧 restore 镜像与当前 Inferno 的 chip-id 补丁不兼容**（上游 FAQ 第一条） | App 侧无解。按 `docs/inferno-android.md` 的流程重新 restore：编辑页开「恢复模式」→ companion 跑 idevicerestore → 打 InfernoFSPatcher → 关恢复模式重启。不是改启动参数能绕过的 |
| `init_data_protection: Gigalocker file ... doesn't exist` / `Failed to initialize gigalocker: 2` | 还原的第二阶段（数据迁移）没做完，或 nvme.1 损坏（上游 issue #227/#230） | 重新 restore 或用完整镜像覆盖 nvme.1；先试重启 2–3 次排除偶发 |
| `at24c-eeprom: Backing file size ...` | `sep_nvram` 不是精确 64 KiB | 重启一次虚拟机会自动补零（`AppleAssets.repair()`）；仍不行就重新导入还原包 |
| `SEP Boot Failure` / `SEP ROM timeout` / `cannot find IOAESAccelerator` | SEP ROM/固件不匹配，或启动期偶发 | 先重启几次；持续失败则核对 `AppleSEPROM-Cebu-B1` 与 sep-firmware 是否来自 14.0b5 还原包 |
| 卡在 `SEP accepted IMG4` / `skipping unencrypted volume` 附近 | 上游已知偶发（FAQ 第三条、issue #159） | 直接重启，直到过；不需要动镜像 |
| `error: No such file or directory` 指向 `apple/` 下某个文件 | 资源不完整或过小 | 编辑页重新导入还原包 zip；状态卡片会列出缺哪几项 |

**恢复模式（重做 restore）**：编辑页 → iOS 资源 → 打开开关。
App 会额外挂 `-initrd <apple>/038-44135-124.dmg`（还原 ramdisk，导入 zip 时
一并收下），并把 `boot-mode=enter_recovery` 与 `usb-conn-*` 加进 `-machine`。
companion 地址默认 `127.0.0.1:8030`，可在开关下的输入框改。
底层是 `VmConfig.extraArgs` 里的两个哨兵：

```
-pvm-apple-restore                    # 开关本体
-pvm-apple-usb=192.168.31.5:8030     # 可选，覆盖 companion 地址
```

`startApple` 会把它们翻译成真正的 QEMU 参数，不会把哨兵透传给 QEMU。
正常启动时命令行与官方脚本逐字一致，恢复模式是唯一的例外。

> 口径：目前只做到「能进 iOS 内核、能定位到 data-protection」，
> **没有到 SpringBoard / 桌面**。旧镜像的兼容问题属于上游 restore 流程，
> 不是 Android 移植引入的，也不是 App 参数拼错。

## 16 KB 页设备（Android 15+）

一部分 Android 15+ 新机内核用 16 KB 页（`adb shell getconf PAGESIZE` 返回 16384）。
本仓库的测试机小米 14 Pro（SM8650）是 4 KB 内核，**不能**靠设置/OTA 切成 16 KB，
只能按 4 KB 兼容继续跑。16 KB 页设备上，linker64 对每个 `PT_LOAD` 要求
`p_align >= 0x4000` **且** `p_offset ≡ p_vaddr (mod 0x4000)`；安装器也会拒绝并
逐个列出未对齐的库（「此应用不符合 16 KB 对齐要求」）。

**怎么看本机页大小 / 是否对齐**

- App 内：环境页「页大小」（`device.txt` 的 `pageSizeKb=`，16 就是 16 KB 设备）；
  能力检查里多一条「页大小」告知项（警告级，不拦启动）。
- 宿主机：`python scripts/elf-page-align.py --verify android/app/src/main/jniLibs/arm64-v8a`
  与 `--verify android/app/build/outputs/apk/perf/app-perf.apk`（APK 会连依赖自带的
  `androidx.graphics.path`、`datastore_shared_counter` 一起查，并检查 STORED 条目的
  zip data offset 是否 16 KB 对齐）。
- 构建门禁：`verifyElfPageAlign` 在 `preBuild` 前查 jniLibs；
  `verifyDebugApkElfPageAlign` / `verifyPerfApkElfPageAlign` / `verifyReleaseApkElfPageAlign`
  在对应 assemble 之后复查最终 APK 内全部 `.so`；`scripts/verify.sh` 也会跑这两道 `--verify`。

**报错长什么样、怎么修**

- 安装被拒、提示「此应用不符合 16 KB 对齐要求」并列出库名 → 该 `.so` 还是 0x1000 对齐。
- 启动即失败、QEMU 日志出现 `CANNOT LINK EXECUTABLE ... "empty/misaligned PT_LOAD"` 或
  `dlopen failed ... "empty/misaligned PT_LOAD"` → 同一个原因（`FailureHints` 的中文
  归因是「执行层 ELF 段对齐不足」）。
- 自己的库（`jniLibs/arm64-v8a/`）：`python scripts/elf-page-align.py --fix android/app/src/main/jniLibs/arm64-v8a`
  重排（只搬 `p_offset`、把 `p_align` 提到 0x4000，段内容逐字节不变，`--fix` 自带等价
  自检）；**不要**手工重排 APK 里依赖自带的库——升级/更换依赖，或确认该依赖已支持 16 KB。
- 重建 QEMU / 换任何 `.so` 之后：先跑 `python scripts/elf-page-align.py --check ...` 再构建；
  重建 QEMU 后还必须重新打 PAC-free 补丁（`python scripts/patch-qemu-pac.py --verify ...`）。
- `scripts/build-qemu-android*.sh` 已带 `-Wl,-z,max-page-size=16384`；Alpine 交叉链出来的
  `libgmp` / `libhogweed` / `liblzfse` / `libnettle` / `libpng16` / `libtasn1` / `libpvm-probe`
  没有这个参数，2026-12-23 已用 `--fix` 重排过一次，**每次重新取这批库都要再跑**。
- 静态探针 `libpvm-probe.so` 已重排为 0x4000：4 KB / 16 KB 页设备都会执行探针（`DeviceInfo.elfLoadsCompatible`
  先按探针自身 ELF 段对齐判断，64 KB 页或误换回 4 KB 对齐的探针时才跳过，不会误报「静态执行不可用」）。

**4 KB 兼容性**

重排后的库 `p_align=0x4000` 对 4 KB 页设备向后兼容（`p_align` 可以大于页大小，
`p_offset` / `p_vaddr` 对 4 KB 仍同余）。2026-12-24 在小米 14 Pro（4 KB 页）上真机复验，
App 内置 VNC 画面能显示 Windows 11 安装程序，`device.txt` 记 `pageSizeKb=4`；2026-12-25
重建的 debug / perf APK 内 20 个 `.so` 全部通过 `--verify` 严格复核。

**证据边界（不要越界宣称）**

- 截至 2026-12-25：**没有在真实 16 KB 页设备上复验**。现有证据只有全部随包 `.so` +
  APK 内依赖库的 ELF 静态校验、构建门禁、以及 4 KB 真机回归；16 KB 真机安装 / QEMU 启动 /
  Arch Linux ARM 客机启动仍列在 `KNOWN-ISSUES.md` 待办。
- 宿主页大小与客户机内核页大小无关：Arch Linux ARM 客机跑自己的 4 KB 内核，不因为宿主是
  16 KB 页就要求换客机内核。
- 16 KB 宿主上 QEMU 起不来时，先看诊断包 `device.txt` 的 `pageSizeKb=`、`lastAppExit=` 和
  `qemu-probe.txt`，别直接把 App 崩溃归到页大小；issue #4 的「点画面闪退」已确认是 VNC
  主线程 socket（`NetworkOnMainThreadException`），与 16 KB 无关。

## APK 覆盖安装报签名不匹配

现象：`adb install -r app-debug.apk` 返回

```
INSTALL_FAILED_UPDATE_INCOMPATIBLE: Existing package dev.pocketvm signatures do not match newer version
```

根因（2026-11-12 的 `dev.pocketvm` 实例）：主包来自 `0bc379c` 的
`apk-branch.yml` 分支 APK，当时工作流**还没有** `Restore sideload signing key`
一步，Gradle 回退到 GitHub Actions runner 的默认 debug keystore
（`CN=Android Debug`，SHA-256 `ace9861360…`）。runner 是一次性环境，这把私钥
既不在仓库也不在本机，无法再用来签名。之后 `~/.pocketvm/pocketvm-signing.jks`
（`CN=PocketVM Sideload`，SHA-256 `69c6c571…`）才在 13:29 创建，`8896d34`
（13:30）才把 CI 改成从 Secret 恢复同一把 key；`dev.pocketvm.debug` 又是本机
debug key `3b72ab67…`。三把 key 互不匹配，Android 一律拒绝覆盖。

处理：旧私钥丢失时只能卸载重装。**不备份直接卸载，虚拟机数据全部清空**
（磁盘在 `Android/data/dev.pocketvm/files/vms/`，配置主存储 Room 在内部
存储，卸载一并删除）。保留虚拟机的迁移步骤（issue #4）：

1. 关机所有虚拟机（保证 qcow2 一致）。
2. 把整个 `Android/data/dev.pocketvm/files/`（至少 `vms/` + `images/`）
   复制到 Download 或电脑。0.11.5 及以前的 perf 版包名是 `dev.pocketvm.debug`，目录同理换包名；
   两个包数据目录分开，不能互相覆盖。
3. 每台虚拟机再导出一次诊断包，留着里面的 `config.json`（Room 的
   live 配置）：0.11.4 及以前新建/改过的虚拟机，磁盘目录里没有或只有
   过期的 `config.json` 镜像，恢复时要用诊断包这份覆盖
   `vms/<id>/config.json`（id 须与目录名一致）。修复版起保存时自动同步
   镜像，这一步可省。
4. 卸载旧版、装新版，**先不要打开 App**，把 `files/` 复制回原位
   （含第 3 步的 config.json），再首次打开。修复版起即使先打开了，
   之后复制回来也会在下次启动时补导入识别。

只是本地开发包签名不同，可改用 `-PpvmSideBySide=true` 生成
`dev.pocketvm.debug` 侧载包，不要动主包。

**2026-12-26 再次换 key（0.11.6 起）**：0.11.6 改用新侧载密钥 `CN=PocketVM`
（证书 SHA-256 `FD:1B:EF:6D:2C:CB:8F:E7:47:A5:24:AE:72:C3:EB:47:9C:A2:24:82:D6:BC:6E:0C:F2:97:A7:1F:60:2C:14:F7`）。
0.11.1–0.11.5 的正式包是 `CN=PocketVM Sideload`（`69c6c571…`），本机之前的 debug 签名包是
`e9e912b8…`，两者都不能覆盖到 0.11.6，需按上面 1–4 步备份后卸载重装一次。
0.11.6 起 GitHub Release 与本地构建使用同一把新 key（本机 `~/.pocketvm/pocketvm-signing.jks`，
GitHub Actions Secret `SIGNING_KEY`），之后版本之间可正常覆盖升级。核对命令：
`apksigner verify --print-certs app-perf.apk`，证书 SHA-256 应为 `FD:1B:…:14:F7`。
0.11.6 起正式版（perf）包名固定为 `dev.pocketvm`，测试版（debug）包名固定为
`dev.pocketvm.debug`，两者可同时安装；不再需要 `-PpvmSideBySide` 区分。

已堵住的复发点：`apk-branch.yml` / `release.yml` 在 `SIGNING_KEY` 缺失时直接
失败，不再回退 runner debug key；本地构建仍允许回退（新机器开箱可编）但构建时会打醒目警告，产物
只适合临时安装，不能覆盖已发布的 `dev.pocketvm`。release 构建类型
也挂同一把侧载签名，不再产出未签名包。核对命令：

```
apksigner verify --print-certs app-debug.apk
```



控制台 → 导出诊断包，得到 zip：`device.txt`、`qemu-probe.txt`、`config.json`、
`vm/timeline.txt`（启动里程碑，每步 +N.Ns）、`vm/last-failure.txt`（已剔旧）、每次运行的
`run-*.log`、`run-*.serial.log`、`run-*.watchdog.jsonl` 与 `run-*.json`（含完整 argv 与退出码）。
这比让用户复述现象可靠得多。

