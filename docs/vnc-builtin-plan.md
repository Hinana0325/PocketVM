# 内置 VNC 画面方案

> 状态：阶段 1–3 已实现（main，协议/纯逻辑/假服务端有 JVM 单测，待真机验收）。2026-12-23。
> 背景：VNC 现靠外部客户端连 `127.0.0.1:5900+d`（局域网已下线，D1=B），
> 键盘输入不可控（issue #4：吞字/错位）。目标：App 内画面 + 触控映射 +
> 软键盘 + 按键面板一体，输入链路全在自己手里。

## 1. Vectras VM 怎么做（已核实）

- 社区版内置 VNC 基于 **androidVNC**（antlersoft 系）源码内嵌，
  包名 `android.androidVNC`，`ConnectionBean` 管连接参数；
  另有独立仓库 `vectras-android-vnc`（Kotlin）。
- 许可证 **GPL-2.0**（仓库 LICENSE 核实）。PocketVM 自有代码 MIT，
  **不能抄它的代码**，只能借鉴交互设计：内置画面上的悬浮按钮、
  外置鼠标模式、Send text、Ctrl/Alt/Win 修饰键、Shift 字符修复记录
  （其更新日志里这些都是踩过的坑，说明键盘是主要难点）。
- 它的 Play 商店版已改用 SPICE 客户端，VNC 降为 legacy——侧面说明
  VNC 体验上限有限，但 PocketVM 执行层未编 SPICE，不在此列。

## 2. 路线对比

| 路线 | 许可证 | 工作量 | Compose 集成 | 键盘/触控 | 维护 |
| --- | --- | --- | --- | --- | --- |
| A. 自研 RFB 客户端（Kotlin） | 自有 MIT | 中高（协议+解码+输入） | 原生 Canvas/Bitmap，完全可控 | 完全可控，IME 自己接 | 自己维护，协议稳定 |
| B. 嵌 noVNC（WebView） | 核心 MPL-2.0，HTML/CSS BSD-2 | 低中（打包+桥接） | WebView 嵌套，主题/手势割裂 | WebView IME 老问题，组词不可控 | 上游活跃（1.7.0） |
| C. 引 androidVNC/bVNC 库 | GPL-2.0/3.0 | 低 | View 体系，需桥接 | 成熟 | 与 MIT 冲突，排除 |

关键事实：

- **无官方方案**：Google/JetBrains 没有 RFB 客户端库，官方技术栈规则
  在此无适用项，只能自研或引成熟开源。
- noVNC 需要 WebSocket：QEMU `-vnc` 有 `websocket` 选项（端口
  5700+display），但依赖 QEMU 构建时 `--enable-vnc-ws`（GnuTLS），
  **PocketVM 现有 QEMU 构建是否编入未核实**；没编入就要自写
  WebSocket 桥（原生 socket 转发 RFB 帧给 JS），工作量优势消失大半。
- RFB 协议本身不复杂：握手、安全类型（None/VNC 密码 DES）、
  帧缓冲更新、指针/键盘事件。难的是编码效率与输入细节。
  本机回环带宽充足，但 TCG 下 CPU 紧张，Raw 全屏帧
  （1920×1080×4 ≈ 8MB/帧）不可接受，必须支持增量编码。
- QEMU VNC 支持的编码里，ZRLE（zlib 瓦片）和 Hextile 是性价比最高的
  两档；CopyRect 对窗口拖动很有效。Tight/JPEG 需要额外解码器，先不做。

## 3. 推荐：路线 A，自研 Kotlin RFB 客户端

理由：

1. 许可证干净（MIT），与项目一致；C 路线 GPL 直接排除。
2. issue #4 的根源是输入不可控。WebView 的 IME 组词行为同样不可控，
   B 路线治不好病根；自研可以把软键盘输入逐字转 keysym，
   修饰键、按键面板全自己定。
3. Compose 原生渲染（Bitmap + Canvas 缩放/平移），主题与手势
   与 App 一体，不割裂。
4. 协议面可裁剪：只对接自家 QEMU，不需要兼容所有 VNC 服务器，
   安全类型只做 None + VNC 密码，编码只做 ZRLE/Hextile/CopyRect/Raw。

代价：工作量最大，编码解码与输入细节要自己踩坑
（Vectras 更新日志里的 Shift/Ctrl 问题就是前车之鉴）。

## 4. 分阶段计划

### 阶段 1：最小可用（画面 + 触控 + 软键盘）——已实现，待真机验收

实现落点：`runtime/vnc/`（RfbProtocol 纯函数 / RfbDecoders / RfbClient，
无 Android 依赖）+ `ui/VncConsoleTab.kt`（控制台「画面」Tab）。
已覆盖：RFB 3.8 握手、None/VNC 密码、ZRLE/Hextile/CopyRect/Raw 解码、
DesktopSize 改尺寸、增量更新循环、等比黑边显示、绝对定位触控
（点按/拖动=左键）、软键盘逐字 keysym（Shift 字符自动组合、退格哨兵、
组词中不发送）。协议层/解码/假服务端集成有 JVM 单测。
边界：阶段 2（按键面板/手势/Send text）与阶段 3（剪贴板/节流/脏区合并）
见下，均已实现；中文逐字走 Unicode keysym，QEMU usb-kbd 键表大概率
丢弃，仍以 ASCII 为准；多客户端共享（shared=1）与真机帧率/CPU 影响未验证。

