# Keep kotlinx.serialization models and generated serializers
-keep class com.tinysync.network.** { *; }

# Keep ZXing / journeyapps QR scanner classes
-keep class com.journeyapps.** { *; }
-dontwarn com.journeyapps.**
