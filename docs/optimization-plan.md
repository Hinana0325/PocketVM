# PocketVM 全面深度优化方案

基于对当前代码库（构建、架构、Compose UI、运行时性能、测试体系）的全面审计，梳理出以下六个维度的优化建议与落地方案：

## 当前落地进度（2026-11-19）

- **P0 已完成**：`gradlew.bat` 清理 PATH 中第三方工具遗留的未闭合双引号；`:app:testDebugUnitTest` 通过 Manifest Pathing Jar 规避 Windows 32K 命令行限制。本机当前全量实跑 56 套件 / 493 用例、0 失败，6 个依赖宿主机 `qemu-img` / `qemu-io` 的用例按 `assumeTrue` 跳过。
- **P1.2 已完成**：移除 `material-icons-extended`，只保留 `material-icons-core`；15 个扩展图标落到 `ui/icons/PocketVmIcons.kt`。Debug APK 从 2026-11-12 旧包的 93.29 MB 降到 62.78 MB（-30.53 MB；旧包仍含 extended，是主要差异）。
- **P1.3 已完成**：控制台日志/串口从 `UiState` 拆成独立的 `consoleLog: StateFlow<ConsoleLogState>`，`ConsoleScreen` 自己收集；性能采样也从 `UiState` 拆成独立的 `metricsByVm: StateFlow<Map<String, VmMetrics?>>`，列表/详情/控制台按需收集。`tickLog` 只在控制台活跃时读日志/串口，根 `UiState` 不再因日志或 1Hz 性能采样重组。
- **P1.4 完成（2026-12-23）**：`VmSession.kt` 再从 1476 行降到 1045 行（拆分前 2152 行），剩余两块已拆：⑤「启动前预检」在 `runtime/LaunchPreflight.kt`（Android 磁盘检查、环境探测与 `environmentSummary`、配置校验/拒绝文案、固件与 UEFI vars 重置、虚拟磁盘置备与异常退出后一致性检查、QEMU 共享数据、QMP/串口 socket 与文件权限预检、TPM 2.0 启动、VNC 端口避让、El Torito 引导镜像；通过 Hooks 回写状态/失败/TPM 会话，不抢锁）；⑥「iPhone 11（Apple T8030）启动链」在 `runtime/AppleLaunchRunner.kt`（Inferno 二进制探测、iOS 资源自愈与校验、恢复模式/companion USB 参数翻译、argv/manifest、拉起与 20 秒 QMP + 15 秒稳定窗口判活、panic 归因）；`LaunchPreflight.kt` 内的 `LaunchChecks` 收敛了端口/socket/文件权限/上次异常退出判定，供 Apple 路径复用。2026-11-19 的拆分记录：`VmSession.kt` 2152→1476 行，四块执行路径已拆成单一职责组件。①「串口监听 + UEFI Shell 自动救援」在 `runtime/SerialRescueWatcher.kt`；②「运行期快照控制」在 `runtime/LiveSnapshotController.kt`；③「运行期看门狗」在 `runtime/VmWatchdogController.kt`（5 秒采样 QMP/VNC/串口/线程 CPU，异常窗口仍发 `watchdog.*` 事件，`VmSession` 只保留诊断回调）；④「启动降级阶梯」在 `runtime/QemuLaunchLadder.kt`（标准→兼容→最小、每 attempt 独立 runId/log/manifest、manifest 先落盘、QMP + 2.5 秒稳定窗口、bootImage/CD/USB 输入降级、失败汇总均原样保留），`VmSession` 只保留预检、生命周期与监控接线。`LaunchOutcome` 也已迁到独立文件。真机启动/停止已验证（2026-11-19）：`run-5795f701` 看门狗 seq 1–8 全 `HEALTHY`，停止后 `exit=0`、`stop.done(alive=false)`、界面显示「已退出 (exit=0)」。预检与 Apple T8030 链路已于 2026-12-23 拆出（见上）；`VmSession` 现留生命周期、停止流程、健康/性能监控与 `awaitExit` 收尾。本轮拆分后 `:app:compileDebugKotlin` 与全量单测已跑（当时 470 tests，1 个 `/proc` 环境相关用例 `VmMetricsRealProcTest` 在本云主机因 `/bin/sh` 的 VmRSS 读数为 0 失败，与拆分无关）；AVF 执行层落地后的最终全量实跑为 56 套件 / 493 用例 / 0 失败 / 6 跳过，真机启动/停止复验待做。
- **P2.5 已完成（2026-12-23）**：Gradle Daemon 已为 `-Xmx2560m`；Configuration Cache 已在 `gradle.properties` 默认启用（`org.gradle.configuration-cache=true`），实测 `:app:testDebugUnitTest` 首次存储、二次复用（55s → 26s，配置阶段被跳过）。为符合缓存规范改写两处任务闭包：`verifyQemuPacPatch` 不再捕获脚本顶层 val/`file(...)`；Windows pathing-jar 的 `doFirst` 不再引用 `project`/`temporaryDir`（临时目录与 FileCollection 在配置期取好）。需要绕过时加 `--no-configuration-cache`。
- **P2.6 已完成（2026-11-19）**：新增 `VmSessionHostTest` / `DiskProvisionerTest` / `LogCleanupWorkerTest`；当时全量 386 个纯 JVM 单测、0 失败、6 个按 `assumeTrue` 跳过（当前 56 套件 / 493 用例）。为纯 JVM 可测性做了三处小改造：VNC 端口选择抽成 `VncPortAllocator`；`DiskProvisioner` 增加测试专用 qemu-img provider 构造；`LogCleanup` 增加按目录运行的入口。顺手修了宿主并发准入：内存预算抽成 `MemoryReservation`，锁内统计「已预留」而非只统计 `isRunning`，两台 VM 同时启动时只有一台能通过检查。最新 Debug APK 已覆盖安装到小米 14 Pro，2 台 VM 与 15G 数据保留；真机冒烟启动后 vCPU 101%、RSS 1059 MB，停止后界面显示 `已退出 (exit=0)`，QEMU 进程已消失。
- **签名收口（2026-11-19）**：`dev.pocketvm` 主包已从旧的 GitHub Actions runner debug key（`ace986…`）迁移到本机 Sideload key（`69c6…`）；15G 外部数据与 Room 配置先备份、卸载重装、再恢复，2 台虚拟机均在。CI 的 `apk-branch.yml` / `release.yml` 在缺少 `SIGNING_KEY` 时改为直接失败，不再生成无法覆盖安装的 runner debug key 包。根因见 `docs/troubleshooting.md` 的「APK 覆盖安装报签名不匹配」。

