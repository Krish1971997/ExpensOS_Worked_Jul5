package com.expenseos.cloud;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import com.expenseos.dao.ReceiptDao;
import com.expenseos.dao.RecycleBinDao;
import com.expenseos.util.AppConfig;

import java.util.concurrent.TimeUnit;

/**
 * Uploads attachments that were saved locally while offline. Runs only when a network is available.
 */
public class AttachmentSyncWorker extends Worker {

    public AttachmentSyncWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        Context ctx = getApplicationContext();
        // Retrying cannot fix a missing configuration; the work is kicked again after the next save / app start
        if (!AppConfig.get(ctx).isSupabaseConfigured()) return Result.success();
        try {
            ReceiptDao dao = new ReceiptDao(ctx);
            dao.migrateLocalBlobsToCloud();
            RecycleBinDao binDao = new RecycleBinDao(ctx);
            binDao.migrateAttachmentsToCloud();
            int queued = StorageQueue.drain(ctx);
            // Retry local uploads, legacy bin blobs and queued moves/deletes.
            return (dao.countPendingLocalBlobs() > 0 || binDao.countPendingAttachmentMigrations() > 0 || queued > 0)
                    ? Result.retry() : Result.success();
        } catch (Exception e) {
            return Result.retry();
        }
    }

    /**
     * Schedules a sync as soon as the phone is online. Safe to call often: duplicate requests are ignored.
     */
    public static void kick(Context ctx) {
        Constraints net = new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build();
        OneTimeWorkRequest req = new OneTimeWorkRequest.Builder(AttachmentSyncWorker.class)
                .setConstraints(net)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build();
        WorkManager.getInstance(ctx.getApplicationContext())
                .enqueueUniqueWork("attachment-sync", ExistingWorkPolicy.KEEP, req);
    }
}
