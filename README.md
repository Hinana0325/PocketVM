# PocketVM

在未 Root 的 arm64 Android 手机上，用 QEMU TCG 跑 Windows ARM64 等操作系统的虚拟机应用。
Kotlin/Compose 只做配置、状态与进程监督；QEMU 是独立进程，崩溃不带走 UI；画面走 VNC 输出。
目标设备：小米 14 Pro（骁龙 8 Gen 3），未 Root。定位是开发者导向的移动端虚拟化实验室，
见 [docs/roadmap.md](docs/roadmap.md)。

> **当前状态：0.12.0 已构建**（2026-12-26；QEMU 11.2.0 / edk2 2026.11，待真机复验）。
> 真机已验证两条到桌面的路径：预装优化好的 Windows 11 ARM64 磁盘导入后启动到桌面，
> 以及 Arch Linux ARM 在 QEMU 里装到 XFCE 桌面（2026-12-25，见下图）。
> **还没通的是在手机上从原版 Win11 ISO 全新安装**：2026-12-24 真机复验停在空白转圈页
> （挂不挂 TPM/安全启动绕过应答盘都一样，根因待查）。细节见
> [docs/changelog.md](docs/changelog.md) 的验证状态。0.11.6 修复 issue #4（配置镜像/固件优先级/启动兜底）
> 和内置 VNC「画面」首触即崩，补齐 16 KB 页对齐构建门禁，并带出诊断增强与 qcow2 导出 raw 入口。
>
> **签名变更提醒**：0.11.6 起改用新的侧载签名密钥（证书 SHA-256 `FD:1B:EF:6D:2C:CB:8F:E7:47:A5:24:AE:72:C3:EB:47:9C:A2:24:82:D6:BC:6E:0C:F2:97:A7:1F:60:2C:14:F7`）。
> 0.11.1–0.11.5 及本机 debug 签名的旧包无法覆盖升级，请先按 [docs/troubleshooting.md](docs/troubleshooting.md) 备份 `files/`，再卸载重装一次。

![小米 14 Pro 上 PocketVM 启动 Arch Linux ARM：XFCE 4.20 桌面](docs/images/arch-xfce-desktop.jpg)

*真机截图（小米 14 Pro / Android 17，PocketVM 0.11.5）：Arch Linux ARM 装进 256 GB 虚拟盘，用 pacman 装好 XFCE 4.20 桌面。做法见 [docs/linux-guest-arch.md](docs/linux-guest-arch.md)。*

## 快速开始

