# iDroid 学习点落地记录（0.11.4）

来源：通读 tiann/iDroid 全历史（1290 提交）提炼的 Top 10。iDroid 为
GPL-3.0，PocketVM 为 MIT——**只借思想，不借代码**，以下实现均为自写。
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
