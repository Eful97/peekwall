package dev.smartmirror.tv

/**
 * Android TV flavor identity. The frozen protocol has no `androidtv` platform
 * value, so an Android TV device reports `android` (§6.1).
 */
object FlavorConfig {
    const val LABEL = "Android TV"
    const val PLATFORM_NAME = "android"
    const val DEFAULT_DEVICE_NAME = "Android TV"
}
