package com.smartmirror.sender

import android.app.Application
import android.content.Context
import android.os.Build
import java.io.File

/** Keeps the last crash on the phone; nothing leaves it unless the user shares it. */
class PeekwallApp : Application() {

    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val version = packageManager.getPackageInfo(packageName, 0).versionName
                crashFile(this).writeText(
                    "Peekwall $version, Android ${Build.VERSION.RELEASE}, ${Build.MANUFACTURER} ${Build.MODEL}\n\n" +
                        error.stackTraceToString(),
                )
            }
            previous?.uncaughtException(thread, error)
        }
    }

    companion object {
        fun crashFile(context: Context) = File(context.filesDir, "last-crash.txt")
    }
}
