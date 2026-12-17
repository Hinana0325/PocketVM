# 网络实验室与多架构模板研究方案

> 状态：研究方案，未实现、未真机验证。基线为本地 `main`（`6de5737`）。
> 排期位置对应 [roadmap.md](roadmap.md) 的 P3「多 VM 互联与网络实验室」；
> x86_64 / RISC-V 在路线图里仍是「扩展，不进 P0–P2」，本文只给模板路线，
> 不改变既有优先级。现状事实以代码为准，本文不复制
> [architecture.md](architecture.md) 与 [../AGENTS.md](../AGENTS.md) 的全文。

## 结论先行

1. **多 VM 互联不需要 Root，也不需要 TAP。** 推荐保留现有第一张网卡
   `user` NAT（出网 + hostfwd），再加第二张网卡接一个 **App 内虚拟交换机**：
   每台 QEMU 用 `-netdev stream,addr.type=unix` 连到内部存储的 unix socket，
   App 按 MAC 学习/泛洪转发以太帧。任意启动顺序、两台以上、实验室之间隔离，
   且不把帧送上局域网。`socket listen/connect` 与 `mcast` 只作探针与兜底，
   `vde`、`tap` 在未 Root 安卓上不成立（理由见第 3 节）。
2. **多架构的第一道门不是模板字段，而是新执行层。** 当前只编
   `aarch64-softmmu` 一个 target；x86_64 与 RISC-V 各要一个跑在 arm64 宿主上、
   模拟异架构客户机的 QEMU 二进制（各约数十 MB、都要打 PAC 补丁、都要过
   16 KB 页对齐校验），外加各自的固件与 `-L` ROM。模板抽象应先以现有 ARM
   为唯一实现抽出来并用黄金 argv 测试锁住行为，再接新架构。
3. **顺序建议：网络实验室 → 模板抽取 → RISC-V Linux → x86_64。**
   RISC-V `virt` 与现有 ARM `virt` 的设备模型最接近，适合验证抽象；
   x86_64 需求最大但 TCG 跨架构性能预期最差、设备差异最多，放最后且
   首发只承诺轻量 Linux / DOS / 旧系统实验，不承诺 Windows x64 可用。

## 1. 现状

### 1.1 客户机网络：单网卡 user NAT

`QemuCommandBuilder` 只生成一张网卡（`enableNet ?: profile.net` 为真时）：

```text
-netdev user,id=net0[,hostfwd=tcp:<bind>:<hostPort>-:<guestPort>...]
-device virtio-net-pci,netdev=net0
```

- 后端是 libslirp 用户态 NAT：客户机固定拿到 `10.0.2.15`，出网走手机网络，
  无需 Root/TUN，无桥接（[architecture.md](architecture.md)「网络与控制台通道」）。
- `hostfwd` 只支持 TCP（`PortForward` 模型只有 host/guest 端口），绑定地址
  跟随 VNC 姿态：仅本机时 `127.0.0.1`，局域网时 `0.0.0.0`（当前局域网被
  校验器以 `VNC_LAN_UNAVAILABLE` 拦下，实际只有回环）。手机侧端口 ≥1024，
  校验器查范围、单机内重复、跨 VM 复用（`ConfigValidator`）。
- 网卡不设 MAC：所有 VM 用 QEMU 默认 MAC。单机 NAT 下互不可见所以没暴露；
  一旦互联，重复 MAC 会让交换机/ARP 直接乱套，这是实验室必须先补的。
- `-L` 数据目录缺 `efi-virtio.rom` 时整张网卡被禁用（`VmSession` 预检），
  降级阶梯的最小档（`LaunchProfile.MINIMAL`）也关网络。实验室网卡若沿用
  这套逻辑，会出现「VM 起了但实验室静默没接上」——必须改成显式失败或显式保留。
- VNC 只绑 `127.0.0.1`（显示号 = 端口 − 5900），局域网模式因执行层缺 DES
  后端不可用（决策 D1=B）。QMP 与串口走内部存储 unix socket（FUSE 建不了
  unix socket）。这两条决定了实验室的敞口基线：**只走回环/unix，不上局域网**。

