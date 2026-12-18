# Keep Android entrypoints & ContentProviders
-keep public class dev.stickerfiesta.stickers.StickerFiestaApplication { *; }
-keep public class dev.stickerfiesta.stickers.MainActivity { *; }
-keep public class dev.stickerfiesta.stickers.WhatsAppStickerProvider { *; }
-keep public class dev.stickerfiesta.stickers.SyncJob { *; }
-keep public class dev.stickerfiesta.stickers.StickerKeyboardService { *; }
-keep class dev.stickerfiesta.stickers.WhatsAppCatalogImport { *; }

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
