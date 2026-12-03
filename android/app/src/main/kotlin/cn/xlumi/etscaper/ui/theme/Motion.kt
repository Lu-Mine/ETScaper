package cn.xlumi.etscaper.ui.theme

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith

/**
 * Material Design 3 动效规范（https://m3.material.io/styles/motion/easing-and-duration）。
 *
 * 按导航关系区分动效类型，所有进出动画正反向对等、随时可打断：
 * - 层级进入/返回（列表 ↔ 工作台）：Shared Axis X
 * - 顶层切换（登录 ↔ 列表）：Fade Through
 * - 同级模式切换（本地 ↔ 托管）：方向跟随的 Shared Axis X
 */
object EtsMotion {
    val Emphasized = CubicBezierEasing(0.2f, 0f, 0f, 1f)
    val EmphasizedDecelerate = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)
    val EmphasizedAccelerate = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)

    const val DURATION_SHORT = 200
    const val DURATION_MEDIUM = 300
    const val DURATION_LONG = 380

    fun sharedAxisXEnter(forward: Boolean = true): EnterTransition {
        val sign = if (forward) 1 else -1
        return slideInHorizontally(
            initialOffsetX = { (it * 0.24f * sign).toInt() },
            animationSpec = tween(DURATION_LONG, easing = EmphasizedDecelerate),
        ) + fadeIn(
            animationSpec = tween(
                durationMillis = 220,
                delayMillis = 60,
                easing = EmphasizedDecelerate,
            ),
        )
    }

    fun sharedAxisXExit(forward: Boolean = true): ExitTransition {
        val sign = if (forward) -1 else 1
        return slideOutHorizontally(
            targetOffsetX = { (it * 0.12f * sign).toInt() },
            animationSpec = tween(DURATION_MEDIUM, easing = EmphasizedAccelerate),
        ) + fadeOut(
            animationSpec = tween(
                durationMillis = 160,
                easing = EmphasizedAccelerate,
            ),
        )
    }

    fun fadeThroughEnter(): EnterTransition =
        fadeIn(
            animationSpec = tween(
                durationMillis = 240,
                delayMillis = 70,
                easing = EmphasizedDecelerate,
            ),
        ) + scaleIn(
            initialScale = 0.94f,
            animationSpec = tween(
                durationMillis = DURATION_MEDIUM,
                easing = EmphasizedDecelerate,
            ),
        )

    fun fadeThroughExit(): ExitTransition =
        fadeOut(
            animationSpec = tween(
                durationMillis = 150,
                easing = EmphasizedAccelerate,
            ),
        ) + scaleOut(
            targetScale = 0.97f,
            animationSpec = tween(
                durationMillis = 180,
                easing = EmphasizedAccelerate,
            ),
        )

    fun sharedAxisXTransform(forward: Boolean): ContentTransform =
        sharedAxisXEnter(forward) togetherWith sharedAxisXExit(forward)
}
