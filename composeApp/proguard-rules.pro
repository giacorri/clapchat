# kotlinx.serialization: keep generated serializers.
-keepattributes *Annotation*, InnerClasses
-keepclassmembers class app.clapchat.** { *** Companion; }
-keepclasseswithmembers class app.clapchat.** { kotlinx.serialization.KSerializer serializer(...); }
-keep,includedescriptorclasses class app.clapchat.**$$serializer { *; }
# Ktor and OkHttp pull optional classes that are not on Android.
-dontwarn org.slf4j.**
-dontwarn java.lang.management.**
-dontwarn io.ktor.**
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
