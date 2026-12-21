package com.smartmirror.sender

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.smartmirror.sender.rtc.VideoProfile

/** The few things worth remembering between launches. */
object Settings {
    private const val SMOOTH = "smooth"
    private const val LAST_ADDRESS = "last_address"
    private const val ASKED_PERMISSIONS = "asked_permissions"

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun isSmooth(context: Context) = prefs(context).getBoolean(SMOOTH, false)
    fun setSmooth(context: Context, value: Boolean) = prefs(context).edit { putBoolean(SMOOTH, value) }
    fun profile(context: Context): VideoProfile =
        if (isSmooth(context)) VideoProfile.SMOOTH else VideoProfile.SHARP

    fun lastAddress(context: Context): String = prefs(context).getString(LAST_ADDRESS, null).orEmpty()
    fun setLastAddress(context: Context, value: String) = prefs(context).edit { putString(LAST_ADDRESS, value) }

    fun askedPermissions(context: Context) = prefs(context).getBoolean(ASKED_PERMISSIONS, false)
    fun setAskedPermissions(context: Context) = prefs(context).edit { putBoolean(ASKED_PERMISSIONS, true) }
}
