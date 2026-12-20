# Native callbacks call these methods through JNI.
-keep class com.zane.zanebox.core.NativePlatform { public *; }
-keep interface com.zane.zanebox.core.SingBoxPlatformBridge { *; }
-keep class com.zane.zanebox.core.SingBoxNative { *; }
-keep class com.zane.zanebox.core.RustCore { *; }
-keep class com.zane.zanebox.core.ExtraCoreNative { *; }
-keep class com.zane.zanebox.core.ExtraCoreXrayNative { *; }
-keep class com.zane.zanebox.core.ExtraCoreMihomoNative { *; }
-keep interface com.zane.zanebox.core.ExtraCoreProtect { *; }
