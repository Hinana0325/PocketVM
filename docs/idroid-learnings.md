# 借鉴 iDroid 技术到 PocketVM：五项落点研究

> 研究日期：2026-12-18。基线：PocketVM `main` 本地 `6de5737`；iDroid 本地检出
> `10075dd`（`~/workspace/idroid`）。
>
> **许可边界**：iDroid 为 GPL-3.0（见其仓库 `LICENSE`，部分文件标注
> GPL-3.0-or-later）。本文只研究其公开源码与文档所体现的**思路、架构与工程方法**，
> 不复制、不改写其代码、协议表、补丁或素材到 PocketVM（PocketVM 自有代码为 MIT）。
> 后续若要引入任何第三方组件，必须单独走
> [third-party-sources.md](third-party-sources.md) 的来源与许可审查；本文提到的
> QEMU 通道与 Android API 均为上游公开机制，落地时按各自上游文档独立实现。
>
> 本文是研究文档，不改变任何现有行为。文中工作量为粗估级，未经真机验证的判断
> 均已标注。

## 0. 先说清不可比之处

iDroid 与 PocketVM 的执行模型根本不同，借鉴必须先过这一关：

| | iDroid | PocketVM |
|---|---|---|
| 客户机代码 | iOS arm64 代码在宿主 CPU 上原生运行，`ikernel` 以 seccomp 拦截系统调用冒充 XNU，无 CPU 模拟、无 hypervisor | Windows/Linux 在 QEMU `virt` 机型上运行，未 Root 只有 TCG 软件模拟（Windows 启动约 3–8 分钟，见 [architecture.md](architecture.md)） |
| 图形 | Metal 命令经 reims-vgpu / metal2vulkan 翻译到宿主 Vulkan，`AHardwareBuffer` 零拷贝上屏，最高到屏幕刷新率（120 FPS） | `ramfb` 线性帧缓冲（默认）或 `virtio-gpu-pci`（Linux 可选），画面经 QEMU 内置 VNC（RFB）送出，App 不内置渲染器 |
| 宿主能力 | 客户机进程就是宿主进程，定位/相机/传感器经自研 guest daemon + 私有 socket 直达 Android API | 客户机是隔离的整机模拟，只能经 QEMU 设备模型（virtio/USB/网络/串口）与宿主交换 |
| 置备 | `tools/fwprep`（Go）一份实现同时编译为 App 内 `libfwprep.so` 与宿主二进制 | Kotlin 侧 `QemuAssets` / `FirmwareManager` / `DiskProvisioner` / `IsoImporter` 分散置备 |

因此可借鉴的是**工程方法**：帧节奏的测量与丢帧纪律、能力分级与降级阶梯、
把工作前移到置备期、纯函数管线 + 单测、可选组件的校验式按需下载。
不可借鉴的是其具体通道（私有 socket + guest daemon 直连宿主 API）在整机模拟
下不存在对应物——PocketVM 的每条透传都必须先回答「客户机里谁来接」。

### 工作量估级口径

| 级 | 含义 |
|---|---|
| S | ≤1 周，单人，纯 Kotlin/文档，不动执行层构建 |
| M | 2–4 周，可能含少量 QEMU 参数/构建调整，需真机验证 |
| L | 1–3 个月，含客户机侧组件或执行层重建 |
| XL | >3 个月或研究性项目，成败取决于上游/驱动条件 |

### 五项结论速览

| # | 项 | 一句话结论 | 估级 |
|---|---|---|---|
| 1 | 图形帧节奏 | 学测量与丢帧纪律，不学 GPU 翻译；ramfb+VNC 下先做帧统计与客户端节奏，GPU 加速只对 Linux/virtio-gpu 有意义 | S（统计）→ L（内置渲染） |
| 2 | 宿主能力透传 | 剪贴板、共享文件夹可先行（VNC cut-text / 9p·virtiofs 限 Linux），定位/相机/旋转在 Windows 客户机无现成落点，需自研 guest agent 才谈得上 | S–XL 分项 |
| 3 | 启动性能工程 | 客户机启动被 TCG 主导不可比；宿主侧热路径（探针执行、资产解压、降级重试）可借「置备期前移 + 结果缓存 + 分段计时」 | S–M |
| 4 | fwprep 式可测试管线 | PocketVM 已有纯函数 + 386 单测的底子，缺的是置备编排的计划/执行分离与内容校验，补齐即可 | M |
| 5 | 可选组件按需下载 | Sileo 模式（不随包、钉死大小+SHA-256、校验后解包）适合固件变体/驱动盘/guest 工具；QEMU 可执行文件受 W^X 约束不能走下载 | M |

---

## 1. 图形帧节奏

### 1.1 iDroid 怎么做

