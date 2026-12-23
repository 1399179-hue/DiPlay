package com.shilapi.xcertplay

import android.content.Context
import com.shilapi.xcertplay.orchestration.CarPlayController

/**
 * BYD call-key broadcast receiver removed for Lynk & Co 03 (CS11_A4).
 * Lynk steering wheel keys are handled via GeelySteeringWheelInputChannel and standard Android keys.
 */
internal object CarPlayCallKeys {
    fun install(context: Context) = Unit

    fun onKey(context: Context, keyCode: Int, down: Boolean, controller: CarPlayController? = null): Boolean = false
}
