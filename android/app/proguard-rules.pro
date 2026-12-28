# Keep Android manifest-declared components
-keep class dev.cathode.bridge.accessibility.CathodeAccessibilityService { *; }
-keep class dev.cathode.bridge.media.CathodeMediaListenerService { *; }
-keep class dev.cathode.bridge.config.ProvisionReceiver { *; }
-keep class dev.cathode.bridge.ui.SetupActivity { *; }

# Keep kotlinx.serialization generated serializers for Cathode Bridge DTOs
-keepattributes *Annotation*, InnerClasses, Signature
-dontnote kotlinx.serialization.AnnotationsKt

-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class dev.cathode.bridge.model.**$$serializer { *; }
-keepclassmembers class dev.cathode.bridge.model.** {
    *** Companion;
}
-keepclasseswithmembers class dev.cathode.bridge.model.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep class dev.cathode.bridge.model.** { *; }

# Keep Ktor CIO server engine, plugins, and serialization reflection hooks
-keep class io.ktor.server.cio.** { *; }
-keep class io.ktor.server.engine.** { *; }
-keep class io.ktor.serialization.kotlinx.** { *; }
-keep class io.ktor.network.** { *; }
-keepclassmembers class io.ktor.** {
    *** INSTANCE;
}

# Ktor / SLF4J / Coroutines optional JVM-only references not present on Android
-dontwarn io.ktor.**
-dontwarn org.slf4j.**
-dontwarn java.lang.instrument.**
-dontwarn java.lang.management.**
-dontwarn javax.management.**
-dontwarn sun.misc.Unsafe
