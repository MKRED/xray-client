package com.mkred.xrayclient.ui

import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Запущено на Android TV (или на приставке без сенсорного экрана). */
fun isTv(context: Context): Boolean {
    val ui = context.getSystemService(UiModeManager::class.java)
    return ui?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
}

@Composable
fun rememberIsTv(): Boolean {
    val context = LocalContext.current
    return remember(context) { isTv(context) }
}

/** Цвета рамки фокуса: белая — чтобы не путать с зелёным «выбрано». */
private val FocusRing = Color.White
private val FocusFill = Color.White.copy(alpha = 0.08f)

/**
 * Индикация для всех `clickable` в приложении: обычная «волна» при нажатии
 * плюс заметная белая рамка, когда элемент в фокусе пульта (D-pad).
 * При управлении пальцем фокуса нет — на телефоне ничего не меняется.
 */
object FocusIndication : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode = FocusRingNode(interactionSource)
    override fun equals(other: Any?): Boolean = other === this
    override fun hashCode(): Int = 0x7f0c05
}

private class FocusRingNode(private val source: InteractionSource) : DelegatingNode(), DrawModifierNode {
    private var focused = false

    init {
        delegate(ripple().create(source))
    }

    override fun onAttach() {
        // UNDISPATCHED: подписаться сразу, чтобы не пропустить Focus, отправленный вслед за созданием узла
        coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
            var count = 0
            source.interactions.collect { i ->
                when (i) {
                    is FocusInteraction.Focus -> count++
                    is FocusInteraction.Unfocus -> count--
                    else -> return@collect
                }
                val now = count > 0
                if (now != focused) {
                    focused = now
                    invalidateDraw()
                }
            }
        }
    }

    override fun ContentDrawScope.draw() {
        drawContent()
        if (!focused) return
        val w = 2.5.dp.toPx()
        // Форму элемента индикация не знает: скругление как у карточек, у круглых — круг
        val r = minOf(16.dp.toPx(), size.minDimension / 2)
        drawRoundRect(FocusFill, cornerRadius = CornerRadius(r))
        drawRoundRect(
            FocusRing,
            topLeft = Offset(w / 2, w / 2),
            size = Size(size.width - w, size.height - w),
            cornerRadius = CornerRadius((r - w / 2).coerceAtLeast(0f)),
            style = Stroke(w),
        )
    }
}

/**
 * Делает некликабельный блок (карточку статистики) доступным с пульта:
 * на нём можно остановиться, он подсвечивается и прокручивается в видимую часть.
 */
fun Modifier.tvFocusable(): Modifier = composed {
    val source = remember { MutableInteractionSource() }
    indication(source, FocusIndication).focusable(interactionSource = source)
}

/**
 * Прокрутка стрелками пульта области без кнопок внутри (лог, текст ошибки).
 * У края прокрутки нажатие отдаётся дальше — фокус уходит на соседние кнопки.
 */
fun Modifier.dpadScroll(vertical: ScrollableState?, horizontal: ScrollableState? = null): Modifier = composed {
    val scope = rememberCoroutineScope()
    val step = with(LocalDensity.current) { 160.dp.toPx() }
    val job = remember { arrayOfNulls<Job>(1) }
    onKeyEvent { e ->
        if (e.type != KeyEventType.KeyDown) return@onKeyEvent false
        val (state, delta) = when (e.key) {
            Key.DirectionDown -> vertical to step
            Key.DirectionUp -> vertical to -step
            Key.DirectionRight -> horizontal to step
            Key.DirectionLeft -> horizontal to -step
            else -> return@onKeyEvent false
        }
        if (state == null) return@onKeyEvent false
        if (delta > 0 && !state.canScrollForward || delta < 0 && !state.canScrollBackward) return@onKeyEvent false
        job[0]?.cancel()
        job[0] = scope.launch { state.animateScrollBy(delta) }
        true
    }.tvFocusable()
}
