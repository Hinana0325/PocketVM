# 平台支持

各平台在 PocketVM 里的状态与做法。Windows 装机配方是社区验证路径；
Android、iOS 与 Wear OS 的结论是实测记录，不等于「已支持」。
阶段与优先级见 [roadmap.md](roadmap.md)，iOS 执行层构建细节见
[inferno-android.md](inferno-android.md)。

## 装 Windows 11 ARM64（社区验证路径）

这条链路综合了 dariaphoebe、richliu、sekin 三份独立教程在 `virt` 平台上装 Win11
ARM64 的一致结论，PocketVM 的默认配置与回退逻辑就是按它搭的：

1. **磁盘用 NVMe**（安装程序自带 `stornvme`），**光驱默认「自动」**：先走 USB
   （edk2 与 WinPE 都支持的唯一总线），被 SIGILL 杀死后自动整体回退
   virtio-scsi + virtio 输入，并记住这个选择。
2. **显示用 ramfb**（编辑页 → 引导相关 → 显示设备）。virtio-gpu 的驱动交接会让
   QEMU 清空显示输出（`ui/console.c dpy_gfx_replace_surface`），安装途中出现
   「Display output is not active.」占位画面；ramfb 没有这个交接，是社区安装
   Windows ARM64 的一致选择。   代价是固定 800x600——固件界面按 **F10** 进 Setup
   把首选分辨率改成 1024x768，设置写入 vars.fd，重启保留。ramfb 的重绘不完整会留下
   残影，这是已知问题，忽略即可（装好驱动后再切回 virtio-gpu）。
3. **镜像版本**：**22589 可用，25226 已知必坏**（启动即未处理异常）。
4. **驱动盘**：回退到 virtio-scsi 后，WinPE 读不到 virtio-scsi 上的
   `install.wim`，挂一张 virtio-win ISO 作驱动盘（AHCI 总线，WinPE 的 `storahci`
   能读它），在 WinPE「加载驱动」里进 `驱动盘盘符 → vioscsi → w11 → ARM64`
   （认准含 `vioscsi.inf` 的目录）。**挂驱动盘时安装 ISO 只走 virtio-scsi**：
   Windows 无法同时配置两个 ISO 设备，同挂必冻结（richliu 实测）——若加载驱动
   失败，卸掉驱动盘重启，安装 ISO 会恢复 AHCI 副本，无需任何 virtio 驱动即可读盘。
5. **安装假死**：`Getting ready` 超过 10 分钟不动、或看门狗 BSOD，直接重启，
   TCG 下这是常态；提示 `Windows installation cannot proceed` 时
   Shift+F10 → `regedit` → `HKLM\SYSTEM\Setup\Status\ChildCompletion\Setup`
   改成 3 → 重启。
6. **签名**：首次设置（国家/键盘）界面 Shift+F10 开命令提示符，执行
   `bcdedit /set TESTSIGNING ON`——virtio 驱动虽然带签名，不开这项照样装不上。
7. **进桌面后**：从驱动盘把 NetKVM / viostor / vioscsi / viogpudo 的 `.inf`
   （`w11\ARM64` 目录）右键安装；遇签名提示先把 `cert` 目录里的证书装进
   「受信任的发布者」。之后可把显示切回 virtio-gpu（1280x800）。
8. **TPM 2.0**：0.11.3 起内置软件 TPM（swtpm 0.10.2 进程管理 + 自编开 TPM2 的
   edk2 2026.08 固件为默认），编辑页「虚拟 TPM 2.0」开关（默认关）已落地，属 0.11.4
   发布版内容、真机 `tpm.msc`/`Get-Tpm` 验证待做。默认关着时原版 Win11 会停在
   「这台电脑当前不能满足 Windows 11 系统要求（TPM 2.0 / 安全启动）」——main（未发版）
   实现了 `autounattend.xml` 应答盘（`WindowsUnattend`，在兼容性检查前写 `LabConfig` 绕过），
   但 2026-12-24 深夜第二轮真机复验后**默认不挂**（`ATTACH_ENABLED=false`：挂与不挂都停在
   空白转圈页，转圈与应答盘无关，根因待查；见 `docs/troubleshooting.md`）。
