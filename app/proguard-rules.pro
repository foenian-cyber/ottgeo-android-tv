# Keep WebView JavaScript Bridge
-keepattributes JavascriptInterface
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class net.ottgeo.tv.MainActivity$AndroidBridge { *; }

# Keep LibVLC JNI bindings
-keep class org.videolan.libvlc.** { *; }
-dontwarn org.videolan.libvlc.**

# Keep Jellyfin Media3 FFmpeg audio decoder JNI bindings
-keep class org.jellyfin.media3.** { *; }
-dontwarn org.jellyfin.media3.**

# Keep Media3 / ExoPlayer classes instantiated via reflection
-keep class androidx.media3.** {
    public <init>(...);
}
-keep class androidx.media3.ui.AspectRatioFrameLayout { *; }
-keepclassmembers class * extends androidx.media3.exoplayer.BaseRenderer {
    public <init>(...);
}
-dontwarn androidx.media3.**

# Keep FileProvider for OTA APK updates
-keep class androidx.core.content.FileProvider { *; }

# Optional runtime dependencies referenced by OkHttp / Okio
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn javax.annotation.**
-dontwarn kotlin.annotations.jvm.**
-dontwarn kotlinx.coroutines.**
