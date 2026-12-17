# Instrumentation tests run in a separate APK against the smoke APK's shared runtime.
# Keep the app, AndroidX, Kotlin, and OkHttp/Okio boundary intact so androidTest can
# exercise R8-processed builds alongside MockWebServer and native libnfs/libsmb2/DSP bridges.
-keep class app.whisp.** { *; }
-keep class androidx.** { *; }
-keep class kotlin.** { *; }
-keep class kotlinx.coroutines.** { *; }
-keep class kotlinx.serialization.** { *; }
-keep class com.google.common.** { *; }
# MockWebServer in the test APK instantiates the shared OkHttp and Okio runtime.
-keep class okhttp3.** { *; }
-keep class okio.** { *; }
