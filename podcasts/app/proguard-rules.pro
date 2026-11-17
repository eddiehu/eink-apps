# Keep Kotlinx Serialization generated serializers
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.epod.podcasts.**$$serializer { *; }
-keepclassmembers class com.epod.podcasts.** {
    *** Companion;
}
-keepclasseswithmembers class com.epod.podcasts.** {
    kotlinx.serialization.KSerializer serializer(...);
}
