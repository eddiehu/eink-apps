# Keep Kotlinx Serialization generated serializers
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.epod.camera.**$$serializer { *; }
-keepclassmembers class com.epod.camera.** {
    *** Companion;
}
-keepclasseswithmembers class com.epod.camera.** {
    kotlinx.serialization.KSerializer serializer(...);
}
