# AGENTS.md

PocketVM：在未 Root 的 arm64 Android 手机上用 QEMU TCG 跑 Windows ARM64。Kotlin/Compose 只做配置、状态与进程监督，QEMU 是独立进程——崩溃不该带走 UI。分层与 ADR 见 `docs/architecture.md`，错误码含义见 `docs/troubleshooting.md`。

## 当前状态与文档地图

- 当前发布版 `0.11.6-qemu11.1.2-edk2026.08`（versionCode 64，2026-12-26 发布）；Win11 已真机到桌面。0.11.6 修复 issue #4（配置镜像/孤儿补导入、默认固件显式优先级、启动异常兜底）与内置 VNC「画面」首触即崩，16 KB 页对齐门禁收口，带出诊断增强、快照页 qcow2 导出 raw、Arch Linux ARM 客机到 XFCE 桌面（手工装机文档）；**0.11.6 起换用新侧载签名**（`CN=PocketVM`，证书 SHA-256 `FD:1B:EF:6D…`），旧版需备份后卸载重装一次。AVF 全链路与 VNC 手势/剪贴板真机未验。0.11.4 的 iDroid 十条学习点、0.11.3 的虚拟 TPM 2.0 开关（tpm.msc）真机验证仍待做。版本历史与验证结论单点存放在 `docs/changelog.md`，不要在别处复制一份。
- **技术栈规则**：凡有官方（Google/JetBrains）方案的地方一律用官方的，不用自写替代品。例外：QEMU 11.1.2 + edk2（Windows / x86 等没有官方通用虚拟化方案；AVF 只跑 ARM64 Linux，不能替代它）、JSch（没有官方 SSH 库）、HiddenApiBypass 6.1（AVF 的 `android.system.virtualmachine.*` 是 @SystemApi，公开 `android.jar` 里没有，只能反射并在 Application.onCreate 放开隐藏 API 例外）。
- 平台状态与装机配方见 `docs/platforms.md`（Arch Linux ARM 客机 256 GB 盘扩容 / XFCE 桌面、无 App 的手工调试通道见 `docs/linux-guest-arch.md`）；项目全景见 `docs/project-overview.md`；阶段与版本节奏见 `docs/roadmap.md`；优化进度见 `docs/optimization-plan.md`。README 只留入口与索引，细节进对应文档、事实单点存放。

## 硬约束（动手前先读）

- `android/app/build.gradle.kts` 必须保留 `jniLibs.useLegacyPackaging = true`。Android 10+ 的 W^X 只允许从 `nativeLibraryDir` 执行文件，so 不解压到磁盘就无法 exec；没了这个开关整套启动链就断了。
- 执行层是**改名成 `.so` 的 ELF 可执行文件**（`libqemu-system-aarch64.so`、`libqemu-img.so`），依赖库（glib/pixman/slirp/pcre2/intl）同样。AGP 只打包 `lib*.so`，所以每个依赖都被 patchelf 改过 SONAME 与 DT_NEEDED，并靠 `DT_RUNPATH=$ORIGIN` 互相查找。别当普通共享库处理，也别改名成非 `lib*.so`。
- **不要改成静态链接**。`-static`（即使 `-no-pie`/ET_EXEC）在本机实测 `exit=139`，问题在 bionic 静态运行时自举而非 PIE 标志位。动态 PIE 由 `/system/bin/linker64` 加载，是唯一验证过的形态。
- 只构建 `arm64-v8a`；`minSdk = 30` 是 `memfd_create` 的下限，不要降。
- **执行层 .so 从 0.10.10 起带了「PAC-free 协程切换」补丁**：ARMv9（本机 SM8650）上 bionic 的 `sigsetjmp/siglongjmp` 用**每线程**的 APIA 密钥给 SP/LR 签名，而 QEMU 的 sigaltstack 协程允许在 A 线程创建、在 B 线程首次 enter，`longjmp` 里的 `autiasp` 校验必然失败；FEAT_FPAC 直接 SIGILL，进程以 exit=132 消失（tombstone 停在 `libc longjmp+460`，`x0=x1=3` 即 `COROUTINE_ENTER`）。`scripts/patch-qemu-pac.py` 把 `sigsetjmp/siglongjmp` 的 .plt 槽改跳新增 PT_LOAD 里的 `jmp_save/jmp_restore`（`scripts/qemu-pac-shim.S`）。**重建 QEMU 后必须重新打补丁**（`--verify` 会拦下未打补丁的二进制，`android/app/build.gradle.kts` 的 `verifyQemuPacPatch` 也会在构建前按 SHA256 拦下），否则又会随机崩在 50–300 秒之间。别用 `prctl(PR_PAC_SET_ENABLED_KEYS)` 试图绕过：Linux 的 PAC 钥匙开关是 per-thread 的，管不到 QEMU 自己的线程。
- **16 KB 页设备（部分天玑 9xxx / Android 15+）**：`jniLibs/arm64-v8a/` 下**每一个** `.so` 的所有 PT_LOAD 都要 `p_align >= 0x4000` 且 `(p_vaddr - p_offset) % 0x4000 == 0`，否则 linker64 报 `empty/misaligned PT_LOAD` 直接拒绝加载，安装器也会弹「不符合 16 KB 对齐要求」。执行层与 QEMU 依赖走 `-Wl,-z,max-page-size=16384` 构建，本来就是 0x4000（`scripts/build-qemu-android*.sh` 里有这个参数，别删）；`scripts/patch-qemu-pac.py` 新增的段也是 0x4000（16 KB 页），脚本与 Gradle 校验都会检查。**Alpine 链出来的那批默认是 0x1000**（`libgmp` / `libhogweed` / `liblzfse` / `libnettle` / `libpng16` / `libtasn1` / `libpvm-probe`），2026-12-23 用 `scripts/elf-page-align.py --fix <dir>` 重排过（只搬 `p_offset` 并把 `p_align` 提到 0x4000，`p_vaddr` / `p_filesz` / `p_memsz` / `p_flags` 与段内容逐字节不变，非 LOAD 程序头与段外 section 同步搬迁，写回前强制作自检）。**换/新增任何 `.so` 后先跑 `python scripts/elf-page-align.py --verify android/app/src/main/jniLibs/arm64-v8a`**（`--verify` 严格复核：AArch64、首段偏移、越界/重叠、section 自洽；直接传 `.apk` 会连同依赖自带的库一起查）；`android/app/build.gradle.kts` 的 `verifyElfPageAlign` 在 `preBuild` 前按同样口径拦截，另有按变体注册的 `verifyDebugApkElfPageAlign` / `verifyPerfApkElfPageAlign` / `verifyReleaseApkElfPageAlign` 在对应 assemble 之后复查最终 APK 内**全部** `.so`（当前 20 个，含 AAR 自带的 `libandroidx.graphics.path.so` 与 `libdatastore_shared_counter.so`；只查 jniLibs 会漏掉它们）。`scripts/verify.sh` 会跑这两道 `--verify`，`scripts/install-qemu.sh` 拷贝完也会跑 `--check`，`scripts/test_elf_page_align.py` 是脚本自测（6 例）。`libpvm-probe.so`（静态执行自检）已重排为 0x4000：4 KB / 16 KB 设备都会执行探针，`DeviceInfo.elfLoadsCompatible` 按探针自身 ELF 段对齐判断（64 KB 页或误换回 4 KB 对齐的探针才返回 null 跳过，不误报「静态执行不可用」）。另：APK 内 `.so` 是 deflate 压缩存放（`jniLibs.useLegacyPackaging = true`），zip 内 data offset 不对齐不影响，安装器会解压到 `/data/app/.../lib/arm64/` 再 dlopen；门禁对 STORED 条目也查 data offset，属于防御。**证据边界（2026-12-25）**：全部 `.so` 静态校验/构建门禁通过、4 KB 小米 14 Pro（SM8650，无官方 16 KB 切换包）兼容运行；**未在真实 16 KB 页设备上复验**，不要宣称「16 KB 全支持」，也不要把它当成 Arch 闪退 / issue #4 的根因。
- **VNC 事件不能回主线程写 socket（2026-12-23 真机踩过）**：`VncSession` 的 `sendPointer` / `sendKeyTap` / `sendText` / `sendWheel` / `sendClientCutText` / `close` 全部投到单线程执行器 `pocketvm-vnc-<port>-events`，UI 线程只入队。Compose 的 `pointerInput` 跑在 Main，直接写 RFB socket 会被 StrictMode 变成 `NetworkOnMainThreadException`——表现是切到「画面」第一下触摸 App 无对话框直接消失。`RfbClient` 本身保持「任意线程可调、写加锁串行化」的契约不变（纯 JVM 单测依赖它），不要在 UI 层绕过 `postEvent` 直接调。
- 没有要求时不要重建 QEMU：需要 Linux + NDK r27c + meson/ninja/patchelf，5–10 分钟 / 24 核，`scripts/build-qemu-android*.sh` 是 bash 脚本，`.build-qemu/` 有几个 GB（已 gitignore）。脚本头部的注释记录了必须踩过的坑，改参数前先读。

