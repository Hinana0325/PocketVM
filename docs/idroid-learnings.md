# iDroid 学习点落地记录（0.11.4 → v0.12 增量）

来源：通读 tiann/iDroid 全历史（1290 提交）提炼的 Top 10，以及其 **v0.12.0**
（2026-12-22）release notes 与近期提交再提炼的七条（见文末「v0.12 增量」）。
iDroid 为 GPL-3.0，PocketVM 为 MIT——**只借思想，不借代码**，以下实现均为自写。
已在 0.11.2 落地的三条（调度纪律、负缓存、畸形输入拒绝）不在此重复。

| # | 学习点 | 落点 | 状态 |
|---|---|---|---|
| 1 | 进程监督认身份握手 + generation | `runtime/SessionGeneration.kt`（代际守卫、全部停止终端化）、`EndpointIdentity`（QMP greeting / RFB banner 校验，QmpClient 认领前验身份）、`VmSessionHost.stopAll()` | 代码+单测；停止/异常退出的终端化真机可见（见「真机核对记录」） |
| 2 | 事务暂存→校验→原子发布，派生状态自愈 | `storage/AtomicPublish.kt`（staging+校验+fsync+rename+回滚、`readOrRebuild` 自愈）；RunManifestStore 已接入。ISO/Apple 导入此前已有 `.part`+rename，属已合规 | 代码+单测，真机未验 |
| 3 | 能力探针保真，分必填/警告给修复路径 | `runtime/CapabilityProbe.kt`（分级、中文原因、修复入口、警告不硬拦、UNKNOWN 不当失败）、`ui/EnvironmentScreen.kt`「能力检查」卡（`environmentReport`） | 环境页已接（必填失败/逐 VM 内存警告/修复入口上屏）；首启引导流程与真机交互待验 |
| 4 | 内存压力绝对下限、三档处置、只处置超出量 | `runtime/MemoryPressure.kt`（绝对下限、后台暂停保前台、交互豁免、冷却、只处置超出量），`MemoryPressure.advice()` 供 `device.txt` 输出 `memoryPressure=` 行（等级 + 实测可用 + 该档口径 + 自曝实验性） | 已接诊断展示；**自动处置仍不做**（中途停 Windows 客户机有损盘风险，AGENTS.md 硬口径：绝不自动暂停），阈值未真机标定 |
| 5 | 控制面私有化审计 | 见下表；审计发现 `extraArgs` 可绕过私有化，已把保留参数升 ERROR 并补全清单（-chardev/-serial/-netdev/-gdb/-spice/-daemonize） | 审计+修复+单测 |
| 6 | 对照式测试 | `scripts/check-test-discovery.sh`+基线（CI 门，只许涨不许跌）、golden argv 快照断言钉监听面。bench 门未做（无真机性能回归诉求，先不引入 JMH） | CI 门+单测 |
| 7 | 诊断做成用户产品 | `diagnostics/DiagnosticsProduct.kt`（死亡四分类、里程碑时间线、失败上屏文案、诊断包预览过滤磁盘/密钥） | `DeathClassifier` 已接入 `VmSession.awaitExit`（`run.exit` 事件带 `deathCause`，退出上屏文案带死因）；诊断包导出前经 `DiagnosticsExporter.preview` 弹确认框（`PocketVmRoot` 渲染 `DiagnosticsPreview.render()`，确认后才打包分享）；里程碑时间线**已接线**：`VmSession` 在启动开始/预检完成/QEMU 已拉起/QMP 就绪/进程退出打点，失败上屏经 `failureSummary` 指名「卡在「X」之后」，诊断包新增 `vm/timeline.txt` 并列入预览清单 |
| 8 | 输入优先与帧路径测量 | `runtime/vnc/InputDiscipline.kt`（按键跟踪释放、指针合并限频、日志速率预算、帧拷贝计数）；RfbClient 关闭前释放全部已按键（`KeyStateTracker` 已接） | 部分接线：**`PointerCoalescer` 尚未接进 `RfbClient.sendPointer`**——16 ms 合并会牺牲慢速拖动停在半途的最后一帧，要真机手感确认后才接；其余代码+单测，真机帧率未验 |
| 9 | Guest 桥接契约 | `docs/guest-bridge-contract.md`（默认关、手动同意、不覆盖 guest 选择、确认落地才消费源）。核心链路真机验收前不开工实现 | 文档 |
| 10 | 社区运营纪律 | `KNOWN-ISSUES.md` 随版滚动、issue 模板两态（needs-device-evidence / needs-clarification）、`runtime/UpdateCheck.kt`（重定向+ETag 避 API 限流、来源校验） | 文档+纯逻辑单测；`runtime/UpdateChecker.kt` 网络层（手动重定向校验 + ETag/304）与关于页「检查更新」手动入口已接，真机网络未验 |

