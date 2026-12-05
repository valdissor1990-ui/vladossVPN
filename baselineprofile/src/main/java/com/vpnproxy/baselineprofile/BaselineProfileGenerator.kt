package com.vpnproxy.baselineprofile

import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Generates the startup baseline profile for the app variant under test.
 * Run on a connected device/emulator: ./gradlew :app:generateDirectBaselineProfile
 */
@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {
    @get:Rule
    val rule = BaselineProfileRule()

    @Test
    fun generate() {
        // In self-instrumenting mode targetContext is the test APK itself, so the app package
        // comes from the argument the baseline-profile plugin passes to the runner.
        val packageName = requireNotNull(
            InstrumentationRegistry.getArguments().getString("androidx.benchmark.targetPackageName")
        ) {
            "Run this test via ./gradlew :app:generate<Variant>BaselineProfile"
        }
        rule.collect(
            packageName = packageName,
            includeInStartupProfile = true,
        ) {
            pressHome()
            startActivityAndWait()
        }
    }
}