### 1.2 多机同跑已有，互联没有

`VmSessionHost` 按 vmId 持有多个 `VmSession`：独立 QEMU 进程、VNC 端口避让、
`SessionBudget` 内存预算（系统保留 1 GB）、保活服务引用计数。也就是说
「同时跑两台」的基础设施已在（真机验证待做），缺的只是 VM 之间的那段链路
和它的生命周期管理。

现有配置下其实有一个零代码的互通土办法：VM B 在客户机里连
`10.0.2.2:<hostPort>`（slirp 的宿主别名），经 VM A 的 hostfwd 进 A 的服务。
它只能通预先映射的 TCP 端口、源地址被 NAT、没有 ping/广播/邻居发现，
只能算临时绕法，不是实验室（见 3.1）。

### 1.3 架构耦合点（模板要拆的东西）

当前只有 ARM64 一条 UEFI 链路（另有 Inferno `t8030` 专用执行层，不在本
方案范围）。写死 ARM 的地方至少包括：

| 耦合点 | 现状 | 位置 |
| --- | --- | --- |
| 执行层 | 只编 `aarch64-softmmu`，产物 `libqemu-system-aarch64.so`（约 34 MB） | `scripts/build-qemu-android-dynamic.sh` |
| 执行层选择 | 扫描 `libqemu-system*`，含 `aarch64` 的排前面，取第一个能跑的 | `QemuEnvironment.resolve()` |
| 平台枚举 | `UEFI_ARM64` / `APPLE_T8030` / `ANDROID_ARM64`，Room 存字符串 | `VmPlatform` |
| 机器/CPU | `-machine virt,highmem=on,gic-version=3`；档位 CPU `max` / `cortex-a76` | `QemuCommandBuilder`、`LaunchProfile` |
| 固件 | edk2 AAVMF pflash，code/vars 必须等长且当前固定 64 MiB | `FirmwareManager`、`QemuAssets` |
| 设备 | ramfb / virtio-gpu、NVMe / virtio-blk、USB xHCI 输入、ich9-ahci 光驱副本、`tpm-tis-device` | `QemuCommandBuilder` |
| 串口 | Linux `console=ttyAMA0`（PL011） | 文档与救援逻辑 |
| ROM 哨兵 | 以 `efi-virtio.rom` 是否存在判断 `-L` 数据完整性与网卡可用 | `QemuAssets`、`VmSession` |

## 2. 目标与非目标

目标（网络实验室第一版）：

- 两台以上 VM 在同一虚拟二层网段互通：ARP、ICMP、TCP/UDP、广播可用；
  不同实验室互不可见。
- 任意启动/停止顺序；一台重启不拖垮其他成员；成员增减不要求重启全组。
- 第一张网卡的出网与 hostfwd 行为不变；实验室可选择纯隔离（关上行）。
- 全程不 Root、不上局域网、不新增系统权限弹窗。

非目标：桥接到手机 Wi-Fi/局域网、让局域网设备访问客户机、VLAN/路由协议
实验平台、抓包分析器（只预留计数与可选 pcap 导出）、KVM 接入。

## 3. 多 VM 互联方案对比

| 方案 | 拓扑 | 启动顺序 | 未 Root 可行性 | 主要问题 | 判定 |
| --- | --- | --- | --- | --- | --- |
| `user` + hostfwd 串联 | 映射端口的 TCP | 任意 | 已可用 | 无二层、无 ping/广播、手动映射 | 临时绕法 |
| `socket listen/connect`（TCP 回环） | 点对点，恰好 2 台 | 监听方先起 | 可行，端口 ≥1024 | 角色分配、断线重连、第三台无处接 | 探针/兜底 |
| `socket mcast`（UDP 组播） | 共享总线，N 台 | 任意 | 待真机验证 | 组播是否只走回环、静默失败、无鉴权 | 探针，验证后可作兜底 |
| `dgram` unix 点对点 | 点对点，恰好 2 台 | 任意 | 可行，路径在内部存储 | 仍是 2 台；路径重复会静默抢链路 | 探针 |
| **`stream` unix + App 虚拟交换机** | 星型，N 台 | 任意 | 可行，复用 QMP 的 unix socket 经验 | 要自己写交换机（帧转发/计数/背压） | **推荐** |
| `vde` | 经 vde_switch 的 N 台 | 任意 | 需移植 libvdeplug + 守护进程 | 当前构建没编入；多一个常驻进程 | 不做 |
| `tap` / bridge | 宿主网桥，N 台 | 任意 | **不可行** | 建 TAP/网桥要 `CAP_NET_ADMIN`，SELinux 域也不放行 | 不做 |
| `VpnService` TUN | 三层，整机流量 | 任意 | 可行但要用户授权 | 占系统唯一 VPN 槽、只有 IP 包没有以太帧 | 不做 |