9. **容量与内存**：Win11 要求 64 GB 起，建议 128 GB；内存低于 4096 MB 时
   安装程序展开镜像容易失败。

## Linux（QEMU 平台：Arch Linux ARM）

「Windows / Linux（UEFI）」平台（`VmPlatform.UEFI_ARM64`，QEMU TCG）跑 ARM64 Linux 已经
真机到桌面：小米 14 Pro 上把 Arch Linux ARM 装进 256 GB 虚拟盘（`fdisk` + `resize2fs`
在线扩容），`pacman` 装 XFCE 4.20 + LightDM 图形登录。完整步骤、踩坑与「无 App 的手工
调试通道」（adb shell 直起 QEMU / QMP / SSH / VNC 抓帧）见
[linux-guest-arch.md](linux-guest-arch.md)。这是手工装出来的结果，App 侧还没有 Linux
导入向导 / 配方；AVF（pKVM）是另一条硬件加速路线，见下节。

## Android（ARM64）镜像

「新建虚拟机 → 平台 → Android（ARM64）」后导入一份**可 UEFI 启动的 arm64 Android 磁盘镜像**（`.img` / `.qcow2`）。应用只是把镜像复制到 `vms/<id>/disk.qcow2`，启动时按 qcow2 魔数判断格式，固定 `virtio-gpu`、关闭光驱、内存 4 GB 起。

- 镜像必须自带引导链（UEFI 或 Android 自己的 boot 分区）；单独一份 GSI `system.img` 不能直接启动，GSI 组件拼装仍在实验阶段。
- Android 首次启动会格式化 userdata，耗时比 Linux 长；建议先用小分辨率、4 GB 内存试。
- 没有导入镜像时启动会被拦下，不会创建空盘。

**GSI 组件拼装（实验）**：导入 kernel/ramdisk/system/vendor，sparse 自动展开，拼 GPT
物理分区盘并转 qcow2，已在 App 内落地（单测过）。主机 QEMU 实验已打通首阶段到
zygote（根因是 GPT `PARTNAME` 与 fstab 的 `vdaN` 对不上，用
`androidboot.partition_map` 自映射解决），但 SurfaceFlinger 仍 SIGABRT 循环、
**未到 `boot_completed`**，且未在产品链路验证。不要写成「Android 已经能启动」；
细节见 [roadmap.md](roadmap.md) 与 [../AGENTS.md](../AGENTS.md) 的 Android 机型一节。

Wear OS 方面见下文专节。

## Linux（AVF 加速，pKVM 硬件虚拟化）

「新建虚拟机 → 平台 → Linux（AVF 加速）」走 Android 官方 Virtualization Framework（pKVM + crosvm），只支持 **ARM64 Linux 自定义内核**，**不能跑 Windows**（Windows 仍走 QEMU 的 UEFI 平台）。实现见 `runtime/avf/` 与 `AvfAssets.kt`；当前 main 未发版、**真机未验证**。

- **设备前提**：Android 14+（API 34）；系统声明 `android.software.virtualization_framework`；`VirtualMachineManager.getCapabilities()` 含非保护型能力位（只支持 protected VM 的设备无法加载自定义内核）。
- **开发态权限**：第三方 APK 需 adb 一次性授予（Shizuku 的 rish 同样可用；卸载重装后需重授）：
  ```
  adb shell pm grant dev.pocketvm android.permission.MANAGE_VIRTUAL_MACHINE
  adb shell pm grant dev.pocketvm android.permission.USE_CUSTOM_VIRTUAL_MACHINE
  ```
  正式包（非 `.debug` 后缀）包名是 `dev.pocketvm`；侧载调试包按实际包名替换。环境页「能力检查」的 AVF 项会显示当前缺哪一项并给出命令。
