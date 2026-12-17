# Android GSI 真机复验方案（P2）

> 状态：研究方案，未实施。基线：main `6de5737`。
> 阶段定义见 [roadmap.md](roadmap.md) 第 7 节：P2 = Android GSI 启动与日志分析，
> **真机复验，不以主机 QEMU 结果代替**。平台口径见 [platforms.md](platforms.md)，
> 实验原始记录见 `research/android-guest/`（M1–M6、B1）。
> 项目分离：OriginOS 7 移植是独立项目，不在本仓库、不与本文记账；
> 本文的 Android 是「用 GSI 做启动测试场景」，与 OriginOS 无关。

## 0. 结论先行

PC 上已经证明的只有一件事：**Guest 侧启动链能走到 zygote，卡在
SurfaceFlinger 的图形 HAL 缺失**。这条结论来自两条不同的 PC 实验线，
且两条线用的镜像、磁盘布局、启动方式都不一样（见 §1.2），
**没有任何一条在手机的产品链路里跑过**。

真机复验因此分两步走，不要一步到位：

1. **R1（先做）**：在真机 shell 里用 App 自带的 `libqemu-system-aarch64.so`
   直跑 PC 实验同款 argv（`-kernel` 直启 + 多盘），不改 App 代码。
   目的只有一个：把「手机 QEMU 11.1.2 + TCG + 真机环境」这一个变量
   与 PC 结果对齐，确认卡点位置不变、日志能取。
2. **R2（后做）**：再把同一套工件塞进 App 产品链路（拼盘单盘 + UEFI），
   逐项补齐 §2.3 列的缺口。R1 没过之前不要动 R2——否则卡住时分不清
   是 Guest 的问题还是 App 链路的问题。

图形路线结论不变：**VirtIO GPU 2D + ANGLE + SwiftShader（`vulkan.pastel.so`）
+ minigbm + drm_hwcomposer** 是唯一短期可行路线（M4 已论证，见 §4），
但三件套（pastel / minigbm / drm_hwcomposer）**一件都还没构建接入**，
所以 R1 的预期终点就是复现 SurfaceFlinger 崩溃循环，不是
`boot_completed`。谁把 R1 的验收写成 boot_completed，谁就是在排假计划。

## 1. 现状

### 1.1 App 侧已落地的

- **GSI 组件拼装**（2026-11-12，实验）：`gsi/GsiAssembler.kt` +
  `gsi/GptDisk.kt` + `gsi/SparseImage.kt`，UI 在 `ui/GsiViewModel.kt`。
  导入 kernel / ramdisk / system / vendor（sparse 自动展开），拼一张
  GPT 物理分区盘（`metadata` 16 MiB / `system` / `vendor` / `userdata`
  1–16 GiB），`qemu-img convert` 转 qcow2 落到 VM 的 `disk.qcow2`。
  单测 `GsiAssemblyTest` 覆盖拼装本身。
- **Android 机型位**：`VmPlatform.ANDROID_ARM64` 已存在，新建时强制
  `virtio-gpu-pci`、内存 ≥ 4 GB、关光驱、隐藏 ISO/驱动盘/磁盘控制器；
  启动时无磁盘直接拦下（`VmSession.kt`），不创建空盘。
- **启动链只有 UEFI 一条**：`QemuCommandBuilder` 固定
  `-machine virt,highmem=on,gic-version=3` + 双 pflash edk2 + 单盘
  （NVMe 或 virtio-blk）。**没有 `-kernel` / `-initrd` / `-append` 通道**，
  kernel 与 ramdisk 导入后只是留存在 `vms/<id>/gsi/`，不参与启动
  （`GsiAssembler.Component` 的 hint 里写明了「先留存，启动链未打通」）。
  唯一的逃生口是 `extraArgs`，但 UI 没有自由文本入口（只有 iOS 恢复模式
  两个开关在写它），且 kernel/ramdisk 路径不在 VM 目录契约内。

### 1.2 PC 实验的两条线（不要混为一谈）

