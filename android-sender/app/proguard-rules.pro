# SmartMirror sender — release rules.
#
# The app is not minified in v0.1 (isMinifyEnabled = false); these rules exist so a
# future release build keeps the WebRTC JNI entry points and ZXing reflection intact.

-keep class org.webrtc.** { *; }
-keep class com.journeyapps.barcodescanner.** { *; }
-keep class com.google.zxing.** { *; }
-dontwarn org.webrtc.**