随包二进制的帮助串里有 `user` / `socket` / `stream` / `dgram` / `tap`
后端，构建脚本是 `--without-default-features` 加显式
`--enable-tcg --enable-vnc --enable-slirp`，没有 `--enable-vde`、jniLibs 里
也没有 libvdeplug——即 `vde` 后端大概率没编进来（通用帮助串里出现 `vde`
字样不算证据），要用先在真机上以 `-netdev vde,...` 实测报错为准。

### 3.1 user netdev 的限制（为什么不能靠它做实验室）

slirp 在 QEMU 进程内终结二层：每个 VM 的 `10.0.2.0/24` 是各自独立的
NAT 域，客户机之间没有共同网段。固有限制包括：入站只能靠 hostfwd 逐端口
映射（本项目还只暴露了 TCP）；ICMP 基本不通（ping 宿主/外网不可靠，
ping 另一台客户机无从谈起）；广播/组播/邻居发现不出 NAT 域；
客户机看到的源地址是 NAT 网关而非对端。`10.0.2.2` 串联绕法（1.2 节）
继承全部这些限制。它适合「出网 + 发布几个服务」，不适合「一个网段」。

### 3.2 socket listen/connect

`-netdev socket,id=net1,listen=127.0.0.1:<port>` 与对端
`connect=127.0.0.1:<port>` 之间传以太帧（TCP 流内带 4 字节大端长度前缀）。
优点是确定性：回环 TCP 在安卓上行为可预期，不依赖组播。缺点是结构性的：
一条链路恰好两端；监听方必须先起（连接方连不上时 QEMU 不报错、不重试，
链路静默不形成——这一点需在随包版本上复核）；监听方停机后对端悬空，
重连语义不可靠。App 若用它，必须自己管角色分配与「谁先起」，且第三台
只能再拉一条链路做链式拓扑，广播域被切碎。适合两台直连的探针，
不适合做实验室底座。

### 3.3 mcast

`-netdev socket,id=net1,mcast=239.x.x.x:<port>,localaddr=127.0.0.1`：
所有同组 QEMU 共享一条 UDP 组播总线，N 台、任意顺序、零 App 代码，
是 QEMU 官方文档里多客户机共享网段的经典做法。风险全在安卓侧，
且失败方式是静默的（接口 up、地址有了、帧就是不通）：

- 组播流量是否被 `localaddr` 钉在回环、会不会从 Wi-Fi 泄到局域网
  （泄漏既是安全问题也是耗电问题），必须真机抓包验证；
- HyperOS/SELinux 对组播 socket 的态度、Wi-Fi 组播锁是否影响回环组播，
  无现成结论；
- 无鉴权：同机其他 App 猜到组地址+端口即可注入/窃听帧（随机端口只能
  抬高门槛）；不同实验室靠不同组地址隔离，隔离强度弱于 unix socket；
- 仍然没有 DHCP/DNS/网关，地址要静态配或另想办法。

判定：值得做一次真机探针（第 8 节）；即使探针通过，也只建议作
「无交换机兜底模式」，不作默认。

### 3.4 vde 与 tap：未 Root 下不成立

- **tap/bridge**：创建 TAP 设备、把它挂上网桥都要 `CAP_NET_ADMIN`；
  普通 App 的 UID 没有这个能力，`untrusted_app` SELinux 域也不放行
  `/dev/net/tun` 的建设备 ioctl，`qemu-bridge-helper` 那种 setuid 助手
  在安卓上没有落点。预创建并 chown 给 App 的 TAP 同样需要有人先以
  特权创建——未 Root 前提下无人可做。直接排除，不留探针。