---

## 优化维度一览与优先级矩阵

| 优化项 | 类别 | 影响 / 收益 | 建议优先级 |
|---|---|---|---|
| **1. 突破 Windows 命令行超长，恢复本地 Gradle 单测** | 工程化 / 体验 | 已解除 Windows 本机无法跑单测的阻塞，当前 56 套件 / 493 个纯 JVM 用例可本地实跑 | 🔴 P0 (最高，已完成) |
| **2. 依赖瘦身：移除 `material-icons-extended`** | 构建 / 包体积 | 实测 Debug APK 减少 30.53 MB，dex 编译同时变快 | 🟡 P1（已完成） |
| **3. UI 状态解耦与 `tickLog` 轮询空转优化** | 性能 / CPU & 功耗 | 消除后台及非控制台界面的每秒无谓 I/O 与 Compose 根重组 | ✅ P1（已完成） |
| **4. `VmSession.kt` 架构拆分与职责解耦** | 架构 / 可维护性 | 六块执行路径全部拆为单一职责组件，`VmSession` 从 2152 行降到 1045 行 | ✅ P1（已完成：串口/快照/看门狗/启动阶梯/预检/Apple T8030） |
| **5. Gradle 配置加速与 Configuration Cache 评估** | 构建性能 | 提升本地增量构建与索引响应速度 | 🟢 P2（已完成：堆上调 + Configuration Cache 默认启用） |
| **6. 补充并发与边界单元测试** | 质量保障 | 覆盖 `VmSessionHost` 与多机同跑的竞态条件 | 🟢 P2（已完成 2026-11-19） |