- **零拷贝上屏**：Metal → Vulkan 在 `gpu-host` 进程完成，每次 swap 的 surface
  画进 `AHardwareBuffer` 直接交给 App 的 layer，无拷贝、按屏幕刷新率呈现
  （iDroid `docs/architecture.md`「Hardware rendering」、`gpu/README.md`）。
  CPU 回退路径走 panel link，帧率上限 60 FPS 且受配置刷新率约束，画面不变
  不发帧。
- **刷新率协商**：`--refresh HZ` 在启动时定下客户机的 display beat，App 同步
  向窗口/layer 请求该刷新率；省电模式开启时宿主侧降到 60 Hz、关闭恢复，
  客户机 beat 到下次重启才变（iDroid `docs/development.md`）。弱 GPU
  （Mali 小 floor 模式）只在该模式下把刷新率压到 60 Hz，过标准 floor 的
  GPU 保持原生高刷（`docs/gpu/mali-panvk.md`）。
- **能力 floor + 分级降级，而非按厂商名分支**：metal2vulkan 启动时检查
  Vulkan 特性 floor；不过 floor 时依次尝试备用驱动（Adreno 740 走 Mesa
  Turnip、Mali Bifrost/Valhall 走 PanVK）、Vulkan 适配层（1.1/1.2 补 1.3
  操作）、small floor（放宽 `shaderOutputLayer`、compute workgroup 512），
  甚至只加速壁纸/相机服务、窗口合成走 CPU。**胜出的驱动/模式记入
  `files/gpu-driver`，下次启动先试它**；App 包或系统版本变化时才重新全试
  （`gpu/README.md`「In the app」「Vulkan adapter」）。
- **Mali 适配的具体纪律**：PanVK 路径下显示缓冲用线性未压缩
  `AImageReader` 缓冲、等 acquire fence（`poll` + EINTR 重试，超时帧丢弃
  不发布）再交给 App，避免 MediaTek SurfaceFlinger 黑帧；内部离屏目标仍开
  AFBC；shader 缓存有界（512 MiB）+ 异步提交线程；驱动身份用
  `driverID` 校验，防止静默回退到厂商驱动冒充 PanVK
  （`docs/gpu/mali-panvk.md`）。
- **帧节奏可测量**：`--trace-frames` 记录每帧 swap/present 的 7 个
  `CLOCK_MONOTONIC` 时间戳（请求开始、生产者等待、锁、投递、拷贝等待、
  present 返回、请求结束），明确区分「拷贝等待含调度与抢锁，不是 GPU
  执行时间，也不是物理上屏时间」；测帧率时用 SurfaceFlinger 的呈现时间戳
  算 cadence，并列出让数字说谎的因素（刚启动、热降频、厂商锁 60 Hz）
  （`gpu/README.md`「Display timing」「Measuring frame rates」）。
- **输入与帧的耦合**：90 Hz 以上且客户机/显示同频时，单指拖动等
  SurfaceFlinger 提交上一帧，最多等一个刷新周期，移动续期 40 ms、抬手
  用半刷新上限——即**宁可丢/等一帧，不排队积压**。

### 1.2 PocketVM 现状

- 默认 `ramfb`：哑线性帧缓冲，无客户机驱动，默认 800×600、经固件设置升
  1024×768 并持久化在 vars pflash。选它是因为 virtio-gpu 的 GOP
  `FrameBufferBase/Size` 为 0，Windows Boot Manager 会解引用 NULL 崩溃
  （gdbstub 实测，见 `DisplayDevice` 注释，
  `android/app/src/main/java/dev/pocketvm/core/model/VmConfig.kt`）。
  Linux 客户机可选 `virtio-gpu-pci`（1280×800，DRM 驱动可用）。
- 显示出口只有 QEMU 内置 VNC（仅绑 `127.0.0.1`），App 不内置渲染器
  （ADR-002，[architecture.md](architecture.md)）；`QemuCommandBuilder`
  只拼 `-device ramfb|virtio-gpu-pci` 与 `-vnc`，无刷新率、更新节奏、
  脏矩形相关参数。帧节奏完全由 QEMU VNC 服务端与外部 RFB 客户端决定，
  App 侧无任何帧统计（看门狗只探 VNC banner 是否响应）。
- 瓶颈不在上屏拷贝，而在 TCG：客户机 CPU 是软件模拟，Windows 桌面本身
  的重绘速率就远低于 60 FPS。任何「120 FPS」式目标在此模型下不成立。

### 1.3 落点方案

分三步，前两步不动执行层：

1. **帧统计先行（S）**：在 App 内置或外置 RFB 客户端探针中记录帧到达
   间隔、脏矩形面积占比、编码类型与字节数，写入现有诊断体系
   （`run-<id>.watchdog.jsonl` 同级新增帧统计摘要）。口径学 iDroid：
   区分「帧到达」与「上屏」，标注热降频/厂商锁帧等干扰因素。没有这组
   数字之前，不做任何节奏调优承诺。
