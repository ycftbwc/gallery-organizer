# Keep rules for kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt

-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}

-keep,includedescriptorclasses class com.galleryorg.app.**$$serializer { *; }
-keepclassmembers class com.galleryorg.app.** {
    *** Companion;
}
-keepclasseswithmembers class com.galleryorg.app.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Keep rules for ONNX Runtime Android JNI
-keep class ai.onnxruntime.** { *; }
