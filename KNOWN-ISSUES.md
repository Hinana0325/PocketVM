# 已知问题（随版滚动）

每版更新两栏：旧版已修、仍未修。证据状态分两态：
`needs-device-evidence`（缺真机证据，方向没问题）与
`needs-clarification`（信息不足/方向待定）。纯逻辑改动不欠真机，
欠的只点名具体路径。

## 仍未修 / 未验证（0.11.6）

- [needs-clarification] Windows 11 原版 ISO 全新安装在真机停在空白转圈页
  （2026-12-24 两轮：挂/不挂 TPM/安全启动绕过应答盘都一样，看门狗 HEALTHY、
  vCPU 约 93%–107%、串口停在 277 字节，根因未定位；`WindowsUnattend.ATTACH_ENABLED`
  默认关）。预装优化盘导入到桌面正常。
- [needs-device-evidence] 虚拟 TPM 2.0 真机未验：Windows 里
  tpm.msc / Get-Tpm 识别、Room v1→v2 真机迁移、开关 UI 观感。
- [needs-device-evidence] 单 swtpm 会话：两台 VM 同时开 TPM，
  第二台明确报错，暂不支持多机同开。
- [needs-clarification] GLib LGPL 合规待 owner 拍板（重链接材料 /
  改动态链接 / 法务确认）。
- [needs-device-evidence] 内置 VNC 真机未验：帧率、触控、输入法；
  0.11.4 输入释放/合并手感、0.11.5 阶段 2/3（粘滞修饰键/功能键/Send text、
  双指缩放平移/滚轮/长按右键、剪贴板双向同步默认关、33ms 请求节流、
  脏矩形合并）单测已过，手势/剪贴板真机行为待验。
- [needs-device-evidence] 调度纪律收益、负缓存命中、内存压力
  阈值（实验性默认值）均未真机标定。
- [needs-device-evidence] 界面真机视觉、快照/qcow2 转换/多机同跑/
  调试接口真机验证待做。
- VNC 回环无密码时本机任意 App 可连 127.0.0.1 看画面发键鼠
  （Android 回环不按 UID 隔离）；建议设 VNC 密码。根治需 DES
  后端或私有通道，待 QEMU 重建评估。
- Android Guest 未到 boot_completed（SurfaceFlinger EGL），
  GSI 线实验性质，勿当已支持。
- [needs-device-evidence] AVF（Linux 加速，0.11.5 起发版）全链路真机未验证：
  设备特性/非保护型能力、adb 授权、crosvm 启动、串口 hvc0 与回调收尾均无真机证据。
- [needs-device-evidence] 16 KB 页设备宿主真机未验：随包 18 个 jniLibs `.so` 与
  debug/perf APK 内 20 个 `.so` 已通过 ELF 静态校验与构建门禁，4 KB 真机
  （小米 14 Pro，SM8650 无官方 16 KB 切换包）兼容运行；但尚无真实 16 KB 页设备，
  安装器校验、QEMU / Inferno 启动、Arch Linux ARM 客机在 16 KB 宿主上启动均待验。
  构建通过不等于 16 KB 已真机支持；不要把它当成 Arch 闪退 / issue #4 的根因。

## 旧版已修（滚动保留最近三版）

- 0.11.6（issue #4）：默认固件靠文件名排序误选自编 TPM2 版（Alpine
  启动闪退嫌疑）→ 显式优先级、TPM 关自动用普通版；配置只存 Room
  致卸载重装复制目录不识别 → config.json 镜像 + 孤儿补导入；
  启动异常无兜底崩 App → ViewModel 转提示。真机复验待 reporter。
- 0.11.6：内置 VNC「画面」首触即闪退（主线程写 socket）→ 事件投递到单线程执行器，真机复验通过；
  qcow2→raw 无 UI 入口 → 快照页「导出为 raw」；16 KB 页对齐静态门禁与 APK 全量 `.so` 复核收口。
  0.11.6 起更换侧载签名密钥，旧版需备份后卸载重装一次。
- 0.11.4：extraArgs 保留参数升 ERROR 拦截（此前可把 QMP/VNC
  监听开到全网卡）；QMP 认领先验 greeting 身份。
- 0.11.3：虚拟 TPM 2.0 无 UI 开关（靠写死常量）→ 设置开关落地。
- 0.11.2：调度无名册/滞回、探针无负缓存、畸形输入可致大分配。
- 0.11.1：杀进程恢复回退栈只有一层、keymap 解压漏检致 VNC 吞字。