2. **客户端节奏纪律（M，前提是做内置 RFB 客户端）**：若未来 App 内置
   VNC 客户端渲染（当前 ADR-002 明确不内置，需先改决策），节奏规则照
   iDroid 的纪律独立实现：以 `Choreographer` 的 vsync 为节拍、只保留
   最新一帧（迟到帧直接丢弃不排队）、分辨率/编码按实测帧间隔自适应
   降档（如持续 >100 ms/帧时降分辨率或切更省带宽的编码）、后台/息屏
   停止请求增量更新。ramfb 分辨率固定，旋转/缩放只能在客户端做。
3. **GPU 加速只对 Linux 线评估（L–XL，研究性）**：virtio-gpu 的 3D
   （virglrenderer / Venus）需要执行层重建带入对应后端 + 客户机驱动；
   Windows 无 virtio-gpu 3D 驱动，ramfb 路线没有 GPU 加速落点。评估时
   学 iDroid 的 floor 方法：先定义特性 floor 与降级阶梯（3D → 2D blit
   → ramfb），胜出模式按「包版本 + 系统版本」缓存，下次启动先试；
   Mali/Adreno 差异以 Vulkan 特性检查判定，不写厂商名分支。小米 14 Pro
   为 Adreno 750，Mali 适配对当前目标机不直接相关，但 floor 方法对
   未来机型矩阵有用。

明确不做：把 Metal/Vulkan 翻译层思路搬到 Windows 客户机——客户机里
没有可翻译的图形 API 入口，Windows 基本显示驱动只写线性帧缓冲。

### 1.4 工作量与风险

- 估级：统计 S；内置客户端节奏 M（且需先推翻 ADR-002）；Linux GPU
  加速 L–XL。
- 风险：① 在 TCG 瓶颈下调帧节奏收益上限低，易把「客户端流畅」误报为
  「客户机流畅」——统计口径必须分开；② 内置 RFB 客户端是长期维护面
  （编码、输入法、触控映射），与「VNC 是显示 API」的现有定位冲突；
  ③ virgl/Venus 在 Android 未 Root 环境的可用性未经验证，可能重演
  Android Guest 图形线（VirtIO GPU 2D + SwiftShader/ANGLE，E1c 后卡在
  EGLConfig）的卡点，两条线不要重复投入、结论要互通。

### 1.5 验收标准

- 帧统计能在真机 Win11 桌面空闲/拖窗口两种场景产出帧间隔中位数与
  P95、脏矩形占比，并注明测量口径与干扰因素；数字可复现（同场景
  两次测量偏差有解释）。
- 若做内置客户端：迟到帧丢弃有计数、后台停止增量请求有日志证据；
  不以 FPS 单指标验收，以帧间隔分布验收。

---

## 2. 宿主能力透传

### 2.1 iDroid 怎么做

模式统一：**Android 侧 Link 类采集 → 私有 Unix socket → ikernel 共享
arena → guest daemon 以客户机原生接口转交**，且处处带权限与生命周期
纪律：

- **定位**：`LocationLink.java` 仅在 App 前台时把 Android 融合定位
  fix（含时间戳）经 battery link 送入，ikernel 只对带特定 entitlement
  签名的 `idroid-location` 暴露，guest 侧以 CoreLocation 的模拟定位
  交给 `locationd`；有 GPS 配件时停模拟、断开 2 秒后恢复。App 仍按
  iOS 权限向 `locationd` 请求，宿主不绕过客户机权限模型。
- **文件**：用户在设置里授权一个 Android 文件夹（只读），iOS Files
  经 `guest/share` 的 File Provider 扩展浏览；停止共享只阻断新读，
  已下载到 iOS 的副本不回收——边界在 README 明说。IPA 安装同理走
  inbox + guest daemon 建容器。
- **剪贴板**：`guest/clipboard` 按需纯文本 helper，Android 侧
  `GuestClipboard.java` 处理深睡计时与前台 App 恢复；只做文本、
  按需触发，不做常驻双向同步。
- **相机**：`guest/camera` 为 Camera2 provider，fwprep 按宿主枚举的
  前后摄 YUV 输出生成配置并发布 IOKit 服务；NV12 预览/静态图经本地
  socket，socket 写阻塞时只留最新预览帧、静态图保序；首次请求才弹
  Android 相机权限；硬件 AVC 编码走 Android MediaCodec，失败回退
  软件编码。
- **旋转/传感器**：加速度计/陀螺仪/磁力计按客户机请求的速率开启
  （不用不开），样本换算为 iOS 单位与时间经 panel link 送入；
  设备朝向由重力推导、变化时才发，`locationd` 据此转屏；Android
  自动旋转锁与 iOS 控制中心方向锁双向同步，且只改 App 窗口方向、
  不需 `WRITE_SETTINGS`。

### 2.2 PocketVM 现状：客户机孤岛