---

## 详细优化措施与技术方案

### 1. 突破 Windows 本机 Gradle 单测命令行超长限制 (P0，已完成)

#### 落地结果
- `android/gradlew.bat` 在启动前清理 PATH 中第三方工具遗留的未闭合双引号，避免 JVM 参数解析被破坏。
- `android/app/build.gradle.kts` 为 `Test` 任务生成 Manifest Pathing Jar，把 490+ 个 jar 的 classpath 收进 jar 清单，绕过 Windows 32,767 字符的命令行限制。
- 本机命令 `.\gradlew.bat :app:testDebugUnitTest` 已可直接运行：当前 56 套件 / 493 个纯 JVM 用例、0 失败；6 个依赖宿主机 `qemu-img` / `qemu-io` 的用例按 `assumeTrue` 跳过。

---

### 2. 移除 `material-icons-extended` 依赖 (P1，已完成)

#### 现状与分析
- `libs.androidx.compose.material.icons.extended` 包含数以万计的图标类。
- 代码库全局检索发现，实际只用了 **15 个扩展图标**（`Article`、`Computer`、`Dashboard`、`DesktopWindows`、`ExpandLess`、`ExpandMore`、`Folder`、`Insights`、`Memory`、`MonitorHeart`、`Speed`、`Stop`、`Storage`、`Terminal`、`Tv`），另外 6 类来自 `material-icons-core`（`Add`、`Info`、`Refresh`、`PlayArrow`、`AutoMirrored.Filled.ArrowBack`、`AutoMirrored.Filled.KeyboardArrowRight`）。
- 引入该包导致未开启混淆（Debug/Perf 构建）时 DEX 臃肿，编译时间明显延长。

#### 落地结果
1. 新增 `ui/icons/PocketVmIcons.kt`：15 个 `ImageVector`，路径数据取自 extended 的 24dp filled 版本。
2. 从 `android/app/build.gradle.kts` 和 `libs.versions.toml` 中彻底移除 `androidx-compose-material-icons-extended`，改为 `material-icons-core`。
3. Debug APK：2026-11-12 旧包 **93.29 MB** → 新包 **62.78 MB**，减少 **30.53 MB**；旧包仍含 extended，是主要差异。

---

### 3. UI 状态解耦与 `tickLog` 轮询优化 (P1，已完成)

#### 痛点根因
1. **全量 State 更新频繁**：
   - `VmViewModel.UiState` 包含了 30+ 字段。
   - 1Hz 的性能采样（`metrics`）和每秒一次的 `tickLog` 会不断创建新的 `UiState` 实例。
   - `PocketVmRoot` 根 Composable 订阅了整个 `ui` 流，导致根视图和未在浏览的页面高频重新计算与重组。
2. **`tickLog()` 轮询无感知**：
   - 只要有 VM 在运行，`tickLog()` 每秒都在调用 `sessions.readLog()` 与 `sessions.readSerialTail()`，解码大量文本字符串。即使用户在“虚拟机列表”或“关于”页面，也在空耗主线程算力与 GC。

#### 优化方案
- **生命周期/可见性感知**：
  - 仅在控制台页面（ConsoleScreen）处于活跃/前台时才触发日志和串口尾部的定时刷新。
  - 用户切离控制台时暂停定时器。
- **状态流细分（Fine-grained StateFlows）**：
  - 将高频动态的 `metrics: StateFlow<VmMetrics?>` 与 `consoleLog: StateFlow<LogState>` 独立出来。
  - 静态/配置类信息（`vms: StateFlow<List<VmConfig>>`）单独更新。
  - `PocketVmRoot` 不直接监听 1Hz 的日志变化，从而阻断无关重组。

