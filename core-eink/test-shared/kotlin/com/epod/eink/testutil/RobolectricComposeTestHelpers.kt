package com.epod.eink.testutil

import android.content.ComponentName
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.prewarmComposeFontFamily
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.robolectric.Shadows

/**
 * Registers Compose's [ComponentActivity] with a no-action-bar theme in Robolectric's
 * [PackageManager] shadow before each test method runs.
 */
class ComponentActivityTestWatcher : TestWatcher() {
    override fun starting(description: Description) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val componentName = ComponentName(context, ComponentActivity::class.java)
        val activityInfo = try {
            context.packageManager.getActivityInfo(componentName, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            ActivityInfo().apply {
                name = ComponentActivity::class.java.name
                packageName = context.packageName
                applicationInfo = context.applicationInfo
                exported = true
            }
        }
        activityInfo.theme = android.R.style.Theme_DeviceDefault_NoActionBar
        Shadows.shadowOf(context.packageManager).addOrUpdateActivity(activityInfo)
    }
}

private object BundledUiFontPrewarmer {
    @Volatile
    private var prewarmed = false

    fun prewarmOnce(context: Context) {
        if (prewarmed) return
        synchronized(this) {
            if (prewarmed) return
            val appCtx = context.applicationContext ?: context
            for (font in EInkFontCatalog.bundledFonts) {
                prewarmComposeFontFamily(
                    family = font,
                    preferredWeight = EInkFontWeight.REGULAR,
                    context = appCtx,
                )
                if (font.supportsMedium) {
                    prewarmComposeFontFamily(
                        family = font,
                        preferredWeight = EInkFontWeight.MEDIUM,
                        context = appCtx,
                    )
                }
                if (font.supportsSemiBold) {
                    prewarmComposeFontFamily(
                        family = font,
                        preferredWeight = EInkFontWeight.SEMIBOLD,
                        context = appCtx,
                    )
                }
            }
            prewarmed = true
        }
    }
}

fun prewarmBundledEInkFontsOnce(
    context: Context = ApplicationProvider.getApplicationContext(),
) {
    BundledUiFontPrewarmer.prewarmOnce(context)
}