## 第 5 条审计表（0.11.3 现状核对）

| 入口 | 监听面 | 身份校验 | 默认 | 结论 |
|---|---|---|---|---|
| QMP | Unix socket（应用私有目录），`-monitor none` | 靠 UID 沙箱+私有目录 | VM 运行时常开 | 合规 |
| VNC | TCP 127.0.0.1 回环；LAN 被校验器 ERROR 拒绝 | 密码可选，默认无 | 随 VM 启动 | 基本合规；回环无密码时本机任意 App 可连，记入 KNOWN-ISSUES |
| swtpm | Unix socket，无 TCP | 靠私有目录 | 默认关 | 合规 |
| 调试 API | 127.0.0.1:18080 | Token 常量时间比较，控制双门控 | 默认关 | 合规 |
| SSH hostfwd | 恒回环（跟随 VNC 姿态） | 靠 guest sshd；客户端不验主机密钥 | 默认空 | 合规，回环风险低 |
| 串口 socket | Unix socket（私有目录） | 靠私有目录 | 默认开 | 合规 |

审计修复：`extraArgs` 原样拼 argv 末尾，保留参数此前只 WARNING 不拦截，
可写 `-qmp tcp:0.0.0.0:4444` 把控制面开到全网卡。0.11.4 起升 ERROR
并补全保留清单。

## 真机核对记录（2026-12-23，小米 14 Pro / 23116PN5BC / Android 17 / SM8650）

侧载 `dev.pocketvm.debug`（`sourceRevision=203dd64`）跑一次 VM 后从 App 导出诊断包，
逐项对着真实机型读过：

| 项 | 真机读数 |
| --- | --- |
| 里程碑打点顺序 | `vm/timeline.txt` = 启动开始 +0.0s → 预检完成 +0.5s → QEMU 已拉起 +0.5s → QMP 就绪 +3.2s → 进程退出 +223.8s |
| `memoryPressure=` | `NORMAL（可用 4487 MB，高于 1536 MB 下限，无需处置；阈值实验性，未真机标定）` |
| 最近失败剔旧 | `runs=2 failures=0 cleanEnds=1 legacyFailuresIgnored=0` / `result=本次版本没有失败记录` |
| 采集覆盖自证 | `sourceRevision=203dd64`、`logcat=未采集（App 无 READ_LOGS 权限）` |
| 网络四行 | `network=wifi ipv4=192.168.1.84 gateway=fe80::1`、`dns=fe80::1%wlan0,192.168.1.1`、`privateDns=off`、`vpn=false` |
| 子进程上限 | `childProcessLimit=sdk=37 state=监控已关闭 flag=false` |
| 上次 App 退出 | `lastAppExit=CRASH reason=4 rssMb=299`（`AppExitRecord` 现场取证） |
| 用户停止 vs 异常退出 | 停止后上屏「已由用户停止」、`outcome=STOPPED_BY_USER exit=0`；未收尾的会话在列表页以红字「上次会话未正常结束（应用被系统终止）」提示 |
| 后台存活 | 运行中接听来电（`InCallActivity` 前台约 80 s），QEMU 子进程未被杀，回到 App 仍在跑 |

仍未验证：代际守卫的迟到回调、原子发布的断电恢复、探针在**缺权**机型上的文案
（本机已授权，看不到拒绝态）、内存阈值标定、输入释放与合并手感
（`PointerCoalescer` 仍未接线）、更新检查网络层。手感与阈值类结论等更多真机数据
再定，不抄上游数字。

## v0.12 增量（iDroid v0.12.0，2026-12-22）

v0.12.0 的 release notes 与同期提交里，对 PocketVM 可迁移的是七条。按
「值得学」排序，前三条已落地，其余记为待办；**本轮不追的部分单列在最后**。

