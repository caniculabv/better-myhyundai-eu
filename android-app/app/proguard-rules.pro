# Keep kotlinx.serialization serializers
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.custom.hyundai.domain.**$$serializer { *; }
-keepclassmembers class com.custom.hyundai.domain.** {
    *** Companion;
}
-keepclasseswithmembers class com.custom.hyundai.domain.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# OkHttp & Conscrypt / platform warnings
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# BiometricPrompt
-keepclassmembers class androidx.biometric.** { *; }

# EncryptedSharedPreferences / Tink
-keepclassmembers class com.google.crypto.tink.** { *; }
-dontwarn com.google.crypto.tink.**

# WorkManager, AppWidgetProvider, TileService & BroadcastReceivers
-keep class * extends androidx.work.CoroutineWorker { *; }
-keep class * extends android.appwidget.AppWidgetProvider { *; }
-keep class * extends android.service.quicksettings.TileService { *; }
-keep class * extends android.content.BroadcastReceiver { *; }
