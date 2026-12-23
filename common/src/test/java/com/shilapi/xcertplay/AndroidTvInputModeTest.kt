package com.shilapi.xcertplay

import android.content.pm.PackageManager
import android.content.res.Configuration
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class AndroidTvInputModeTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun touchscreenAndTvOverridesStayDisabledForLynkCockpit() {
        context.resources.configuration.touchscreen = Configuration.TOUCHSCREEN_FINGER
        assertFalse(AndroidTvInputMode.shouldUseKnobAsPrimaryInput(context))

        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_LEANBACK, true)
        assertFalse(AndroidTvInputMode.shouldUseKnobAsPrimaryInput(context))

        context.resources.configuration.touchscreen = Configuration.TOUCHSCREEN_NOTOUCH
        assertFalse(AndroidTvInputMode.shouldUseKnobAsPrimaryInput(context))
    }
}