## P1 决策记录（2026-10-31，人类 owner）

- **D1 = B**：VNC 局域网入口下线/隐藏并文档化，执行层不重建；DES 支持留到未来重建 QEMU 时再做。`ConfigValidator` 的 `VNC_LAN_UNAVAILABLE` 保留为兜底。
- **D2 = MIT**：PocketVM 自有代码用 MIT（`LICENSE`）；随包 QEMU / Inferno / edk2 与依赖库仍按各自上游许可证分发，见 `THIRD_PARTY_NOTICES.md` 与 `docs/third-party-sources.md`。法律文本以人类最终确认为准。
- **D4 = 0.11.0 为 P1 里程碑**：P1 验收通过时才升 minor 并打 tag；日常合并只升 patch，分支内不擅自改 `versionName`。阶段↔版本映射见 `docs/roadmap.md`。

## 两个执行层（0.10.26 起）

- `libqemu-system-aarch64.so`：QEMU 11.1.2 + edk2，跑 Windows / Linux（`VmPlatform.UEFI_ARM64`）。
- `libqemu-inferno-system-aarch64.so`：ChefKiss Inferno（QEMU 10.0.2 fork）的 `t8030` 机型，跑 iPhone 11（`VmPlatform.APPLE_T8030`）。**不要互相替换**：启动参数、磁盘格式（raw NVMe vs qcow2）与显示链路完全不同。
- Inferno 的 Android 构建在 WSL Alpine：NDK r27c，依赖 glib 2.80.5 / pixman 0.44.2 / libslirp 4.8.0 / libtasn1 4.19 / nettle 3.10.2 + gmp 6.3.0 / lzfse / libpng16。bionic 的 `sigsetjmp` 会跨线程 SIGILL，Inferno 用源码级替换（`util/pvm-pac-shim.S`，只在 Android 交叉编译时加入）；开机图路径用环境变量 `PVM_BOOTSPLASH` 覆盖（APK 里没有安装前缀）。这两处是源码补丁，重建前先确认还在。
- iOS 资源（kernelcache / DeviceTree / SEP / trustcache / ticket / nvram / nvme.1–7）**不进仓库、不进 APK**：Apple 版权 + 25.8 GB 系统盘。走编辑页「导入还原包 zip」，落在 `vms/<id>/apple/`。
- `nvme.7` 必须挂成 `nsid=7,nstype=8`（panic log），写成 7 内核会找不到 panic log；`sep_nvram` 必须是 64 KiB（旧还原包给 2 KiB，导入时补零）。
- **iOS 现状（2026-11-12 复核，别写成「iOS 已经能启动」）**：启动命令与官方 `iphone_startup.sh` 逐字对齐；真机稳定卡在 `panic(... userspace panic: boot task failure: data-protection - exited due to exit(2))`。上游 FAQ 第一条确认是 chip-id 补丁变化导致**旧 restore 镜像的数据卷打不开**；同族日志还有 `Gigalocker file ... doesn't exist`（还原第二阶段没做完）。App 侧修不了，唯一正路是最新代码重新 restore（companion + idevicerestore + 14.0b5 IPSW）+ InfernoFSPatcher。卡在 `SEP accepted IMG4` / `skipping unencrypted volume` 则是上游已知偶发，重启几次即可。详见 `docs/inferno-android.md` 与 `docs/troubleshooting.md` 的 iOS 专章。
- **重建 restore 的环境已在本机搭好并跑到 `Uploading filesystem: 77%`**（2026-11-12 晚，用户中途叫停交接他人）。资产在 Arch VM 的 `~/pvm`（Inferno host 构建、idevicerestore 含两处补丁、companion initramfs、restore 磁盘、`start-*.sh`），IPSW 与 assets 在 `C:/tmp/ios-restore/`，**临时交接文档 `C:/tmp/ios-restore/HANDOFF.md`**（含 SSH 凭据、复现步骤、踩坑清单）。三个必踩的坑：`irecv_init` 新版已移除、`HardwareModel` 要把 `N104DEV` 转小写 `n104ap` 再查表、`-chardev socket,...,logfile=` + `-serial chardev:` 会 `error_setv` 断言 core dump（改 `-serial file:`）。
- 编辑页「恢复模式」开关把 `-pvm-apple-restore`（可选 `-pvm-apple-usb=<IP>:<端口>`）写进 `extraArgs`，`startApple` 翻译成 `-initrd 038-44135-124.dmg` + `boot-mode=enter_recovery` + `usb-conn-*`；用 extraArgs 当载体是为了不动 Room 表结构。正常启动时这些参数一个都不出现，改 `AppleCommandBuilder` 后要跑 `AppleCommandBuilderTest` 里 `normal boot keeps the upstream command` 那条。
- `sep_nvram` 必须**精确 64 KiB**（`at24c-eeprom` 按定值校验后盾文件，旧还原包给 2 KiB）：`AppleAssets` 导入时补零、启动前再幂等 `repair()` 自愈；`status()`/`validate()` 按精确大小判定，别退回「≥2 KiB 就算过」。还原 ramdisk `038-44135-124.dmg` 是可选资源，导入时收下但不参与必需校验。

## AVF（pKVM）执行层（0.11.5 起发版，真机未验证）