- **启动资源**（编辑页 / 向导第 1 步「AVF 启动资源」按 VM 导入到 `vms/<id>/avf/`，不进 APK）：
  - 内核（必需）：raw ARM64 Linux `Image`，或 gzip 压缩的 `vmlinuz` / `Image.gz`；启动前自动解压为 `kernel.raw` 并校验偏移 0x38 的 `ARM\x64` 魔数。
  - initrd（可选）：`initramfs`；多数发行版需要。
  - rootfs 磁盘（可选）：raw 镜像，作为可写 virtio-blk（`/dev/vda`）挂给客户机。
  - 额外内核命令行（追加，≤1024 字符，如 `root=/dev/vda rw`）与 virtio-net 开关。
- **自动附加命令行**：`console=hvc0 earlycon keep_bootcon ignore_loglevel mitigations=off arm64.nompam`；多核时追加 `nr_cpus=N`。注意 `setCpuTopology` 只能选 1 核或 MATCH_HOST（克隆宿主大小核拓扑，部分 SoC 可能早启动复位），精确 vCPU 数的 AIDL 改写未实现，目前靠 `nr_cpus` 兜底。
- **交互与观测**：没有 QEMU/QMP/VNC/SSH。串口 hvc0 输出泵进 `run-<id>.serial.log`，控制台只显示「控制台（串口终端）」与「性能」两个 Tab（性能页暂无数据）；输入经 `getConsoleInput()` 写回客户机。停止调用 `VirtualMachine.stop()` 并等回调，超时强制收尾。
- **风险与限制**：依赖 @SystemApi 反射（`HiddenApiBypass 6.1` 在 Application.onCreate 放开 `android.system.virtualmachine` / `android.system.virtualizationservice` 隐藏 API 例外）；不同厂商 AVF 版本可能缺少自定义镜像/网络/GPU 配置 API，失败会以中文原因显示在状态与日志里。

### 真机探测结论：小米 14 Pro（SM8650 / Android 17）不支持 AVF

2026-12-23 用 adb 逐项实测（全部只读命令，不需要 root），结论：**这台机器上 AVF 起不来，原因不在 App 侧**。

| 检查 | 命令 | 结果 |
| --- | --- | --- |
| 系统 feature | `pm list features \| grep virtualization` | 空，无 `android.software.virtualization_framework` |
| KVM 节点 | `ls -l /dev/kvm`、`cat /proc/misc \| grep kvm` | 都不存在 |
| 启动参数 | `getprop ro.boot.hypervisor.protected_vm.supported` | `false` |
| system_server 服务 | `dumpsys -l \| grep -i -E 'machine\|virtual'` | 只有 `virtualdevice` / `virtualdevice_native`，没有 virtualization 服务 |
| AVF 组件 | `ls /apex/com.android.virt/bin` | 齐全：`crosvm` / `virtualizationservice` / `virtmgr` / `vm` / `vmnic`；另有预装 `com.android.virtualization.terminal` |

- **`init.svc.virtualizationservice=stopped` 不是故障信号**：`/apex/com.android.virt/etc/virtualizationservice.rc` 里就是 `disabled` + `oneshot` 的 lazy 服务，只有客户端拿这条 AIDL 时才被拉起。别拿它当能力判定。
- **真正的原因：EL2 被高通的 Gunyah 占着**。设备上有 `/dev/gunyah`（SELinux 标签 `vendor_gunyah_dev`，全局 rw）、`/dev/qgunyah`（root only），以及一整套 `gh_*` 内核模块（`gunyah_loader` / `gunyah_qcom` / `gh_ctrl` / `gh_rm_drv` / `gh_msgq` / `gh_dbl` / `gh_irq_lend` / `gh_mem_notifier` / `gh_panic_notifier` / `hvc_gunyah` / `qrtr_gunyah` …），binder 上还注册了 `vendor.qti.qvirt.IVirtualizationService`。pKVM 与 Gunyah 都要当 EL2 host，不能共存，所以厂商把 pKVM 关了。`/dev/vhost-vsock` 的标签仍是 `kvm_device`（AVF 期望的形态），说明框架层给 AVF 留了插槽，只是没通电。
- **对 PocketVM 的含义**：这台机器只有 QEMU TCG 一条路；AVF 平台要真机验证必须换设备（要求 `ro.boot.hypervisor.protected_vm.supported=true` 且 `/dev/kvm` 存在，如 Pixel 8/9）。Gunyah 还在跑虚拟摄像头（`vendor.xiaomi.hardware.camera.synthetic`）等厂商功能，指望系统更新开放 pKVM 的可能性低。
- App 侧行为是对的：能力检查会把 AVF 项判「不支持」，不会误报「已就绪」——这份探测等于给 `AvfProbe` 的判定补了真机证据。

