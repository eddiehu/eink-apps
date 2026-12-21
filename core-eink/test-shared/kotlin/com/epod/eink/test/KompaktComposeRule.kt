package com.epod.eink.test

import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import com.epod.eink.testutil.ComponentActivityTestWatcher
import com.epod.eink.testutil.prewarmBundledEInkFontsOnce
import java.util.Locale
import java.util.TimeZone
import org.junit.rules.RuleChain
import org.junit.runner.Description
import org.junit.runners.model.Statement

/**
 * Shared JUnit [ComposeContentTestRule] for Mudita Kompakt Robolectric Compose and Roborazzi tests.
 * Registers `ComponentActivity` with a no-action-bar theme via [ComponentActivityTestWatcher],
 * and optionally prewarms bundled E-Ink UI fonts and pins [Locale.US] / `UTC` around each test.
 */
class KompaktComposeTestRule(
    private val delegate: ComposeContentTestRule = createComposeRule(),
    private val prewarmFonts: Boolean = false,
    private val fixedLocaleUtc: Boolean = false,
) : ComposeContentTestRule by delegate {

    override fun apply(base: Statement, description: Description): Statement {
        val wrapped = RuleChain
            .outerRule(ComponentActivityTestWatcher())
            .around(delegate)
            .apply(base, description)
        if (!prewarmFonts && !fixedLocaleUtc) return wrapped
        return object : Statement() {
            override fun evaluate() {
                val previousLocale = if (fixedLocaleUtc) Locale.getDefault() else null
                val previousTimeZone = if (fixedLocaleUtc) TimeZone.getDefault() else null
                if (fixedLocaleUtc) {
                    Locale.setDefault(Locale.US)
                    TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
                }
                if (prewarmFonts) {
                    prewarmBundledEInkFontsOnce()
                }
                try {
                    wrapped.evaluate()
                } finally {
                    if (fixedLocaleUtc) {
                        Locale.setDefault(previousLocale!!)
                        TimeZone.setDefault(previousTimeZone!!)
                    }
                }
            }
        }
    }
}

fun createKompaktComposeRule(
    prewarmFonts: Boolean = false,
    fixedLocaleUtc: Boolean = false,
): KompaktComposeTestRule = KompaktComposeTestRule(
    prewarmFonts = prewarmFonts,
    fixedLocaleUtc = fixedLocaleUtc,
)