- **vde**：功能上正是「一个虚拟交换机」，但要 libvdeplug 编进 QEMU
  加一个 vde_switch 守护进程常驻。当前构建两者皆无；移植到 bionic、
  管守护进程生命周期、处理它的 socket 目录权限，工作量不小于自己写
  一个只做 MAC 学习+泛洪的交换机，且多一个外部依赖。排除。
- **VpnService**：安卓给未 Root App 的唯一 TUN 通道，但它是三层
  （只有 IP 包、没有以太帧和广播域）、要用户授权、占系统唯一 VPN 槽
  （与用户自己的 VPN 互斥）、路由的是整机流量而非客户机帧。
  与实验室的二层语义不匹配，排除。

### 3.5 推荐：stream unix + App 内虚拟交换机

QEMU 7.2 起的 `stream`/`dgram` 后端原生支持 unix socket。`stream` 模式
帧格式与 `socket` TCP 相同（4 字节大端长度 + 原始以太帧），Kotlin 侧用
`LocalServerSocket`/`LocalSocket` 即可收发，不需要原生代码——QMP 与串口
已经证明内部存储 unix socket 这条路在真机上通。拓扑：

```text
VM A ── virtio-net-pci(net1) ── stream unix ──┐
VM B ── virtio-net-pci(net1) ── stream unix ──┼─ App 虚拟交换机（每实验室一个）
VM C ── virtio-net-pci(net1) ── stream unix ──┘   MAC 学习 / 未知单播与广播泛洪
每台 VM 另有 net0 = user NAT（出网 + hostfwd，可关）
```

交换机只做二层转发：星型拓扑天然无环，不需要生成树；每端口有界队列、
超限丢帧并计数，绝不阻塞 QMP/UI 线程；帧长上限按 MTU 1500 设防
（超长帧丢弃计数，jumbo 不在第一版）。App 进程被杀时交换机随之消失——
但 QEMU 子进程与 App 同 UID、同进程组，App 被杀时 VM 本就难独活，
这与现有多机同跑的存活模型一致，不新增不一致。

相比 mcast，它把不可控的系统组播换成自己可观测的转发路径：每端口
收发帧数/字节/丢弃、MAC 表、最后帧时间都能进诊断页；实验室隔离是
「不同 socket 目录」而非「不同组地址」；后续在交换机上挂一个虚拟端口
做 DHCPv4 服务（发地址、网关、DNS）是自然延伸，mcast 方案则要 App
自己加入组播组才能做到。

## 4. 推荐网络路线

### 4.1 数据模型与寻址

- 新增「实验室」实体：id、名称、网段、成员（vmId + MAC + 可选静态 IP）。
  落 Room 新表，按仓库规矩写 `Migration`，不许清库回退。
- MAC 必须持久且唯一：本地管理地址（`52:54:00:xx:xx:xx` 或 `02:` 前缀），
  由 vmId+实验室 id 派生并做碰撞检查，写入配置后不再变（客户机里绑了
  MAC 的网络配置才不会漂移）。现有 net0 也应顺带固定 MAC，消除默认
  MAC 全员相同的问题。
- 网段默认 `192.168.100.0/24`（避开 slirp 的 `10.0.2.0/24` 与家庭
  局域网常见的 `192.168.0/1.0/24`，减少客户机双网卡路由混淆）。
  第一版静态地址（成员表里分配 `.11`、`.12`…，UI 展示照抄即可）；
  DHCP 放第二阶段，由交换机虚拟端口提供，池 `.100–.200`，网关 `.1`
  在没有 NAT 网关实现前不下发或下发为「无网关」，避免客户机默认路由
  被实验室网卡抢走——双网卡时默认路由必须留在 net0。
- 上行模式三档：`NAT 上行`（默认，net0 照常）、`纯隔离`（不挂 net0，
  hostfwd 随之失效并在 UI 明说）、`网关 VM`（某成员自己做路由，
  App 不参与，只靠二层互通，属用户玩法不做专门支持）。

