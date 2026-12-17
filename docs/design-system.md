# PocketVM 设计系统

> 2026-12-18 界面重做立项。视觉方向：中性灰白、层级导航、一类一页、
> 统一图标、克制转场。禁止琥珀/橙色等暖色强调；状态色只用绿/红/灰，
> 且只在有语义时出现。令牌唯一事实源是
> `ui/theme/Tokens.kt` 的 `PocketTokens`，配色与字号在 `ui/theme/Theme.kt`。
> 新代码一律引用令牌，不写 `.dp` / `tween(ms)` 字面量；旧页面逐页迁移。

## 现状审计（2026-12-18，迁移前）

- 主题层已有基础：灰白深浅配色、完整字号阶梯、Hero/Card/Chip 三个形状常量。
- 间距散落：全 UI 279 处 `.dp` 字面量，8/12/6/16 占大头，但 5/7/10/14/18
  等非阶梯值并存，同一层级在不同页面间距不一致。
- 圆角散落：8/10/12/14/16/18/20/24/26 九种并存。
- 图标来源基本统一：本地 `PocketVmIcons`（15 个 Material filled 路径）+
  `material-icons-core`，已移除 extended（见 AGENTS.md）；但显示尺寸
  16/18/20/28/32/40 并存，无规范。
- 动效散落：tween 120/200/300/400/600/900ms 并存；页面转场已有
  `NavTransitions`（进 240 / 出 160），数值未令牌化。
- 颜色基本收口：主题外硬编码 `Color(0x…)` 只剩 Components.kt 12 处
  （状态色深浅变体与 Hero 深色玻璃），迁移时并入主题。

## 令牌表

### 间距 `PocketTokens.Spacing`

| 令牌 | 值 | 用途 |
| --- | --- | --- |
| xxs | 2dp | 图标与文字贴身间距 |
| xs | 4dp | 最小间隔 |
| sm | 8dp | 同组元素、分组标题与内容 |
| md | 12dp | 卡片间距、卡内段落 |
| lg | 16dp | 页面边距、卡片内边距 |
| xl | 20dp | 大区块间隔 |
| xxl | 24dp | 页面上下留白 |
| xxxl | 32dp | 空状态/头图留白 |

语义别名：`pageHorizontal`（页面左右边距）、`cardPadding`、`cardGap`、
`sectionGap`。优先用语义别名，其次阶梯值。

### 圆角 `PocketTokens.Radius`

| 令牌 | 值 | 用途 |
| --- | --- | --- |
| sm | 8dp | 图标块、小控件 |
| md | 12dp | 内嵌块、统计块 |
| lg | 16dp | 卡片 |
| xl | 24dp | Hero 头图 |
| pill | 50dp | 状态胶囊 |

### 图标 `PocketTokens.Icon`

- 来源：`PocketVmIcons` + `material-icons-core`，24dp 视口、filled 路径；
  禁止 `material-icons-extended`。新图标按 Material 24dp filled 路径搬进
  `PocketVmIcons`，不引新依赖。
- 显示尺寸三档：sm 18dp（行内）、md 24dp（标准）、lg 32dp（强调）。
- 分类行：32dp 灰底圆角块（`tile`，圆角 sm）+ 18dp 图标，
  行最小高度 52dp。
- 颜色：默认 `onSurfaceVariant`，选中/强调 `onSurface`，状态语义才上色。

### 组件尺寸 `PocketTokens.Size` / 阴影 / 阶梯外字号

间距阶梯表达不了的固定尺寸收口在 `Size`：状态点 6、进度轨道 6、
按钮高 48/56/32、图标按钮 28、大图标块 40、折线图 32、FAB 底部留白 120、
诊断标签列 52/44、SSH 端口框 104、画面占位 168、日志/串口/SSH 面板
360/220/280、原始快照上限 240、空状态圆环 112/88/64。数值沿用迁移前
布局，不借迁移改版式。阴影 `Elevation`：resting 8 / pressed 12 /
floating 14。阶梯外字号 `Text`：Hero 水印 64sp、Hero 字距 0.4sp、
SSH 等宽输出 12sp。

### 动效 `PocketTokens.Motion`

| 令牌 | 值 | 用途 |
| --- | --- | --- |
| pageEnterMs | 240 | 页面进入（淡入+横移 1/8 宽） |
| pageExitMs | 160 | 页面退出、收起 |
| expandMs | 220 | 展开/收起、高度变化 |
| stateMs | 300 | 状态色、指示器切换 |
| progressMs | 600 | 进度条数值 |
| pulseMs | 900 | 状态点呼吸脉冲半周期 |

曲线：标准 `FastOutSlowInEasing`；展开/收起用强调曲线
`CubicBezier(0.2, 0, 0, 1)`。页面转场统一走 `NavTransitions`，
方向规则：前进新页右滑入，返回上一页左滑入。

### 配色与字号

- 配色在 `Theme.kt` 深浅两套 ColorScheme，中性灰白；状态色
  Success 绿 / Danger 红 / Warning 灰，只表语义不做装饰。
- 字号阶梯在 `Theme.kt` Typography：display 28 / headline 26·22 /
  title 20·16·14 / body 16·14·12 / label 14·12·11。页面不直接写
  `fontSize`，选最近的阶梯样式；等宽日志用 `MonoTextStyle`。

## 页面规范

- 一类一页、逐层进入，不做一长页；列表页只放入口行，细节进子页。
- 分组用 `SectionCard`（可带分类图标块）；可折叠分组用
  `CollapsibleSection`，展开/收起带令牌动画。
- 页面边距 `pageHorizontal`，卡片间距 `cardGap`，不另 invent 数值。
- 顶栏/底栏/FAB 从当前路由判定（PocketVmRoot），页面不自带导航状态。

## 迁移进度

- [x] 令牌对象 + 本文档（2026-12-18）
- [x] `NavTransitions`、旧形状常量接令牌
- [x] `SectionCard` / `CollapsibleSection` 令牌化 + 分类图标块
- [x] 样板页：执行环境页（EnvironmentScreen）
- [x] VM 列表/详情/关于、控制台四 Tab/快照、配置/连接、诊断中心/诊断 Tab/创建向导逐页迁移（2026-12-18，全 UI `.dp`/`tween(ms)`/`.sp` 字面量清零，令牌定义处除外）
- [x] Components.kt 12 处硬编码颜色并入主题（状态色变体与 Hero 玻璃色，2026-12-18）
- [ ] 各页 SectionCard 分类图标块全面铺开（样板页已用，其余页待逐页挑图标）