| | 线 A：拼盘实验（2026-11-12） | 线 B：Android Guest（2026-11-15，M1–M6） |
| --- | --- | --- |
| 启动方式 | 单张 GPT 盘（拼盘同款思路） | `-kernel Image -initrd ramdisk.cpio.gz` 直启，多块 virtio-blk 盘（vda…） |
| QEMU | 主机 QEMU（版本未在仓库记录） | AOSP prebuilt 10.2.90，`-cpu max -smp 2 -m 2048`，TCG |
| vendor | 模拟器 vendor（`fstab.ranchu` 带 `logical`，要求 super 分区） | 自建 vendor：SELinux 标签修复、Software KeyMint、E1c 的 `init.qemu.rc` setprop 桥 |
| 结果 | 首阶段→二阶段→zygote / surfaceflinger，SF SIGABRT 循环，**无 tombstone** | 同样到 zygote，SF 崩溃根因已定位到 tombstone 级（见 §1.3），E1c 后失败点移到 ANGLE 选 EGLConfig |
| 工件位置 | 用户 PC `C:/tmp/pvm-gsi/`，不在仓库 | `~/workspace/bootable-ramdisk/` 等，不在仓库（M6 日志已归档 `research/android-guest/artifacts/m6/`） |

两条线共同证明：内核 + virtio 链路通、first-stage 能挂载并 switch_root、
second-stage init / APEX / post-fs-data 能过、zygote 能起。
共同未证明：SurfaceFlinger 稳定运行、`sys.boot_completed=1`、
以及以上任何一步在手机上成立。

注意线 A 的一个可信度折扣（技术方案 §2.2 已标注）：它用的 first-stage
init 二进制未经独立核实。R1 应以线 B 的工件为准，线 A 只作卡点佐证。

### 1.3 已定位的卡点（有证据的）

1. **GPT `PARTNAME` 与 fstab `vdaN` 对不上**（线 A）：first-stage
   `InitDevices()` 按 `uevent.partition_name` 匹配 `basename(blk_device)`，
   拼盘分区名是 `metadata/system/vendor/userdata`，fstab 写的是 `vdaN`，
   匹配失败 → `reboot('bootloader')`。最小解是 cmdline 自映射
   `androidboot.partition_map=vda1,vda1;…`（纯参数，不改镜像）。
   注意线 A 实验盘有 7 个分区（userdata 是 vda7），而 App 拼盘只有
   4 个分区——**自映射参数不能照抄，要按实际分区数重写**。
2. **userdata 未格式化**（拼盘遗漏）：`GsiAssembler` 只在 GPT 里留了
   userdata 分区空间，内容全零（magic 0x0）；metadata 同样是空的。
   线 A 实验里必须给 `/data` 挂一块**已格式化的 ext4** 才能继续，
   且要改 vendor 的 `fstab.ranchu`（去掉 `logical`）和 `/data` 的
   加密标志。App 拼盘三件都没做。`platforms.md` 里「Android 首次启动
   会格式化 userdata」指的是自带引导链的完整镜像，**不适用于拼盘盘**
   ——拼盘盘的 first-stage 不会替你格式化。
3. **SurfaceFlinger 找不到 EGL 实现**（线 B，tombstone 实证）：
   RenderEngine 线程 `eglGetDisplay` → libEGL loader 按
   `persist.graphics.egl` / `ro.hardware.egl` / `ro.board.platform`
   三个属性找实现，三个全空、`/vendor/lib64/egl` 不存在、GSI 无
   SwiftShader EGL、无 Vulkan ICD → `LOG(FATAL)` → SIGABRT，
   约每 19.5 s 一轮，zygote 被 onrestart 连带 SIGKILL。
   **zygote 是受害者，不是原因。** 内核侧 virtio-gpu DRM 已初始化
   （`/dev/dri/card0` minor 0），不是驱动问题；HWC/gralloc 缺失是
   下一道坎，还没轮到。