| # | 学习点（上游依据） | 落点 | 状态 |
|---|---|---|---|
| 1 | 能力状态读**真实值**而不是用户自述（#4396 权限/授权态、#3866） | `runtime/CapabilityProbe.kt` 新增 `batteryItem`（`BatteryOptimization.isWhitelisted` 现场读，H4 冻结的唯一 App 侧缓解）；环境页「能力检查」传入真实值；AVF 项此前已读 `hasSystemFeature` + `checkSelfPermission` + `getCapabilities` | 代码+单测，真机文案未验 |
| 2 | 诊断包带**环境快照**，与日志分开（#4306–#4312、#4334） | `diagnostics/DiagnosticsEnvironment.kt`（`EnvironmentFacts.render()` 纯函数）：app 版本/机型/指纹/SoC/页大小/ABI、内存与 Java 堆上限、CPU 拓扑（性能核/能效核）、**温控档位**、**电池白名单**、存储、执行层与 AVF 状态；`DiagnosticsExporter` 改写 `device.txt`，读不到的一律 `unknown` | 代码+单测，未真机读包 |
| 3 | 「最近一次失败」要**剔旧**（commit `7845104`：上游把旧版本的关机/重启记录混在 last failure 里） | `diagnostics/DiagnosticsProduct.kt` 新增 `FailureHistory`：干净收尾（`EXITED_OK`/`STOPPED_BY_USER`）不算失败、旧 App 版本的记录不当依据但如实计数；诊断为 `vm/last-failure.txt` 随包发布，预览清单同步列出 | 代码+单测，未真机读包 |
| 4 | 线程名册贴宿主真实限制（#3854/#3871、#4069 联发科 31 线程上限、#4143、#4032/#4142） | 已有 `VmPerformanceScheduler` 的线程名册与上限 12；**未**按 SoC 读真实上限（联发科设备仍可能撞硬上限） | 待办 |
| 5 | 负缓存必须有**失效键**（#3663/#3644/#3909） | 0.11.2 已落地（缓存键含 SoC+系统指纹+内核，只缓存明确不可用结论） | 已完成（见上表 #2） |
| 6 | 原子发布失败要**显式返回**、畸形输入在 staging 就拒（commit `26814b3`、#3696–#3747） | 已有 `storage/AtomicPublish.kt`（staging+校验+fsync+rename+回滚，失败返回布尔）；本轮补到诊断包外的路径：`FailureHistory` 只读已发布的 run-*.json，读不出就跳过，不拿半成品当依据 | 部分落地 |
| 7 | 帧缓冲 **resize 要持续重绘到缓冲换新**（commit `924da7b`）、边缘触摸**按落点**（#2525 / `dbcd32c`）、手写板别判成鼠标（#3874）、缺省压力报最大值（`ac9fbbb`） | `runtime/vnc/RfbClient.kt`：改尺寸时丢弃旧尺寸下解出的脏区，`awaitingFullFrame` 期间一律发非增量请求，直到一帧（合并后）覆盖整屏（`RfbDecoders.coversFully`）；`runtime/vnc/TouchInput.kt`：轻点按**落点**发送，拖动先 `DragStart(fromX,fromY)` 在落点按下再拖到当前点 | 代码+假服务端单测，真机手势/缩放未验 |

另外两条只做记录，不实现：

- **清掉上次启动残留的临时目录**（#4008，上游平板五天 3.4 GB）：PocketVM 的临时
  产物已经是 `*.part`/`*.tmp` 且由每天一次的 `LogCleanupWorker` 清（24 小时未动过），
  这条已覆盖，不另开机制。
- **OEM/第三方回调异常隔离**（`a3752fa`）：PocketVM 是普通 App，没有宿主注入的
  第三方回调面；同类风险只存在于 `AVF` 的 `VirtualMachine.Callback`，已在
  `AvfLaunchRunner` 里 try/catch 兜住，不再扩。

### 不值得跟（v0.12 复核结论不变）

GPU 翻译栈（metal2vulkan / Turnip / PanVK）、XNU 内核语义、APFS 合成磁盘、
AirPlay/CarPlay、动态岛、tvOS/HomeView——这些是「在 Android 上跑 iOS」的
特有工程，PocketVM 的平台是 QEMU 起 Windows/Linux 客户机与 AVF 起 Linux，
搬到本仓库只会变成无法验证的死代码。

