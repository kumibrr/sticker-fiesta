package dev.stickerfiesta.stickers;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.format.DateUtils;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;

public final class SyncJob extends JobService {
    private static final int JOB_ID = 0x575553;
    private AtomicBoolean cancellation;

    static synchronized void schedule(Context context) {
        boolean connected = SyncEngine.session(context) != null;
        boolean hasTracked = connected && !new PackStore(context).tracked().isEmpty();
        schedule(context, connected, hasTracked);
    }

    static synchronized void schedule(Context context, boolean telegramConnected, boolean hasTracked) {
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (!telegramConnected || !hasTracked) {
            scheduler.cancel(JOB_ID);
        } else if (scheduler.getPendingJob(JOB_ID) == null) {
            JobInfo job = new JobInfo.Builder(JOB_ID, new ComponentName(context, SyncJob.class))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setRequiresBatteryNotLow(true)
                    .setPersisted(true)
                    .setPeriodic(6 * DateUtils.HOUR_IN_MILLIS)
                    .build();
            scheduler.schedule(job);
        }
    }

    @Override public boolean onStartJob(JobParameters parameters) {
        AtomicBoolean stopped = new AtomicBoolean();
        cancellation = stopped;
        Context context = getApplicationContext();
        SyncEngine.QUEUE.execute(() -> {
            try {
                SyncEngine.Session session = SyncEngine.session(context);
                if (session != null) {
                    for (var source : new PackStore(context).tracked()) {
                        if (stopped.get()) break;
                        try {
                            SyncEngine.sync(context, source, session, stopped::get);
                        } catch (IOException error) {
                            // Each source records its own error; other sources can still refresh.
                        }
                    }
                }
            } finally {
                new Handler(Looper.getMainLooper()).post(() -> {
                    if (!stopped.get() && cancellation == stopped) {
                        cancellation = null;
                        jobFinished(parameters, false);
                    }
                });
            }
        });
        return true;
    }

    @Override public boolean onStopJob(JobParameters parameters) {
        if (cancellation != null) {
            cancellation.set(true);
            cancellation = null;
        }
        return true;
    }
}
