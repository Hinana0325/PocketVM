package dev.pocketvm.ui.theme

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * PocketVM 设计令牌（2026-12-18 界面重做第一步）。
 *
 * 背景：审计发现主题层已有灰白配色与字号阶梯，但间距/圆角/图标尺寸/动画时长
 * 散落在各页面硬编码（279 处 .dp 字面量、圆角 8/10/12/14/16/18/20/24/26 并存、
 * tween 120–900ms 并存）。令牌是唯一事实源：新代码一律引用这里，
 * 旧页面逐页迁移，规范见 docs/design-system.md。
 *
 * 视觉方向（owner 定）：中性灰白、层级导航、一类一页、统一图标、克制转场；
 * 禁止琥珀/橙色等暖色强调，状态色只用绿/红/灰且只在有语义时出现。
 */
object PocketTokens {

    /** 间距阶梯：4 的倍数为主，2/6 只用于图标与文字的贴身间距。 */
    object Spacing {
        val none: Dp = 0.dp
        val xxs: Dp = 2.dp
        val xs: Dp = 4.dp
        val sm: Dp = 8.dp
        val md: Dp = 12.dp
        val lg: Dp = 16.dp
        val xl: Dp = 20.dp
        val xxl: Dp = 24.dp
        val xxxl: Dp = 32.dp

        /** 页面左右边距。 */
        val pageHorizontal: Dp = lg

        /** 卡片内边距。 */
        val cardPadding: Dp = lg

        /** 卡片与卡片之间。 */
        val cardGap: Dp = md

        /** 分组标题与内容之间。 */
        val sectionGap: Dp = sm
    }

    /** 圆角阶梯：小控件 8、内嵌块 12、卡片 16、Hero 24、胶囊全圆。 */
    object Radius {
        val sm: Dp = 8.dp
        val md: Dp = 12.dp
        val lg: Dp = 16.dp
        val xl: Dp = 24.dp
        val pill: Dp = 50.dp

        val shapeSm = RoundedCornerShape(sm)
        val shapeMd = RoundedCornerShape(md)
        val shapeLg = RoundedCornerShape(lg)
        val shapeXl = RoundedCornerShape(xl)
        val shapePill = RoundedCornerShape(pill)
    }

    /**
     * 图标规范：统一 24dp 视口的 Material filled 路径（本地 PocketVmIcons +
     * material-icons-core，禁止 material-icons-extended，见 AGENTS.md）。
     * 显示尺寸只用下面三档；分类行图标放在 32dp 的灰底圆角块里。
     */
    object Icon {
        val sm: Dp = 18.dp
        val md: Dp = 24.dp
        val lg: Dp = 32.dp

        /** 分类行左侧图标块边长。 */
        val tile: Dp = 32.dp
        val tileRadius: Dp = Radius.sm

        /** 可点击行最小高度（触控目标）。 */
        val rowMinHeight: Dp = 52.dp
    }

    /** 描边：发丝线 1dp，透明度由调用方按语义取 0.45（卡片）/ 0.24（深色 Hero）。 */
    object Stroke {
        val hairline: Dp = 1.dp

        /** 折线图线宽。 */
        val chartLine: Dp = 2.dp
    }

    /**
     * 组件尺寸（2026-12-18 逐页迁移时补）：不是间距阶梯能表达的固定尺寸，
     * 一律收口到这里，页面不写字面量。数值沿用迁移前实测布局，不借迁移改版式。
     */
    object Size {
        /** 状态小圆点。 */
        val dot: Dp = 6.dp

        /** 进度条轨道高度。 */
        val progressTrack: Dp = 6.dp

        /** 标准按钮高度（触控目标）。 */
        val buttonHeight: Dp = 48.dp

        /** 主操作大按钮高度。 */
        val buttonHeightLarge: Dp = 56.dp

        /** 紧凑按钮高度。 */
        val buttonHeightSmall: Dp = 32.dp

        /** 卡片头小图标按钮。 */
        val iconButton: Dp = 28.dp

        /** 列表卡片左侧大图标块。 */
        val tileLarge: Dp = 40.dp

        /** 迷你折线图高度。 */
        val sparkline: Dp = 32.dp

        /** 折线图末端圆点半径。 */
        val chartDot: Dp = 3.dp

        /** 列表底部给 FAB 让出的滚动留白。 */
        val fabClearance: Dp = 120.dp

        /** 诊断行标签列宽（vCPU 名 / 百分比）。 */
        val labelColumn: Dp = 52.dp
        val labelColumnNarrow: Dp = 44.dp

        /** SSH 端口输入框宽。 */
        val labelColumnWide: Dp = 104.dp

        /** 连接页画面占位区高度。 */
        val previewPanel: Dp = 168.dp

        /** 控制台日志 / 串口 / SSH 输出面板高度。 */
        val logPanel: Dp = 360.dp
        val serialPanel: Dp = 220.dp
        val terminalPanel: Dp = 280.dp

        /** 诊断原始快照最大高度。 */
        val rawSnapshotMax: Dp = 240.dp

        /** 空状态三层圆环。 */
        val emptyRingOuter: Dp = 112.dp
        val emptyRingMid: Dp = 88.dp
        val emptyRingInner: Dp = 64.dp
    }

    /** 阴影高度：静止 / 按下 / 悬浮底栏。 */
    object Elevation {
        val resting: Dp = 8.dp
        val pressed: Dp = 12.dp
        val floating: Dp = 14.dp
    }

    /** 阶梯外字号：只剩 Hero 水印与 SSH 输出两处，收口在此。 */
    object Text {
        val heroWatermark: TextUnit = 64.sp
        val heroTracking: TextUnit = 0.4.sp
        val monoOutput: TextUnit = 12.sp
    }

    /**
     * 动效：页面转场与状态变化分开。进场比退场慢一点点，曲线统一
     * FastOutSlowIn（Material 标准）；强调曲线只用于展开/收起。
     */
    object Motion {
        /** 页面进入（淡入+横移）。 */
        const val pageEnterMs: Int = 240

        /** 页面退出。 */
        const val pageExitMs: Int = 160

        /** 展开/收起、高度变化。 */
        const val expandMs: Int = 220

        /** 状态色/指示器切换。 */
        const val stateMs: Int = 300

        /** 进度条数值动画。 */
        const val progressMs: Int = 600

        /** 状态圆点呼吸脉冲（无限循环的半周期）。 */
        const val pulseMs: Int = 900

        val standard: Easing = FastOutSlowInEasing
        val emphasized: Easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)
    }
}