### 4.2 生命周期与降级语义

- 交换机随第一个成员启动、随最后一个成员停止而停；成员的 socket 路径
  在 fork 前登记进 manifest（沿用「先写 manifest」契约），路径在
  `filesDir/internal/run/lab/<labId>/` 下，注意 unix socket 路径长度上限。
- 成员启动顺序任意：交换机先监听，QEMU 以 `server=off` 连接；
  `stream` 后端有 `reconnect-ms` 选项，成员重启/交换机短暂不可用时
  可自动重连（随包版本行为待探针确认）。
- 降级阶梯：实验室网卡不参与静默降级。最小档关 net0 可以，但 net1
  要么保留、要么让本次启动显式失败并说明——不许「起了但没接上」。
  同理 `efi-virtio.rom` 缺失时，优先给实验室网卡加 `romfile=`（禁用
  option ROM、放弃 PXE 启动）解除依赖，而不是整卡禁用；此点需探针验证
  客户机驱动不受影响。
- 校验器新增：MAC 唯一、静态 IP 不冲突且在网段内、实验室成员数与
  `SessionBudget` 内存预算联动提示（实验室不改变预算算法，只把
  「开 N 台」变成显式场景）。

### 4.3 分阶段

| 阶段 | 内容 | 出口条件 |
| --- | --- | --- |
| N0 探针 | 真机 shell 用随包二进制直跑两台最小 Linux，对比 listen/connect、mcast、stream+临时转发脚本（第 8 节） | 三种传输的通/不通与吞吐有实测记录 |
| N1 两台互通 | 实验室实体 + 交换机 + 第二网卡 + 静态 IP + 计数 | 第 7 节网络验收 1–5 过 |
| N2 完整实验室 | DHCP、纯隔离模式、诊断页计数/MAC 表、pcap 导出（可选） | 第 7 节网络验收全部过 |
| N3 兜底模式（可选） | mcast 直连（仅当 N0 证明回环隔离成立） | 局域网抓包无泄漏证据 |

## 5. 多架构硬件模板

### 5.1 先抽模板，再加架构

把 `QemuCommandBuilder` 里写死的机器/固件/设备选择抽成模板描述，
ARM 为唯一实现，黄金 argv 单测保证抽取前后逐字一致。模板至少描述：

```text
HardwareTemplate
  platform            用户可见平台（VmPlatform 新增值，如 UEFI_RISCV64 / UEFI_X86_64）
  binaryName          libqemu-system-<target>.so，按架构选，不再「第一个能跑的」
  machine / cpuProfiles   机器类型与降级阶梯的 CPU（档位语义不变）
  firmware            类型（pflash 对 / -bios / SeaBIOS）、code/vars 尺寸、
                      vars 初始化方式（零填充自格式化 vs 必须拷模板）
  devices             显示 / 输入 / 存储 / 光驱 / 网卡 / rng / TPM 的设备名集合
  serialConsole       客户机串口名（ttyAMA0 / ttyS0）与救援逻辑开关
  romFiles            -L 目录里该架构需要的 ROM 与完整性哨兵
  validatorRules      固件尺寸、内存下限、ISO 架构提示等校验差异
```

`VmPlatform` 存 Room 字符串，加枚举值不需要迁移；SeaBIOS 与 OVMF 这类
同架构子模板先做成模板内选项，不急着加新列。Inferno `t8030` 不进模板
体系（它不是「换个机器类型」而是另一套执行层与磁盘模型）。

构建侧每个新 target 都要重复现有全套纪律：`--target-list` 增加
`x86_64-softmmu` / `riscv64-softmmu`；产物改名 `lib*.so`、patchelf
改 SONAME/DT_NEEDED、`DT_RUNPATH=$ORIGIN`；**PAC 补丁按二进制逐个打、
逐个验**（补丁修的是宿主 bionic 的 sigsetjmp 跨线程问题，与客户机架构
无关，每个在 arm64 上跑的 QEMU 都需要）；16 KB 页对齐；`verify.sh`
与 Gradle 的 SHA 校验从单文件扩到多文件；`THIRD_PARTY_NOTICES.md`
补 OVMF/OpenSBI/SeaBIOS 来源。APK 体积按每个 target 数十 MB 增长，
动态功能模块/分包与侧载分发方式冲突，先实测体积再决定是否拆分，
不在本方案预设。

