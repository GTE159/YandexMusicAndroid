# Keep kotlinx.serialization serializers & models
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.SerializationKt
-keep,includedescriptorclasses class com.flow.yandexmusic.domain.model.**$$serializer { *; }
-keepclassmembers class com.flow.yandexmusic.domain.model.** {
    *** Companion;
}
