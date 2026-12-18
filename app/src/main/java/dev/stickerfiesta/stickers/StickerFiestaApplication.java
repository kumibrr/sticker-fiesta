package dev.stickerfiesta.stickers;

import android.app.Application;
import com.google.android.material.color.DynamicColors;
import io.sentry.android.core.SentryAndroid;

public final class StickerFiestaApplication extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        // Follow the user's Material You / Dynamic Color wallpaper palette on Android 12+.
        DynamicColors.applyToActivitiesIfAvailable(this);
        // Start loading saved pack metadata & cover thumbnails immediately on a background thread
        // so MainActivity renders the populated grid on its very first frame.
        MainActivity.preloadAtAppStart(this);
        if (BuildConfig.GLITCHTIP_DSN.isEmpty()) return;

        // Defer Sentry initialization off the main thread so crash reporting never slows launch.
        Thread initThread = new Thread(() -> SentryAndroid.init(this, options -> {
            options.setDsn(BuildConfig.GLITCHTIP_DSN);
            options.setRelease("sticker-fiesta-android@" + BuildConfig.VERSION_NAME + "+" + BuildConfig.VERSION_CODE);
            options.setEnvironment(BuildConfig.DEBUG ? "development" : "production");
            options.setSendDefaultPii(false);
            options.setTracesSampleRate(0.0);
            options.setEnableAutoSessionTracking(false);
            options.setMaxBreadcrumbs(0);
            options.setAttachScreenshot(false);
            options.setAttachViewHierarchy(false);
            options.setSendClientReports(false);
            options.setBeforeSend((event, hint) -> {
                event.setUser(null);
                event.setRequest(null);
                event.setServerName(null);
                event.setMessage(null);
                event.setExtras(null);
                event.setBreadcrumbs(null);
                if (event.getExceptions() != null) {
                    for (var exception : event.getExceptions()) {
                        exception.setValue("Unexpected error");
                    }
                }
                return event;
            });
        }), "sentry-init");
        initThread.setDaemon(true);
        initThread.start();
    }
}