### 5.2 x86_64 模板要改什么

| 项 | ARM 现状 | x86_64 模板 |
| --- | --- | --- |
| 执行层 | `qemu-system-aarch64` | `qemu-system-x86_64`（宿主仍是 arm64 ELF） |
| 机器 | `virt,highmem=on,gic-version=3` | `q35`（现代 PCIe）默认；`pc`（i440FX）作老系统兼容档 |
| CPU | `max` / `cortex-a76` | `qemu64` 基线；`max` 暴露的特性在 TCG 下可能让老系统/Windows 挑食，作为实验档而非默认；`host` 在 TCG 下无意义，不提供 |
| 固件 | AAVMF pflash 64 MiB 对 | OVMF X64 code/vars pflash 对（常见 4 MiB 规格，尺寸以随包固件为准，不套用 64 MiB 校验）；vars 必须拷模板、不能零填充；Secure Boot 是另一套固件+SMM 选项，首发不做。另备 SeaBIOS（`-bios` 内置）给 DOS/老系统，无 vars |
| 显示 | ramfb 默认 | `VGA`（std）默认，Windows 基本显示与老系统都认；`virtio-vga` 给 Linux。ramfb 在 x86 上不是常规选择 |
| 输入 | USB xHCI 键鼠 | PS/2 键鼠为机器自带；`usb-tablet` 改善指针。USB 光驱的 SIGILL 史是 ARM 链路的实测，x86 链路要重新实测，不能直接继承结论 |
| 存储/光驱 | NVMe + USB CD / virtio-scsi+AHCI 双挂 | AHCI 是 q35 原生部件、OVMF 有 AHCI 驱动，光驱单挂即可（总线名以实测为准）；磁盘 NVMe / virtio-blk / AHCI 三选，Windows 安装程序认 NVMe 与 AHCI |
| 网卡 | virtio-net-pci | `e1000e`（Windows 内置驱动）与 virtio-net（需驱动盘）二选；实验室第二网卡同理 |
| TPM | `tpm-tis-device,ppi=on` | `tpm-tis` 或 `tpm-crb`（设备名不同，swtpm 进程管理可复用） |
| 串口 | ttyAMA0 | ttyS0（COM1） |
| 引导 | BOOTAA64.EFI | BOOTX64.EFI；El Torito 抽取逻辑的架构假设要改 |

### 5.3 RISC-V 模板要改什么

| 项 | 说明 |
| --- | --- |
| 执行层 | `qemu-system-riscv64` |
| 机器 | `virt`；`acpi=on/off` 与中断控制器（PLIC / AIA `aplic-imsic`）的选择影响客户机枚举，第一版按目标发行版的官方 QEMU 配方定死一组，不做成用户选项 |
| CPU | `rv64` 基线 / `max`；新发行版（如 Ubuntu 25.10 起）要求 RVA23S64 配置文件（`rva23s64`，需 QEMU ≥10.1，随包 11.1.2 应支持，以构建产物 `-cpu help` 为准） |
| 固件 | 两层：OpenSBI（M 模式，`-bios` 默认加载 `fw_dynamic`，需随 `-L` 打包）+ EDK2 `RISCV_VIRT_CODE/VARS` pflash 对，**每份恰好 32 MiB**；或 U-Boot（S 模式）经 `-kernel` 加载。vars 拷模板。64 MiB 的 ARM 校验逻辑必须按模板参数化 |
| 设备 | virtio 有 mmio 与 pci 两种传输：`virtio-net-device`/`virtio-blk-device`（mmio）与 `-pci` 版都可用，发行版配方多用 mmio 网卡+virtio 磁盘；显示 virtio-gpu、输入 virtio 键鼠、串口 ttyS0（16550）、rng 同 ARM |
| 系统 | 只有 Linux（Debian/Ubuntu/Fedora/Alpine 的 riscv64 构建）；无 Windows，UI 文案与新建向导要按此收敛 |

