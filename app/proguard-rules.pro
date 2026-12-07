# Owlwatch ProGuard / R8 Full Mode Rules

# --- ViewBinding ---
-keepclassmembers class * implements androidx.viewbinding.ViewBinding {
    public static *** bind(android.view.View);
    public static *** inflate(android.view.LayoutInflater);
    public static *** inflate(android.view.LayoutInflater, android.view.ViewGroup, boolean);
}

# --- Kotlin Coroutines ---
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keepclassmembernames class kotlinx.** {
    volatile <fields>;
}
-dontwarn kotlinx.coroutines.debug.**
-assumenosideeffects class kotlinx.coroutines.internal.FastServiceLoader {
    boolean ANDROID_DETECTED;
}

# --- MediaCodec & Hardware Media Pipeline ---
-keep class android.media.MediaCodec { *; }
-keep class android.media.MediaCodecInfo { *; }
-keep class android.media.MediaCodecList { *; }
-keep class android.media.MediaFormat { *; }
-keepclassmembers class tr.net.projecttienediagadv.owlwatch.core.DeviceCapabilities$* {
    <fields>;
    <methods>;
}

# --- Future TensorFlow Lite / Edge Inference Readiness ---
-keep class org.tensorflow.lite.** { *; }
-dontwarn org.tensorflow.lite.**
-keepclasseswithmembernames class * {
    native <methods>;
}

# --- Keep line numbers for crash diagnostics ---
-keepattributes SourceFile,LineNumberTable

# --- Intent Extra Enum Preservation ---
-keep class tr.net.projecttienediagadv.owlwatch.ui.MainActivity$BroadcastMode { *; }
