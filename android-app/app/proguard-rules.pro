# kotlinx.serialization, OkHttp and Firebase ship their own rules; this keeps the DTOs' generated serializers.
-keepclassmembers class com.example.pvmonitor.data.** { *** Companion; kotlinx.serialization.KSerializer serializer(...); }
-keep,includedescriptorclasses class com.example.pvmonitor.data.**$$serializer { *; }
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
