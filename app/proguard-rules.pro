# Native JNI, ORT, and OpenCV rules are inherited from :engine consumer-rules.pro.
-dontwarn java.awt.**

# Keep zero-arg constructors on Firebase/ML Kit ComponentRegistrar implementations
# loaded reflectively by MlKitComponentDiscoveryService under R8 full mode.
-keep class * implements com.google.firebase.components.ComponentRegistrar {
    <init>();
}

# Keep AndroidX Test runner tracing and shared Kotlin/Coroutines runtime so
# FixedSignatureUpgradeTest (compiled against debug) can execute inside the
# fixed-signature Release APK during CI upgrade verification.
-keep class androidx.tracing.Trace { public static *; }
-keep,allowoptimization class kotlin.** { *; }
-keep,allowoptimization class kotlinx.coroutines.** { *; }

# Keep RoomDatabase.close() and the app data/storage/preference/renderer APIs
# invoked by FixedSignatureUpgradeTest (including historical baseline test APKs).
-keep class androidx.room.RoomDatabase { public void close(); }
-keep class com.kitsunescan.core.data.** { *; }
-keep class com.kitsunescan.core.storage.** { *; }
-keep class com.kitsunescan.core.designsystem.CanvasTone { *; }
-keep class com.kitsunescan.core.designsystem.ColorSource { *; }
-keep class com.kitsunescan.core.designsystem.MlKitScannerMode { *; }
-keep class com.kitsunescan.core.designsystem.ScannerChoice { *; }
-keep class com.kitsunescan.core.designsystem.ThemeMode { *; }
-keep class com.kitsunescan.core.designsystem.UiPreferences { *; }
-keep class com.kitsunescan.core.designsystem.UiSettings { *; }
-keep class com.kitsunescan.engine.ai.LocalBackendChoice { *; }
-keep class com.kitsunescan.engine.ai.LocalRestorationParameters { *; }
-keep class com.kitsunescan.engine.ai.PaperConfig* { *; }
-keep class com.kitsunescan.engine.ai.PreprocessingConfigKt { *; }
-keep class com.kitsunescan.engine.ai.QualityPreset { *; }
-keep class com.kitsunescan.engine.ai.QualityPresetConfig { *; }
-keep class com.kitsunescan.engine.renderer.GeometryEdits { *; }
-keep class com.kitsunescan.engine.renderer.PageRenderer { *; }
-keep class com.kitsunescan.engine.renderer.RenderSpec { *; }
-keep class com.kitsunescan.restoration.** { *; }
