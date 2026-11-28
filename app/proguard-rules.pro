-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-dontwarn org.jsoup.**
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn com.google.crypto.tink.**

-keep class com.manuu.wifiautologin.** { *; }
-keep class com.google.crypto.tink.** { *; }
-keep class androidx.security.crypto.** { *; }
