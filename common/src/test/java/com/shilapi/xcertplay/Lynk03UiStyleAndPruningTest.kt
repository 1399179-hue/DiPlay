package com.shilapi.xcertplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class Lynk03UiStyleAndPruningTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun uiStyleDefaultsToBlueWhiteAndPersistsAllThreeChoices() {
        context.getSharedPreferences("xcertplay_airplay", 0).edit().clear().commit()
        assertEquals(DiPlayUiStyle.DEFAULT_BLUE_WHITE, AirPlayPersistence.loadUiStyle(context))

        AirPlayPersistence.saveUiStyle(context, DiPlayUiStyle.LYNK_COLD_BLUE)
        assertEquals(DiPlayUiStyle.LYNK_COLD_BLUE, AirPlayPersistence.loadUiStyle(context))
        assertNotSame(DiPlayPalette.DARK, DiPlayPalette.of(night = true, style = DiPlayUiStyle.LYNK_COLD_BLUE))

        AirPlayPersistence.saveUiStyle(context, DiPlayUiStyle.LYNK_TRACK_RED)
        assertEquals(DiPlayUiStyle.LYNK_TRACK_RED, AirPlayPersistence.loadUiStyle(context))
        assertNotSame(DiPlayPalette.DARK, DiPlayPalette.of(night = true, style = DiPlayUiStyle.LYNK_TRACK_RED))
    }

    @Test fun rightHandDriveRemainsDisabledEvenIfPreviouslySaved() {
        AirPlayPersistence.saveRightHandDrive(context, true)
        assertFalse(AirPlayPersistence.loadRightHandDrive(context))
    }
}
