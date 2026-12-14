# Keep the release build honest: no shrinking in v0.1, but the rules file must exist
# so enabling minify later does not silently strip the org.webrtc JNI entry points.
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**
