# 架构

## 分层

```
Compose UI (ui/)
    ↓ 只调用 ViewModel
VmViewModel ── 持有 UiState，不碰进程
    ↓
VmSession (runtime/) ── 唯一的进程所有者：预检 → 置备 → fork → 确认 → 监督
    ├─ QemuLaunchLadder  标准→兼容→最小降级循环、manifest/QMP 健康窗口
    ├─ SerialRescueWatcher 串口监听与 UEFI Shell 自动救援
    ├─ BootDiagnosis     从串口终态句判「没东西可引导」（只认终态句，过程句仅归因）
    ├─ LiveSnapshotController savevm/loadvm
    ├─ VmWatchdogController 运行期 QMP/VNC/串口/线程采样
    ├─ QemuEnvironment   找到可执行文件并 *真的执行一次* 验证
    ├─ QemuCommandBuilder 纯函数，argv 可单测
    ├─ QmpClient         Unix socket 上的 QMP，用于优雅关机
    ├─ FirmwareManager   pflash code/vars 的等长约束
    ├─ DiskProvisioner   只产出 qcow2，没有 raw 回退
    └─ RunManifestStore  启动前写盘的 argv 快照
```

UI 与执行层的唯一耦合是 `VmRuntimeState` 这个密封接口：

```kotlin
Idle → Preparing(step) → Running(pid, port) → Stopping → Exited(code, hint)
                       ↘ Failed(reason, hint)
```

`VmSession` 由 `VmSessionHost`（@Singleton）按 vmId 管理，不在 ViewModel 里。旋转屏幕、
返回列表、甚至 Activity 重建都不会碰到 QEMU 进程；UI 只是附着在状态流上。
多机同跑（第一版）：每台 VM 独立 QEMU 进程与 VNC 端口，`SessionBudget` 按设备内存
（系统保留 1 GB）拦截明显装不下的启动，前台保活服务按运行台数引用计数；
控制台/诊断按 `activeVmId` 聚焦一台。真机验证待做。

## 一次启动的时序

| 步骤 | 动作 | 失败时的后果 |
| --- | --- | --- |
| 1 | `QemuEnvironment.resolve()` 扫描 `nativeLibraryDir`，执行 `--version` | `QEMU_MISSING`，附带每个候选的失败原因 |
| 2 | `ConfigValidator` 校验内存/固件/ISO/权限 | 阻止 fork，返回结构化错误列表 |
| 3 | `FirmwareManager.prepare()` 校验 code/vars 等长，缺失则按 code 大小创建 | 不等长 → 明确提示删除 vars 重建 |
| 4 | `DiskProvisioner.ensure()` qemu-img 或内置 QCOW2 写入器，只产出 qcow2 | 置备失败 → 中止，不产生半成品 manifest |
| 5 | `QemuLaunchLadder` 按档位构建 argv | 纯函数，无失败路径 |
| 6 | **写 manifest**（argv / 固件 / 磁盘 / 日志路径） | 崩溃也留痕 |
| 7 | `ProcessBuilder` fork，stdout+stderr 重定向到日志 | fork 失败 → `LAUNCH_FAILED` |
| 8 | 连接 QMP socket（最长 20s）+ 2.5 秒稳定窗口 | 连不上/窗口内退出说明机器初始化失败，立即归因并尝试下一档 |
| 9 | 进入 `Running`，启动监控协程等 `waitFor()` | 退出后写 exit code + hint |

第 8 步是关键设计：进程活着不代表虚拟机活着。QEMU 在 machine init 阶段 abort 时，
进程可能还存活数百毫秒，只看 `isAlive` 会误报「启动成功」。QMP greeting 是第一个
可靠的「已进入主循环」信号。

## 为什么用 QMP 而不是 kill

Windows 客户机写盘时被 SIGKILL，qcow2 的 refcount 表可能停留在不一致状态。
关机顺序：`system_powerdown`（ACPI，等同按电源键）→ 25s 宽限 → `quit` → 5s → `destroy()`。
宽限期给的是「Windows 正在关闭」的时间，不是给 QEMU 的。

## 关键决策

**ADR-001 执行层用独立进程而不是 JNI 内嵌**
QEMU 崩溃（段错误、OOM）不应该带走 UI；独立进程还能拿到真实 exit code 与完整日志。
代价是无法共享内存、需要 Unix socket 通信。

**ADR-002 显示走 VNC 而不是 `-display none` + 自绘**
`virtio-gpu` + VNC 是 QEMU 在无 GPU 环境下的成熟路径，且与后续 RFB 客户端解耦。
VNC 只绑 `127.0.0.1`，不暴露到局域网。

