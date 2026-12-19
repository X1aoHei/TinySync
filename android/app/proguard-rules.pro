# Keep only kotlinx.serialization models and generated serializers so R8 can optimize TinySyncClient & LanDiscovery
-keepattributes *Annotation*, InnerClasses
-keep,includedescriptorclasses class com.tinysync.network.**$$serializer { *; }
-keepclassmembers class com.tinysync.network.** {
    *** Companion;
}
-keepclasseswithmembers class com.tinysync.network.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep @kotlinx.serialization.Serializable class com.tinysync.network.** { *; }

# Keep ZXing / journeyapps QR scanner classes
-keep class com.journeyapps.** { *; }
-dontwarn com.journeyapps.**