4. **属性桥缺失**（线 B，M5）：init 不会把 `androidboot.hardware.egl`
   派生为 `ro.hardware.egl`，必须 vendor `init.qemu.rc` 里 setprop
   复制。E1c 补桥后通过：loader 走到 ANGLE（GSI 自带
   `libEGL_angle.so`），失败点移到 `eglChooseConfig`
   （`no suitable EGLConfig found`），因为 ANGLE 没有 Vulkan 后端
   ——缺 `vulkan.pastel.so`。这正是图形三件套的第一件。
5. **附带问题**：audioserver 因缺 audio HAL SIGSEGV 循环（独立问题，
   不阻塞图形链）；Pixel vendor 分支已止损冻结（M6，Boot HAL 被
   SELinux 设备标签挡住），不要在真机复验里复活它。

## 2. 真机复验步骤

目标设备：小米 14 Pro（SM8650，未 Root），与 roadmap 的取舍前提一致。
复验前电池设置把 PocketVM 设「无限制」——HyperOS cgroup 冻结会把
App 与 QEMU 进程组整体冻住（H4 已定位），不设的话长跑必被冻，
且冻结症状和 Guest 卡死长得一模一样，会污染结论。

### 2.1 R1：shell 直跑，复现 PC 结果（不改 App）

**镜像准备**

1. 归集线 B 工件并冻结清单：kernel `Image`、ramdisk cpio.gz、
   system.img（GSI）、自建 vendor 镜像（E1c 版 `vendor-m5-e1c.img`
   为当前基线）、metadata、**已格式化的 ext4 userdata**。
   每件记录 SHA-256。工件现在散在仓库外（`~/workspace/bootable-ramdisk/`
   等），R1 的第一步就是把清单和哈希写进实验记录，否则复验不可复现。
2. userdata 用副本跑，原盘不动——tombstone 事后要从 userdata 提取，
   跑完的盘就是证据，覆盖掉就没了（M3/M5 都是这么做的）。
3. 推送到手机：走 `adb push` 到 App 外部 files 目录或 `/data/local/tmp`。
   注意本机 VM 出口带宽约 2.2–2.4 MB/s，大镜像从 VM 传手机不现实；
   工件在用户 PC 上的就从 PC 直推，不要绕 VM。

**启动参数**

用 App 自带执行层直跑（shell 能直接 exec APK 里的
`libqemu-system-aarch64.so`，`LD_LIBRARY_PATH` 指向 nativeLibraryDir，
AGENTS.md 已验证；注意每次重装 APK 哈希路径会变，脚本里现查现用）：

```text
libqemu-system-aarch64.so \
  -machine virt -cpu max -smp 4 -m 4096 \
  -accel tcg,thread=multi \
  -kernel Image -initrd ramdisk.cpio.gz \
  -append "console=ttyAMA0,115200 androidboot.console=ttyAMA0 \
    androidboot.hardware=qemu androidboot.verifiedbootstate=orange \
    androidboot.vbmeta.device=none printk.devkmsg=on \
    androidboot.cpuvulkan.version=4202496 \
    androidboot.hardware.gralloc=minigbm \
    androidboot.hardware.hwcomposer=drm \
    androidboot.hardware.egl=angle \
    androidboot.hardware.vulkan=pastel \
    androidboot.opengles.version=196609" \
  -drive if=none,id=disk0,format=raw,file=<system> \
  -device virtio-blk-pci,drive=disk0 \
  ...（vendor / metadata / userdata 同理，顺序与 PC 实验一致） \
  -device virtio-gpu-pci \
  -display none -serial file:<serial.log> -monitor none -no-reboot
```

与 PC 的差异只许有三处，且都要记录：`-smp/-m` 按手机给（4 核 / 4 GB
起步，App 的 Android 预设下限就是 4 GB）、QEMU 版本（手机 11.1.2
vs PC 10.2.90）、CPU 型号。`-cpu max` 在手机 TCG 上暴露的特性集与
PC 不同，若 Guest 内核因此异常，退到 `cortex-a76` 对照跑一轮
（Windows 链路已验证 a76 可用），不要直接改其他变量。
SELinux 保持 enforcing，不许用 permissive 绕——M 系列全程 enforcing，
真机降级等于换实验。