- 已通的宿主↔客户机通道只有：VNC（显示+键鼠）、QMP（控制面）、串口
  socket（固件控制台/救援）、用户态 NAT + hostfwd（网络）、SSH 控制台
  （经 hostfwd 连客户机 sshd）。性能仪表明确「无需 guest agent」
  （`VmMetrics.kt`）。
- 无剪贴板同步（App 内剪贴板只用于复制 VNC 地址/诊断文本）、无共享
  文件夹、无定位/相机/传感器透传、无显示旋转/动态分辨率。SPICE
  未编入执行层、App 无客户端，spice-vdagent 路线当前不存在
  （[architecture.md](architecture.md)）。
- QEMU 构建明确 `--disable-guest-agent`（见
  [inferno-android.md](inferno-android.md) 的构建参数记录），即 qga
  二进制不在包内；virtio-serial 通道也未在 `QemuCommandBuilder`
  中声明。

### 2.3 QEMU 通道可行性（逐项）

前提共识：整机模拟下每条透传 = QEMU 设备/通道 + **客户机侧驱动或
agent**。Windows 客户机只有微软自带驱动 + 用户可装的 virtio-win；
Linux 客户机驱动齐全但需发行版内核模块在场。

| 能力 | 候选通道 | Linux 客户机 | Windows 客户机 | 估级 |
|---|---|---|---|---|
| 剪贴板（文本） | RFB cut-text（VNC 协议自带，QEMU 服务端支持） | 取决于 RFB 客户端 | 同左；QEMU VNC 的剪贴板需客户端配合，外部客户端行为不可控 | S（验证）/ M（内置客户端时） |
| 共享文件夹 | virtiofs（需 virtiofsd 守护进程） | 可行：内核 virtiofs 驱动成熟；但 virtiofsd 是独立二进制，Android 上需打包为 `lib*.so` 并解决其沙箱/权限 | 无官方驱动（WinFsp 的 virtiofs 为实验性第三方），不可靠 | L（Linux）/ 不做（Windows） |
| 共享文件夹 | virtio-9p（`-fsdev` + `virtio-9p-pci`） | 可行：9pnet_virtio 常见；性能弱于 virtiofs，语义有损（权限/锁） | 无驱动 | M（Linux only） |
| 共享文件夹 | SMB 经用户态 NAT（QEMU `smb=` 需宿主 smbd） | 可行但需宿主侧 SMB 服务 | 原生支持网络驱动器 | M–L，宿主服务维护面大 |
| 文件投递（单向） | 只读 ISO/虚拟 U 盘热挂、hostfwd + 客户机服务 | 可行 | 可行（现有 CD 通道即先例） | S–M |
| 通用 agent 通道 | virtio-serial + qga（需重建执行层启用 guest-agent 并在客户机装 qemu-ga） | qemu-ga 常见包 | qemu-ga 有 Windows 版（virtio-win 附带） | M（通道） |
| 定位 | qga 无定位命令；需自研 guest agent 写客户机定位 API，或伪造 GPS 串口（NMEA over virtio-serial/USB 串口） | gpsd 可吃 NMEA | Windows 定位平台不吃裸 NMEA，需驱动/agent | L–XL |
| 相机 | USB 摄像头透传（`usb-host` 需宿主 USB 权限与设备节点，未 Root 基本不可行）；QEMU 无通用虚拟摄像头设备 | — | — | XL / 不做 |
| 旋转/动态分辨率 | virtio-gpu scanout 尺寸协商 + RFB DesktopSize | DRM 可响应 | ramfb 固定分辨率，Windows 基本显示无动态模式 | M（Linux）/ 不做（Windows ramfb） |
| 传感器/电池 | ACPI 电池（QEMU 有限支持）、自研 agent | 部分 | 部分 | L，收益低 |

### 2.4 落点方案

按「客户机侧零安装优先」排序：

1. **剪贴板先验证后承诺（S）**：真机验证现有 QEMU VNC + 主流 RFB
   客户端的 cut-text 双向行为，结论写进文档；若未来做内置客户端，
   学 iDroid 纪律：只做纯文本、用户显式触发或前台时同步、大小上限、
   不做图片/文件剪贴板。
2. **共享文件夹分客户机**：Linux 线做 virtio-9p 只读共享（M，用户
   选目录、只读默认、停止共享即断开新读，边界文案学 iDroid 明说
   「已拷入客户机的副本不回收」）；virtiofs 作为 9p 验证后的升级项
   单独评估 virtiofsd 打包。Windows 线不做文件系统共享，改做
   **单向文件投递**（S–M）：把用户选的文件打包为只读 ISO/虚拟盘
   热挂或下次启动挂载，复用现有 CD 通道经验。
3. **agent 通道预留（M）**：下次重建执行层时评估启用 guest-agent
   并在 `QemuCommandBuilder` 增加可选 virtio-serial + qga 通道
   （默认关、纯函数拼参 + 单测）。它本身不透传任何能力，但为
   剪贴板增强、客户机关机/快照一致性、未来定位 agent 留门。
   启用前先确认构建体积与攻击面（qga 命令集需在客户机侧裁剪）。
