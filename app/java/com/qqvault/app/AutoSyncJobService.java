package com.qqvault.app;

import android.app.job.JobParameters;
import android.app.job.JobService;

public final class AutoSyncJobService extends JobService {
    @Override public boolean onStartJob(JobParameters params) {
        Thread t = new Thread(() -> { try { SyncEngine.run(this, true); } finally { jobFinished(params, false); } }, "qqv-job");
        t.setDaemon(true); t.start();
        return true;
    }
    @Override public boolean onStopJob(JobParameters params) { return false; }
}