- RFB 3.8 握手、安全 None/密码、ServerInit、SetPixelFormat（32bpp）、
  SetEncodings（ZRLE、Hextile、CopyRect、Raw、DesktopSize 伪编码）。
- FramebufferUpdate 增量请求循环，解码到 Bitmap，Compose Canvas
  等比缩放显示；分辨率变化（DesktopSize）重建 Bitmap，并**持续请求整屏
  直到新缓冲被补齐**（改尺寸时丢弃旧尺寸下解出的脏区，`coversFully` 判定；
  iDroid `924da7b` 的教训：只补一次会一直画旧缓冲）。
- 触控：单指移动=指针移动，点击=左键，两个触控模式
  （绝对定位 / 触控板相对移动），先做绝对定位。
- 软键盘：隐藏输入框接 IME，逐字发 keysym（ASCII 直映射，
  Shift 字符发 Shift+键组合），退格/回车单独处理。
- 入口：控制台新增「画面」Tab，连接已有 127.0.0.1 VNC 端口，
  与外部客户端共存（QEMU VNC 支持多客户端需核实共享模式）。

### 阶段 2：按键面板与手势——已实现，待真机验收

实现落点：`runtime/vnc/TouchInput.kt`（StickyModifiers / WheelAccumulator /
TouchGestureMachine 纯逻辑）+ `runtime/vnc/ViewTransform.kt`（缩放/平移）
+ `ui/VncConsoleTab.kt`（面板与手势接线）。

- 修饰键面板（Ctrl/Alt/Shift/Win 粘滞键，可叠加、再点取消、下一次按键后
  自动释放）、功能键 F1–F12、方向键/Home/End/Ins/Del/PgUp/PgDn/Esc/Tab/
  Enter/退格；Ctrl+Alt+Del 走 `onGuestCombo`（QMP send-key 已有通道）。
- 单指：点按=左键、拖动=左键拖动、长按=右键；**轻点与拖动都在手指落点
  生效**（`DragStart.fromX/fromY`，从黑边滑进画面时按下点不会被带偏）；
  双指：点按=右键，
  1x 时上下滑=滚轮（自然滚动，单次封顶 20 格），捏合以质心为焦点缩放
  （1x–4x），放大后双指拖动=平移（边界钳制）；「适应画面」一键复位。
- Send text：对话框粘贴整段文本逐字转 keysym 发送（上限 2000 字符，
  提示密码场景风险与中文大概率被丢弃）。

### 阶段 3：剪贴板与打磨——已实现，待真机验收

- RFB ClientCutText/ServerCutText 与安卓剪贴板双向同步：**默认关**，
  用户点「剪贴板同步」开启；剪贴板面板另有「发送剪贴板」手动单向按钮。
  `InputDiscipline.ClipboardBridge` 记录最近回传文本做回路抑制，避免
  guest→宿主→guest 反复覆盖；超长文本按 `MAX_CUT_TEXT_BYTES`（64 KB）
  截断/拒收，防止异常长度打爆缓冲。
- 更新请求节流（`minFrameIntervalMs = 33`，约 30fps 上限）与脏矩形合并
  （`RfbDecoders.mergeDirtyRects`，同行相邻或包含/被包含矩形合并后再回调）。
- 外部 VNC 入口保留为高级选项：控制台仍显示 `127.0.0.1:5900+d` 端口，
  可继续用桌面客户端经 `adb forward` 连接；README/连接页文案已同步。
- 全屏与旋转：画面右下角叠一个视频播放器式半透明圆形放大按钮（四角向外
  图标）；进入后隐藏控制台顶栏/Tab/输入面板与系统栏，默认把 Activity 切到
  传感器横屏并让 Canvas 铺满整屏；全屏右上角可「切换竖屏/横屏」，右下角
  圆形按钮切为四角向内图标用于「退出全屏」，系统返回键也先退出全屏。
  退出/离开页面/VM 停止时恢复原 requestedOrientation 与系统栏；全屏内
  单指/双指手势、缩放平移仍按 Canvas 当前尺寸计算，坐标映射不变。

## 5. 风险点

- **CPU 开销**：TCG 已吃满大核，ZRLE 解码 + Bitmap 绘制再叠加，
  可能拖慢客户机。需真机测帧率与客户机性能影响，必要时降分辨率档。
- **键盘细节**：Shift 字符、中文输入法组词、功能键映射是重灾区，
  阶段 1 就要用 Alpine 登录 + Windows 桌面双场景验收。
- **多客户端**：内置画面与外部客户端同时连 QEMU VNC 的行为
  （共享/踢掉）需核实，决定入口互斥策略。
- **密码 DES**：VNC 密码认证是弱 DES，只在本机回环用，
  与现有 password 选项保持一致，不新增暴露面。
- **分辨率与缩放**：ramfb 固定分辨率与手机屏幕比例不一致，
  黑边/拉伸策略要在阶段 1 定死（等比 + 黑边）。

## 6. 来源

- Vectras VM 仓库与 LICENSE（GPL-2.0）、`android.androidVNC` 包结构：
  github.com/xoureldeen/Vectras-VM-Android（2026-12-18 克隆核实）
- noVNC 许可证与编码支持：github.com/novnc/noVNC
- QEMU `-vnc websocket` 选项与构建依赖：QEMU 文档
