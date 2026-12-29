package eu.kanade.tachiyomi.util.system

import android.content.Context
import android.content.Intent

/**
 * Opens the standalone Google Lens app
 * (https://play.google.com/store/apps/details?id=com.google.ar.lens).
 *
 * This deliberately never falls back to the web version: it must always be the app.
 *
 * @return true if the app was launched, false if it is not installed on the device.
 */
fun Context.openGoogleLensApp(): Boolean {
    // Standard launch intent for the Lens app
    packageManager.getLaunchIntentForPackage(GOOGLE_LENS_PACKAGE)?.let { intent ->
        return runCatching { startActivity(intent) }.isSuccess
    }

    // Some builds don't report a launcher activity; try Lens' own launcher activity directly
    return runCatching {
        startActivity(
            Intent().apply {
                setClassName(GOOGLE_LENS_PACKAGE, GOOGLE_LENS_ACTIVITY)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
        )
    }.isSuccess
}

private const val GOOGLE_LENS_PACKAGE = "com.google.ar.lens"
private const val GOOGLE_LENS_ACTIVITY = "com.google.vr.apps.ornament.app.lens.LensLauncherActivity"