**日志抓取**

- 串口：`-serial file:` 全量落盘，这是主证据。判读节点按顺序：
  内核启动 → first-stage mount/switch_root → second-stage init →
  APEX bootstrap → post-fs-data（`vdc checkpoint`）→ zygote →
  surfaceflinger 崩溃轮次与间隔。
- tombstone：停机后把 userdata 副本拉回 PC，`e2fsck` 修复副本后
  debugfs 提取 `/tombstones/`。**只看串口日志判不了 SF 死因**
  （线 A 就是无 tombstone 只能猜），Abort message 才是验收物：
  R1 预期是 E1c 的 `no suitable EGLConfig found`，若退回
  `couldn't find an OpenGL ES implementation`，说明 setprop 桥或
  属性链在真机上断了，先查这个，不要往下走。
- 宿主侧：`adb logcat` 同窗抓 App/QEMU 进程的信号与冻结记录；
  QEMU 退出码单独记（exit=132 是 PAC/usb-storage 类宿主问题，
  与 Guest 无关，别记到 Guest 头上）。

**R1 通过标准**：串口日志走到 zygote，surfaceflinger 崩溃循环的
Abort message 与 PC E1c 一致，QEMU 进程本身不崩、不被冻死。
到这一步只证明「手机能复现 PC 卡点」，不证明 Android 能启动。

### 2.2 R2：进 App 产品链路

R1 通过后才做。App 链路与 R1 的差异就是要逐项补的缺口清单：

| 缺口 | 现状 | R2 要做的 |
| --- | --- | --- |
| 启动方式 | 只有 UEFI pflash + 单盘；无 `-kernel/-initrd/-append` | 二选一：给 Android 机型加直启通道（kernel/ramdisk/cmdline 进 VM 配置），或把 boot 组件做成可 UEFI 引导的形态。前者是启动实验室（roadmap 说属 P2），倾向前者 |
| 磁盘布局 | 拼盘单盘 4 分区（metadata/system/vendor/userdata） | 与线 B 多盘布局对齐，或证明单盘 + `partition_map` 自映射（按 4 分区重写）在真机成立；二选一，别两条都留 |
| userdata | 空分区未格式化，metadata 同样为空 | 拼装时格式化 ext4（或 first-stage 侧格式化，二选一并写清）；fstab 去 `logical`、去 `/data` 加密标志的 vendor 改造要进拼装输入契约，不能靠手工改镜像 |
| vendor 来源 | UI 让用户导入任意 vendor.img | 复验用自建 vendor（KeyMint + setprop 桥 + 标签修复）；用户导入的 ranchu vendor 已知跑不通，UI 文案要如实标注，不能暗示导入任意 GSI 组件就能启动 |
| 显示 | Android 预设已强制 virtio-gpu | UEFI 阶段 virtio-gpu GOP 无线性帧缓冲，固件画面看不到（Windows 链路已实证）；直启通道下无此问题。VNC 只看 Guest 送显结果，SF 没起来之前黑屏是预期，不是故障 |
| 日志 | App 已有 manifest（完整 argv）+ 串口日志 + watchdog 时间线 | 确认 `serialRecovery` 开关打开时串口全量落盘（`logs/run-<id>` 一组）；tombstone 提取流程文档化（停机→拉盘副本→debugfs），App 内不做自动提取 |

R2 的每项改动单独验证、单独提交，不要打包成一个大改动——
这是 M 系列「每轮只改一处、独立 vendor 镜像」的纪律，搬到 App 侧同样适用。

## 3. 预期卡点逐项（真机特有 + 已知卡点在真机的表现）

按大概率出现的顺序：

1. **工件不在手边**：线 B 工件不在仓库，R1 前先归集 + 哈希。
   这是排期卡点，不是技术卡点，但它排第一。
2. **cgroup 冻结**：电池没设「无限制」时 QEMU 进程组被冻，
   串口日志停在中途、无 panic、解冻后自愈。先排除它再谈 Guest。
