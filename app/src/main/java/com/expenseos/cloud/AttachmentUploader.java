package com.expenseos.cloud;

import android.app.Activity;
import android.content.Context;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;

import com.expenseos.dao.ReceiptDao;
import com.expenseos.model.Receipt;

import java.util.ArrayList;
import java.util.List;

/**
 * Encrypts and saves receipts one by one behind a non-cancelable progress dialog.
 *
 * <p>Offline-first: the row is written to the local database (already encrypted), so this never
 * needs a network. The actual upload happens later through {@link AttachmentSyncWorker}, which is
 * kicked once the save finishes.
 */
public final class AttachmentUploader {

    public interface Callback {
        /**
         * Runs on the UI thread. failedIndexes are positions in the list passed to upload().
         */
        void onDone(List<Integer> failedIndexes, String firstError);
    }

    private AttachmentUploader() {
    }

    public static void upload(Activity a, List<Receipt> receipts, Callback cb) {
        int pad = (int) (20 * a.getResources().getDisplayMetrics().density);
        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setPadding(pad, pad, pad, pad);
        TextView tv = new TextView(a);
        tv.setText("Saving attachment…");
        tv.setPadding(pad, 0, 0, 0);
        box.addView(new ProgressBar(a));
        box.addView(tv);
        AlertDialog dlg = new AlertDialog.Builder(a).setView(box).setCancelable(false).create();
        // A local save takes a few ms: show the dialog only if it runs longer, so there is no flash and no dim
        android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
        Runnable showLater = () -> {
            if (!a.isFinishing() && !a.isDestroyed()) dlg.show();
        };
        ui.postDelayed(showLater, 400);

        final Context app = a.getApplicationContext();
        new Thread(() -> {
            ReceiptDao dao = new ReceiptDao(app);
            List<Integer> failed = new ArrayList<>();
            String[] firstError = {null};
            for (int i = 0; i < receipts.size(); i++) {
                final int idx = i;
                a.runOnUiThread(() -> tv.setText("Saving attachment " + (idx + 1) + " / " + receipts.size() + "…"));
                try {
                    dao.insert(receipts.get(idx));
                } catch (Exception e) {
                    failed.add(idx);
                    if (firstError[0] == null) firstError[0] = e.getMessage();
                }
            }
            AttachmentSyncWorker.kick(app);             // upload in the background as soon as a network is available
            a.runOnUiThread(() -> {
                if (a.isDestroyed())
                    return;            // the files are stored already; nothing left to update
                ui.removeCallbacks(showLater);
                try {
                    if (dlg.isShowing()) dlg.dismiss();
                } catch (Exception ignored) {
                }
                cb.onDone(failed, firstError[0]);
            });
        }).start();
    }
}
