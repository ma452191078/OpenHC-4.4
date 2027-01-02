package io.github.gcbond.openhc.settings

import kotlin.test.Test
import kotlin.test.assertEquals

class AppSettingsUiScaleTest {

    @Test
    fun acceptsOnlyPresetChoices() {
        for (choice in listOf(100, 85, 75, 65)) {
            assertEquals(choice, AppSettings.sanitizeUiScalePercent(choice))
        }
    }

    @Test
    fun fallsBackToDefaultForUnknownValues() {
        for (invalid in listOf(0, -10, 1, 70, 90, 101, 200)) {
            assertEquals(100, AppSettings.sanitizeUiScalePercent(invalid))
        }
    }
}