### 5.4 TCG 性能预期（不许诺数字，先定口径）

现状 ARM 客户机已经是 TCG（同架构但无 KVM，翻译照样发生，Windows
启动分钟级）。异架构再叠加前端翻译差异：

- **x86_64 最差**：变长指令、段/特权级语义、x87/SSE/AVX、x86 强内存
  序在 ARM 弱内存序上要插屏障、自修改代码与端口 I/O 仿真，都是翻译
  成本。预期定位：DOS、老 Windows、轻量 Linux 控制台/小桌面实验；
  Windows 10/11 x64 即使能装也大概率慢到不可用，首发不承诺、不宣传。
- **RISC-V 居中**：指令集规整、内存模型与 ARM 接近，翻译成本低于
  x86；但向量扩展（V）密集负载、原子 LR/SC 仿真仍贵。预期定位：
  Linux 控制台与轻服务可用，桌面环境慢。
- 多线程 TCG（`thread=multi`）在异架构 target 上的可用性与收益要逐个
  实测，不能假设 ARM 的档位参数平移；`tb-size` 同理。
- 验收前先在目标机（小米 14 Pro）上用固定负载测基线（启动到登录、
  编译小工程、iperf3），把实测写回本文再谈「可用」口径。任何对外
  文案引用性能都必须带这组实测，不引用桌面 QEMU 的经验值。

## 6. 风险

| 风险 | 影响 | 缓解 |
| --- | --- | --- |
| stream 后端在随包构建里行为与上游文档不一致（重连、帧长） | 交换机方案落空 | N0 探针先行；兜底顺序 mcast（若隔离成立）→ listen/connect 两台直连 |
| mcast 帧泄漏到局域网或被系统吞掉 | 安全/静默不通 | 只作探针；抓包证明回环隔离前不进产品 |
| 交换机转发成为瓶颈或广播风暴拖垮 App | VM 卡顿、看门狗误报 | 有界队列+丢帧计数、广播限速、转发线程与 UI/QMP 隔离；验收含压力项 |
| 双网卡默认路由被实验室抢走 | 客户机「能上实验室、不能上网」 | DHCP 不下发网关；静态配置指引写明；验收查路由表 |
| 重复 MAC / IP 冲突 | ARP 乱、时通时不通 | 持久唯一 MAC + 校验器查冲突（4.1） |
| 降级阶梯静默摘掉实验室网卡 | 用户以为接上了其实没有 | 4.2 显式失败语义 + 单测 |
| 新 target 二进制漏打 PAC 补丁 | 跑 50–300 秒随机 SIGILL（已有前科） | 构建/校验脚本按文件清单逐个验 SHA，不靠人记 |
| APK 体积膨胀（每 target 数十 MB + 固件） | 分发/安装失败 | 先实测；必要时再议拆分，不预先承诺 |
| x86 Windows 预期管理失败 | 用户按「能跑 Windows」理解、实际不可用 | 首发定位写进 UI 与文档；验收不含 Windows x64 |
| 固件尺寸/vars 初始化套用 ARM 假设 | pflash 映射失败或变量存储损坏 | 模板参数化尺寸与初始化方式；每架构一条固件单测 |
| 多机同跑本身未真机收口 | 实验室建在未验证地基上 | N1 前先完成多机同跑真机验证（路线图未决事项） |

## 7. 验收标准

网络实验室（真机，小米 14 Pro；两台 ARM Linux 为基线）：

1. 两台静态 IP 互 ping 通、ARP 表出现对端 MAC、TCP（ssh 或 iperf3）
   与 UDP 双向通；第三台加入同一实验室后三方互通，另一实验室的 VM
   ping 不通本实验室地址。
2. 启动顺序任意排列（含先起成员后建实验室的拒绝路径）、停一台再起、
   重启一台，其余成员连接不断或可自动恢复；全组停止后交换机进程/
   socket 无残留。
3. net0 出网与 hostfwd（SSH/RDP 预设）在实验室开启时行为不变；
   客户机默认路由仍走 net0；纯隔离模式下客户机无外网且 UI 明示。