### v0.12 增量真机核对（2026-12-23）

第 2、3 条已按真实机型读过诊断包（`device.txt` / `vm/last-failure.txt`），第 1 条的
电池授权读到 `batteryWhitelisted=true`，读数见「真机核对记录」。仍未验证：第 1 条
在**缺权**机型上的拒绝态文案（本机已授权）；第 6、7 条的 `awaitingFullFrame` 补齐
要靠真机改分辨率（Windows 里切显示设置）看是否一次补齐，轻点落点在真机边缘
手感上是否更准，需要手指在画面边缘试。第 4 条（线程上限按 SoC 读真实值）没有
联发科设备，暂不开工。

## 全史穷尽（立项 → 2026-12-23）

前面两节按「release notes + 近期提交」取样。这一节是**另一种做法**：把上游
仓库整条历史拉下来逐主题读一遍，避免只学被宣传过的那几条。

- 取样口径：`git clone https://github.com/tiann/iDroid.git`，1577 个提交，最早
  `4c693927`（2026-12-08，「ikernel: run the iOS 27.2.1 user space on Android,
  up to the Home Screen」），HEAD `461353ce`。逐条读完全部 320 条 `app:` 主题，
  并按主题分布抽查 `kernel:`(297) / `gpu:`(180) / `fwprep:`(111) / `net:`(19) /
  `panel:`(20) / `docs:`(16) / `ci:`(36)。
- 结论先说：**PocketVM 能拿的增量已经拿完了**。这一轮真正可落地的是四条，
  落在「诊断保真」这一个方向上；其余要么已经落地过，要么碰平台前提，要么
  搬过来就是无法验证的死代码。

### A. 已经落地的（不重复做）

见上面两张表共 17 条（Top-10 + v0.12 七条）。全史复核后**没有**发现与它们
冲突或需要返工的地方；0.11.2 的三条（调度纪律、负缓存、畸形输入拒绝）同样
仍然成立。

### B. 本轮落地（4 条，全部围绕「退出归因不说瞎话」）

| # | 学习点（上游依据） | 落点 | 状态 |
|---|---|---|---|
| 1 | 宿主杀进程**不留自述**，只能靠同时刻旁证；phantom 进程上限（Android 12+ 默认 32 个子进程）与 LMKD 的表现完全一样，都是 137（上游 `panel/Setup.java` 的 phantom 判定、`ExitSummary.java` 的 `likelyPhantomKill`） | `runtime/ExitEvidence.kt`（`KillSuspect` 四分类 + `collect` 现场取真值）、`runtime/FailureHints.kt` 的 137 分支改为「有证据就带数字、无证据退回旧文案」、`VmSession.awaitExit` 退出时现场取证并写进 `run.exit`（`killSuspect` / `childProcesses`） | 代码+单测，真机未验 |
| 2 | 子进程上限要读**真实标志位**，且 ADB 提升只是自述、一旦怀疑被杀就作废（同上，上游把「我用 adb 提过」当未复核事实） | `runtime/ChildProcessLimit.kt`（`FeatureFlagUtils` 口径解析：未设置＝开、只有明确非 true 才是关；三段式 ADB 命令；`ADB_CONFIRMED` 自述态）；`diagnostics/ChildProcess.kt` 新增 `countChildren`（读不到返 null，不拿 0 冒充实测） | 代码+单测，真机未验 |
| 3 | 网络类问题取决于「当时那台机器怎么联网」：VPN 与私有 DNS 会把域名解析改道，默认网关能解释 hostfwd 为什么打不通（上游 `net:` 系的诊断快照） | `runtime/NetworkInfo.kt` 新增 `NetworkFacts` + `snapshot(context)`（传输类型 / IPv4 / 默认网关 / DNS / 私有 DNS / VPN，读不到 unknown）；`EnvironmentFacts` 渲染成 `network=` `dns=` `privateDns=` `vpn=` 四行 | 代码+单测，未真机读包 |
| 4 | 诊断包要能自证「这份包是哪次提交编的」，并**声明采集覆盖**（没采的东西不能让人以为「包里没有就是没问题」） | `app/build.gradle.kts` 的 `readGitSha(rootDir)`（直接解析 `.git/HEAD` 与 `packed-refs`，不起 git 进程，失败写 `unknown`）→ `BuildConfig.GIT_SHA`；`EnvironmentFacts` 新增 `sourceRevision=` 与 `logcat=未采集（App 无 READ_LOGS 权限）` | 代码+单测，`GIT_SHA` 本机构建实测为 `68d206e` |

