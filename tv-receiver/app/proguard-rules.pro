# Called from native code.
-keep class org.webrtc.** { *; }
-keep class org.jni_zero.** { *; }
-dontwarn org.webrtc.**
# Java-WebSocket logs through SLF4J, which has no binding here.
-dontwarn org.slf4j.**
# Optimising WebSocketServer.run() yields bytecode that ART rejects (VerifyError).
-keep class org.java_websocket.** { *; }