4. VNC 仍只绑回环；实验室流量在局域网侧抓包不可见（Wi-Fi 开启状态下
   用另一设备监听组播/广播验证无泄漏）。
5. 诊断页能看到每端口收发/丢弃计数与 MAC 表；广播风暴注入时 App
   不卡死、丢帧计数增长、QMP 看门狗不误报。
6. 性能基线记录：iperf3 吞吐与 ping 延迟实测写回本文；与 N0 探针的
   直连基线对比，交换机开销有量化结论（阈值在 N0 后定，不预先编造）。
7. 单元测试：交换机转发逻辑（学习/泛洪/丢弃）纯 JVM 测试；
   `QemuCommandBuilder` 实验室 argv 黄金测试；校验器 MAC/IP 冲突用例；
   Room 迁移测试。

多架构模板（每架构独立验收，不互相背书）：

1. 模板抽取后 ARM 黄金 argv 与抽取前逐字一致，现有单测全绿。
2. 新二进制：`--version` 探针、PAC 补丁校验、16 KB 对齐校验、
   依赖闭包检查全部进 `verify.sh` 并通过。
3. RISC-V：OpenSBI+EDK2 启动一个主流发行版到登录、串口可交互、
   virtio 网卡经 net0 出网、磁盘写入重启后保留、vars 持久化。
4. x86_64：SeaBIOS 与 OVMF 各启动一个轻量系统到可用界面、VGA 显示
   与键鼠输入、e1000e 或 virtio 网卡出网、光驱安装路径走通一次。
5. 性能基线按 5.4 口径实测并写回本文；UI/文档文案与实测一致
   （尤其 x86 不承诺 Windows）。
6. APK 体积增量有实测数字，`THIRD_PARTY_NOTICES.md` 同步更新。

## 8. 下一步第一步

**只做 N0 真机探针，不写 App 代码。** 在小米 14 Pro 上用 shell 直跑
随包 `libqemu-system-aarch64.so`（`LD_LIBRARY_PATH` 指向 nativeLibraryDir，
此法已在 AGENTS.md 记录），两台最小 ARM Linux 客户机各挂第二张网卡
（显式不同 MAC、静态 IP `192.168.100.11/12`），依次验证：

1. `socket listen/connect` 回环直连：ping/iperf3 通不通、监听方后起时
   是否静默不通、停监听方后对端表现；
2. `socket mcast` + `localaddr=127.0.0.1`：互通与否、Wi-Fi 开启时
   局域网侧能否抓到帧、飞行模式下是否仍通；
3. `stream` unix 连一个临时转发脚本（长度前缀帧原样转发）：互通、
   `reconnect-ms` 行为、`romfile=` 后客户机网卡是否正常。

三组各记录：通/不通、ping 延迟、iperf3 吞吐、失败时的日志原文。
结论写回本文第 3 节与第 7 节第 6 条的阈值，再决定是否进入 N1。
探针同时顺带确认随包二进制 `-netdev help` 的实际后端清单
（尤其 `vde` 是否编入），把 3 节的推断换成实测。

## 参考

- QEMU `stream`/`dgram` 后端与 unix socket 支持（7.2 引入）：
  <https://john-millikin.com/improved-unix-socket-networking-in-qemu-7.2>
- QEMU RISC-V `virt` 机器（OpenSBI、pflash 32 MiB、设备清单）：
  <https://qemu.googlesource.com/qemu/+/94d68c11362240a26ce425f56e2451d88f6814e1/docs/system/riscv/virt.rst>
- Ubuntu 在 QEMU RISC-V 上的官方配方（EDK2/U-Boot、RVA23 要求）：
  <https://ubuntu.com/hardware/docs/boards/how-to/qemu-riscv/>
- EDK II / OVMF 网络与设备（e1000、virtio-net、option ROM）：
  <https://www.tianocore.org/tianocore-wiki.github.io/development/tutorials-howto/edkii_network_over_qemu.html>
- Linux TUN/TAP 权限模型（`CAP_NET_ADMIN`）：
  <https://android.googlesource.com/kernel/common/+/refs/heads/android-mainline/Documentation/networking/tuntap.rst>