- 第四个平台 `VmPlatform.AVF_ARM64`（「Linux（AVF 加速）」）：Android 官方 Virtualization Framework（pKVM + crosvm）启动**非保护型自定义 ARM64 Linux 客户机**。**不能跑 Windows**，Windows 仍走 QEMU。代码在 `runtime/avf/`（`AvfCapabilities` / `AvfLaunchPlan` / `AvfKernel` / `AvfExitReason` / `AvfAssets` / `AvfReflect` / `AvfProbe` / `AvfLaunchRunner`）、`ui/AvfViewModel.kt`、配置与列表/控制台/环境页分支。
- **隐藏 API 与权限**：`android.system.virtualmachine.*` 不在公开 `android.jar`，全部经 `AvfReflect` 反射；`PocketVmApp.onCreate` 调 `AvfReflect.exemptHiddenApis()`（HiddenApiBypass 6.1，只放 `Landroid/system/virtualmachine/`、`Landroid/system/virtualizationservice/`）。Manifest 声明可选 feature `android.software.virtualization_framework` 与开发态权限 `MANAGE_VIRTUAL_MACHINE` / `USE_CUSTOM_VIRTUAL_MACHINE`；第三方 APK 必须 `adb shell pm grant <包名> ...`（或 Shizuku rish），卸载重装后需重授。设备需 Android 14+ 且能力位含非保护型（只支持 protected VM 不能加载自定义内核）。只读能力探测在 `AvfProbe.check`，环境页「能力检查」的 `CapabilityProbe.avfItem` 只在缺权限时标警告并给命令，无 AVF 特征只标未知。
- **启动资源**：按 VM 存在 `vms/<id>/avf/`（`AvfAssets`）：`kernel` 必需（raw ARM64 Image 或 gzip vmlinuz；`AvfKernel.prepareRaw` 启动前解压到 `kernel.raw` 并校验偏移 0x38 的 `ARM\x64` 魔数）、`initrd` 可选、`rootfs.img` 可选（raw，作为可写 `/dev/vda`）。资源不进 APK，经编辑页/向导第 1 步「AVF 启动资源」导入（`.part` 原子改名）。配置新字段 `avfCmdline`（追加，≤1024 字符）与 `avfNetwork`（默认开；设备 `isFeatureEnabled("com.android.kvm.NETWORK")` 为 false 时启动器自动按无网络启动并在日志注明）。
- **命令行与拓扑**：基命令 `console=hvc0 earlycon keep_bootcon ignore_loglevel mitigations=off arm64.nompam`，多核加 `nr_cpus=N`。`setCpuTopology` 只能 1 核（ONE_CPU）或 MATCH_HOST（克隆宿主大小核拓扑，部分 SoC 早启动复位）；精确 vCPU 数的 AIDL 改写未实现，靠 `nr_cpus` 兜底。
- **运行链路**：没有 QEMU/QMP/VNC/SSH。`AvfLaunchRunner` 经 `AvfReflect` `getOrCreate` → `setConfig`（不兼容则 delete+create）→ `setCallback` → `getConsoleOutput/Input` → `run()`；串口输出泵进 `run-<id>.serial.log`（>8MB 截断留最近 64KB），输入由控制台写 `getConsoleInput()`。`VmSession.startLocked` 在 Apple 分支旁分派到 `avfRunner.start`，hooks 回写 `Preparing/Running(pid=0)/Exited`；`stopLocked` 在无 QEMU 进程且 AVF 活跃时调 `avfRunner.stop`（`VirtualMachine.stop()` + 等回调，超时强制收尾）。`AvfExitReason` 把回调 STOP_REASON/ERROR 翻成中文。网络开时声明无头 2D GPU（避免 Pixel virtmgr 选缺 net 的 crosvm_minimal）。
- **UI**：`ConsoleScreen` 对 AVF 只显示「控制台（串口终端）」与「性能」两 Tab（复用 LogsTab，隐藏 QEMU 输出/画面/SSH/概览）；列表/详情/向导/配置页对 AVF 隐藏 QEMU 固件、ISO、驱动盘、磁盘容量、VNC、hostfwd 等，平台统计/摘要改显示串口 hvc0 与网络开关。`CreateVmViewModel.refreshIssues` 对 AVF 校验 `AVF_KERNEL_MISSING` / `AVF_KERNEL_INVALID`（ERROR）与 `AVF_MEMORY_LOW` / `AVF_BOOT_MEDIA_EMPTY`（WARNING）。
- **真机探测（2026-12-23，小米 14 Pro / SM8650 / Android 17）**：这台机器**不支持 AVF，且不是 App 侧问题**——`pm list features` 无 `android.software.virtualization_framework`、`/dev/kvm` 与 `/proc/misc` 里的 kvm 条目都不存在、`ro.boot.hypervisor.protected_vm.supported=false`、system_server 没有 virtualization 服务；AVF 组件（APEX / `crosvm` / `virtualizationservice` / `vm` / 预装的 `com.android.virtualization.terminal`）齐全但没开。根因是 EL2 被高通 **Gunyah** 占着（`/dev/gunyah` 标签 `vendor_gunyah_dev`、`/dev/qgunyah`、一整套 `gh_*` 模块、binder 上的 `vendor.qti.qvirt.IVirtualizationService`），pKVM 与 Gunyah 不能共存。**`init.svc.virtualizationservice=stopped` 不能当能力判定**：rc 里是 `disabled`+`oneshot` 的 lazy 服务，被客户端拉起才运行。AVF 全链路（能力/授权/crosvm/串口/回调）仍未在任何真机验证，要验必须换支持 pKVM 的设备（`protected_vm.supported=true` 且 `/dev/kvm` 存在，如 Pixel 8/9）；完整证据表见 `docs/platforms.md` 的「真机探测结论」。参考过 Podroid（GPLv2）只查 API 事实，**未复制其代码**（PocketVM 为 MIT）。

## Android（ARM64）机型（0.10.27）

- 走现有 UEFI 链路，但磁盘是用户导入的**完整镜像**：落在 `vms/<id>/disk.qcow2`（qcow2 或 raw 均可），`DiskProvisioner.detectFormat()` 按 qcow2 魔数判断；不再创建空盘。
- 平台切换时强制 `displayDevice = VIRTIO_GPU`、`bootFromCd = false`、内存 ≥ 4 GB；编辑页隐藏 ISO/驱动盘/磁盘控制器（Android 镜像自带引导）。
- **GSI 启动链（PC QEMU 实验，2026-11-12 更新；详见 `.workbuddy/memory/2026-11-12.md`，工件在 `C:/tmp/pvm-gsi/`）**：首阶段的 `reboot('bootloader')` 已定位并打通，**根因不是 ueventd**——AOSP 首阶段 init 自带 coldboot 会自己建 `/dev/block/*`（补 `ueventd → /init` 符号链接已用对照实验证伪）；真实原因是 GPT 的 `PARTNAME`（metadata/system/vendor…）与 fstab 写的 `vdaN` 对不上，`InitDevices()` 按 `uevent.partition_name` 匹配 `basename(blk_device)`。最小解是 `androidboot.partition_map=vda1,vda1;…;vda7,vda7` 自映射（纯 cmdline）。后续还需改 vendor 的 `fstab.ranchu`（模拟器原版带 `logical`，要求 super 分区）、去掉 `/data` 的加密标志、并给 `/data` 挂一块**已格式化的 ext4**（拼盘时 vda7 是空的，magic 0x0）。现在能跑到 zygote / surfaceflinger，但 **surfaceflinger SIGABRT 循环，未到 boot_completed**；加 `virtio-gpu-pci` 只把首次崩溃从 50 s 推迟到 148 s，未根除，串口日志无 tombstone。口径仍然是不算「Android 已经能启动」。以上全部只在主机 QEMU 验证，App 侧零改动、零提交，启动参数未在产品链路验证，不要写进产品。

## 手表系统（Wear OS）研究结论（2026-10-28）

- **watchOS 不可行**：Inferno 只模拟 iPhone 11（A13 / t8030），Apple Watch 的 S 系列 SoC 与外设没有开源模拟方案。
- **Wear OS 3（`system-images;android-30;android-wear;arm64-v8a`）在 QEMU `virt` 上的实测**：
  - 内核 5.4.86 **只支持 GICv2**；`gic-version=3` 时无任何串口输出，必须 `-M virt -cpu cortex-a57`。
  - 磁盘顺序：`vda` = metadata（GPT 分区 `metadata`）、`vdb` = system.img（GPT `vbmeta` + `super`）、`vdc` = userdata。
  - 能进 Android second stage：ueventd、SELinux、`/system` 与 `/vendor` 挂载、apexd、surfaceflinger 启动，virtio-gpu 的 DRM 驱动初始化成功。
  - **卡在 vendor 图形 HAL**：`hwcomposer.ranchu.so` / `android.hardware.graphics.mapper@3.0-impl-ranchu.so` 依赖 goldfish_pipe/sync；vendor EGL 只有 `libEGL_emulation`（host 编码器），镜像里没有 drm_hwcomposer / minigbm / 软件合成器，SurfaceFlinger 与 zygote 崩溃循环。
  - 要真正显示，需要移植 Android 图形栈（minigbm + drm_hwcomposer + 软件 GL，或把 goldfish 设备搬进 QEMU），属于多天的平台级工程，不是 App 侧能解决的。

## 常用命令

Gradle 根是 `android/`，不是仓库根。全部命令都要先 `cd android`。

```bash
cd android
./gradlew :app:assembleDebug            # 测试版；固定包名 dev.pocketvm.debug，产物 app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:assemblePerf             # 正式版（性能版）：非 debuggable + 侧载签名，包名 dev.pocketvm，产物 apk/perf/app-perf.apk
./gradlew :app:testDebugUnitTest
./gradlew :app:testDebugUnitTest --tests "dev.pocketvm.QemuCommandBuilderTest"   # 单个测试类
bash scripts/run-jvm-test.sh dev.pocketvm.LogTailReaderTest   # 纯 JVM 测试：短 classpath 直接 JUnitCore，绕开 Windows 命令行长度限制
```

- `scripts/verify.sh` 是**提交前唯一需要手工跑的自检**：检查执行层架构、跑单元测试、检查 APK 的 `extractNativeLibs=true`。bash-only，SDK 位置先看 `ANDROID_HOME`、再退到 `android/local.properties` 的 `sdk.dir`；没有 `file(1)` 时直接读 ELF 头（e_machine=0xb7）判断架构，所以在 Git Bash 里也能跑，别在 PowerShell 里跑。
  - **Windows 本机已支持直接跑 JVM 单测**：此前因系统环境变量 PATH 中第三方工具遗留的未闭合双引号破坏命令行解析（报 `ClassNotFoundException: <路径片段>`），现已在 `gradlew.bat` 加入 PATH 双引号自动净化，并在 `build.gradle.kts` 中配置了防御性 Pathing Jar 机制。Windows 下直接跑 `.\gradlew.bat :app:testDebugUnitTest` 即可运行全部纯 JVM 单元测试（当前 60 套件 / 524 用例，6 个按 `assumeTrue` 跳过；无需退回 CI）。
- 需要 JDK 17+ 与 Android SDK 37；Windows 下用 `gradlew.bat`。
- 有 GitHub Actions CI（`.github/workflows/ci.yml`，在 JDK 17 + Android SDK 37 上跑单元测试）；没有 pre-commit 配置。

## 测试