3. **TCG 性能与时序**：PC 上 SF 约 19.5 s 一崩、guest 时间数百秒；
   手机 ARM TCG 速度不同，崩溃间隔、post-fs-data 耗时都会变，
   判读看事件顺序不看绝对时间。温控降档（性能调度 MODERATE 切能效核）
   会进一步拉长，长跑时记录温控状态。
4. **`-cpu max` 特性差异**：手机 TCG 的 max 与 PC 不同，Guest 内核
   若对某特性敏感会以新方式失败。对照组 `cortex-a76` 备好。
5. **App 内存上限**（Android 17，未验证的最大风险，AGENTS.md 已记）：
   QEMU 子进程与 App 同 UID，4 GB 客户机内存可能触发上限被杀
   （`REASON_OTHER` + `MemoryLimiter:AnonSwap`）。R1 是 shell 直跑、
   不经 App，先绕开；R2 必须实测，`adb shell am memory-limiter status` 可查。
6. **存储路径性能**：VM 磁盘在外部 files 目录（FUSE），qcow2 随机写
   性能与 PC raw 盘差距大，userdata 格式化、APEX 会话、tombstone
   落盘都受影响。R1 用 raw 盘放 `/data/local/tmp` 隔离这个变量；
   R2 再测 FUSE 上的真实表现。
7. **已知 Guest 卡点原样复现**：SF 崩溃循环（Abort message 应与
   E1c 一致）、audioserver SIGSEGV。复现即 R1 通过，不要当新故障修。
8. **图形三件套未构建**：pastel / minigbm / drm_hwcomposer 都还没
   接入（§4），所以 `boot_completed` 在本方案周期内不可达。
   这是最大的预期管理点：P2 复验 ≠ P2 完成（见 §5）。

## 4. 图形路线可行性：VirtIO GPU 2D + SwiftShader/ANGLE

M4 已做三路线比较，结论是路线 A（Cuttlefish `guest_swiftshader`
模式）唯一短期可行，本文不重论证，只核对它在真机上的成立条件：

- **宿主侧零新增依赖**：`virtio-gpu-pci`（2D）App 已在用，
  不需要 virglrenderer / rutabaga / 宿主 GL——手机 QEMU 构建脚本
  没编这些，`-gl`/`-rutabaga` 设备名串存在但运行时可用性未核实，
  路线 B/C 的宿主加速前提在手机上不存在。路线 A 不碰这条线。
- **Guest 侧三件套，来源都是现成的**：
  ① `vulkan.pastel.so`（SwiftShader Vulkan ICD，AOSP
  `external/swiftshader`，装 `/vendor/lib64/hw/`，靠
  `ro.hardware.vulkan=pastel` 发现；LLVM 16 是构建长尾，预计数小时）；
  ② minigbm（allocator-service + mapper，`external/minigbm`）；
  ③ drm_hwcomposer（`hwc3-service.drm`，`external/drm_hwcomposer`）。
  ANGLE 已在 GSI 里，不用构建。B1 审计确认 Cuttlefish vendor 里
  三件套齐全且 pastel 只依赖 bionic 基础库——可作裁剪参照与版本对照，
  但**不能整包搬用**（Pixel 专有 HAL 缺失、SELinux/分区形态不同），
  按组件重组装进自建 vendor。
- **每件单独验收**（M4/M5 已定，照用）：E2 pastel 被 loader 找到且
  ANGLE 能选出 EGLConfig（只看文件存在/属性生效不算数）→
  E3 minigbm 分配成功 → E4 drm_hwcomposer 注册并打开
  `/dev/dri/card0` → 全链 SF 稳定、zygote 不被 onrestart 杀、
  system_server 起、`sys.boot_completed=1`。
- **性能定位**：SwiftShader 是 CPU 光栅化，叠 TCG 是双重 CPU 税。
  目标是「静态画面出图、链路通」，不是流畅可用；帧率只记录实测，
  不承诺目标。宿主加速是远期工作，不进 P2。