4. **定位/相机/旋转明确不做（当前阶段）**：定位与相机在 Windows
   客户机无现成落点，自研 agent + 驱动的投入与开发者实验室定位
   不匹配；旋转只在 Linux + virtio-gpu 线随动态分辨率一起评估。
   若未来定位要做，学 iDroid 的权限纪律：仅前台、首次请求才申请
   Android 权限、客户机侧仍走其原生权限模型、fix 带原始时间戳。

### 2.5 风险

- 共享文件夹是数据外泄面：客户机可读宿主目录，默认只读、用户显式
  选目录、路径不落日志；9p 的权限语义有损，写共享另行评审。
- virtiofsd/qemu-ga 等新二进制都要过 W^X 打包（`lib*.so` +
  `useLegacyPackaging`）与第三方许可审查。
- 外部 RFB 客户端行为不可控，剪贴板「支持」结论必须绑定实测的
  客户端与版本，不写泛化承诺。

### 2.6 验收标准

- 剪贴板：真机记录至少一个外部客户端的双向文本结果（成功/失败
  均可），文档结论与实测一致。
- 9p 只读共享：Linux 客户机可列目录/读文件，宿主侧改文件后客户机
  可见性有实测说明；停止共享后新读失败；Windows 配置不出现该选项。
- agent 通道（如做）：默认关时 argv 与现行一致（单测锁定），开启时
  qga `guest-ping` 在装了 qemu-ga 的客户机有响应。

---

## 3. 启动性能工程

### 3.1 iDroid 怎么做

核心是**把工作从启动热路径搬到置备期，并让启动期只做查表**：

- 一次性置备：dyld shared cache 在安装期 rebase 到 slide 0、重写
  线程指针与 ISA 兼容指令，启动时不再处理；IOKit registry 由设备树
  编译成 `registry.bin`，启动时只刷新旧版；launchd job cache 预先
  生成，缺失硬件的 daemon 在 Data 卷置备时就禁用、锁屏关闭，避免
  启动后等不存在的服务（`docs/architecture.md`「Firmware
  preparation」）。首次启动数分钟（迁移 49 个系统 App），后续
  <1 分钟到主屏。
- 懒加载：`pacga` 采用懒重写，只碰真正执行的页，不预扫全缓存
  （`docs/pacga.md`）；传感器按客户机请求速率开启、音频只在播放时
  传输、定位只在前台——**不用不开**。
- 结果缓存：GPU 胜出驱动/模式记入 `files/gpu-driver`，下次先试，
  包/系统变化才重探（见 §1.1）；PowerVR 的 pipeline cache 让二次
  打开屏幕免编译卡顿。
- 不与启动抢 CPU：开机动画默认禁用，理由直说「60 FPS 重绘不与
  iOS 启动抢 CPU」。
- 分段计时：`fwprep install` 每步报耗时到 stderr，进 CI 日志与
  App 的 `fwprep.log`；慢启动的排查口径是「多半在等挂死/崩溃
  循环的 daemon」，看 watchdog 触发点而非盲目优化。

### 3.2 PocketVM 现状

启动分三段，量级完全不同：

1. **App 冷启动**：Hilt/Room/DataStore 官方栈，已做 UiState 解耦、
   日志增量读等优化（[optimization-plan.md](optimization-plan.md)）。
2. **宿主侧 VM 启动**（点启动 → Running）：`QemuEnvironment.resolve()`
   扫描 `nativeLibraryDir` 并**真的执行**每个候选二进制 `--version`
   探针（含 qemu-img、静态探针），无结果缓存；`QemuAssets` 首次
   解压固件（3 份 64 MiB pflash，gzip 约 3.4 MB）与 `-L` 数据，
   靠 marker + 哨兵文件短路；`FirmwareManager` 校验等长、
   `DiskProvisioner.ensure()` 建盘/检查（`qemu-img check` 可能
   修盘）；`QemuLaunchLadder` 标准→兼容→最小逐档试，每档 QMP
   握手 + 2.5 秒稳定窗口，失败档的成本全额计入启动时间。
3. **客户机启动**：TCG 下 Windows 3–8 分钟，宿主侧优化对其占比
   可忽略；已有 manifest + 启动报表（`SessionReport` 聚合
   started→QMP、started→Running 中位数与成功率），但**没有
   预检各步的分段耗时**，慢在哪一步无数据。

### 3.3 落点方案

1. **分段计时先行（S）**：manifest 增加宿主侧各步耗时（探针、资产
   解压、固件校验、磁盘置备/检查、fork、QMP 握手、稳定窗口、
   降级档位与每档耗时），`SessionReport` 聚合中位数。口径学
   iDroid：每步报耗时、进诊断包；先有数据再谈优化（见 §6 第一步）。