测试数量以 `:app:testDebugUnitTest` 实跑为准，全在 `app/src/test/`，纯 JVM：没有 Robolectric、没有 `androidTest` 源集，不需要设备或模拟器。本机无 JDK/SDK 时不要当成已通过。6 个 `qemu-img`/`qemu-io` 交叉校验用例因宿主机未装而 `assumeTrue` 跳过，所以「测试全绿」不等于 qcow2 格式真的被交叉校验过。

`Qcow2CreatorTest` 里两个用例通过 `assumeTrue` 依赖宿主机的 `/usr/bin/qemu-img`（还有一个要求 `qemu-io`）：宿主机没装就**静默跳过**。所以「测试全绿」不等于 qcow2 格式真的被交叉校验过。

新增错误码时要同时改三处：`ConfigValidator` 的 issue code、`FailureHints` 的日志归因、`docs/troubleshooting.md` 的对照表。

## Android 17（API 37，targetSdk 37）

- 工具链：AGP 9.1.1（支持 API 37 的最低版本；AGP 9.0 最高只到 36.1）+ Gradle 9.3.1 + Kotlin 2.2.10（AGP 9.1 的 KGP 下限）+ compileSdk/targetSdk 37。AGP 9 内置 Kotlin，`kotlin-android` 插件已移除（与新 DSL 不兼容）；`kotlin-compose` / `kotlin-serialization` 仍显式应用，版本与 `kotlin` 对齐（Issue #1，CI 有检查）。Compose BOM 本次未动（2024.10.01）。**平台包名是 `platforms;android-37.0`，不是 `platforms;android-37`**：AGP 9 给 API 37 编了 minor 版本（37.0/37.1/37.2），仓库里没有裸的 android-37，写错 sdkmanager 只报 “Failed to find package”（2026-11-12 连踩两次）；build-tools 仍钉 36.0.0（AGP 9.1.1 的默认值），不跟 compileSdk 走。
- 行为变更审计（2026-11-12，结论：无需改 Kotlin 代码）：
  - 本地网络权限 `ACCESS_LOCAL_NETWORK`：**回环（127.0.0.1）豁免**。VNC、QMP（unix socket）、SSH hostfwd 全走回环/域套接字，不受影响。局域网模式（0.0.0.0）若将来恢复，必须先声明并运行时申请该权限（见 `VncAccess` 注释）。
  - Safer Native DCL：只约束 `System.load()` 加载的 native 库；PocketVM 的执行层是 fork 出来的进程（exec），从不 `System.load()`，也没有 JNI，不受影响。
  - 大屏可调大小：未声明 `screenOrientation` / `resizeableActivity`，系统忽略这些约束等于无操作；但大屏/桌面模式下的 UI 适配仍需真机验证。
  - `static final` 不可改 + MessageQueue 无锁化：`VmSession.pidOf()` 反射的是实例字段 `pid`（非 static final），且已有 `/proc` 兜底；不触及 MessageQueue 私有字段。无改动。
  - 前台服务：`specialUse` + `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` 已是正确类型；通知是标准 `NotificationCompat`（无自定义 RemoteViews），不受 RemoteViews 内存上限影响。
  - 16KB 页：执行层与全部随包/依赖 `.so` 已按 0x4000 对齐（门禁 `verifyElfPageAlign` + `verify*ApkElfPageAlign`），4 KB / 16 KB 设备都会执行静态探针；Android 17 没有新增的 16KB 要求。**16 KB 真机仍未验证**（见 KNOWN-ISSUES）。
  - 不适用：SMS OTP、蓝牙 RFCOMM、CP2 联系人、ContentCapture、后台音频——均未使用。
- **待真机验证的最大风险：App 内存上限**。Android 17 对所有 App 按设备内存设上限；QEMU 子进程（与 App 同 UID）占几个 GB 客户机内存，可能触发上限导致 App 被杀（`ApplicationExitInfo` 里 `REASON_OTHER` + `MemoryLimiter:AnonSwap`）。与 cgroup 冻结（H4）是两回事：冻结是暂停后自愈，内存上限是直接杀掉。先在 Android 17 真机上跑满内存的 VM 验证，`adb shell am memory-limiter status` 可查。**（main 未发版起）这条已有自证**：`runtime/AppExitRecord.kt` 在每次启动时回读 `ActivityManager.getHistoricalProcessExitReasons`（API 30，与 minSdk 对齐），把「上次被 MemoryLimiter / LMK / 崩溃结束」连同 RSS 写进 AgentFeed 的 `app.exit_prev` 与 `device.txt` 的 `lastAppExit=`；App 被杀时进程内没有任何东西能写日志，这是唯一可靠来源，不要再靠用户口述「闪退」。

## 数据层（P2，2026-11-12，未验证）

- **Room 2.7.2 + KSP 2.2.10-2.0.2**（KSP 第一段必须与 Kotlin 2.2.10 一致；room-ktx 自 2.7.0 起已并入 room-runtime，不要再引）。库 `pocketvm.db` v1，只有 `vm_configs` + `meta` 两张表；`exportSchema=false`，无 `fallbackToDestructiveMigration`——将来改表必须写 `Migration`，绝不能清库。
- **配置镜像与孤儿补导入**（issue #4 修复）：Room 是一手存储，每次保存同步一份镜像到 `vms/<id>/config.json`（`VmConfigStore.saveMirror`，原子写）；启动扫描（`VmConfigRepository.ensureMigrated`，每进程一次）把磁盘上有镜像、Room 里没有的 id 补导入（只补缺失、绝不覆盖现行行），并回填存量行的镜像。签名更换被迫卸载重装时，复制 `Android/data/<包名>/files` 回来即可恢复虚拟机，先打开 App 再复制也能在下次启动识别。读不出的 config.json（损坏、id 与目录名不一致）跳过，记 AgentFeed `room.migration_skipped`。诊断包里的 `config.json` 写 Room 的 live 配置。
- **DataStore Preferences**：应用偏好是独立实例 `app_prefs`（主题：跟随系统/浅色/深色；新建默认值：上次新建的 CPU/内存/磁盘），与导航状态的 `nav_state` 分开。电池白名单提示仍是运行时状态，不进偏好。
- **网络**：`NetworkMonitor`（ConnectivityManager + NetworkCallback，跟 App 走）是唯一网络状态源；`NetworkInfo.localIpv4()` 先走 ConnectivityManager 再回退枚举网卡；不做 Ping/Socket 检测。连接信息页新增「本机网络」卡。权限加了 `ACCESS_NETWORK_STATE`（普通权限）。
- **SAF 已合规，无需改**：5 个文件选择器（ISO/驱动盘/固件/Android 磁盘/iOS 还原包）早就是 `ActivityResultContracts.OpenDocument()`，`IsoImporter` 早就把 `content://` 拷进应用私有目录再给 QEMU 真实路径。P2 只核对了这一点，没动代码。
- **前台服务已合规，无需改**：`VmKeepAliveService` 已是 `specialUse` + `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`、通知渠道、12h 唤醒锁、`START_NOT_STICKY`、`startForeground` 带类型、启动失败只记事件不崩 App；manifest 权限齐全。P2 只核对了规范，没动代码。
- **没进 Room 的**：运行清单、诊断事件、AgentFeed 是追加型日志，仍走文件。
- **P2 的头号构建风险**：KSP 插件与 AGP 9.1.1 内置 Kotlin 的配合未经验证——CI 若报 KSP 找不到 Kotlin 编译任务，备选是 kapt（已废弃但 Kotlin 2.2.10 仍可用）。其次是 Room 2.7.2（2025-06）与 Kotlin 2.2.10（2026）的组合未经官方对照表背书；当前最新稳定是 2.8.5，方案定 2.7.x，升 2.8.x 另议。
- 验证（小米 14 Pro 真机）：首次启动后旧虚拟机全在、能正常启动；改一次配置、杀进程重进，配置还在；诊断包里的 config.json 与当前配置一致；ISO 导入流程不变；主题切换后重启还在；新建虚拟机默认沿用上次的 CPU/内存/磁盘；断网/切 Wi-Fi 后连接信息页的网络状态跟着变；前台服务保活如常。

## 性能调度（2026-11-12，未验证）

