# Preserve source file names and line numbers for readable stack traces
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Preserve @Keep annotations
-keep @androidx.annotation.Keep class * { *; }
-keepclassmembers class * {
    @androidx.annotation.Keep *;
}

# CellWatch: classes accessed via reflection, AIDL, Binder, or system services
-keep class com.signalguard.s24.platform.daemon.** { *; }
-keep interface com.signalguard.s24.platform.daemon.** { *; }
-keep class com.signalguard.s24.daemon.** { *; }
-keep interface com.signalguard.s24.daemon.** { *; }
-keep class com.signalguard.s24.platform.accessibility.QuickSettingsAccessibilityService { *; }
-keep class com.signalguard.s24.domain.radio.BandDecoder { *; }
-keep class com.signalguard.s24.domain.model.** { *; }

# Preserve AIDL-generated Stub/Proxy classes
-keep class * extends android.os.IInterface { *; }
-keep class * extends android.os.Binder { *; }
-keepclassmembers class * implements android.os.IInterface {
    public static ** asInterface(android.os.IBinder);
}

# LSPosed HiddenApiBypass
-keep class org.lsposed.hiddenapibypass.** { *; }
-dontwarn org.lsposed.hiddenapibypass.**

# Android internal API references used by the privileged shell daemon
-keep class com.android.internal.** { *; }
-dontwarn com.android.internal.**
