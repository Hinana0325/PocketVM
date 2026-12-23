# iDroid 学习点落地记录（0.11.4 → v0.12 增量）

来源：通读 tiann/iDroid 全历史（1290 提交）提炼的 Top 10，以及其 **v0.12.0**
（2026-12-22）release notes 与近期提交再提炼的七条（见文末「v0.12 增量」）。
iDroid 为 GPL-3.0，PocketVM 为 MIT——**只借思想，不借代码**，以下实现均为自写。
已在 0.11.2 落地的三条（调度纪律、负缓存、畸形输入拒绝）不在此重复。

| # | 学习点 | 落点 | 状态 |
|---|---|---|---|
| 1 | 进程监督认身份握手 + generation | `runtime/SessionGeneration.kt`（代际守卫、全部停止终端化）、`EndpointIdentity`（QMP greeting / RFB banner 校验，QmpClient 认领前验身份）、`VmSessionHost.stopAll()` | 代码+单测，真机未验 |
| 2 | 事务暂存→校验→原子发布，派生状态自愈 | `storage/AtomicPublish.kt`（staging+校验+fsync+rename+回滚、`readOrRebuild` 自愈）；RunManifestStore 已接入。ISO/Apple 导入此前已有 `.part`+rename，属已合规 | 代码+单测，真机未验 |
| 3 | 能力探针保真，分必填/警告给修复路径 | `runtime/CapabilityProbe.kt`（分级、中文原因、修复入口、警告不硬拦、UNKNOWN 不当失败）、`ui/EnvironmentScreen.kt`「能力检查」卡（`environmentReport`） | 环境页已接（必填失败/逐 VM 内存警告/修复入口上屏）；首启引导流程与真机交互待验 |
| 4 | 内存压力绝对下限、三档处置、只处置超出量 | `runtime/MemoryPressure.kt`（绝对下限、后台暂停保前台、交互豁免、冷却、只处置超出量） | 框架+单测，阈值实验性未真机标定，未接自动处置 |
| 5 | 控制面私有化审计 | 见下表；审计发现 `extraArgs` 可绕过私有化，已把保留参数升 ERROR 并补全清单（-chardev/-serial/-netdev/-gdb/-spice/-daemonize） | 审计+修复+单测 |
| 6 | 对照式测试 | `scripts/check-test-discovery.sh`+基线（CI 门，只许涨不许跌）、golden argv 快照断言钉监听面。bench 门未做（无真机性能回归诉求，先不引入 JMH） | CI 门+单测 |
| 7 | 诊断做成用户产品 | `diagnostics/DiagnosticsProduct.kt`（死亡四分类、里程碑时间线、失败上屏文案、诊断包预览过滤磁盘/密钥） | `DeathClassifier` 已接入 `VmSession.awaitExit`（`run.exit` 事件带 `deathCause`，退出上屏文案带死因）；诊断包导出前经 `DiagnosticsExporter.preview` 弹确认框（`PocketVmRoot` 渲染 `DiagnosticsPreview.render()`，确认后才打包分享）；里程碑时间线已实现但未接入上屏 |
| 8 | 输入优先与帧路径测量 | `runtime/vnc/InputDiscipline.kt`（按键跟踪释放、指针合并限频、日志速率预算、帧拷贝计数）；RfbClient 关闭前释放全部已按键 | 代码+单测，真机帧率未验 |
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

## 未验证（如实标注）

全部十条均未真机验证：代际守卫的迟到回调、原子发布的断电恢复、探针
文案、内存阈值、诊断文案、输入释放与合并手感、更新检查网络层。
CI 只证明编译+单测。阈值与手感类结论等真机数据再定，不抄上游数字。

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

### v0.12 增量未验证（如实标注）

第 1–3、6、7 条只有编译与纯 JVM 单测：诊断包里的 `device.txt` /
`vm/last-failure.txt` 没有在真机上按真实机型读过一遍；`awaitingFullFrame`
的补齐收敛要靠真机改分辨率（Windows 里切显示设置）看是否一次补齐；轻点
落点在真机边缘手感上是否更准，需要手指在画面边缘试。第 4 条（线程上限按
SoC 读真实值）没有联发科设备，暂不开工。