第 1 条的判定口径（写进代码注释，避免以后被改成「永远报内存」）：

1. 不是 137 就不下结论，交回文本规则；
2. 子进程上限监控开 且 幸存子进程数在 16–32 之间 → 疑为上限（幸存数量只会偏小，
   因为 QEMU 已经死了，所以宁可漏判也不误判）；
3. `lowMemory=true` 或可用内存 ≤ 总量 8% → 疑为内存压力；
4. 温控 ≥ SEVERE → 疑为热/省电（并注明「温控主要降频、直接杀进程少见」，是推断）；
5. 都没有 → `UNKNOWN`，给排查顺序，不给假答案。

### C. 值得但本轮不做（待办，附理由）

| 学习点 | 为什么不做 |
|---|---|
| 可续传固件下载器（HTTP Range + 强 ETag `If-Range` + 分块校验 + 断点记录上界） | 上游这么写是因为 IPSW 动辄几个 GB。PocketVM 的下载面只有 edk2 固件与更新检查（几十 MB 以内、失败重下代价低），现有 `UpdateCheck` 的 ETag/304 已够；等真有大文件下载需求再上 |
| 「双端同源单一实现」（同一个解析器既编成宿主二进制又编成 `.so`） | 这是 Go 工程手法；PocketVM 没有第二端，Kotlin 侧也不需要同一份逻辑跑两处 |
| 安装/导入时长 ETA | 需要在各设备上标定吞吐才能给准数，没标定就给 ETA 等于编数字；先不做 |
| 统一设计系统与设置内搜索 | 纯 UI 优化，PocketVM 的设置项还不到需要搜索的规模 |
| 亚秒级帧路径测量 | 与第 8 条（`InputDiscipline` 的帧拷贝计数）同源，已有计数；真机帧率仍未测，先把测量做实再谈细分 |
| 多语言 UI（上游 24 语言） | 仓库口径是中文（代码/注释/文档/UI），多语言不是当前优先级 |
| SoC 级线程上限（联发科 31 线程） | 无联发科设备，阈值不可验证，沿用现有 12 名册 |

### D. 明确不跟（平台前提不同）

- **GPU 翻译栈**：metal2vulkan / reims-vgpu / Turnip / PanVK。上游要把 Metal 翻成
  Vulkan 才能在 Android 上出画面；PocketVM 的 QEMU 客户机走 ramfb/virtio-gpu + VNC，
  没有 Metal 这一侧。
- **XNU / Mach IPC / seccomp 冒充内核**：那是「在 Linux 进程里做 XNU」的全部工程。
- **APFS / AEA / dyld 共享缓存 / Data volume**：iOS 镜像格式特有；PocketVM 的
  iOS 侧是 ChefKiss Inferno 现成链路，格式由上游 host 侧处理。
- **AirPlay / CarPlay / 动态岛 / tvOS HomeView / 相机传感器音频链路**：都是「跑 iOS」
  的周边，与「跑 Windows/Linux 客户机」无关。
- **ADPF hint session**：PocketVM 的 vCPU 在子进程里，ADPF 只接受本进程线程；
  已有的 `taskset` 绑核 + nice 才是能落地的那一层。
- **零拷贝 AHardwareBuffer 呈现**：PocketVM 的图是 VNC 帧，最终由 Compose 画，
  没有走 Surface 的直通路径。

### 本轮真机核对（2026-12-23）

第 1、2、4 条已在真机读到值：`lastAppExit=CRASH reason=4 rssMb=299`、
`childProcessLimit=sdk=37 state=监控已关闭 flag=false`、`network/dns/privateDns/vpn`
四行齐全、`sourceRevision=203dd64`，读数见「真机核对记录」。仍未验证：`137` 的四条
分支没有在真机上制造过一次真实 SIGKILL；`ChildProcessLimit.readFlag` 的
`Settings.Global` → `getprop` 兜底没在别的 ROM 上对过值；`NetworkInfo.snapshot`
的 VPN / 私有 DNS 取值只覆盖了「都没开」这一路（`vpn=false privateDns=off`），
开着 VPN 的设备上还没看过。

