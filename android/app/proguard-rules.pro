# ==============================================================================
# Buddy Mobile AI — R8 / ProGuard Release Rules
# ==============================================================================

-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod

# ------------------------------------------------------------------------------
# JNI / llama-jni native bridge & C++ callbacks
# ------------------------------------------------------------------------------
-keep class com.buddy.mobile.llama.** { *; }
-keepclasseswithmembernames class com.buddy.mobile.llama.** {
    native <methods>;
}

# ------------------------------------------------------------------------------
# Hilt / Dagger DI
# ------------------------------------------------------------------------------
-keep class dagger.hilt.** { *; }
-keep class javax.inject.** { *; }
-keep class * extends androidx.lifecycle.ViewModel {
    <init>(...);
}
-keepclassmembers class * {
    @javax.inject.Inject <init>(...);
}
-dontwarn dagger.hilt.**
-dontwarn dagger.internal.**

# ------------------------------------------------------------------------------
# Room Database & Entities / DAOs
# ------------------------------------------------------------------------------
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao interface * { *; }
-keep class com.buddy.mobile.core.database.** { *; }
-dontwarn androidx.room.**

# ------------------------------------------------------------------------------
# Kotlinx Serialization (protocol, cloud DTOs, model manifests)
# ------------------------------------------------------------------------------
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.buddy.mobile.**$$serializer { *; }
-keepclassmembers class com.buddy.mobile.** {
    *** Companion;
}
-keepclasseswithmembers class com.buddy.mobile.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# ------------------------------------------------------------------------------
# OkHttp & Okio
# ------------------------------------------------------------------------------
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-keepnames class okhttp3.internal.publicsuffix.PublicSuffixDatabase

# ------------------------------------------------------------------------------
# AndroidX Security Crypto & Google Tink
# ------------------------------------------------------------------------------
-keep class androidx.security.crypto.** { *; }
-keep class com.google.crypto.tink.** { *; }
-dontwarn com.google.crypto.tink.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn org.joda.time.**

# ------------------------------------------------------------------------------
# Kotlin Coroutines
# ------------------------------------------------------------------------------
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keepclassmembers class kotlinx.coroutines.** {
    volatile <fields>;
}
-dontwarn kotlinx.coroutines.**
