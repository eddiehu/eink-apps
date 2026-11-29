# Keep Kotlinx Serialization generated serializers for :reader-backends
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.epod.reader.backends.**$$serializer { *; }
-keepclassmembers class com.epod.reader.backends.** {
    *** Companion;
}
-keepclasseswithmembers class com.epod.reader.backends.** {
    kotlinx.serialization.KSerializer serializer(...);
}
