package dev.stickerfiesta.stickers;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import java.util.List;

final class ImportNotification {
    static final String RESUME = "dev.stickerfiesta.stickers.RESUME_IMPORT";
    private static final String CHANNEL = "whatsapp_imports";
    private static final int ID = 31;

    private ImportNotification() {}

    static void clear(Context context, String source) {
        context.getSystemService(NotificationManager.class).cancel(source, ID);
    }

    static void update(Context context, PackStore.Source source, List<WhatsAppInstallStatus.Part> parts, String client) {
        var manager = context.getSystemService(NotificationManager.class);
        if (!manager.areNotificationsEnabled()) return;
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "WhatsApp imports",
                NotificationManager.IMPORTANCE_LOW));
        int total = 0, added = 0;
        for (var part : parts) {
            total += part.stickerCount();
            if (part.status() == WhatsAppInstallStatus.ADDED) added += part.stickerCount();
        }
        var intent = new Intent(context, MainActivity.class).setAction(RESUME)
                .setData(new Uri.Builder().scheme("stickerfiesta").authority("import").appendPath(source.name()).build())
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        var resume = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        var notification = new Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(source.title())
                .setContentText(WhatsAppInstallStatus.progressLabel(parts, client))
                .setProgress(total, added, false).setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_PROGRESS).setVisibility(Notification.VISIBILITY_PRIVATE)
                .setContentIntent(resume).setTimeoutAfter(86400000L).build();
        manager.notify(source.name(), ID, notification);
    }
}
