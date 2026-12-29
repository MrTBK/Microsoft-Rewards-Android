# Keep kotlinx.serialization serializers & classes
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.SerializationKt
-keep,includedescriptorclasses class com.msrewards.mobile.**$$serializer { *; }
-keepclassmembers class com.msrewards.mobile.** {
    *** Companion;
}
-keepclasseswithmembers class com.msrewards.mobile.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Keep WorkManager worker & BroadcastReceivers
-keep class * extends androidx.work.CoroutineWorker { *; }
-keep class * extends android.content.BroadcastReceiver { *; }
-keep class * extends android.appwidget.AppWidgetProvider { *; }

# OkHttp optional platform warnings
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
