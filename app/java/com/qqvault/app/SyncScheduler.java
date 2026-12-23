package com.qqvault.app;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import org.json.JSONObject;

final class SyncScheduler {
    static final int JOB_ID = 9101;
    static void apply(Context ctx, JSONObject settings) {
        if (settings == null) return;
        JobScheduler js = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js == null) return;
        if (!settings.optBoolean("autoSync", false)) { js.cancel(JOB_ID); return; }
        int min = Math.max(15, settings.optInt("autoSyncIntervalMin", 30));
        long interval = min * 60_000L;
        JobInfo job = new JobInfo.Builder(JOB_ID, new ComponentName(ctx, AutoSyncJobService.class))
                .setPeriodic(interval)
                .setPersisted(true)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .build();
        try { js.schedule(job); } catch (Exception ignored) {}
    }
    static void atBoot(Context ctx) { apply(ctx, SyncEngine.readJson(SyncEngine.settingsFile(ctx))); }
}