- **未核实项**（实施时以实验为准）：ANGLE+pastel 在 API 37 GSI 上的
  实际初始化；minigbm 在 `CONFIG_DMABUF_HEAPS_SYSTEM` 未开的内核上
  走 dumb buffer 是否够用；drm_hwcomposer 对单 scanout、无 EDID
  细节的 virtio-gpu 2D 的行为；Fedora 文档提到的
  `cuttlefish-surfaceflinger.patch` 是否必需（E2 后 RenderEngine
  仍失败再查，不要预设）。

结论：路线 A 在真机上**成立且是唯一选择**，但它是一条还要走
E2→E3→E4 三步构建接入的路线，不是复验时顺手能打开的开关。

## 5. 风险

- **口径风险（最高）**：把「真机复现到 zygote」说成「Android 能启动了」。
  roadmap 与 platforms.md 的口径一直是未到 `boot_completed` 不算能启动，
  复验汇报必须分栏：已复现的卡点 / 未到达的阶段。
- **工件可复现性**：线 B 工件不在仓库、线 A 工件在用户 PC，
  且 Pixel first-stage 是参考样本、最终产品要 AOSP 自建启动组件
  （不依赖 Pixel 专有二进制进分发）。复验结论绑定具体工件哈希，
  换工件等于重验。
- **SELinux 纪律**：全程 enforcing、按 file-contexts 逐项打标签，
  不许 blanket 标 `vendor_file`、不许 permissive 绕过。真机上
  赶进度时最容易破这条，破了结论作废。
- **Software KeyMint 边界**：它只是让 keystore2 不崩的软件实现，
  不等于 TEE/StrongBox；`/data` 加密标志是去掉的，复验盘不承载
  真实用户数据，不要把复验结论外推到加密与完整性。
- **真机环境污染**：冻结、温控、内存上限、FUSE 性能都会伪装成
  Guest 故障。每轮记录宿主状态（电池设置、温控、退出码），
  否则日志不可比。
- **范围蔓延**：复验中顺手做图形三件套、顺手改 App 启动链、
  顺手碰 OriginOS——三件都禁止。R1 只复现，R2 只进产品链路，
  图形三件套是独立的 E2–E4 构建线。

## 6. 验收标准：什么算 P2 里程碑

分两级，不要混：

**P2 复验里程碑（本方案的验收）**——真机证据齐全即达成：

1. R1 在小米 14 Pro 上用冻结工件（清单 + SHA-256 在记录里）跑通到
   zygote，surfaceflinger 崩溃循环的 tombstone Abort message 与
   PC E1c 一致（`no suitable EGLConfig found`），串口日志全量归档。
2. 宿主侧无未解释的 QEMU 崩溃/冻结（退出码、电池设置、温控状态有记录）。
3. R2 至少完成缺口表的前两项决策（启动方式二选一、磁盘布局二选一）
   并落成代码或明确排期；userdata 格式化与 vendor 契约有结论。
4. 日志分析闭环可重复：换一个人按本文步骤能复现同一卡点、
   取到同一 Abort message。

**P2 完成（不在本方案周期内）**：图形三件套接入后，真机上
SurfaceFlinger 稳定运行、zygote 不被 onrestart 杀、system_server
启动、`sys.boot_completed=1`，且经 App 产品链路（不是 shell 直跑）
达成。静态画面即可，触摸/Launcher 交互与性能是其后的事。
版本号按 roadmap 的 D4 节奏，P2 完成才谈升 minor，复验里程碑不升。

## 7. 下一步第一步

**归集并冻结线 B 工件清单（kernel / ramdisk / GSI system /
`vendor-m5-e1c.img` / metadata / 已格式化 ext4 userdata），
逐件记录 SHA-256，写进 `research/android-guest/` 的实验记录，
然后在真机 shell 直跑 R1。**

理由：这是唯一不依赖任何新代码、且能把「PC 结论在手机上是否成立」
这个 P2 核心问题答掉的一步；工件不冻结，后面每一步的结论都不可比。
R1 结果出来之前，不改 App、不构建图形三件套、不动拼盘逻辑。
