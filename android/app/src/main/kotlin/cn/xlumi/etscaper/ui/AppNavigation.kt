package cn.xlumi.etscaper.ui

import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import cn.xlumi.etscaper.ui.theme.EtsMotion
import kotlinx.coroutines.CancellationException

/**
 * 宽屏两栏模式下的右栏预见式返回容器（https://m3.material.io/foundations/interaction/gestures）。
 *
 * 窄屏单栏直接交由 Navigation Compose 2.9+ 原生驱动双屏 SeekableTransitionState，
 * 避免拦截手势；仅在宽屏无 NavHost 的右栏详情页启用此处理器，跟手微缩 + 轻位移 + 淡出，
 * 取消时按对等曲线平滑归位。
 */
@Composable
fun DetailPanePredictiveBack(
    enabled: Boolean,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    if (!enabled) {
        Box(modifier = modifier.fillMaxSize()) { content() }
        return
    }

    val progress = remember { Animatable(0f) }

    PredictiveBackHandler(enabled = enabled) { events ->
        try {
            events.collect { event: BackEventCompat ->
                progress.snapTo(event.progress.coerceIn(0f, 1f))
            }
            progress.animateTo(1f, tween(EtsMotion.DURATION_SHORT, easing = EtsMotion.EmphasizedAccelerate))
            onBack()
            progress.snapTo(0f)
        } catch (_: CancellationException) {
            progress.animateTo(0f, tween(EtsMotion.DURATION_SHORT, easing = EtsMotion.EmphasizedDecelerate))
        }
    }

    val p = progress.value
    Box(
        modifier = modifier
            .fillMaxSize()
            .graphicsLayer {
                val scale = 1f - 0.06f * p
                scaleX = scale
                scaleY = scale
                translationX = size.width * 0.08f * p
                alpha = 1f - 0.35f * p
            }
            .clip(RoundedCornerShape((24f * p).dp)),
    ) {
        content()
    }
}
