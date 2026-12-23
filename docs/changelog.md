# 版本演进与验证状态

本页是版本历史与真机验证结论的单点存放处（原在 README，2026-12 文档瘦身时拆出）。
当前发布版 **0.11.5**（2026-12-23，QEMU 11.1.2 / edk2 2026.08）。

## 版本演进（当前 0.11.5 / QEMU 11.1.2 / edk2 2026.08）

| 版本 | 关键变化 |
| --- | --- |
| 0.6.x | 执行层改为**动态链接 PIE**（静态 bionic 在本机 self-boot 即 SIGSEGV）；QMP 套接字移到内部 ext4 |
| 0.7–0.8.x | 失败原因取 QEMU 原始错误行；VNC 端口自动避让；pflash 固件自愈；`efi-virtio.rom` 放到 `-L` 根目录 |
| 0.9.0–0.9.1 | 提取 El Torito EFI 引导镜像；修复 **SIGILL（exit=132）**：引导镜像由 `usb-storage` 改挂 `virtio-blk` |
| 0.9.2 | **UEFI Shell 串口自动恢复**：监听固件串口，检测到 `Shell>` 自动输入 `fs0..fs3:\EFI\BOOT\BOOTAA64.EFI` |
| 0.10.0 | **升级 QEMU 11.1.2**（Debian `+ds` 源码 + NDK r27c）；适配新版 meson（pixman/`librt`/dtc/pc-bios），RUNPATH 归一 `$ORIGIN` |
| 0.10.1 | 修正 memfd 垫片：`shm_open` 名字含 `/` 会被 `memfd_create` 拒绝，去掉前导斜杠 |
| 0.10.2 | 合并远程改动（恢复被覆盖的 QEMU 11 适配 + 保留 glib 镜像/libffi 容错）；新增 `-PpvmSideBySide` 并行安装；纠正版本号回退 |
| 0.10.3 | **光驱改走 USB**：edk2 能从 virtio-scsi 光驱引导，但 WinPE 没有 `vioscsi`、读不到 `install.wim`；AHCI 正相反（WinPE 能读，edk2 无驱动引导不了）——**USB 是两边都支持的唯一总线**。新增 `CdTransport`（AUTO/USB/VIRTIO_SCSI），AUTO 先用 USB，若 QEMU 被信号杀死则自动降级 virtio-scsi 重试 |
| 0.10.4 | **固件升级到 edk2 2026.08**（原为 2024.02，老了两年半）：内置 2 份可选固件（2026.08 普通版 / 旧 2024.02 兜底），默认选 2026.08；Secure Boot 版未随包，需要时在界面「导入固件」覆盖；同时把**所有引导相关项做成可选**（光驱总线、输入设备、串口自动恢复、网卡、RNG、是否提取引导镜像、CPU 模型） |
| 0.10.5 | **UI 重构 + 最终版固件**：界面从两块平铺卡片升级为带底部导航（虚拟机 / 环境 / 关于）的分层界面——列表页渐变 Hero + 聚合统计 + 可展开环境就绪条 + 重做虚拟机卡片（状态色条/规格 chips/磁盘进度条）；控制台页概览/日志双 Tab；新增环境页与关于页。固件定版为 **edk2 2026.08**（原版 2024.02 兜底并列打包，运行时按文件名排序自动优先 2026.08）；修复提取标记升 v6 避免升级短路、移除误删 `QEMU_EFI-*` 的清理逻辑 |
| 0.10.6 | **Windows 安装配方（全网调研落地）**：显示设备可配 ramfb / virtio-gpu——ramfb 是社区三份独立教程一致的安装期显示（virtio-gpu 的驱动交接会清空 scanout，安装途中出现「Display output is not active.」占位画面）；挂 VirtIO 驱动盘时安装 ISO 只走 virtio-scsi（**Windows 无法同时配置两个 ISO 设备，同挂必冻结**，richliu 实测）；占位画面排查补 Ctrl+Alt+F1 / `console=tty0`（社区确认这是引导器→登录界面间的正常过渡）；关于页/控制台补完整 Win11 ARM64 安装配方（22589 可用 25226 必坏、`vioscsi → w11 → ARM64`、TESTSIGNING、NetKVM/viogpudo） |
| 0.10.7 | **性能占用仪表**：控制台新增「性能」Tab，1 Hz 采样 QEMU 进程的 CPU（多线程 TCG 下可超 100%）、每 vCPU 占用、RSS 内存（占手机物理内存比例）、磁盘 I/O（MB/s）与运行时长，附 60 秒 CPU 迷你图。全部宿主机侧采集（`/proc/<pid>/{stat,statm,io}` + QMP `query-cpus-fast`），客户机无需装 agent，Windows 安装过程中也能看 |
| 0.10.8 | **修复子进程 PID 获取（真机上仪表/健康探针静默失效的根因）**：`Process.pid()` 的反射 invoke 在 JDK 16+ 撞模块封装、在 ART 上是隐藏 API，两条反射路都断时 `pidOf` 返回 -1，健康探针与性能仪表会**静默不启动**。新增 `/proc` 扫描兜底（`diagnostics/ChildProcess.kt`：ppid==本进程 且 cmdline 含 qemu 的直接子进程），任何 Linux/ART 上都成立；补 9 个测试：5 个假 /proc 夹具 + 4 个**真内核**集成测试（解析测试 JVM 自身 /proc、采样真实忙等进程、双子进程中按 qemu 名扫描、已回收 PID 返回 null） |
| 0.10.9 | **GICv3 修复 bootmgfw 启动即 Data Abort**：`-machine virt,highmem=on,gic-version=3` 对齐 Windows on virt 已验证配置；同版修掉降级把 `usbInput` 一起写回 false、导致降级一次后键盘永久失效的问题——现在只换光驱、输入保持 USB |
| 0.10.10 | **修复「虚拟机自己关闭」的根因：ARMv9 PAC + 跨线程协程切换**。bionic 的 `sigsetjmp/siglongjmp` 用每线程 APIA 密钥签名 SP/LR，QEMU sigaltstack 协程在别的线程首次 enter 时 `autiasp` 必失败，FEAT_FPAC 直接 SIGILL（exit=132，tombstone 在 libc `longjmp+460`）——表现为跑 50–300 秒后随机消失。新增 `scripts/patch-qemu-pac.py` + `scripts/qemu-pac-shim.S`：把 `sigsetjmp/siglongjmp` 的 .plt 槽改跳新增 PT_LOAD 里的无签名 `jmp_save/jmp_restore`。真机同配置 11 分钟不崩并**首次进入 Windows 11 安装程序界面**。同时把显示设备默认改为 `ramfb`、降级只换光驱不换输入 |
| 0.10.11 | **新增「禁用 USB」选项**：编辑页「引导选项 → USB 总线」设为禁用后，QEMU 不创建 xHCI，USB 键鼠与 USB 光驱全部消失——光驱固定 virtio-scsi + AHCI、输入固定 virtio；给「一碰 USB 栈就 SIGILL」的机型用（本机 usb-storage 实测如此）。配置里对应 `usbDisabled`，即使 CD 总线/输入仍存着 USB 也会被强制覆盖。代价是虚机里没有可用键盘（本机 virtio 键盘收不到按键）。同时修正编辑页里两处过时说明：降级现在只换光驱，不再把输入一起改成 virtio |
| 0.10.12 | **防回归 + 归因提示**：`app/build.gradle.kts` 新增 `verifyQemuPacPatch`，构建前按 SHA256 校验执行层是否带 PAC 补丁——重建 QEMU 后忘记补丁会直接构建失败，不再把「随机崩」带上真机。`FailureHints` 补上 exit=132 的归因（USB 存储栈 / 旧执行层的 ARMv9 PAC），排障文档新增「跑几十秒到几分钟后自己关闭」条目 |
| 0.10.13 | **修性能页的三个数据源**：①「已运行」改用 QEMU 进程 `/proc/<pid>/stat` 的 starttime 推算，不再从 QMP 握手开始算（慢启动不再少算）；② RSS 在 `statm` 不可读时回退 `/proc/<pid>/status` 的 `VmRSS`，两者都读不到时显示「不可用」而不是 0；③ 磁盘 I/O 在 `/proc/<pid>/io` 被系统隐藏时回退 QMP `query-blockstats`，同时修掉「一次读失败后下一拍跨缺口求差、算出巨大假峰值」的 bug（vCPU 读失败同理） |
| 0.10.14 | **新增 App 内 SSH 控制台**：控制台第 4 个 Tab，经 QEMU hostfwd 连接客户机 sshd，逐条执行命令并实时回显 stdout+stderr（mwiede JSch，密码认证）。自带常用快捷命令；密码只在内存里，不落盘。SSH 连接随 VM 停止/切换自动断开，失败原因翻成中文（认证失败/端口拒绝/超时） |
| 0.10.15 | **SSH 交互终端（PTY）**：SSH Tab 新增「交互终端」卡片，打开 `shell` 通道（xterm-256color，160×40），支持 sudo 密码提示这类必须真实终端的命令；输出自动剥 ANSI 转义（颜色/光标/OSC 标题）后与命令模式共用输出区，「^C」按钮发送 Ctrl+C。命令模式（exec）保留，适合脚本化的一次性命令 |
| 0.10.16 | **美术与 UI 优化**：补齐自适应启动图标（琥珀渐变 + 深色终端提示符，含单色主题层），Android 12+ 启动页改用品牌色；浅色主题从默认紫色改成完整的「暖纸」配色（对比度 ≥4.5）；统一字号/行高并给统计数字启用 tabular numerals；卡片加细描边与展开动画，状态胶囊加圆点并按明暗主题取色，进度条/容量条动画过渡，空状态加同心光晕，Hero 头图加半透明光斑，CPU 迷你图改成渐变填充 + 末点标记 |
| 0.10.17 | **天玑 / 16 KB 页设备兼容**：PAC 补丁新增的 PT_LOAD 从 4 KB 改成 16 KB 对齐（原执行层本来就是 0x4000），否则部分天玑 9xxx / Android 15+ 的 16 KB 页设备会被 linker64 以 `empty/misaligned PT_LOAD` 拒绝加载；16 KB 设备跳过 4 KB 对齐的静态探针，避免把对齐问题误报成「静态执行不可用」；`FailureHints` 增加对应中文归因。补丁脚本与 Gradle 构建校验同步检查 16 KB 对齐 |
| 0.10.18 | **UI 超级升级**：页面切换滑动淡入；底部导航改成会展开选中项的悬浮胶囊 dock；首页 Hero 改成深色玻璃 + 琥珀光晕 + 渐变字，统计并入头图；VM 卡片运行中直接显示 CPU / 内存 / I/O 和迷你曲线，并加状态描边；控制台顶栏加状态胶囊 + 一键启停 + 刷新图标，四个 Tab 加图标并做切换动画；执行环境页加 Hero 概览；创建页加配置摘要 chips；状态圆点在启动/停止时呼吸（其余状态零动画）；同时修掉 Scaffold 与页面重复应用 inset 导致的双重留白 |
| 0.10.19 | **全代码审计修复**：启动/停止改为不可被 UI 取消（NonCancellable），退出 App 不会再留下无人监管的 QEMU；前台服务生命周期收回 VmSession（提前启动、退出/失败自动收，修 Android 12+ 后台启动崩溃与唤醒锁泄漏）；`send-key` 移出主线程并按 vmId 校验；日志/串口/argv 按 vmId 隔离（不再串台）；修复 CD 降级与 VNC 端口两次保存互相覆盖、自动回车每 3 秒重复注入、旧 SSH 通道回调关掉新终端、ISO/固件导入留下半个文件（改 `.part` + 可取消 + 大小校验）、删除 VM 被另一台运行误拦、通知与启动按钮忽略 busy、控制台硬件返回键、创建页摘要被运算符优先级截断等 |
| 0.10.20 | **修「不开虚拟机也卡」**：新增 `perf` 构建类型（release 运行时、debug 签名、包名仍是 `dev.pocketvm.debug`，可直接覆盖安装），APK 从 70 MB 降到 53 MB；Compose 侧移除全屏环境光与卡片/导航的尺寸动画，把光晕移到窗口背景层由系统缓存，Hero 渐变改用 `drawWithCache` 缓存 Brush。debug 版本的 debuggable / Compose 调试开销是这次卡顿的主因。构建：`./gradlew :app:assemblePerf -PpvmSideBySide=true` |
| 0.10.21 | **客户机按键面板**：控制台新增方向键 / Enter / Esc / Tab / 空格 / F2 / F10 / Del / Ctrl+Alt+Del 与「键入文本」输入，按键经 QMP 直接注入客户机——手机 VNC 客户端没有方向键也能操作固件启动菜单；串口 watcher 另加「Please select boot device:」自动回车兜底。仍是 perf 构建（非 debuggable，可直接覆盖 0.10.20） |
| 0.10.22 | **实测与细节修复**：真机上滑动 648 帧 Janky 0.15%、90th 9ms；修浅色主题状态栏/导航栏仍是白图标（看不清）；去掉会换行的「应答引导提示」按钮（按键面板已有 Enter）；同时清理死代码 |
| 0.10.23 | **大小核调度（TCG 性能）**：启动时按各核 `cpuinfo_max_freq` 识别性能核簇，用 `/system/bin/taskset` 把 QEMU 限制在性能核（本机 cpu2–7），小核留给 UI；同频/读不到频率/ taskset 不可用时自动回退。OOBE 反复 0x3B 的机器把 vCPU 从 8 降到 4。新增 CpuTopologyTest（含 SM8650 掩码 fc 的用例） |
| 0.10.24 | **主题 redesign**：灰白中性色主题（琥珀品牌色 → Google Stitch 风格，亮/暗两套同步）；局域网模式暂不可用（QEMU 构建缺 DES 后端，校验器以 `VNC_LAN_UNAVAILABLE` 在启动前拦下）；新增 GitHub Actions CI 跑单元测试 |
| 0.10.25 | **界面/交互优化**：编辑页「保存」固定到顶栏，不用滚到表单底部；点 VM 卡片空白处直接进控制台；客户机按键面板加触感反馈与「上次发送 ✓/✗」状态；修每 vCPU 占用全显示 100% 的 bug——Android 16 上 `/proc/<tid>/stat` 返回线程组聚合值，改用 `/proc/<tid>/schedstat` 的每线程运行纳秒 |
| 0.10.26 | **iPhone 11（iOS）机型**：接入 ChefKiss Inferno（QEMU 10.0.2 fork）作为第二个执行层 `libqemu-inferno-system-aarch64.so`，新增 `APPLE_T8030` 平台：`-M t8030` 直接加载 kernelcache/DeviceTree，7 个 NVMe namespace，还原包 zip 在 App 内导入（Apple 固件不进 APK）。已知限制：旧 restore 镜像与最新 Inferno 的 chip-id 补丁不兼容时，iOS 停在 `data-protection` 启动任务 panic，需要按官方流程重新 restore |
| 0.10.27 | **Android（ARM64）机型**：新增平台预设，导入可 UEFI 启动的 arm64 Android 磁盘镜像（.img/.qcow2，自动识别 raw/qcow2），固定 virtio-gpu、关闭光驱、内存 4 GB 起；GSI 组件（system/vendor/kernel）拼装仍在实验阶段 |
| 0.10.28 | **Android 机型加固**：未导入磁盘镜像时启动前直接拦下（不再创建空盘）；创建页 / 列表显示镜像格式（raw / qcow2）与大小；README 增加 Android 镜像准备说明 |
| 0.10.29 | **运行期看门狗（主循环停摆可观测）**：每 5 秒采样 QMP `query-status` 往返、VNC RFB banner、串口字节增量与主线程 / vCPU 分线程 tick，异常窗口写入 `run-<id>.watchdog.jsonl` 并纳入诊断包；`VmSession` 暴露 `diag` / `diagEvents` 供控制台消费；判据阈值与判读方法见 `docs/troubleshooting.md`；新增 21 个单测 |
| 0.10.30 | **下线 VNC 局域网入口（P1 决策 D1=B）**：创建页不再提供「局域网」选项，控制台与端口转发固定展示 127.0.0.1 + adb forward；旧配置仍由校验器以 VNC_LAN_UNAVAILABLE 拦下并给出迁移提示。局域网 VNC 留待未来重建执行层（补 DES/nettle）时恢复 |
| 0.10.31 | **控制台诊断 Tab（T11）**：控制台新增第 5 个 Tab「诊断」，直接消费看门狗的 `diag` / `diagEvents`——展示 7 种判定、QMP / VNC / 串口 / 主线程四信号、线程分布、停摆事件时间线、判读摘要与原始快照；停摆时可一键导出诊断包或停止虚拟机；数据只读快照、UI 不重算判定；新增 22 个纯函数单测 |
| 0.10.32 | **manifest 观测字段（T14）**：新增 sessionId（一次启动跨降级阶梯稳定）、qmpConfirmedAt / runningAt 时间戳，以及 cdTransport / usbInput / serialEnabled 的生效值；旧 manifest 仍可解码；新增 4 个单测。为 P1 报表按 session 聚合启动耗时、阶梯命中与 exit 分布提供数据基础 |
| 0.10.33 | **P0-A 批次 1（操作体验）**：CD 安装介质提示卡与一键「发送 Enter」、Windows ISO 版本/驱动盘提示（22589 / 25226 / 26300）、ISO 导入离页保护（确认 / 取消 / 保留文件并清 `.part`）、平台选择 320dp 布局；新增 11 个单测 |
| 0.10.34 | **A3a 修复 + 25226 二次确认**：CD 提示卡覆盖 FIRMWARE / LOADING / BOOT_PROMPT，不再随阶段前进消失，保留手动关闭与 180s 安全窗口；选择 25226 时二次确认（不硬阻断）；新增 7 个单测 |
| 0.10.35 | **灰白中性色重设计（Stitch）**：虚拟机列表、创建向导、控制台改用灰白中性配色，亮/暗两套主题同步；整理卡片层级与间距 |
| 0.10.36 | **界面细节收敛**：统一间距与文本截断，修复换行/溢出 |
| 0.11.0 | **Android 17 工具链 + 官方技术栈迁移**：AGP 9.1.1 / Gradle 9.3.1 / Kotlin 2.2.10 / compileSdk+targetSdk 37；性能调度（vCPU 绑性能核、温控降档、持续性能模式）；导航迁移 Navigation Compose；数据层 Room 2.7.2 + DataStore + NetworkMonitor；Hilt 2.59.1 依赖注入 + WorkManager 日志清理；H4 冻结归因与启动/会话报表 |
| 0.11.1 | **内置 VNC 阶段 1 + 设计令牌全页 + 0.11.0 后 main 改动一并带出**：自研 Kotlin RFB 客户端（RFB 3.8 握手 None+密码、Raw/CopyRect/Hextile/ZRLE 解码、增量更新、绝对定位触控、软键盘逐字 keysym），控制台新增「画面」Tab 自动连接，不再必须装外部 VNC 客户端；界面设计令牌（间距/圆角/图标/动效）套全部页面，硬编码 dp/sp/tween 清零，规范见 [design-system.md](design-system.md)；修 issue #4 两问题（杀进程恢复深层页垫回退栈、-L 数据解压完整性同时查 keymaps 且标记升 v4 自愈）；文档瘦身（README 只留入口，版本历史/平台状态拆单点文档）。同时带出此前 main 未发版改动：**TPM 2.0 阶段 2**（swtpm 进程管理，默认关、无 UI 开关）、**本机只读调试接口**、**本机/CI 统一侧载签名**、**多机同跑第一版、VM 复制、客户机串口控制台**、**停止态 / 运行时快照与 qcow2 ⇄ raw 转换**（qcow2→raw 无 UI 入口）。以上均含单测、CI 绿，**真机视觉、VNC 真机帧率/触控/输入法及其余新功能真机验证待做** |
| 0.11.2 | **借鉴 iDroid v0.11 三条纪律**：① 调度纪律——性能调度新增线程名册（vCPU>IO>主线程分类排名、上限 12、下发前剔除死 TID）与档位滞回（翻转 30 秒冷却，SEVERE 立即降档）；ADPF 会话只能登记本进程线程、QEMU 是子进程绑不了，纪律落到 taskset+nice 路径，没硬套 ADPF。② 缓存带身份+失败负缓存——能力探测缓存键含 SoC+系统指纹+内核，只缓存明确不可用结论，可用不缓存，畸形缓存拒绝。③ 畸形输入一律拒绝——ZRLE 长度先限幅（64MiB）再分配、矩形尺寸上限、ISO 声明大小负数/超额拒绝、固件超 256MiB 拒绝、快照元数据路径穿越与负大小拒绝、QMP 行长限幅 1MiB，每个拒绝点配畸形样本单测。以上均含单测、CI 绿，**真机调度收益、负缓存命中、VNC 畸形拒绝不误伤正常流均未验证** |
| 0.11.3 | **虚拟 TPM 2.0 开关落实**：虚拟机设置「显示与高级选项」新增「虚拟 TPM 2.0」开关（默认关），配置持久化（Room v1→v2 加 enableTpm 列，已有虚拟机默认关）；开启后启动先拉起 swtpm 并接 tpm-tis-device，关机停进程保留状态，状态按虚拟机隔离。**真机 tpm.msc/Get-Tpm 未验证** |
| 0.11.4 | **iDroid 全历史学习十条落地**（只借思想不借代码，见 docs/idroid-learnings.md）：进程监督身份握手+generation 与全部停止终端化、事务式原子发布与派生缓存自愈、能力探针必填/警告分级、内存压力绝对下限三档处置（阈值实验性）、控制面私有化审计（extraArgs 保留参数升 ERROR 拦截）、CI 测试发现完整性门与 golden argv 断言、诊断死亡四分类/里程碑/预览、输入按键释放与指针合并/日志预算、Guest 桥接契约文档、KNOWN-ISSUES 与 issue 两态及更新检查形态。**全部真机未验证** |
| 0.11.5 | **内置 VNC 阶段 2/3**：粘滞修饰键（Ctrl/Alt/Shift/Win）+ 功能键/方向键/Home/End/Ins/Del/PgUp/PgDn 面板、Ctrl+Alt+Del（QMP send-key）、Send text（2000 字符上限+风险提示）；单指点按/拖动/长按右键、双指点按右键、1x 双指滑动滚轮、捏合 1x–4x 缩放与放大后平移、一键适应画面；RFB ClientCutText/ServerCutText 与安卓剪贴板双向同步（**默认关**，回路抑制，≥64 KB 截断拒收）、更新请求 33ms 节流、脏矩形合并；外部 VNC 客户端保留为高级选项。协议/纯逻辑/假服务端 JVM 单测通过（最终全量实跑 56 套件 / 493 用例 / 0 失败 / 6 跳过），**真机手势/输入法/剪贴板/帧率待验**；**Gradle Configuration Cache 默认启用**（改写 verifyQemuPacPatch 与 Windows pathing-jar 闭包，二次 `:app:testDebugUnitTest` 55s→26s）；**VmSession 拆分收官**（P1.4：预检 → `LaunchPreflight.kt`、Apple T8030 → `AppleLaunchRunner.kt`，1476→1045 行，`LaunchChecks` 复用端口/socket/文件检查）；**更新检查 UI 接入**（`runtime/UpdateChecker.kt`：releases/latest 手动重定向校验 + ETag/304 条件请求，关于页「检查更新」手动入口与发布页跳转，单测覆盖响应判定）；**能力检查 UI 接入**（环境页「能力检查」卡：`CapabilityProbe.environmentReport` 汇总执行层必填项与逐 VM 内存警告，`ProbeRow` 显示状态/原因/修复入口；`run.exit` 事件带 `deathCause`，退出上屏文案按死亡四分类标注宿主杀进程等死因）；**诊断包分享前预览**（`DiagnosticsExporter.preview` 列出将包含的文件与大小并过滤磁盘/密钥，全局确认框点「确认并分享」后才打包分享）；**AVF（pKVM）执行层落地**：新增第四个平台 `AVF_ARM64`（Linux（AVF 加速）），第三方 APK 以反射调用 Android 官方 `android.system.virtualmachine.*`（@SystemApi，HiddenApiBypass 6.1 放开隐藏 API 例外）启动自定义 ARM64 Linux 客户机——内核（raw ARM64 Image 或 gzip vmlinuz 自动解压）与可选 initrd / rootfs 按 VM 导入，串口 hvc0 接入控制台（AVF 平台只有「控制台 / 性能」Tab），停止走 `VirtualMachine.stop()` + 回调收尾；需设备声明 `android.software.virtualization_framework`、支持非保护型 VM，并 adb 授予 `MANAGE_VIRTUAL_MACHINE` / `USE_CUSTOM_VIRTUAL_MACHINE`（卸载重装需重授）；环境页「能力检查」新增 AVF 项并显示授权命令；AVF **不能跑 Windows**（Windows 仍走 QEMU）。含 `AvfLaunchTest` 纯 JVM 单测，**无真机连接，AVF 全链路真机未验证** |
| main（未发版） | **iDroid v0.12 增量三条落地**（只借思想不借代码，见 docs/idroid-learnings.md 的「v0.12 增量」）：① 能力检查读真实状态——新增「电池白名单」警告项（`BatteryOptimization.isWhitelisted` 现场读，H4 冻结的唯一 App 侧缓解），环境页「能力检查」传入真实值；② 诊断包环境快照——`diagnostics/DiagnosticsEnvironment.kt` 把 app 版本/机型/指纹/SoC/页大小/内存与 Java 堆上限/CPU 拓扑/温控档位/电池白名单/存储/执行层与 AVF 状态写进 `device.txt`，读不到的一律 `unknown`；③ 诊断包「最近一次失败」剔旧——`FailureHistory` 把干净关机与旧 App 版本的记录排除在外（只计数不采用），输出 `vm/last-failure.txt` 并进预览清单；④ 内置 VNC 两处真机手感修复——改分辨率后丢弃旧尺寸脏区并**持续请求整屏直到新缓冲补齐**（`coversFully`），轻点与拖动改为**在落点生效**（`DragStart.fromX/fromY`）；⑤ **iDroid 全史（1577 提交，立项→2026-12-23）复核后的四条诊断保真落地**：`exit=137` 不再一律报「内存压力」——退出时现场收证据（剩余子进程数 / 可用内存与 `lowMemory` / 温控档位 / 子进程上限状态），按「子进程上限 → 内存压力 → 热与省电 → 证据不足」四条分支给带数字的中文归因，证据不足时给排查顺序而不是假答案（`runtime/ExitEvidence.kt`，`run.exit` 事件带 `killSuspect` / `childProcesses`）；新增**子进程上限**事实（`runtime/ChildProcessLimit.kt`，按 `FeatureFlagUtils` 口径解析标志位、三段式 ADB 命令、「ADB 提过」只是自述且一旦怀疑被杀就作废）；`device.txt` 新增**网络快照**（传输类型 / IPv4 / 默认网关 / DNS / 私有 DNS / VPN，`NetworkInfo.snapshot`）与**源码修订**（`BuildConfig.GIT_SHA`，构建时直接解析 `.git/HEAD`，不起 git 进程），并写明 `logcat=未采集` 的采集覆盖。含新增纯 JVM 单测（137 四条分支与文案数字、标志位解析、子进程计数、环境快照新分组，`IdroidFullHistoryTest` 13 例；全量实跑 **59 套件 / 516 用例 / 0 失败 / 6 跳过**），**真机读包与真实 SIGKILL 复现仍待验** |
| main（未发版·诊断补充） | **App 自己被杀的取证**（对应 GitHub issue #4 用户反馈的「Alpine 启动即闪退」）：`runtime/AppExitRecord.kt` 每次启动回读 `ActivityManager.getHistoricalProcessExitReasons`（API 30），把上次异常退出的原因归类为「App 内存上限 / LMK / 崩溃 / ANR / 其它」，连同 RSS 写进 AgentFeed 的 `app.exit_prev` 与 `device.txt` 的 `lastAppExit=`；正常退出（自退 / 用户结束 / 安装更新）不播报，基线推进不重复。成因：App 被杀时进程内无人能写日志，此前「闪退」只能靠用户口述。含 `AppExitRecordTest` 5 例 |
真机（Redmi K70 Pro / SM8650 / Android 16）已达到：QEMU 进程稳定运行、edk2 固件画面出现、VNC 可连。
失败时优先看三处：`run-<id>.log`（QEMU 原始错误行）、`run-<id>.serial.log`（固件串口输出）、诊断包里的 `qemu-probe.txt`。