- 启动时 taskset 把整个 QEMU 进程绑到性能核（`CpuTopology`：`cpu_capacity` 优先读，任一核读不到整体回退 `cpuinfo_max_freq`；容量阈值 60%/40%，频率阈值 80%；顶档只有一颗核或没有大小核时不绑核）。启动参数（档位/磁盘/内存/核数）不受影响。
- 启动后 `VmPerformanceScheduler`（QMP 握手 + 稳定窗口之后才绑，vCPU 线程在机器初始化完成前不存在）按 `query-cpus-fast` 的 vCPU 线程号逐个 `taskset -p` 绑核，并把优先级提到 -4（`THREAD_PRIORITY_DISPLAY`；Android 的 RLIMIT_NICE=40 允许无 Root 提权到 -20）。主线程不动，留在启动掩码上。失败只记事件，绝不影响已跑起来的 VM。
- 温控：`PowerManager` 温控监听；MODERATE 及以上把 vCPU 切到能效核、优先级回 0，降温后恢复；SEVERE 及以上发 `perf.thermal_warning` 并在诊断页警告。绝不自动暂停 VM（中途停 Windows 有损坏磁盘的风险，停不停由用户决定）。没有可区分的能效核时降无可降，只警告。
- 持续性能模式：`MainActivity` 在 VM 运行时开 `Window.setSustainedPerformanceMode`（仅 `isSustainedPerformanceModeSupported()` 为真时），峰值可能略降、换长时间稳定；Activity 不可见时失效，回到前台后重新按运行状态设置。
- H4 缓解：诊断页健康卡「去设置电池无限制」按钮，一键打开 `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`（manifest 已声明该权限；MIUI 上仍要手动点「无限制」）。
- 不可行（别再试）：Kotlin 直接调 `sched_setaffinity`（`android.system.Os` 没有这个公开 API；隐藏 API 反射在 Android 16 上被拦）、实时调度（要 CAP_SYS_NICE）、改 cgroup/cpuset（要 root）、读 `cgroup.freeze`（SELinux 拒绝）、`HardwarePropertiesManager` 温度（要 DEVICE_POWER 签名权限）、运行时改 vCPU 数/TCG 线程数（QEMU 不支持，需重启）。
- 验证（小米 14 Pro 真机）：绑核后 `taskset -p <tid>` / `Cpus_allowed_list` 看 vCPU 是否在性能核，`/proc/<tid>/stat` 第 19 字段 nice 应为 -4；温控降档看 logcat `perf.mode_changed` 与诊断页「温控」行；长时间跑看是否更稳；电池按钮点开后确认能进系统白名单页。

## 依赖注入与定时任务（P3，2026-11-12，未验证）

- **Hilt 2.59.1 + androidx.hilt 1.3.0**。手写的 AppContainer 已删，依赖图由 Hilt 在编译期生成：`@HiltAndroidApp`（PocketVmApp）、`@AndroidEntryPoint`（MainActivity）、`@HiltViewModel`（VmViewModel，构造函数注入全部依赖）、`@HiltViewModel(assistedFactory=…)` + `@AssistedInject`（CreateVmViewModel——Hilt 不能直接注入另一个 ViewModel，vm 用 @Assisted 在 PocketVmRoot 的 `hiltViewModel { factory -> factory.create(vm) }` 里传）、`@Module`（di/AppModule，只放构造函数注入不够用的两处：Room databaseBuilder、NetworkMonitor 建完要 start）。其余依赖直接在类上写 `@Inject constructor`；`VmSessionHost` 是 `@Singleton`，按 vmId 持有多个 `VmSession`（多机同跑第一版）。版本选择：2.57 解开 Kotlinx Metadata 支持 Kotlin 2.2.0，2.57.1/2.57.2 修了 Gradle 插件在 Gradle 9.0.0 上的 transform 注册与 AGP 检测，**但 2.57.2 在 AGP 9.1.1 上应用即失败（“Android BaseExtension not found”，dagger#4944）**，2026-11-12 升到 2.59.1（要求 AGP 9.0+）；androidx.hilt 用 1.3.0——**1.4.0 要求 AGP 9.2.0+（官方 release notes：Compose compileSdk 升到 37），本项目 AGP 9.1.1 不能用**，与 P0 的 navigation 2.10.2 是同一个坑；1.3.0 起 `hiltViewModel()` 搬到 `hilt-lifecycle-viewmodel-compose`（包名 `androidx.hilt.lifecycle.viewmodel.compose`）。代码生成走 KSP，与 Room 共用 KSP 2.2.10-2.0.2。
- **VmKeepAliveService 没进 Hilt**：它没有可注入的依赖（只用系统服务），加 `@AndroidEntryPoint` 是空转，不加。
- **WorkManager 2.12.0**（最新稳定版，2026-09-23；2.12.0 起 minSdk 24，本项目 minSdk 30 不受影响）。只迁了一个任务：**日志清理**（`work/LogCleanupWorker`，每天一次，`setRequiresBatteryNotLow(true)`，KEEP）：删 `vms/<id>/logs/` 里 90 天前、且不在最近 20 次里的旧运行日志组（整组删），顺带清中断导入留下的 `*.part` / `*.tmp`（24 小时没动过）；绝不碰磁盘、vars.fd、config.json、镜像库、固件、AgentFeed、QMP socket。清理逻辑是纯函数（`LogCleanup.planRunSets` / `planTempFiles`），有纯 JVM 测试 `LogCleanupPolicyTest`；Worker 本身（@HiltWorker，注入 VmStorageLayout）与调度（`LogCleanupScheduler.enqueue`，PocketVmApp.onCreate 里排队一次）要真机验证。配置走 Hilt 的 HiltWorkerFactory：manifest 里用 `tools:node="remove"` 关掉 WorkManager 默认的 androidx.startup 初始化，PocketVmApp 实现 `Configuration.Provider`。
- **没迁的（有意为之）**：VmSession 的健康/性能采样（5 秒/7 秒）、VmViewModel 的 1 秒日志轮询、控制台与诊断页的轮询——全是「VM 在跑 / 页面可见时才有意义」的实时循环，WorkManager 的可延后、能杀进程重跑的语义与它们完全不合，动了就是错。AgentFeed 与看门狗日志的轮转是写时单文件轮转（`.1`），有界，不用定时任务。导入复制、SSH 会话是用户当场发起的前台操作，不进 WorkManager。
- **P3 的头号构建风险（已验证一半）**：Hilt 2.57.2 的 Gradle 插件在 AGP 9.1.1 上应用即失败（“Android BaseExtension not found”，CI 2026-11-12 实测），已升到 2.59.1；若 2.59.1 也失败，备选是放弃 Hilt、把 AppContainer 恢复回来（P3 是可选优化，不值得为它升 AGP）。其次是 androidx.hilt 1.3.0 与 Dagger 2.59.1 的配对未经官方对照表背书；再次是 Hilt 生成的 Application 注入时序（字段在 `super.onCreate()` 之前可用，AgentFeed 的 attach 与定时任务排队都依赖它）。
- 顺手修的一个旧问题：P1 加的 `ViewModelProvider(this)[VmViewModel::class.java]` 漏了 VmViewModel 的 import，之前那版 MainActivity 是编不过的，P3 接线时补上了。
- 验证（小米 14 Pro 真机）：App 能正常启动；列表/启动/停止/VNC/QMP/SSH、诊断页一切如常；杀进程重进后注入与导航恢复都正常；`adb shell dumpsys jobscheduler` 能看到 log-cleanup 的周期任务（或等一天看 AgentFeed 的 `work.log_cleanup` 事件）；跑满 20 次以上的 VM、等一天，确认 90 天前的旧运行日志组被删、最近 20 组还在、正在跑的 VM 的日志没动、诊断包里的运行历史只剩最近的。

## 从文件名看不出来的约定