#### 落地结果
- 已完成日志/串口部分：新增 `ConsoleLogState` 与 `consoleLog: StateFlow<ConsoleLogState>`，从 `UiState` 删除 `log` / `serial`；`ConsoleScreen` 通过参数拿到该流并 `collectAsStateWithLifecycle()`，根 `UiState` 不再承载每秒日志。
- 已完成性能采样拆分：新增 `metricsByVm: StateFlow<Map<String, VmMetrics?>>`，从 `UiState` 删除 `metrics` / `metricsByVm`；`VmListScreen`、`VmDetailScreen`、`ConsoleScreen` 只在自身可见时收集，根 `UiState` 不再因 1Hz 采样更新。
- 已完成轮询裁剪：`tickLog()` 仅在 `consoleActive` 时读日志/串口；磁盘检查降为每 5 秒一次，未变化时返回原 `UiState`。
- 真机验证（2026-11-19，Android 16 / 小米 14 Pro）：详情页显示 vCPU 107%、RSS 344 MB；控制台性能页显示 129% 与 8 个 vCPU 分项；停止后 manifest `exitCode=0`、`outcome=STOPPED_BY_USER`。

---

### 4. `VmSession.kt` 架构拆分 (P1，阶段完成)

#### 现状
`VmSession.kt` 当前 1045 行（拆分前 2152 行），六块执行路径已拆（预检 → `LaunchPreflight.kt`、Apple T8030 → `AppleLaunchRunner.kt`）；仍保留：
- QEMU 进程守护与优雅关机（QMP `system_powerdown` -> `quit` -> `kill`）
- 启动前预检（校验、固件、磁盘置备、socket/路径检查、VNC 端口、引导镜像）
- 性能指标采集协同与 `awaitExit` 生命周期收尾
- Apple T8030 专用启动链
- 文件/端口/进程工具函数

#### 已完成切片（2026-11-19）
- `runtime/SerialRescueWatcher.kt`：接管串口连接重试、CD 启动提示自动回车、启动设备菜单自动确认、UEFI Shell `map` + `fsN:\EFI\BOOT\BOOTAA64.EFI` 救援、串口日志与 AgentFeed 事件；对外只暴露 `start/stop/isConnected/isLive/send`；另有一个 `onBootHint` 回调，把 `BootDiagnosis` 的结论交给 `VmSession` 上屏。
- `runtime/LaunchOutcome.kt`：启动结果契约独立成文件，`VmSession` 不再自带 `LaunchOutcome` 定义。
- `runtime/LiveSnapshotController.kt`：接管 `savevm/loadvm` 的 HMP 命令、300 秒超时、`loadvm` 后自动 `cont`，`VmSession` 的 `saveVmState/loadVmState` 只做委托。
- `runtime/VmWatchdogController.kt`：接管每 5 秒的 QMP/VNC/串口/线程 CPU 采样、`run-<runId>.watchdog.jsonl`、异常窗口 `watchdog.window_open` / `window_close` / `error` 事件；`VmSession` 只保留 `DiagSnapshot`/`DiagEvent` 回调与 `watchdog.start/stop`。
- `runtime/QemuLaunchLadder.kt`：接管标准→兼容→最小降级循环、每 attempt 独立 runId/log/manifest、manifest 先落盘、QMP 握手 + 2.5 秒稳定窗口、bootImage/CD/USB 输入降级、config-fatal 中止与失败汇总；`VmSession` 只保留预检、进程/QMP 字段和成功后的监控/串口接线。
- 真机验证（2026-11-19，覆盖启动阶梯与看门狗）：小米 14 Pro 上启动 Android VM 后 `attempt.start` / `attempt.qmp` / `attempt.running` 依次到达，QEMU pid 30630 存活、vCPU 绑核 `perf.armed` 生效、`serial.connected` 到达、`run-5795f701.serial.log` 写入 `BdsDxe: starting Boot0004`；`run-5795f701.watchdog.jsonl` 采样 seq 1–8 均为 `verdict=HEALTHY`、`qmp_ok=true`、`vnc_banner=RFB 003.008`。停止后 `stop.requested` → `serial.closed` → `run.exit(exit=0, stoppedByUser=true)` → `stop.done(alive=false)`，QEMU 进程消失，重新打开 App 后界面显示「已退出 (exit=0)」与「已由用户停止」。
- 快照控制器本次只做编译与全量单测回归，**未在真机执行 `savevm`/`loadvm`**；真正的快照往返仍待后续验证。
- 启动阶梯拆分后全量单测为当时 386 tests / 45 suites / 0 failures / 0 errors / 6 skipped（当前 56 套件 / 493 用例）；真机启动/停止冒烟已完成。
- 预检与 Apple T8030 拆分（2026-12-23）：`VmSession.kt` 1476 → 1045 行；新增 `runtime/LaunchPreflight.kt` 与 `runtime/AppleLaunchRunner.kt`，`VmSession` 只留生命周期、停止、健康/性能监控与 `awaitExit` 收尾。