**ADR-003 每台 VM 独立的 pflash vars**
共享 vars 会让两台 VM 的启动项互相污染，且并发写会破坏 flash 镜像。
代价是每台 VM 多占一份固件大小（64 MB）的空间。

**ADR-004 磁盘格式只用 qcow2，不降级**
`qemu-img` 是第二个二进制，打包失败或缺少依赖时不应让整个 MVP 不可用。
检测到没有 `qemu-img` 时由内置写入器直接写 QCOW2 v3 头，始终只产出 qcow2，
没有 raw 回退：raw 落在 FUSE 上可能真的吃掉全部虚拟容量。

## 已知技术债

1. ~~`Screen` 用手写状态而不是 Navigation Compose~~ —— 0.11.0 起已迁到 Navigation Compose（P1），本条作废。
2. ~~日志每 1s 轮询尾部 64 KB，未做增量 offset~~ —— **已解决（2026-11-13）**：
   `LogTailReader` 按文件偏移增量读取，`length == offset` 时直接返回上次结果（零 IO），
   有新增只读新增字节；换文件或文件变短自动重置。`VmSession.readLog` / `readSerialTail`
   已切到它，`LogTail.read` 保留给一次性场景（诊断导出、调试接口、失败归因）。
   延迟若要再降（亚秒级）才需要 inotify，当前 1s 轮询下的开销已经只剩「增量字节 + 解码」。
   顺带修了两个 off-by-one：`lines().takeLast(n)` 把末尾空串算成一行（要 n 行给 n-1 行）；
   首次从 `length - maxBytes` 切入时首行是半截。
3. `VmSession` 的监控协程未在进程退出后 join，极端情况下 `Exited` 会晚于 UI 重建。
4. 没有持久化「上次异常退出」标记，冷启动后无法区分「用户停止」与「崩溃」。

## 存储布局

- 外部存储（`Android/data/dev.pocketvm/files`，走 FUSE）：`vms/<vmId>/`（disk.qcow2、
  vars.fd、日志、快照）、`images/`、`firmware/`、`qemu/share`。
- 内部存储（`filesDir/internal/`，真 ext4）：`filesDir/internal/run/` 放 unix socket——
  QMP socket 与串口 socket，因为 **FUSE 建不了 unix socket**。
- pflash 的 code 与 vars 必须**等长**（当前 64 MiB）；<32 MiB 会被判为「误下了
  2 MiB 的 `-bios` 镜像」。固件自愈与导入覆盖见 [platforms.md](platforms.md) 与
  [third-party-sources.md](third-party-sources.md)。

## 执行层为什么叫 `libqemu-system-aarch64.so`

Android 10 起 W^X 生效：`filesDir` 里的文件即使 `chmod +x` 也会 `EACCES`。
唯一被允许的可执行路径是 APK 的 `lib/` 目录（`nativeLibraryDir`，只读、可执行），
所以 QEMU 与依赖库都改名成 `lib*.so` 打进 jniLibs，靠 `DT_RUNPATH=$ORIGIN`
互相查找；`jniLibs.useLegacyPackaging = true` 必须保留，否则 so 不解压到磁盘、
无法 exec。动态 PIE 由 `/system/bin/linker64` 加载；静态链接在本机自举即
SIGSEGV，不要改。硬约束全文见 [../AGENTS.md](../AGENTS.md)。

磁盘只产 qcow2、没有 raw 回退：`/Android/data` 在 FUSE（sdcardfs）上，稀疏空洞
不保证保留，256 GB 的 raw 可能真吃掉 256 GB；qcow2 的稀疏性是格式自带的，
文件长度 = 元数据 + 已分配簇。优先 `qemu-img create`，没打包时内置写入器直写
QCOW2 v3 头（256 KiB）。qcow2 ⇄ raw 转换走 `qemu-img convert`（临时文件 +
原子替换，停止态操作）。

## 启动降级阶梯

部分芯片/系统上，标准参数会在机器初始化阶段直接退出（`tb-size` 分配失败、
`-cpu max` 特性不受支持、rng 初始化失败等）。`QemuLaunchLadder` 内置降级阶梯，
每档独立日志与 manifest：

| 档位 | 加速器 | CPU | 可选设备 |
| --- | --- | --- | --- |
| 标准 | `tcg,thread=multi,tb-size=512` | `max` | virtio-rng + 网络 |
| 兼容 | `tcg,thread=single,tb-size=128` | `cortex-a76` | 网络 |
| 最小 | `tcg,thread=single,tb-size=64` | `cortex-a76` | 无 |
| 最小（不挂介质） | 同上 | `cortex-a76` | 无，且不挂安装介质 |

