package com.shilapi.xcertplay

import android.content.Context
import android.util.Log
import android.view.KeyEvent
import com.shilapi.xcertplay.hud.BydNavigationOutputs
import com.shilapi.xcertplay.hud.BydOutputSettings
import com.shilapi.xcertplay.hud.CarPlayCallKeyPolicy
import com.shilapi.xcertplay.orchestration.CarPlayController

/**
 * Standard Android steering-wheel call keys ([KeyEvent.KEYCODE_CALL], [KeyEvent.KEYCODE_ENDCALL])
 * during an active CarPlay call. BYD-specific keycodes (313/314/309) and hang-up broadcasts
 * are omitted for Lynk & Co 03 (CS11_A4).
 */
internal object CarPlayCallKeys {
    private const val TAG = "DiPlay-CallKeys"

    fun install(context: Context) = Unit

    fun onKey(
        context: Context,
        keyCode: Int,
        down: Boolean,
        controller: CarPlayController? = CarPlayBackgroundSession.snapshot()?.controller,
    ): Boolean {
        if (keyCode != KeyEvent.KEYCODE_CALL && keyCode != KeyEvent.KEYCODE_ENDCALL) return false
        if (!BydOutputSettings.carPlayCallControls(context)) return false
        val sessionActive = controller?.activeAirPlaySessionToken() != null
        val action = CarPlayCallKeyPolicy.onKey(keyCode, down, BydNavigationOutputs.carPlayCall(), sessionActive)
        return when (action) {
            CarPlayCallKeyPolicy.Action.PASS -> false
            CarPlayCallKeyPolicy.Action.CONSUME -> true
            CarPlayCallKeyPolicy.Action.ANSWER -> {
                val sent = controller?.answerCall() == true
                Log.i(TAG, "call key $keyCode: answer CarPlay call sent=$sent")
                true
            }
            CarPlayCallKeyPolicy.Action.END -> {
                val sent = controller?.endCall() == true
                Log.i(TAG, "key $keyCode: end CarPlay call sent=$sent")
                true
            }
        }
    }
}
