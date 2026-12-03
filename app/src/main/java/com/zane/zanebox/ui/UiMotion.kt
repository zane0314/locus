package com.zane.zanebox.ui

import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer

/**
 * Deterministic finite spring tokens. All stiffness values stay >= 700 so Compose animations
 * settle under 300ms and never block test clock synchronization.
 */
internal object ZaneMotion {
    fun <T> fastSpatial() = spring<T>(dampingRatio = 0.9f, stiffness = 1400f)
    fun <T> defaultSpatial() = spring<T>(dampingRatio = 0.9f, stiffness = 700f)
    fun <T> fastEffects() = spring<T>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 3800f)
    fun <T> defaultEffects() = spring<T>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 1600f)
}

@Composable
internal fun Modifier.pressScale(source: InteractionSource, target: Float = 0.97f, enabled: Boolean = true): Modifier {
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (enabled && pressed) target else 1f,
        animationSpec = ZaneMotion.fastSpatial(),
        label = "pressScale",
    )
    return graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

internal enum class LocusHaptic {
    CONFIRM,
    REJECT,
    TOGGLE_ON,
    TOGGLE_OFF,
    GESTURE_START,
    DRAG_STEP,
    LONG_PRESS,
}

internal fun performLocusHaptic(view: View, kind: LocusHaptic) {
    val code = when (kind) {
        LocusHaptic.CONFIRM -> HapticFeedbackConstants.CONFIRM
        LocusHaptic.REJECT -> HapticFeedbackConstants.REJECT
        LocusHaptic.TOGGLE_ON -> HapticFeedbackConstants.TOGGLE_ON
        LocusHaptic.TOGGLE_OFF -> HapticFeedbackConstants.TOGGLE_OFF
        LocusHaptic.GESTURE_START -> HapticFeedbackConstants.GESTURE_START
        LocusHaptic.DRAG_STEP -> HapticFeedbackConstants.SEGMENT_FREQUENT_TICK
        LocusHaptic.LONG_PRESS -> HapticFeedbackConstants.LONG_PRESS
    }
    runCatching { view.performHapticFeedback(code) }
}
