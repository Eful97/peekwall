package dev.smartmirror.tv

/**
 * Fire OS flavor identity. `device.platform` must be one of the values frozen in
 * protocol §6.1 (android/ios/fireos/web); Fire OS reports `fireos`.
 */
object FlavorConfig {
    const val LABEL = "Fire OS"
    const val PLATFORM_NAME = "fireos"
    const val DEFAULT_DEVICE_NAME = "Fire TV"
}
