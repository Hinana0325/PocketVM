package dev.pocketvm.ui.theme

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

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

        val standard: Easing = FastOutSlowInEasing
        val emphasized: Easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)
    }
}