2. **探针结果缓存（S）**：`QemuEnvironment.resolve()` 的执行探针
   结果按「App 包版本 + 系统 build + nativeLibraryDir 路径」缓存
   （学 `files/gpu-driver` 的失效条件），命中时跳过重复 exec；
   缓存失效或启动失败时自动全量重探并回写。注意保留「探针靠执行、
   不靠存在性」的现有原则——缓存的是执行结论，不是文件存在性。
3. **置备前移（S–M）**：固件解压、`-L` 数据完整性校验等一次性
   工作从「点启动」前移到「App 首次打开/升级后后台」完成并落
   marker，启动热路径只查 marker + 哨兵；磁盘 `check` 只在上次
   非正常退出时跑（现有逻辑已接近，确认无正常路径误触发）。
4. **降级档位记忆（S）**：某设备上标准档稳定失败、兼容档胜出时，
   按设备指纹记住胜出档下次先试（学 GPU 驱动记忆），包/系统变化
   时失效；手动锁定档位时不覆盖用户选择。避免每次启动先付一档
   失败 + 2.5 秒窗口的成本。
5. **不用不开（S，审查项）**：看门狗、性能采样、日志轮询已做
   可见性裁剪；再审一遍启动窗口内与 QEMU 抢 CPU 的宿主工作
   （动画、预加载、诊断聚合），能延后到 Running 之后的延后。

明确不做：承诺客户机启动时间改善——TCG 主导，宿主侧优化只改善
「点启动到 QEMU 起来」的体感与失败归因速度，文案不得混淆。

### 3.4 风险

- 缓存探针/档位若失效条件写错，会把「环境已变」误判为「仍可用」，
  表现为启动失败且归因困难；必须有失败自动失效 + 诊断可见。
- 置备前移到后台与 Android 后台限制冲突时，退化为「首次打开
  前台完成」，不强求 WorkManager 保证时效。

### 3.5 验收标准

- 启动报表能给出宿主侧各步中位数耗时与降级档分布，真机数据
  （小米 14 Pro）至少覆盖冷/热各 5 次启动。
- 探针缓存命中时启动日志明确标注，包升级后首启自动重探；
  人为破坏缓存后能自愈且不误报成功。
- 优化前后对比只报宿主段耗时，不报客户机段。

---

## 4. fwprep 式可测试管线

### 4.1 iDroid 怎么做

- **单一实现、双端运行**：`tools/fwprep`（Go + cgo）是固件置备的
  唯一实现，编译为 App 内 `libfwprep.so` 与宿主二进制
  `build/host/fwprep`，电脑侧脚本与手机侧走同一份代码，杜绝
  两处逻辑漂移。
- **步骤化管线**：`install`（解包）→ `cache`（共享缓存重写）→
  `registry`（IOKit 注册表）→ `data`（Data 卷）→ `job`
  （launchd 任务）各为独立子命令，可单独重跑、增量应用（如对
  已置备缓存增量打补丁不必重解固件）；每步报耗时。
- **先校验、后写入**：Sileo 管线在写任何字节前先验两个下载文件的
  大小 + SHA-256（§5）；包任务/IOKit 服务的清单先过滤（重名
  label、缺程序、与系统同名者剔除并逐条记录原因到
  `fwprep-job.log`），冲突不静默吞掉。
- **纯函数 + 单测组织**：`tools/fwprep` 下 17 个 `*_test.go`、
  约 125 个 `func Test*`（本地检出实测计数），与被测文件同目录
  一一对应（`sileo.go`/`sileo_test.go`、`pkgjobs.go`/
  `pkgjobs_test.go` 等）；解析、清单过滤、身份生成等纯逻辑先抽
  成可测函数，IO 留在边缘。另有 `tests/guest`（客户机内自检
  程序）与 `tests/host`（ikernel 部件、设备上跑）分层。

### 4.2 PocketVM 现状

底子不差，缺口在编排层：

- 已有纯函数典范：`QemuCommandBuilder`（纯 argv 构建）、
  `ConfigValidator`、`SessionReport` 聚合、`MemoryReservation`、
  `VncPortAllocator` 等均已抽离并有单测；已有成规模纯 JVM 单测
  （数量以 `:app:testDebugUnitTest` 实跑为准），
  `android/app/src/test` 下 46 个测试文件（本次检出实测）。
- 置备编排仍散在带 Android 依赖的对象里：`QemuAssets`（object +
  `Context` + marker 版本手工递增 v4→v7、哨兵文件防短路）、
  `FirmwareManager`、`DiskProvisioner`（已用 provider 构造支持
  纯 JVM 测试）、`IsoImporter`、GSI 拼装；`VmSession` 仍持有
  预检编排（1476 行，预检与 Apple 链路未拆，见优化方案 P1.4）。
- 缺：置备的**计划/执行分离**（先算出要做什么、校验什么，再执行）、
  输入内容校验（固件/资产只有大小与哨兵，无哈希）、步骤耗时与
  结构化结果（成功/跳过/剔除及原因）、同一管线在宿主侧可跑
  （如 CI 里预检资产完整性）。

