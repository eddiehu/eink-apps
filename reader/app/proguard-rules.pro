# Keep Kotlinx Serialization generated serializers
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.epod.reader.**$$serializer { *; }
-keepclassmembers class com.epod.reader.** {
    *** Companion;
}
-keepclasseswithmembers class com.epod.reader.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Compile-time only annotations referenced by Tink / Guava
-dontwarn com.google.errorprone.annotations.**
