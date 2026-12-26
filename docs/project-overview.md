# PocketVM 项目全景

## 一句话定位

**在未 Root 的 ARM64 Android 手机上，用 QEMU TCG 软模拟运行 Windows / Linux / iOS 虚拟机；Linux 还可选 Android 官方 AVF（pKVM）硬件加速执行层。**

> [!IMPORTANT]
> 目标设备：小米 14 Pro（骁龙 8 Gen 3），未 Root。已在真机上完成 Windows 11 ARM64 从安装到桌面的全流程。

---

## 架构总览

```mermaid
flowchart TD
    subgraph UI["Compose UI"]
        A["VmListScreen / VmConfigScreen / ConsoleScreen"]
        B["VmViewModel"]
    end

    subgraph Runtime["运行时层"]
        C["VmSession — 进程所有者 / 预检 / 生命周期"]
        C1["QemuLaunchLadder — 降级阶梯 + QMP 健康窗口"]
        C2["SerialRescueWatcher — 串口监听 / UEFI Shell 救援"]
        C3["LiveSnapshotController — savevm / loadvm"]
        C4["VmWatchdogController — 运行期采样"]
        D["QemuCommandBuilder"]
        E["QmpClient — Unix Socket"]
        F["QemuEnvironment — 探测 .so"]
        G["VmPerformanceScheduler — 大小核调度"]
    end

    subgraph Storage["存储层"]
        H["DiskProvisioner — qcow2 only"]
        I["FirmwareManager — pflash code/vars"]
        J["IsoImporter — SAF → 私有目录"]
        K["SnapshotManager — 快照/恢复"]
    end

    subgraph Exec["执行层（独立进程）"]
        L["libqemu-system-aarch64.so — QEMU 11.2.0"]
        M["libqemu-inferno-system-aarch64.so — Inferno（iOS）"]
    end

    A --> B --> C
    C --> C1 & C2 & C3 & C4
    C1 --> D & E
    C --> D & E & F & G
    C --> H & I & J & K
    C -->|"fork + exec"| L & M
    E <-->|"QMP"| L
```

### 核心设计原则

| # | 原则 | 说明 |
|---|------|------|
| 1 | **管理层与执行层分离** | QEMU 是独立进程，崩溃不带走 UI |
| 2 | **先 TCG 后 KVM** | 不把硬件加速当阻塞条件 |
| 3 | **每次启动可追溯** | manifest 在 fork 前写盘，崩溃也能回溯 argv |
| 4 | **磁盘只用 qcow2** | raw 落在 FUSE 上会吃满虚拟容量 |
| 5 | **QMP 优雅关机** | ACPI → quit → kill，保护 qcow2 一致性 |

---

## 支持的平台

各平台做法与限制详见 [platforms.md](platforms.md)；版本历史与验证状态见 [changelog.md](changelog.md)。

| 平台 | 执行层 | 状态 |
|------|--------|------|
| **Windows / Linux ARM64** | `libqemu-system-aarch64.so`（QEMU 11.2.0 + edk2） | ✅ Win11 已到桌面 |
| **iPhone 11（iOS）** | `libqemu-inferno-system-aarch64.so`（Inferno，QEMU 10.0.2 fork） | ⚠️ 卡在 data-protection panic，需重新 restore |
| **Android ARM64** | 复用 UEFI 链路，导入预制磁盘镜像 | ⚠️ 实验阶段 |
| **Linux（AVF 加速）** | Android AVF（pKVM + crosvm，第三方 APK 反射 @SystemApi + HiddenApiBypass） | main 未发版；真机未验证（小米 14 Pro 无 pKVM，见 [platforms.md](platforms.md) 的「真机探测结论」） |

---

## 技术栈

| 层 | 技术 |
|----|------|
| 语言 | Kotlin 2.2.10 |
| UI | Jetpack Compose（BOM 2024.10.01） |
| 构建 | AGP 9.5.3 / Gradle 9.6.0 / compileSdk 37.2（minor 2，Android 17） |
| DI | Hilt 2.59.1 |
| 数据 | Room 2.7.2 + DataStore Preferences |
| 导航 | Navigation Compose |
| 定时任务 | WorkManager 2.12.0（日志清理） |
| 执行层 | QEMU 11.2.0 TCG / Inferno（iOS）/ AVF（pKVM，仅 ARM64 Linux） |
| 固件 | edk2 2026.11（AAVMF，64 MiB pflash） |

---

## 源码结构

```
android/app/src/main/java/dev/pocketvm/
├── core/model/        VmConfig, VmPlatform, RunManifest, VmRuntimeState
├── core/config/       ConfigValidator, VmConfigStore
├── data/              Room (VmDatabase, VmConfigDao), DataStore, Repository
├── di/                Hilt AppModule
├── runtime/           QEMU 探测/参数构建/QMP/进程监督/性能调度/热管理；启动阶梯、串口救援、快照、看门狗各自独立组件
├── storage/           磁盘置备/固件/ISO/快照/VM 复制/Apple 资产
├── diagnostics/       日志/manifest/诊断包/看门狗/性能仪表/启动报表
├── tpm/               软件 TPM 进程管理
├── gsi/               GSI 组件拼装（实验）
├── debug/             本机只读调试接口
├── navigation/        Navigation Compose 路由
├── ui/                Compose 界面（列表/编辑/控制台/诊断/环境/关于）
├── work/              WorkManager 日志清理
└── PocketVmApp.kt     Hilt 入口 + WorkManager 配置
```