- `VmSession` 持有**一台** QEMU 进程；`VmSessionHost`（@Singleton）按 vmId 管理多个 `VmSession`，即多机同跑：各自独立进程/VNC 端口，`SessionBudget` 按设备内存拦截明显装不下的启动，前台保活服务按运行台数引用计数。UI 通过 `UiState.runtimes: Map<vmId, VmRuntimeState>` 看所有执行层状态；控制台/诊断按 `activeVmId` 聚焦一台。
- `VmSession.start()` 的顺序是契约：probe → validate → 置备存储 → **先写 manifest** → fork → QMP 确认。manifest 在 fork 之前落盘，崩在中间也留得下完整 argv。QMP 握手（而非 `isAlive`）才是「已进入主循环」的可靠信号。
- **QMP 的 unix socket 必须落在内部 `filesDir/internal/run/`**：`Android/data` 走 FUSE，不支持 unix domain socket。VM 磁盘 / ISO / 日志在外部 files 目录。
- VNC 参数用的是**显示号不是端口**：`QemuCommandBuilder.displayIndex()` = port − 5900；校验器把 <5900 判为错误。`password=on` 只是开启认证，密码要在 QMP 握手后 `set_password` 设置。
- pflash 的 code 与 vars 必须**等长**（当前 64 MiB pflash）；<32 MiB 会被判为「误下了 2 MiB 的 `-bios` 镜像」。
- 启动降级阶梯是 `STANDARD → COMPAT → MINIMAL → MINIMAL_NO_MEDIA`（`LaunchProfile.ladder`）。降级只动 TCG/CPU/可选设备，**绝不改磁盘控制器、内存、vCPU 数**——改了会让已装好的 Windows 无法启动。`cortex-a76` 而不是 a72：Windows ARM64 需要 ARMv8.1 LSE 原子指令。
- 磁盘控制器是 NVMe（Windows 安装程序自带 stornvme）。**光驱必须挂两次**：固件只认 virtio-scsi（ARM virt 的 edk2 构建——Ubuntu 版和 QEMU 官方版都一样——**不含 AHCI 驱动**，`map` 里查不到 `ich9-ahci` 上的任何设备），而 Windows 只认 AHCI（自带 storahci，没有 vioscsi）。所以 `virtio-scsi-pci` + `scsi-cd`（bootindex 1，供固件引导）**加上**同一个 ISO 再挂 `ich9-ahci` + `ide-cd`（供 WinPE 读 install.wim）。`usb-storage` 在本机必 SIGILL（exit=132，与介质大小/类型无关——1 MiB 假 CD 也一样）。真机上 `ich9-ahci` 的端口名是 `ahci.0..5`（不是 `ide.*`），写错报 `Bus not found`。
- 别拿 `Image type X64 can't be loaded on AARCH64 UEFI system` 判断光驱是否可见：那条来自 virtio-net 的 **x86 option ROM**（加 `-nic none` 就消失），与光驱无关。曾据此误判"固件能看到 AHCI 光驱"。
- **显示设备必须挂 `ramfb`，不能挂 `virtio-gpu-pci`（2026-10-26 实测更正）**：`VirtioGpuDxe` 的 GOP 没有线性帧缓冲——`Mode->FrameBufferBase=0`、`FrameBufferSize=0`、PixelFormat=3（BGRx）。bootmgfw 的 surface 初始化（RVA 0x32ea0）在 format==3 且 base==0 时跳过映射，把 NULL 写进 surface+0x98；随后清屏例程（RVA 0x30a68 → memcpy RVA 0x3910）往地址 0 逐行拷贝 → Data Abort（ESR `0x96000047`、FAR 0x0、ELR 镜像内 RVA 0x3990）。换 `-device ramfb` 后同一个 ISO 不再崩溃，bootmgfw 正常显示 "Press any key to boot from CD or DVD"，按键后进入 Windows 11 安装程序（真机复现，见 `C:\tmp\pvm-e2e` 的 ramfb 会话截图）。ramfb 没有 Windows/Linux 驱动，但 Windows Setup 与基本显示走 EFI framebuffer，能正常显示；Linux 客户机反而要选 virtio-gpu（ramfb 下内核交接后无控制台）。默认值已改为 `DisplayDevice.RAMFB`。
- 启动 ISO 时会从 ISO 里抽出 El Torito EFI 启动镜像，挂成 bootindex 1 的只读 virtio-blk（见 `IsoBootImage`）。**这条路径无用**：镜像里只有引导程序，没有 `\boot\bcd` 和 `\sources\boot.wim`，它打印「按任意键从 CD 启动」、按键之后直接退回 UEFI Shell。
- **WinPE 启动崩溃的根因已大幅定位（2026-10-25，x86 宿主 QEMU 8.2.2 TCG + App 同款 argv 复现）**：崩溃点比原先判断的更早——不在「Windows 内核初始化」，而在 bootmgfw（Windows Boot Manager，El Torito 里的 BOOTAA64.EFI，2024-03 构建）自身初始化。屏幕停在 EDK2 的 "Start boot option" 菜单（曾误判成 Windows 转圈动画；三配置逐帧零差异实为冻结画面）。`-d int` 全程 trace：约 600 个 IRQ 后写 FAR=0x0 的 Data Abort（ESR `0x25/0x96000047`），随即死在异常向量 `b .`；**故障指令恒定位于 VBAR+0x990**，即 bootmgfw 镜像内同一处空指针写。实验矩阵（均带 `-d int` 插桩）：GICv2（默认）3/3 必崩；GICv3+`its=off` 3/3 必崩（QEMU ≤8.2 reverse bug：`its=off` 后 ACPI 仍描述 ITS，且 TCG 下无 MSI-X）；GICv3+ITS 默认开——唯一一组不崩的运行是早先**无插桩**的 400s 长跑，加插桩后 60s 内即崩（K2/K6）⇒ **崩与不崩随时序漂移，没有哪个 argv 是确定性修复**。已排除：`pauth=off`、`cortex-a76`、`neoverse-n1`、`-smp 1/4`、内存档位（3 GB 下 `highmem` on/off 的 RAM 落位完全相同，差异只在 PA 位宽广告）、磁盘内容（实验盘全空）。**下一步**：① 内存 dump 反汇编 VBAR+0x990 处的故障指令，确认被解引用的空指针是什么（UEFI 配置表/ACPI 指针？）；② 验证 iPXE 维护者记录的机制——「Windows on ARM 假定 EL3/ATF 响应 `smc`，KVM 空转该指令所以能启动，TCG 正确执行反而崩」，若是则需给 App 的 QEMU 固件链加 EL3（TF-A）或找 `smc` 空转化途径；完整调研档案见 `research/win11-arm64-on-qemu/`（F1–F7）。本次 0.10.9 落地的 `-machine virt,highmem=on,gic-version=3` 只是对齐所有外部已验证配置与研究结论（F4[12]：GICv3 是 Windows 在 virt 上唯一相关的中断控制器）的**部分修复**，不是充分修复。**2026-10-26 更正：以上「崩与不崩随时序漂移」的判断作废——真正变量是显示设备。** 所有崩溃会话挂的都是 `virtio-gpu-pci`；改挂 `ramfb` 后，同一份固件、同一个 ISO、同一套 CPU/内存参数不再出现 Data Abort，bootmgfw 正常显示按键提示并进入 Windows 安装程序。GICv3 可保留，但根因是 VirtioGpuDxe 的 GOP 没有线性帧缓冲（见上一条）。
- **手机上的 VNC 客户端通常没有方向键/功能键**：固件启动菜单这类界面靠控制台的「客户机按键」面板（QMP `send-key`/组合键/`typeText`）操作；串口 watcher 还会在「Please select boot device:」出现时自动回车一次（默认高亮 CD-ROM）。
- **引导失败的结论只认固件终态句**：`runtime/BootDiagnosis.kt` 仅在串口出现 `No bootable option or device was found` 或 `Press any key to enter the Boot Manager Menu` 时才给结论，`failed to load BootXXXX` / `: Time out` 只用来**归因**。正常引导也会先试几个空启动项再成功，仅凭过程句会误报「没有可引导设备」。
- **「按任意键从 CD 启动」的自动应答（2026-12-24）**：这句提示只画在 VNC 画面、**不进串口**（串口只出 `BdsDxe: loading/starting Boot0002 "…USB HARDDRIVE…"`），所以等文本再回车永远等不到，只能按**时序**救。真机时序（`startedAt` 起算）：+6.5 s 串口出第一批字，+15 s 的截图里已画完「Press any key to boot from CD or DVD…… / No bootable option / Press any key to enter the Boot Manager Menu」——提示窗口只有 `starting` 之后几秒、约 5 秒宽。`SerialRescueWatcher` 一读到 `starting Boot…<CD 设备>`（`CdBootPrompt.isCdLoaderStarting`：USB 光驱在 edk2 里叫 `USB HARDDRIVE`，scsi/ide 叫 `CD-ROM`）就按 `CdBootPrompt.PRESS_OFFSETS_MS`（0.5 / 2 / 3.5 / 5 / 6.5 / 8 s）用 QMP `send-key ret` 敲回车（独立协程，不挡串口读循环），每拍前先看串口有没有 `: Time out`（有就收手）；末拍后等 2.5 s，仍无超时句判 `answered`（→ `serial.cd_prompt_rescue` 事件 + `BootStage.BOOT_PROMPT`），有就是 `missed`。**只对空盘开**（`CdBootPrompt.autoAnswerEnabled`：`bootFromCd && iso != null && 磁盘写入 ≤ 4 GiB`，预检记 `cd_prompt_auto` 事件；4 GiB 与概览页「安装完成了吗？」同一个常量）：装了系统就不按键，靠那 5 秒超时让固件回落到硬盘。**每一轮**新的 `starting Boot…<CD>` 行都会重新问虚拟盘（`CdBootPrompt.cdLoaderStartCount` 计数 + watcher 的 `diskStillEmpty` 回调现查 `disk.qcow2` 长度）：还 ≤ 4 GiB 才再救一轮（安装程序退出/重启还能重新进安装盘）；第一阶段写完（> 4 GiB）后固件再试 CD 时没人按键 → 回到硬盘上的 Windows。串口读超时不算读失败（`SerialReadErrors.isIdleTimeout`：`IOException("Try again")` / EAGAIN 不计入「连续读失败 200 次」——旧逻辑启动约 5 分钟就 `serial.closed` 退出，真机 22:15:00 复现）。`boot.qmp_fallback`（串口没接上时的盲敲）共用同一开关。处置文案仍要指向「画面」（手动兜底）。**2026-12-24 真机复验（`b6db7ad`，无线调试）：`answered` 生效，App「画面」（内置 VNC，800x600）画出 Windows 11 安装程序，停在兼容性检查（TPM 2.0 + 安全启动，见下条）。**
- **Windows 11 安装程序的 TPM 2.0 / 安全启动检查自动绕过（2026-12-24，`b6db7ad` 真机复验后新增）**：真机截图原文「这台电脑当前不能满足 Windows 11 系统要求：该电脑必须支持 TPM 2.0。该电脑必须支持安全启动。」——默认没开 swtpm、固件也不是 Secure Boot 构建，两项都过不了；点「关闭」退出后机器重启回固件（上一轮看到的「10 分钟后自己重启、随后卡住」= 安装程序退出 + watcher 已因读超时退出且只敲一轮）。`runtime/WindowsUnattend.kt`：`autounattend.xml` 的 windowsPE 阶段 `RunSynchronous` 三条 `reg add HKLM\SYSTEM\Setup\LabConfig`（`BypassTPMCheck` / `BypassSecureBootCheck` / `BypassSecureBoot`），另加 `<DynamicUpdate><Enable>false</Enable></DynamicUpdate>`（跳过检查更新——WinPE 没网卡驱动，第一轮真机复验 22:38 `run-5f624292` 时报错页已消失、但停在这个空白转圈页 18 分钟），装进 1.44 MB FAT12 镜像（根目录 `autounattend.xml`，LFN + 8.3 短名 `AUTOUN~1.XML`）。`LaunchPreflight` 在 `bootFromCd && iso 文件名带 win && !usbDisabled` 时写 `layout.unattendImageFile`（`files/internal/unattend.img`）并记 `win_compat_bypass` 事件/备注；`QemuCommandBuilder` 在 `needsUsb && mediaPath != null` 时追加第二块 `usb-storage`（`-drive if=none,id=aa0,media=disk,readonly=on,format=raw,file=…` + `-device usb-storage,drive=aa0,bus=xhci.0`，无 bootindex）；`QemuLaunchLadder`/`VmSession` 透传 `unattendImage`。除三条注册表命令外不带其它无人值守设置（选版本/分区/OOBE 仍交互）。**2026-12-24 深夜第二轮真机复验（两轮）**：① `run-197fcd18`（新包已带 `DynamicUpdate=false`，argv 挂 `id=aa0`）：`win_compat_bypass` 生效、TPM / 安全启动报错页不再出现，但**仍停在空白转圈页**——看门狗 169 拍全程 `HEALTHY`（vCPU ≈ 107%）、串口停在 277 字节无新输出、14 分钟无进展（`finishedAtEpochMs=null`，该轮无正常收尾记录）；② 摘掉应答盘（`ATTACH_ENABLED=false`）的 `run-e0810c8e`（23:58→00:14）：**同一张空白转圈页**（抓帧 `win3-frame-3/4.png`），16 分钟后用户停止（`exitCode=0`、`STOPPED_BY_USER`；189 拍全 `HEALTHY`、vCPU ≈ 93%、串口同为 277 字节）。**结论：「应答盘触发 ConX 安装体验」的假设被证伪**——有无应答盘都停在空白转圈页，转圈与应答盘无关、根因未解；`WindowsUnattend.ATTACH_ENABLED` 默认改 `false`（`LaunchPreflight` 门控 + `WindowsUnattendTest` 断言），代码与单测保留。顺带：之前报告的「VNC 32x88」是 PowerShell 抓帧脚本里 `[byte] -shl 8` 被截断成 32 的解析 bug，App 内置 VNC 一直 800x600。
- 新增的错误码、注释、文档、UI 文案一律用中文——仓库现有内容全是中文。
- **调试接口**（`docs/debug-api.md`）：Ktor 内嵌 HTTP，只绑 `127.0.0.1:18080`、默认关闭、除 `/health` 外都要 `X-PocketVM-Token`；控制端点另受「允许远程控制」开关门控。不提供 QMP 透传 / 命令执行 / 任意文件读取。改端口/加端点先读文档 §2 红线。