安装（推荐）：去 [Releases](https://github.com/Hinana0325/PocketVM/releases/tag/v0.11.6)
下载 `app-perf.apk`（**正式版/性能版**，包名 `dev.pocketvm`，日常使用推荐）或 `app-debug.apk`（**测试版**，包名 `dev.pocketvm.debug`，可与正式版同时安装），直接安装。
装 Windows 前先读 [docs/platforms.md](docs/platforms.md) 的装机配方（镜像版本、
ramfb 显示、驱动盘都有坑）。

从源码构建（需要 JDK 17、Android SDK 37）：

```bash
cd android
./gradlew :app:assembleDebug                      # 测试版（dev.pocketvm.debug）
./gradlew :app:assemblePerf                       # 正式版/性能版（dev.pocketvm，日常使用更流畅）
./gradlew :app:testDebugUnitTest                  # 单元测试
```

完整环境搭建见 [docs/build-environment.md](docs/build-environment.md)，
打包与发布链路见 [docs/packaging.md](docs/packaging.md)。

## 功能

| 能力 | 状态 |
| --- | --- |
| QEMU 11.2.0 + edk2 2026.11（TCG，动态 PIE） | 已编入 APK；预装 Win11 盘导入后真机到桌面，手机上从 ISO 全新安装仍停在转圈页（2026-12-24） |
| Linux（QEMU，Arch Linux ARM） | 真机到 XFCE 桌面（2026-12-25，手工装机，App 内暂无 Linux 导入向导） |
| 配置校验 + 中文错误提示、启动降级阶梯、QMP 优雅关机 | 已实现 |
| qcow2 磁盘置备（精简置备）与 qcow2 ⇄ raw 转换 | 已实现；转换真机验证待做 |
| UEFI pflash code/vars 管理 | 已实现 |
| 运行 manifest、日志尾部、失败归因、诊断包、启动报表 | 已实现 |
| 性能仪表、运行期看门狗（H4 冻结归因） | 已实现 |
| VNC（仅本机）、App 内 SSH 控制台、客户机串口控制台 | 已实现 |
| 客户机网络（user 模式 NAT + hostfwd） | 已实现 |
| Android（ARM64）镜像导入、GSI 组件拼装 | 实验阶段，未到 boot_completed |
| iPhone 11（iOS，Inferno 执行层） | 卡在 data-protection panic，需重新 restore |
| Linux（AVF 加速，pKVM 硬件虚拟化） | 0.11.5 起发版；已实现，支持 pKVM 的设备上真机未验证（需设备支持 AVF + adb 授予两个开发态权限，仅 ARM64 Linux）；小米 14 Pro 实测该机无 pKVM（Gunyah 占 EL2），见 [platforms.md](docs/platforms.md) 的「真机探测结论」 |
| Navigation Compose、Room、Hilt、WorkManager | 0.11.0 已实现 |
| TPM 2.0（swtpm）、多机同跑、快照、VM 复制、调试接口 | 已实现（TPM 开关 0.11.3 起）；真机验证待做 |
| GPU / KVM 加速 | 不在范围（KVM 仅只读探测）；AVF（pKVM）另见「Linux（AVF 加速）」平台 |

控制台「画面」Tab 内置 VNC 客户端（自研 RFB，触控/按键面板/滚轮缩放/Send text/剪贴板同步）；外部 VNC 客户端（经 `adb forward`）保留为高级选项。

## 已知限制

- VNC 只有「仅本机」（`127.0.0.1`）通；局域网模式暂不可用（QEMU 构建缺 DES 后端，
  P1 决策 D1=B 已下线该入口）。SPICE 同样不可用（执行层未编入 spice-server）。
- ISO 会被完整复制一份（`content://` 无法跨进程传给 QEMU），请预留 5–6 GB。
- minSdk 30（`memfd_create` 的下限）；只构建 arm64-v8a。
- 快照/回滚已实现但真机验证待做；改配置前仍建议自行备份 `disk.qcow2`。
- 主循环停摆已定位为 MIUI/HyperOS 的 cgroup 冻结（非 QEMU 故障），缓解是把
  PocketVM 电池设为「无限制」；详见 [docs/troubleshooting.md](docs/troubleshooting.md)。

## 文档

| 文档 | 内容 |
| --- | --- |
| [docs/project-overview.md](docs/project-overview.md) | 项目全景：定位、架构图、技术栈、源码结构、里程碑 |
| [docs/architecture.md](docs/architecture.md) | 分层、存储布局、启动时序与降级、网络、可观测性、关键决策 |
| [docs/platforms.md](docs/platforms.md) | Windows 装机配方、Linux（QEMU/AVF）、Android 镜像与 GSI、iOS、Wear OS 研究结论 |
| [docs/linux-guest-arch.md](docs/linux-guest-arch.md) | QEMU 平台装 Arch Linux ARM：256 GB 盘扩容、pacman 装 XFCE 桌面、无 UI 手工调试通道 |
| [docs/changelog.md](docs/changelog.md) | 版本演进（0.6.x–0.11.6）与真机验证状态 |
| [docs/troubleshooting.md](docs/troubleshooting.md) | 错误码、常见现象、看门狗判读、iOS 专章、抓诊断 |
| [docs/debug-api.md](docs/debug-api.md) | 本机只读调试接口（默认关、需 token） |
| [docs/build-environment.md](docs/build-environment.md) | JDK 17 + Android SDK 37 环境搭建、构建与自检 |
| [docs/packaging.md](docs/packaging.md) | 打包、真机安装、Release、推送链路 |
| [docs/third-party-sources.md](docs/third-party-sources.md) | QEMU / Inferno / swtpm / edk2 源码获取与重建 |
| [docs/inferno-android.md](docs/inferno-android.md) | Inferno（iOS 执行层）构建细节 |
| [docs/optimization-plan.md](docs/optimization-plan.md) | 深度优化方案与落地进度 |
| [docs/roadmap.md](docs/roadmap.md) | 定位、现状基线、阶段与版本节奏、未决事项 |
| [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) | 第三方组件许可证声明 |
| [AGENTS.md](AGENTS.md) | 给贡献者 / Agent 的硬约束、常用命令与约定 |

## 许可证

- 自有代码 **MIT**，见 [LICENSE](LICENSE)。
- 随 APK 分发的第三方二进制（QEMU 11.2.0、ChefKiss Inferno、swtpm、edk2/AAVMF
  固件及依赖库）**不属于 MIT 范围**，各自遵循上游许可证；完整清单见
  [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) 与
  [docs/third-party-sources.md](docs/third-party-sources.md)。
- QEMU 以 GPLv2 分发，随包二进制受 GPL 约束；分发 APK 时须能提供对应源码。
  法律文本以人类 owner 最终确认为准。
