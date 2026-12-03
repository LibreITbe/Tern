package dev.tern.beta.ui

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View

/**
 * Haptics (port of the Tauri app's `TernAndroid.haptic`): a short tick when a swipe acts or a
 * long press selects. `performHapticFeedback` needs no permission and follows the phone's
 * "touch feedback" setting. In Compose: `Haptics.tick(LocalView.current)`.
 */
object Haptics {
    /** A swipe passed its threshold / an action happened. */
    fun tick(view: View) {
        val kind = if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY
        view.performHapticFeedback(kind)
    }

    /** A long press (selection starts). */
    fun longPress(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }
}
