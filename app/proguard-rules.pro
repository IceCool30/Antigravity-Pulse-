# Production R8 / ProGuard rules for Antigravity Pulse

# Preserve source line numbers and generics/annotations for runtime deserialization & crash diagnostics
-keepattributes SourceFile,LineNumberTable,Signature,InnerClasses,EnclosingMethod,*Annotation*

# Keep @androidx.annotation.Keep classes & members
-keep @androidx.annotation.Keep class * { *; }
-keepclassmembers class * {
    @androidx.annotation.Keep *;
}

# Firestore models & cloud serialization DTOs
-keep class com.example.data.cloud.** { *; }
-keepclassmembers class com.example.data.cloud.** {
    public <init>(...);
    <fields>;
    <methods>;
}

# Room entities, DAOs, and generated database implementations
-keep class com.example.data.local.** { *; }
-keep class * extends androidx.room.RoomDatabase
-dontwarn androidx.room.paging.**

# AndroidX Credentials & Google Sign-In (Credential Manager / Google ID)
-keep class androidx.credentials.** { *; }
-keep class com.google.android.libraries.identity.googleid.** { *; }
-keepclassmembers class androidx.credentials.** { *; }

# ML Kit Barcode Scanning & CameraX (QR Pairing Scanner)
-keep class com.google.mlkit.** { *; }
-keep class androidx.camera.** { *; }
-keepclassmembers class androidx.camera.** { *; }

# Biometric App Lock
-keep class androidx.biometric.** { *; }
-keepclassmembers class androidx.biometric.** { *; }

# Kotlin Metadata & Coroutines
-keep class kotlin.Metadata { *; }
-keep class kotlinx.coroutines.** { *; }
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keepclassmembers class kotlinx.coroutines.** {
    volatile <fields>;
}

# WebView @JavascriptInterface methods (if any)
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
