package dev.smartmirror.tv

import android.content.Context
import android.provider.Settings

object BuildInfo {
    /** Version reported in `join.device.appVersion` (protocol §6.1). */
    fun version(context: Context): String =
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0"

    /** The name the user gave this TV ("Living room"), shown on the phone. */
    fun deviceName(context: Context): String =
        Settings.Global.getString(context.contentResolver, "device_name")
            ?.trim()?.take(60)?.ifEmpty { null }
            ?: FlavorConfig.DEFAULT_DEVICE_NAME
}
