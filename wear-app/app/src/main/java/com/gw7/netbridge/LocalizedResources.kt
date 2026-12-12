package com.gw7.netbridge

import android.content.Context
import android.content.res.Resources
import androidx.annotation.StringRes
import java.util.Locale

internal fun Context?.getStringOrFallback(
    @StringRes resId: Int,
    fallback: String,
    vararg formatArgs: Any,
): String {
    if (this != null) {
        try {
            return if (formatArgs.isEmpty()) getString(resId) else getString(resId, *formatArgs)
        } catch (_: Resources.NotFoundException) {
            // Robolectric tests configured with @Config(manifest = Config.NONE) do not load R.string resources.
        }
    }
    return if (formatArgs.isEmpty()) fallback else String.format(Locale.US, fallback, *formatArgs)
}
