# SmartMirror sender — release rules.
#
# Keep the WebRTC JNI entry points and ZXing reflection intact.

-keep class org.webrtc.** { *; }
-keep class org.jni_zero.** { *; }
-keep class com.journeyapps.barcodescanner.** { *; }
-keep class com.google.zxing.** { *; }
-dontwarn org.webrtc.**
