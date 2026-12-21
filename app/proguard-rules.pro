# Keep Android entrypoints & ContentProviders
-keep public class com.kumibrr.stickerfiesta.StickerFiestaApplication { *; }
-keep public class com.kumibrr.stickerfiesta.MainActivity { *; }
-keep public class com.kumibrr.stickerfiesta.WhatsAppStickerProvider { *; }
-keep public class com.kumibrr.stickerfiesta.SyncJob { *; }
-keep public class com.kumibrr.stickerfiesta.StickerKeyboardService { *; }
-keep class com.kumibrr.stickerfiesta.WhatsAppCatalogImport { *; }

# Keep FFmpegKit native JNI hooks
-keep class com.arthenica.ffmpegkit.** { *; }
-dontwarn com.arthenica.ffmpegkit.**

# Keep Lottie & Sentry reflection hooks
-keep class com.airbnb.lottie.** { *; }
-dontwarn com.airbnb.lottie.**
-keep class io.sentry.** { *; }
-dontwarn io.sentry.**
-dontwarn org.slf4j.**
-dontwarn javax.naming.**
-dontwarn javax.annotation.**