---

## 一次启动的流程

```mermaid
sequenceDiagram
    participant UI as Compose UI
    participant VM as VmSession
    participant Env as QemuEnvironment
    participant Val as ConfigValidator
    participant FW as FirmwareManager
    participant Disk as DiskProvisioner
    participant Cmd as CommandBuilder
    participant Q as QEMU 进程

    UI->>VM: start(vmId)
    VM->>Env: resolve() — 扫描 nativeLibraryDir，执行 --version
    VM->>Val: validate(config) — 内存/固件/ISO/权限
    VM->>FW: prepare() — code/vars 等长，缺失则创建
    VM->>Disk: ensure() — qcow2 置备
    VM->>Cmd: build(config) — 纯函数，生成 argv
    Note over VM: 写 RunManifest（崩溃也留痕）
    VM->>Q: ProcessBuilder.start()
    VM->>Q: QMP 连接（最长 20s）
    Note over VM: QMP greeting = "已进入主循环"
    VM->>VM: 进入 Running，启动监控协程
    Q-->>VM: waitFor() → Exited(code, hint)
```

---

## 关键工程挑战（已解决）

| 挑战 | 解法 | 版本 |
|------|------|------|
| Android W^X：filesDir 不可执行 | QEMU 改名 `lib*.so`，放 jniLibs，`useLegacyPackaging=true` | 0.6.x |
| 静态链接 bionic 自举 SIGSEGV | 动态 PIE，由 `/system/bin/linker64` 加载 | 0.6.x |
| ARMv9 PAC 跨线程协程 SIGILL | PAC-free 协程切换补丁（patch-qemu-pac.py） | 0.10.10 |
| 16 KB 页设备 linker64 拒绝加载 | 全部随包 `.so`（含 Alpine 链依赖）PT_LOAD 对齐/同余 0x4000；jniLibs + 最终 APK 双重门禁；**16 KB 真机未验** | 0.10.17 / main |
| MIUI cgroup 冻结导致"停摆" | H4 采样间隙检测 + 电池白名单引导 | 0.10.29 |
| PID 获取反射在 ART 上失效 | `/proc` 扫描兜底（ppid + cmdline） | 0.10.8 |

---

## 测试

- **测试数量以 `:app:testDebugUnitTest` 实跑为准**（2026-12-25 实跑：65 套件 / 561 用例 / 0 失败 / 6 个依赖宿主机 `qemu-img` / `qemu-io` 的用例按 `assumeTrue` 跳过），无 Robolectric / `androidTest`
- CI：GitHub Actions（JDK 17 + Android SDK 37）
- 本机自检：`scripts/verify.sh`（架构 / 16 KB 页对齐 / 测试 / APK 结构）
- Windows 本机可直接运行 `.\gradlew.bat :app:testDebugUnitTest`：`gradlew.bat` 清理 PATH 未闭合双引号，`Test` 任务用 Manifest Pathing Jar 规避 32K 命令行限制

---

## 构建

```bash
cd android
./gradlew :app:assembleDebug                            # 测试版（dev.pocketvm.debug）
./gradlew :app:assemblePerf                            # 正式版/性能版（dev.pocketvm）
./gradlew :app:testDebugUnitTest                       # 单测
```

---

## 版本与里程碑

| 阶段 | 版本 | 状态 |
|------|------|------|
| **P0** | 0.1–0.10.36 | ✅ 完成 — 执行环境与启动链 |
| **P1** | 0.11.0 | ✅ 已发布 — Win11 安装到桌面 + Android 17 + 官方技术栈迁移 |
| **P2** | 0.12+（待定） | 🔜 Android GSI 启动（PC QEMU 实验；未到 `boot_completed`） |
| **P3** | 待定 | 📋 多 VM 互联与网络实验室 |
| **P4** | 待定 | 📋 KVM 硬件加速接入 |
| **P5** | 1.0 | 📋 完整移动虚拟机管理器 |

> [!NOTE]
> 当前发布版 0.11.6（2026-12-26）：修复 issue #4（配置镜像/固件优先级/启动兜底）与内置 VNC「画面」首触即崩，16 KB 页对齐门禁收口，带出诊断增强、快照页 qcow2 导出 raw、Arch Linux ARM 客机到 XFCE 桌面（手工装机文档）；**0.11.6 起更换侧载签名密钥**（旧版需备份后卸载重装一次）。AVF、VNC 手势/剪贴板、TPM 2.0 等真机验证待做。