- 默认「自动」逐档尝试，某档在 QMP 握手后再稳定 2.5 秒即采用。
- **磁盘控制器、内存、vCPU 数不参与降级**：换控制器会让已装好的系统无法启动。
- `cortex-a76` 而不是 a72：Windows ARM64 需要 ARMv8.1 的 LSE 原子指令。
- 界面可手动锁定档位（编辑 → 启动模式）。

## 网络与控制台通道

客户机网络是 QEMU 用户态 NAT（libslirp，无需 root/TUN）：客户机自动获得
`10.0.2.15`，出网走手机网络；设备模型 `virtio-net-pci`，依赖 `-L` 数据目录的
`efi-virtio.rom`，ROM 缺失时自动禁用网卡而不是让 VM 起不来。无桥接。

- **VNC** 是显示接口。控制台「画面」Tab 内置自研 RFB 客户端（触控/按键面板/滚轮缩放/Send text/剪贴板同步；阶段 2/3 已实现、真机待验收），外部 VNC 客户端经 `adb forward` 保留为高级选项。只绑 `127.0.0.1`（仅本机）；局域网模式因 QEMU 构建缺 DES 后端不可用，入口已下线（P1 决策 D1=B），校验器以 `VNC_LAN_UNAVAILABLE` 兜底拦截。VNC 参数用显示号不是端口（port − 5900）。
- **端口转发（hostfwd）** 把客户机服务发布到手机：如手机 `5389` → 客户机
  `3389`（远程桌面预设）、`2022` → `22`（SSH）。敞口策略与 VNC 一致；
  手机侧端口从 1024 起（应用无 `CAP_NET_BIND_SERVICE`）。
- **App 内 SSH 控制台**：经 hostfwd 连客户机 sshd，命令模式（exec）与交互
  终端（PTY）两种；密码只在内存，不落盘；暂不支持私钥登录。
- **客户机串口控制台**：`-serial unix` 交互式读写，Linux `console=ttyAMA0`
  可用，Windows 需自行开 EMS。
- **SPICE 不可用**：执行层未编入 spice-server，App 也无客户端。

## 可观测性

- **每次启动可追溯**：manifest 在 fork 之前写盘（argv/固件/磁盘/生效配置/
  sessionId/时间戳），日志尾部、失败归因与诊断包 zip 都围绕它。
- **性能仪表**（控制台「性能」Tab，1 Hz 宿主机侧采样，客户机无需 agent）：
  进程 CPU（`/proc/<pid>/stat`，单核 = 100%，多线程 TCG 超 100% 是常态）、
  每 vCPU 占用（QMP `query-cpus-fast` 拿线程号 → `/proc/<tid>/schedstat`）、
  RSS、磁盘 I/O、运行时长。PID 获取三级降级（反射方法 → 反射字段 →
  `/proc` 扫描），否则仪表会静默不启动。
- **启动报表**（诊断 Tab）：全部 `run-*.json` 按 `sessionId` 聚合成功率、
  QMP/到 RUNNING 中位数、最终档位与 exit 分布；聚合器是纯 Kotlin，UI 只展示。
- **运行期看门狗**：每 5 秒采样 QMP、VNC banner、串口增量与线程 tick，
  异常窗口写 `run-<id>.watchdog.jsonl` 并纳入诊断包；判读见
  [troubleshooting.md](troubleshooting.md)。主循环「停摆」已定位为
  MIUI/HyperOS cgroup 冻结（H4），电池设「无限制」缓解。
- **调试接口**：本机只读 HTTP（`127.0.0.1:18080`，默认关，需 token），
  见 [debug-api.md](debug-api.md)。

## 数据层、性能调度与依赖注入

0.11.0 起官方技术栈：Room 2.7.2 + DataStore（配置与偏好）、Hilt 2.59.1、
Navigation Compose、WorkManager 2.12.0（只做日志清理）。性能调度含 vCPU
绑性能核、温控降档与持续性能模式。这些的硬约束、构建风险与真机验证清单
单点存放在 [../AGENTS.md](../AGENTS.md) 对应章节，此处不复制，避免两处漂移。

## 设计约束（不从计划里删的部分）

1. **管理层与执行层分离**：Kotlin 只负责配置、状态、监督；QEMU 是独立进程，崩溃不影响 UI。
2. **先 TCG 后 KVM**：不把硬件虚拟化当阻塞条件。TCG 的代价是慢（Windows 启动约 3–8 分钟），这一点不掩饰。
3. **固件按平台配置**：不硬编码 `QEMU_EFI.fd` 的文件大小；vars 由 code 大小推导，二者不等长直接报错。
4. **存储分层**：ISO（只读介质）、QCOW2（可写磁盘）、vars（持久固件状态）互不复用。
5. **每次启动可追溯**：manifest 在 fork 之前写盘，崩溃也能看到当时的完整 argv。
