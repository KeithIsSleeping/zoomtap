# Keep line numbers for readable release stack traces.
-keepattributes SourceFile,LineNumberTable

# Manifest-referenced service classes (and the companion `instance` field the
# accessibility detection relies on) must survive shrinking/obfuscation.
-keep class com.precisionbuttons.app.service.KeyAccessibilityService { *; }
-keep class com.precisionbuttons.app.service.OverlayService { *; }

# Strip debug/verbose logging from release builds.
-assumenosideeffects class android.util.Log {
    public static int d(...);
    public static int v(...);
}