## 真机实测事实（小米 14 Pro / Android 16 / HyperOS，2026-10-22 实测）

`SoC=QTI SM8650`、arm64-v8a、14.8 GB 内存、4 KB 页。链路验证进度：

- **显示链已验证**：UEFI 起来、virtio-gpu 出图 1280x800、VNC 服务正常。
- **输入链已验证**：`usb-kbd`+`usb-tablet` 挂 `qemu-xhci` 可用；`virtio-keyboard-pci` 在这台固件上**收不到按键**（RFB 与 QMP `send-key` 都试过）。所以输入设备用 USB，不用 virtio。
- **介质**：见上面的光驱结论。
- **降级只换光驱、不换输入（2026-10-25 实测）**：`usb-storage` 起步在本机必 SIGILL（exit=132），但把光驱换成 `virtio-scsi-pci` + `ich9-ahci` 后，`usb-kbd`/`usb-tablet` 仍可用——隔离实验里 VNC 方向键把 GRUB 高亮从第一项移到第三项、倒计时停止，Linux 客户机枚举 USB 后 QEMU 存活；同一台机器上 `virtio-keyboard-pci` 则完全收不到键（方向键无反应、倒计时照走）。0.10.9 的降级曾把 `usbInput` 一起改成 false 并写回 config，等于降级一次后键盘永久失效；现已改为只换光驱、输入保持 USB，仅当同一档再次被信号杀死才把输入降为 virtio。
- **停止路径**：客户机已进内核时正常关机 `exit=0`；若还停在引导器阶段，`quit` 路径可能以 SIGILL（exit=132）退出，`stoppedByUser=true`、`stop.done` 仍会正常到达，不算失败。
- **「虚拟机自己关闭」的根因（2026-10-26 定位，0.10.10 修复）**：未打补丁的执行层在 50–282 秒内随机以 `exit=132` 消失，UI 只显示 `EXITED_ERROR`、`failureHint=null`（FailureHints 有意不把 132/139 归类）。tombstone 恒为 `signal 4 (SIGILL), code 2 (ILL_ILLOPN)`，PC 在 bionic `longjmp+460`（`autiasp`），`pac_enabled_keys=0xf`，`x0=x1=3`，18 帧栈（libc → QEMU 0x10c03ac → coroutine → `sigsuspend`）在 App 启动与独立 shell 启动的运行里逐帧一致。这是 PAC 跨线程恢复失败，与客户机、用户操作、OOM 无关；客户端串口日志停在中途且无 panic。补丁版用同一套 argv 跑 11 分钟不崩，并首次进到 **Windows 11 安装程序窗口**（800x600，ramfb）。
- **VNC 密码不可用**：这个 QEMU 构建的加密后端不支持 DES（RFB 3.8 的 VNC 密码就是 DES），所以 `password=on` 会在启动前 exit=1；而 `ConfigValidator` 以 `VNC_LAN_UNAVAILABLE` 在启动前拦下局域网配置 ⇒ **局域网模式不可用**，只有「仅本机 + `adb forward`」是通的。要恢复局域网，得在重建执行层时编入支持 DES 的加密后端。
- **两个很省事的工具链事实**：① shell 能直接执行 APK 里的 `libqemu-system-aarch64.so`（`/data/app/**/lib/arm64/` 是只读+可执行路径，`LD_LIBRARY_PATH` 指过去即可），不用过 App 就能验 QEMU 参数；② 每次重装 APK 都会换掉 `/data/app/~~<hash>/<pkg>-<hash>` 里的哈希，写死的路径立刻过期。