## 验证状态

| 项 | 结论 |
| --- | --- |
| 编译（aarch64 动态 PIE） | 通过；单元测试以 `:app:testDebugUnitTest` 实跑为准（2026-12-23 实跑：57 套件 / 498 用例，failures=0 / errors=0，6 个 `qemu-img`/`qemu-io` 交叉校验用例因宿主机未装而 `assumeTrue` 跳过） |
| APK 结构 | `lib/arm64-v8a/libqemu-system-aarch64.so` + keymaps，`extractNativeLibs=true` |
| 真机启动 QEMU | **通过**（小米 14 Pro / Android 16）：UEFI 起来、ramfb/virtio-gpu 均可出图、VNC 服务正常、USB 键盘/数位板输入可用 |
| 安装介质启动 | **通过**：固件从 USB 光驱引导 → Windows 安装程序答完「按任意键」→ `Loading files...` 走完 → WinPE 接管。USB 崩溃回退 virtio-scsi 后：无驱动盘时同一 ISO 双挂（scsi-cd 引导 + AHCI 副本供 WinPE 读 `install.wim`）；挂驱动盘时只走 virtio-cd（两个 ISO 设备同屏会冻结安装） |
| Windows 安装全流程 | **已完成，真机到桌面**（2026-11-12 真机）：审计模式建立本地账户 pvm（pvm/pvm）并完成优化（SysMain/WSearch/DiagTrack 停用、休眠关闭、RDP 开启），压盘后经 App 导入，UEFI + ramfb 从 NVMe（ESP 回退启动）进入锁屏 → 桌面；8 vCPU / 8192 MB。此前两个拦路问题已修——① 显示设备：`virtio-gpu-pci` 的 GOP 没有线性帧缓冲（`Mode->FrameBufferBase=0`、`FrameBufferSize=0`），bootmgfw 把 NULL 存成目标表面，首次清屏 memcpy 写地址 0 触发 Data Abort（ESR `0x96000047`、FAR `0x0`），默认改为 `ramfb`；② 随机消失：ARMv9 PAC 使跨线程 `siglongjmp` 的 `autiasp` 失败（exit=132，libc `longjmp+460`），执行层已打无签名协程切换补丁。此前复现的「主循环停摆」均为 MIUI/HyperOS 的 cgroup 冻结（非 QEMU 故障），电池设「无限制」后持续解冻，App 已加 H4 采样间隙检测（详见 `docs/troubleshooting.md`） |
| 调试接口 | 单测（token/鉴权/钳制/快照排除清单）+ CI 通过；真机联调待做（需先停掉运行中的 VM） |

第一次上机时最值得盯的三件事：`QemuEnvironment` 是否报 `QEMU_MISSING`（找不到 .so）、
日志里有没有 `Could not read keymap`、以及 VNC 端口是否真的在监听。