### 4.3 落点方案

不引入 Go、不做双端二进制（PocketVM 置备全在 Android 侧，宿主侧
只有构建脚本），借的是组织方法：

1. **置备计划纯函数化（M）**：新增 `ProvisionPlan` 纯逻辑层——
   输入（资产清单、目标目录现状快照、配置）→ 输出有序步骤列表
   （解压/校验/建盘/写 marker，每步含前置条件与跳过理由）；
   执行器只按计划做 IO 并回报每步结果与耗时。计划生成全单测
   覆盖（首次、升级、marker 在但哨兵缺失、用户自备固件共存等
   现有真实案例直接转测试用例）。
2. **内容校验替代哨兵猜测（S–M）**：资产清单随包附带每文件
   大小 + SHA-256（构建期生成），置备时校验后才写 marker；
   marker 版本手工递增改为清单哈希驱动，清单变则自动重跑对应
   步骤。校验失败的处置学 fwprep：不写半成品、逐条记录原因。
3. **结构化置备报告（S）**：每步结果（done/skipped/failed +
   耗时 + 原因）进 manifest/诊断包，与 §3 分段计时共用一套
   记录格式；失败归因不再靠翻日志猜。
4. **测试组织对齐（S，持续）**：新置备逻辑遵循「纯函数文件 +
   同名 Test 文件」一一对应；依赖宿主工具的用例继续用
   `assumeTrue` 跳过并注明，不假装覆盖。

### 4.4 风险

- 重构置备编排触碰首次启动与升级路径，回归代价高：必须以现有
  marker/哨兵行为的特征测试（characterization tests）先行，
  计划层与旧路径并行验证后再切换。
- 哈希校验增加首次解压耗时（3 份固件解压后各 64 MiB），需实测；
  可只校验压缩态文件哈希，解压后查大小。

### 4.5 验收标准

- 计划层单测覆盖：首次安装、包升级（清单变化）、哨兵缺失自愈、
  用户自备固件不被覆盖、校验失败不写 marker 五类场景。
- 置备报告在诊断包中可见每步结果与耗时；旧 marker 升级路径
  真机验证一次（覆盖安装后固件仍可选、VM 可启动）。

---

## 5. 可选组件按需下载

### 5.1 iDroid 怎么做（Sileo 模式）

- **不随包携带**：Procursus bootstrap 与 Sileo 本体都不进 APK，
  用户打开设置开关时才从各自上游下载（`tools/fwprep/sileo.go`
  文件头注释明说）。
- **钉死输入**：代码内清单钉死每个文件的 URL、大小、SHA-256，
  注释要求「新版本 = 新 URL + 大小 + 校验和一起换」；组装 tar
  前先逐个校验，任一不符直接报错、不写出半成品。
- **组装而非裸装**：校验后把 bootstrap 与包合并成一个 tar，
  补齐 dpkg status 与文件清单、替换不适配的命令，App 再解包
  到 `/private/var/jb`；包的 launchd 任务/IOKit 服务在每次
  启动前由 `fwprep job -packages` 过滤后注入，开关关掉或安全
  启动时全部移除——**可选组件可完整关闭且不留残留行为**。
- 同一模式也用于固件本体：APK 不含 Apple 软件，安装时从 Apple
  CDN 按 HTTP Range 只下需要的 3 个 IPSW 成员（约 11 GB，可
  续传、按 ZIP CRC 校验），或读用户本地 IPSW。

### 5.2 PocketVM 现状

- 随包携带：两个 QEMU 执行层（主线 + Inferno，各约 20 MB
  `lib*.so`）、依赖闭包、swtpm 相关库；assets 内固件 3 份
  （gzip 合计约 3.4 MB，解压各 64 MiB）、`qemu`/`qemu-ios`
  数据各约 1.3 MB（本地检出实测）。APK 体积主要由执行层决定。
- 无任何按需下载：固件变体（Secure Boot 版）靠用户手动导入；
  VirtIO 驱动 ISO、Windows/Linux ISO 全靠用户自备导入；
  WorkManager 目前只做日志清理。
- 硬约束：Android 10+ W^X 下，只有 `nativeLibraryDir` 里的
  `lib*.so` 可执行，下载到 `filesDir` 的可执行文件无法 exec
  （[architecture.md](architecture.md)）。**QEMU 执行层本身
  不能走「下载后运行」**，除非走 Play 动态交付/分包安装等
  系统通道（当前侧载分发模式下不成立）。

### 5.3 落点方案

适合按需下载的是**数据型组件**，模式照 Sileo 纪律独立实现：