## iOS（iPhone 11）

走第二个执行层 ChefKiss Inferno（QEMU 10.0.2 fork）的 `t8030` 机型，直接加载
kernelcache/DeviceTree，7 个 NVMe namespace。iOS 资源（kernelcache / DeviceTree /
SEP / trustcache / ticket / nvram / nvme.1–7）受 Apple 版权约束，**不进仓库、不进
APK**，由用户在编辑页导入还原包 zip，落在 `vms/<id>/apple/`。构建细节、源码修改
与已知限制见 [inferno-android.md](inferno-android.md)。

现状（2026-11-12 复核）：启动命令与官方 `iphone_startup.sh` 逐字对齐；真机稳定卡在
`panic(... userspace panic: boot task failure: data-protection - exited due to exit(2))`，
根因是旧 restore 镜像与最新 Inferno 的 chip-id 补丁不兼容、数据卷打不开。App 侧修不了，
正路是最新代码重新 restore（companion + idevicerestore + 14.0b5 IPSW）+
InfernoFSPatcher。**不要写成「iOS 已经能启动」。**

## Wear OS 研究结论（2026-10-28，实测，未提供机型）

- **watchOS 不可行**：Inferno 只模拟 iPhone 11（A13 / t8030），Apple Watch 的 S 系列
  SoC 与外设没有开源模拟方案。
- **Wear OS 3**（`system-images;android-30;android-wear;arm64-v8a`）在 QEMU `virt`
  上能进 Android second stage（ueventd、SELinux、`/system` 与 `/vendor` 挂载、apexd、
  SurfaceFlinger 启动，virtio-gpu 的 DRM 驱动初始化成功），但**卡在 vendor 图形 HAL**：
  只有 goldfish/ranchu 实现，缺 drm_hwcomposer / minigbm / 软件合成器，
  SurfaceFlinger 与 zygote 崩溃循环。内核 5.4.86 只支持 GICv2，须 `-M virt -cpu cortex-a57`。
- 要真正显示需移植 Android 图形栈（minigbm + drm_hwcomposer + 软件 GL，或把 goldfish
  设备搬进 QEMU），是多天的平台级工程，不是 App 侧能解决的，所以暂未提供手表机型。

## 16 KB 页设备（宿主页大小）

- 小米 14 Pro（SM8650）内核页大小是 4 KB（2026-12-23 真机 `getconf PAGESIZE` = 4096），没有官方 16 KB 切换包，PocketVM 在它上面按 4 KB 兼容运行。
- 随包 18 个 jniLibs `.so`（QEMU / Inferno 执行层、依赖库、`libpvm-probe.so`）与 APK 里依赖自带的 2 个 `.so` 均已满足 `p_align >= 0x4000` 且 `p_offset ≡ p_vaddr (mod 0x4000)`；门禁见 `verifyElfPageAlign`（jniLibs）与 `verifyDebugApkElfPageAlign` / `verifyPerfApkElfPageAlign`（最终 APK），脚本 `scripts/elf-page-align.py`。
- **16 KB 真机尚未验证**：目前只有 ELF 静态校验、构建门禁与 4 KB 真机回归证据，没有真实 16 KB 设备，不要把构建通过当作 16 KB 已真机验证。宿主页大小不影响客户机内核（Arch Linux ARM 客机跑自己的 4 KB 内核）。
- 排查与重排办法见 [troubleshooting.md](troubleshooting.md) 的「16 KB 页设备（Android 15+）」。

