package com.expenseos.recharge;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import com.expenseos.db.LocalDB;
import com.expenseos.util.AppConfig;
import com.expenseos.util.ConsoleLogger;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Local mirror of the Supabase "recharge_plans" table.
 * The table is read-only on the phone: every sync replaces it completely.
 */
public class RechargePlansRepo {

    // Supabase URL and anon key come from AppConfig (the anon key is safe in the app
    // because RLS on recharge_plans allows SELECT only)
    private static final String PREFS = "recharge_plans";
    private static final String KEY_LAST_SYNC = "last_sync";

    public static class Plan {
        public long id;
        public String operator;
        public int price;
        public int validityDays;
        public String dataInfo;
        public String benefits;
        public String category;
    }

    public static class SyncResult {
        public boolean ok;
        public String message;
        public int rows;
    }

    private static final ConsoleLogger log = ConsoleLogger.get();

    // ── Sync (called by SchedulerWorker and by the refresh button) ──────────
    // Must run on a background thread.
    public static SyncResult syncFromSupabase(Context ctx) {
        SyncResult res = new SyncResult();
        try {
            AppConfig cfg = AppConfig.get(ctx);
            String baseUrl = cfg.getSupabaseUrl();
            String anonKey = cfg.getSupabaseAnonKey();
            if (baseUrl.isEmpty() || anonKey.isEmpty()) {
                res.ok = false;
                res.message = "Supabase URL / anon key is not configured";
                return res;
            }

            String url = baseUrl + "/rest/v1/recharge_plans"
                    + "?select=id,operator,price,validity_days,data_info,benefits,category,updated_at"
                    + "&order=operator.asc,price.asc&limit=1000";
            JSONArray arr = new JSONArray(httpGet(url, anonKey));

            // Safety: never wipe local data because of an empty server response
            if (arr.length() == 0) {
                res.ok = false;
                res.message = "Server returned 0 plans; kept existing local data";
                return res;
            }

            SQLiteDatabase db = LocalDB.getInstance(ctx).getWritableDatabase();
            db.beginTransaction();
            try {
                db.delete("recharge_plans", null, null);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    ContentValues cv = new ContentValues();
                    cv.put("id", o.getLong("id"));
                    cv.put("operator", o.getString("operator"));
                    cv.put("price", o.getInt("price"));
                    cv.put("validity_days", o.isNull("validity_days") ? 0 : o.getInt("validity_days"));
                    cv.put("data_info", o.isNull("data_info") ? null : o.getString("data_info"));
                    cv.put("benefits", o.isNull("benefits") ? null : o.getString("benefits"));
                    cv.put("category", o.isNull("category") ? null : o.getString("category"));
                    cv.put("updated_at", o.isNull("updated_at") ? null : o.getString("updated_at"));
                    db.insertOrThrow("recharge_plans", null, cv);
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }

            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putLong(KEY_LAST_SYNC, System.currentTimeMillis()).apply();
            res.ok = true;
            res.rows = arr.length();
            res.message = "Synced " + arr.length() + " recharge plans";
        } catch (Exception e) {
            log.error("Recharge plans sync failed: " + e.getMessage());
            res.ok = false;
            res.message = "Recharge plans sync failed: " + e.getMessage();
        }
        return res;
    }

    // ── Local reads ─────────────────────────────────────────────────────────
    // operator == null -> all operators
    public static List<Plan> getPlans(Context ctx, String operator) {
        List<Plan> out = new ArrayList<>();
        SQLiteDatabase db = LocalDB.getInstance(ctx).getReadableDatabase();
        String sql = "SELECT id, operator, price, validity_days, data_info, benefits, category "
                + "FROM recharge_plans "
                + (operator == null ? "" : "WHERE operator = ? ")
                + "ORDER BY operator, price";
        try (Cursor c = db.rawQuery(sql, operator == null ? null : new String[]{operator})) {
            while (c.moveToNext()) {
                Plan p = new Plan();
                p.id = c.getLong(0);
                p.operator = c.getString(1);
                p.price = c.getInt(2);
                p.validityDays = c.getInt(3);
                p.dataInfo = c.getString(4);
                p.benefits = c.getString(5);
                p.category = c.getString(6);
                out.add(p);
            }
        }
        return out;
    }

    public static long getLastSyncMillis(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_LAST_SYNC, 0);
    }

    // ── HTTP ────────────────────────────────────────────────────────────────
    private static String httpGet(String urlStr, String anonKey) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
        try {
            c.setConnectTimeout(15_000);
            c.setReadTimeout(20_000);
            c.setRequestProperty("apikey", anonKey);
            c.setRequestProperty("Authorization", "Bearer " + anonKey);
            c.setRequestProperty("Accept", "application/json");

            int code = c.getResponseCode();
            InputStream in = (code >= 200 && code < 300) ? c.getInputStream() : c.getErrorStream();
            StringBuilder sb = new StringBuilder();
            if (in != null) {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line);
                }
            }
            if (code < 200 || code >= 300) throw new Exception("HTTP " + code + " " + sb);
            return sb.toString();
        } finally {
            c.disconnect();
        }
    }
}