| 候选组件 | 现状 | 按需下载收益 | 注意 |
|---|---|---|---|
| 固件变体（Secure Boot、旧版兜底） | 3 份随包 + 手动导入 | 随包只留默认 1 份，其余按需；新固件不必发版 | 校验后仍须满足 64 MiB 等长约束；默认固件必须随包保底离线可用 |
| VirtIO 驱动 ISO（virtio-win） | 用户自备 | Windows 安装体验大改善 | 上游许可与再分发条款需审查；优先链上游官方地址而非自托管镜像 |
| guest 工具包（qemu-ga、剪贴板/agent 工具） | 无 | 为 §2 的 agent 通道供货 | 客户机内安装仍需用户操作，下载只解决「拿到文件」 |
| Linux 云镜像/安装 ISO | 用户自备 | 降低上手门槛 | 体积大、镜像源可信度与许可逐项审查；只提供官方源清单 + 校验，不自托管 |
| Inferno/iOS 数据资产 | 随包 | 不用 iOS 线的用户免带 | 执行层 `.so` 不能下载，收益只限数据部分，评估后再定 |
| QEMU 执行层 | 随包 | — | **不做**：W^X 约束，见上 |

通用机制（M）：

1. **组件清单**：随包钉死每个组件的 id、版本、URL、大小、
   SHA-256、兼容的 App/执行层版本范围；清单更新随 App 发版，
   不做远程清单拉取（避免供应链面扩大；若未来要做，需签名）。
2. **下载与校验**：Range 续传、临时文件落盘、大小 + SHA-256
   校验通过后原子改名入位；校验失败删除临时文件并明说原因，
   不留半成品（学 Sileo「校验前不写任何字节」到最终位置）。
3. **可关闭可删除**：设置页列出已下载组件与占用，可单独删除；
   删除/关闭后行为回到未下载状态（如固件回落默认份），不留
   残留配置指向缺失文件（校验器已有固件缺失报错路径，复用）。
4. **离线保底**：默认固件与 `-L` 数据永远随包，无网也能完成
   首次启动；按需组件全部是增强项。

### 5.4 风险

- 供应链：URL 钉死 + 哈希校验是底线；上游换文件（同 URL 不同
  内容）会导致校验失败而非静默装错，这是期望行为，但需在
  文案里给用户可懂的解释与重试路径。
- 许可：virtio-win、Linux 镜像等再分发/直链条款逐项审查后
  才能进清单；Windows ISO 不可再分发，只引导用户自备。
- 存储：大组件下载前查可用空间，下载中可取消，临时文件纳入
  现有日志/临时文件清理策略。

### 5.5 验收标准

- 任一组件：断网/中断后可续传，校验失败不入位且有明确报错，
  删除后 App 行为与未下载一致（配置校验不报悬空引用）。
- 清单中每个 URL 的许可审查结论记录在
  [third-party-sources.md](third-party-sources.md)。
- 无网全新安装仍可完成首次启动到固件画面（默认固件随包）。

---

## 6. 优先级与下一步第一步

综合收益/风险/依赖，建议顺序：

1. **§3 分段计时 + §4 置备报告**（共用记录格式，先有数据）；
2. **§2 剪贴板验证、文件投递**（零客户机安装的透传）；
3. **§5 组件清单机制**（先固件变体，后驱动 ISO）；
4. **§1 帧统计**（为内置客户端决策提供数据）；
5. **§2 Linux 9p 共享、agent 通道**（随下次执行层重建评估）；
6. Linux GPU 加速、定位、相机：研究项，不排期。

### 下一步第一步（可直接开工的一件事）

**给宿主侧启动加分段计时并进启动报表**（S，纯 Kotlin + 单测）：

- 范围：`VmSession` 预检各步（探针、资产、固件、磁盘、fork、
  QMP、稳定窗口、降级档）记录耗时到 manifest；`SessionReport`
  增加各步中位数聚合；诊断页展示。聚合逻辑纯函数化并补单测，
  不改任何启动行为、不动执行层。
- 为什么先做它：§1 帧节奏、§3 探针缓存/档位记忆、§4 置备
  管线三项的收益判断都缺宿主侧分段数据；这一步零行为风险，
  且产出的数据直接决定后续三项做不做、做哪步。
- 验收：真机冷/热启动各 5 次，报表给出各步中位数；单测覆盖
  聚合（含缺步、降级多档样本）；启动行为与现行一致（argv、
  档位选择不变）。

## 7. 总验收标准（本文档的落地门槛）

- 五项中任一项进入实现前，须有对应小节的验收标准转成任务
  清单，并标注真机验证项；未验证结论不写「已完成」。
- 任何新第三方组件（virtiofsd、qemu-ga、驱动 ISO、镜像源）
  先过许可审查并登记 third-party-sources，再写代码。
- 涉及执行层重建的项（agent 通道、GPU 后端、DES 等）合并
  评估、一次重建多项收益，不为单项反复重建。
- 对外文案（README/设置页）只承诺实测过的能力：帧率、剪贴板、
  共享、启动时间均绑定实测场景与版本。
