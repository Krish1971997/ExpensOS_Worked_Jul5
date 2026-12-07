package com.expenseos.cloud;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Persistent FIFO queue for Storage moves/deletes; WorkManager drains it online. */
public final class StorageQueue {
    private static final String PREFS = "storage_queue";
    private static final String KEY = "ops";
    private static final Object LOCK = new Object();
    private StorageQueue() {}

    public static void move(Context ctx, String from, String to) {
        if (from == null || to == null || from.equals(to)) return;
        synchronized (LOCK) {
            Set<String> ops = read(ctx);
            String reverse = null;
            for (String op : ops) {
                String[] t = op.split("\\|", 4);
                if (t.length == 4 && "M".equals(t[1]) && t[2].equals(to) && t[3].equals(from)) {
                    reverse = op;
                    break;
                }
            }
            if (reverse != null) ops.remove(reverse);
            else ops.add(queueId() + "|M|" + from + "|" + to);
            write(ctx, ops);
        }
        AttachmentSyncWorker.kick(ctx);
    }

    public static void delete(Context ctx, String path) {
        if (path == null || path.isEmpty()) return;
        synchronized (LOCK) {
            Set<String> ops = read(ctx);
            ops.add(queueId() + "|D|" + path);
            write(ctx, ops);
        }
        AttachmentSyncWorker.kick(ctx);
    }

    public static int drain(Context ctx) {
        List<String> ops;
        synchronized (LOCK) { ops = new ArrayList<>(read(ctx)); }
        Collections.sort(ops);
        List<String> done = new ArrayList<>();
        for (String op : ops) {
            String[] t = op.split("\\|", 4);
            if (t.length < 3) { done.add(op); continue; }
            try {
                if ("M".equals(t[1]) && t.length == 4) SupabaseStorage.move(ctx, t[2], t[3]);
                else if ("D".equals(t[1])) SupabaseStorage.delete(ctx, t[2]);
                done.add(op);
            } catch (SupabaseStorage.HttpFail e) {
                Log.w("StorageQueue", "Storage operation failed: " + e.getMessage());
                if (e.code >= 500 || e.code == 408 || e.code == 429) break;
                done.add(op);
            } catch (IOException e) {
                Log.w("StorageQueue", "Storage operation will retry: " + e.getMessage());
                break;
            }
        }
        synchronized (LOCK) {
            Set<String> left = read(ctx);
            left.removeAll(done);
            write(ctx, left);
            return left.size();
        }
    }

    private static String queueId() {
        return String.format(java.util.Locale.ROOT, "%020d",
                System.currentTimeMillis() * 1000L + (System.nanoTime() % 1000L));
    }

    private static Set<String> read(Context ctx) {
        return new HashSet<>(prefs(ctx).getStringSet(KEY, new HashSet<>()));
    }
    private static void write(Context ctx, Set<String> ops) {
        prefs(ctx).edit().putStringSet(KEY, new HashSet<>(ops)).apply();
    }
    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