#### 重构解耦路径
```mermaid
classDiagram
    class VmSession {
        +start(config)
        +stop(vmId)
        +state: StateFlow
    }
    class QemuLaunchLadder {
        +executeLadder(config, binary, layout)
    }
    class SerialRescueWatcher {
        +start(process, socketPath, serialLog, qemuLog)
        +stop()
        +isConnected()
        +send(text)
    }
    class LiveSnapshotController {
        +save(tag)
        +load(tag)
    }
    class VmWatchdogController {
        +start(process, qmp, vncPort, vmId, runId, pid)
        +stop()
    }

    VmSession --> QemuLaunchLadder
    VmSession --> SerialRescueWatcher
    VmSession --> LiveSnapshotController
    VmSession --> VmWatchdogController
```
- **收益**：核心文件从 2152 行降至 1045 行；串口、快照、看门狗、启动阶梯、预检、Apple T8030 六块已可独立演进。

---

### 5. Gradle 构建性能与 JVM 堆分配 (P2，部分完成)

#### 落地现状
1. **Gradle Daemon 堆上限**：`android/gradle.properties` 已使用 `-Xmx2560m -XX:MaxMetaspaceSize=512m`（原 1536m 已上调）。
2. **Configuration Cache 已启用（2026-12-23）**：AGP 9.1 + Gradle 9.3 官方支持；已验证 `verifyQemuPacPatch` 与 KSP 输出可缓存，二次构建跳过配置期。若以后新增任务闭包，注意不要在 `doLast`/`doFirst` 里引用 `project`、脚本顶层 val 或 `file(...)`；必要时 `--no-configuration-cache` 排查。

---

### 6. 并发与未覆盖边界单测补全 (P2，已完成 2026-11-19)

针对多机同跑第一版与新功能，补齐以下重点单测：
- **`VmSessionHostTest`**：8 个用例覆盖并发启动时的内存预留判定（第二台 8 GB 在 15159 MB 设备上被 1024 MB 预留拦截；两个线程同时预留只放行一台）与 VNC 端口避让（首选占用、向后扫描、5999 回绕、全忙保持首选）。`VmSessionHost` 本身需要 Android Context 与真实 `VmSession`，内存准入抽成 `MemoryReservation`，端到端行为由真机冒烟覆盖。
- **`DiskProvisionerTest`**：8 个用例覆盖未打包 `qemu-img` 时的 Qcow2Creator 回退、qemu-img 无法执行时回退、已有 qcow2/raw 不重建、结构校验 `SKIPPED`、截断镜像 `BROKEN`、空盘/缺失盘 `CLEAN` 与薄盘实际占用。
- **`LogCleanupWorkerTest`**：2 个用例用临时目录跑真实 `LogCleanup.run`，验证 90 天前且不在最近 20 组的运行日志整组删除、最近 20 组保留、日志/images/firmware/VM 顶层的过期 `.part`/`.tmp` 清理，以及 `disk.qcow2`、`config.json` 永不触碰。`LogCleanupWorker` 本身是 WorkManager 薄壳，`doWork()` 的 Android 调度仍由真机覆盖。
- 验证：`:app:testDebugUnitTest` 当前 56 套件 / 493 用例 / 0 failures / 0 errors / 6 skipped；`:app:assembleDebug` 成功。