- **2026-11-12 真机收口**：0.11.0 已装；Win11 优化盘 UEFI+ramfb 启动到桌面（pvm/pvm，8 vCPU/8192 MB）；调试接口单测+CI 通过；本机/CI 侧载签名已统一（换 key 后旧包需卸载一次）；硬件加速只读探测、快照（qcow2 内部快照 + vars.fd/TPM）与 GSI 组件拼装（sparse 展开 + GPT 物理分区盘）已落地，单测过；快照真机验证与 GSI 启动链仍待做。

- **2026-11-12 多机同跑（第一版）**：`VmSession` 取消单例、改由 `VmSessionHost` 按 vmId 持有；内存预算（保留 1 GB）、VNC 端口自动避让、保活服务引用计数；单测过、真机验证待做。

**主循环停摆已定位（2026-11-08 真机证实）：系统冻结，不是 QEMU 故障**。MIUI/HyperOS 的 cgroup freezer 把 App 与 QEMU 所在进程组整体冻结（`/sys/fs/cgroup/apps/uid_<uid>/pid_<pid>/cgroup.freeze=1`）：所有线程 parked（S、syscall=-1）、VNC/QMP 失联、App 看门狗同窗停采，解冻后自愈。屏幕亮着 + 前台服务也会被冻。修复：系统电池设置把 PocketVM 设「无限制」（实测持续 `freeze=0`）；App 内以采样间隙（`dtMs > 3×intervalMs`）检测并归因 H4——App 的 SELinux 域读不到 `cgroup.freeze`，只能靠间隙推断，shell 侧可 `cat` 确认。详见 `docs/troubleshooting.md`。判读工具上的坑仍在：**跨 UID 读 `/proc/<pid>/stat` 的 utime/stime 不可靠**（Android 对别的 UID 的聚合值会冻结或为零），要读就逐个读 `/proc/<pid>/task/<tid>/stat`；`wchan`/`io`/`stack`/`debuggerd -b` 被 SELinux 拒绝，卡死点只能靠 App 内部采。真正的 QEMU 内部停摆（H1/H2/H3）尚未在真机复现过——此前两次「停摆」都是冻结。

## 源码比 prose 新（别被过时说明带跑）

- `docs/architecture.md` 的分层图和 ADR-004 已经改成「只产 qcow2，没有 raw 回退」；`QemuEnvironment.resolveQemuImg()` 的注释仍残留「qcow2 失败回退 raw」的旧说法（仅是注释，实现不产 raw）。以代码为准。
- README 的「已知限制」说 VNC 只监听 `127.0.0.1`，实际存在 `VncAccess.LAN`，但校验器以 `VNC_LAN_UNAVAILABLE` 拦下它（缺少 DES 后端），所以只有「仅本机」是通的。
- 测试数量会随分支变化；文档统一写「以 `:app:testDebugUnitTest` 实跑为准」，不要引用历史记录里的旧数字（37/67、14 文件/133 均已作废）。
- README 的「验证状态」记录：真机启动 **已通过**（小米 14 Pro / Android 16），Windows 安装 **已完成并到桌面**（2026-11-12 真机：审计模式建 pvm 账户 + 优化盘，UEFI+ramfb 启动到桌面）。只认有会话证据的结论，不要把沙箱结论当成真机结论，也不要把「进行中」写成通过；P1 验收与 minor 升版是人类 owner 的决策（D4）。

## UI 与构建约定（2026-11-18）

- **图标只用 `material-icons-core`**：扩展图标在 `ui/icons/PocketVmIcons.kt`（15 个 `ImageVector`）。不要再引 `material-icons-extended`：Debug APK 实测会多约 30 MB，且 dex 编译变慢。
- **控制台高频状态**：日志/串口走 `VmViewModel.consoleLog: StateFlow<ConsoleLogState>`，性能采样走 `VmViewModel.metricsByVm: StateFlow<Map<String, VmMetrics?>>`，都不要塞回 `UiState`；`tickLog` 只在 `consoleActive` 时读日志/串口。列表/详情/控制台按需收集 metrics，根界面不再因 1Hz 采样重组。
- 本机 `.\gradlew.bat :app:testDebugUnitTest` 可直接跑全部纯 JVM 单测（当前 65 套件 / 561 用例，6 个依赖宿主机 `qemu-img`/`qemu-io` 的用例按 `assumeTrue` 跳过）；Windows 32K 命令行限制由 `gradlew.bat` 的 PATH 净化 + `Test` 任务的 Manifest Pathing Jar 解决。

## 仓库状态与发布

- **统一侧载签名（2026-11-12）**：本机与 CI 必须用同一把 key，APK 才能互相覆盖升级。私钥**不进仓库**：本地放在 `~/.pocketvm/pocketvm-signing.jks`（或用 `-Ppvm.storeFile` / `PVM_KEYSTORE` 指路径），CI 由 workflow 从 Secret `SIGNING_KEY`（base64）解码到同一位置；`app/build.gradle.kts` 的 debug / perf 优先用 `signingConfigs["sideload"]`，找不到就回退 SDK 默认 debug key（新机器开箱能构建，只是签名不通用）。**CI（`apk-branch.yml` / `release.yml`）缺 `SIGNING_KEY` 时直接失败，不再回退 runner debug key**——2026-11-12 的主包就是回退到 runner 的 `ace986…` key，私钥随 runner 销毁，导致后续 Sideload 包无法覆盖（见 `docs/troubleshooting.md`）。固定口令是 `pocketvm-sideload`（非机密，保护对象是 .jks 文件）。**换 key 后手机上已装的旧包必须卸载重装一次**（签名不同无法覆盖）。**2026-12-26 再次换 key**：0.11.6 起使用新密钥 `CN=PocketVM`（证书 SHA-256 `FD:1B:EF:6D:2C:CB:8F:E7:47:A5:24:AE:72:C3:EB:47:9C:A2:24:82:D6:BC:6E:0C:F2:97:A7:1F:60:2C:14:F7`），本机 `~/.pocketvm/pocketvm-signing.jks` 与 GitHub Secret `SIGNING_KEY` 已同步更新；0.11.1–0.11.5 的 `CN=PocketVM Sideload`（`69c6c571…`）旧包需备份后卸载重装一次。
- 这个工作副本**有 `.git`**（remote `https://github.com/Hinana0325/PocketVM.git`），历史 commit 正常可查（历史作者为 `Hinana0325`）。当前**没有配置** `user.name` / `user.email`，提交时必须显式 `-c user.name="PocketVM-<角色>" -c user.email="<role>@pocketvm.local"`，不要写 git config。**推送链路（2026-10-25 实测）**：github.com:443 可达，但沙箱默认无凭据（`gh` 未登录、沙箱 credential helper 不吐 github.com 凭据、agent-gateway 的 token 服务报 `Connector "github" is not authorized`）。授权形式有两种：① 用户在 CodeBuddy 设置页「连接器」授权 GitHub；② **用户直接给出 token**（0.10.9 即由用户提供 token 推送成功）。拿到 token 后用一次性 URL 推：`git push https://oauth2:${GITHUB_TOKEN}@github.com/Hinana0325/PocketVM.git main`（不动 origin 配置，无需事后清理；token 只经环境变量传递，绝不写进仓库）。这是对外可见的显式动作，未经用户确认不要跑。
- **历史陷阱（0.10.9 收敛时实测，勿再踩）**：远端 main 曾被 `push_via_api.py` 逐 commit 重建，与本地旧历史**消息一一对应但 SHA 全不同**（本地 `d4b8989` ≡ 远端 `82484327`：140 个文件 blob 全部一致，仅 `scripts/release_0.10.5.py`、`release_0.10.6_and_0.10.8.py` 的可执行位被推成 755 而本地是 644）；且本地历史缺远端 0.10.5 及 7 个中间 commit（内容已含在后续 commit 里，累积树等价，无实质丢失）。**收敛方式：`git rebase --onto <远端main> <本地对应commit>` 后 fast-forward 推送，切勿 force push**。判断内容是否等价：API 递归比 tree/blob（本地 `git ls-tree -r -t` vs `GET /repos/Hinana0325/PocketVM/git/trees/<sha>?recursive=1`，注意比 mode 不只是 blob SHA）；git 协议 fetch 全历史在沙箱会卡死（>4 min），`--depth` 浅 fetch 或纯 API 比对快得多，push 增量则只要 1 秒。
- `scripts/push_via_api.py` / `gh-sync.py` 是更早的 API 推送方案（读 `GH_TOKEN`、走 api.github.com git data API），为「git-over-HTTPS 不通 + 工作副本无 .git」的时代而写，两个前提现在都不成立；当前同样卡在拿不到 token。别被 gh-sync.py docstring 里「没有 .git」的旧描述误导。
