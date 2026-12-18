package com.expenseos.cache;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Build;

import com.expenseos.dao.CashBookDao;
import com.expenseos.dao.CategoryDao;
import com.expenseos.dao.ColumnDefinitionDao;
import com.expenseos.db.LocalDB;
import com.expenseos.model.CashBook;
import com.expenseos.model.Category;
import com.expenseos.model.ColumnDefinition;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Read-mostly copy of the master data the quick-add popup needs: cash books, payment types,
 * categories (per type + book) and sub-categories. Reads never touch SQLite after the first load.
 * Refreshed by SuggestionCache.onMastersChanged() / rebuildAllAsync().
 */
public final class MasterCache {

    private static final String FILE = "master_cache_v2.json";
    private static final String[] TYPES = {"EXPENSE", "INCOME"};
    private static MasterCache instance;

    public static synchronized MasterCache get(Context ctx) {
        if (instance == null) instance = new MasterCache(ctx.getApplicationContext());
        return instance;
    }

    public record Book(int id, String name) {
    }

    public record Cat(int id, String name) {
    }

    public record Sub(int id, String name) {
    }

    public record Field(String key, String name) {
    }

    private static final class Snap {
        final List<Book> books = new ArrayList<>();
        final List<String> pays = new ArrayList<>();
        String defPay;
        final Map<String, List<Cat>> cats = new HashMap<>();   // key: "EXPENSE|<bookId>"
        final Map<Integer, List<Sub>> subs = new HashMap<>();  // key: category id
        final Map<String, List<Field>> fields = new HashMap<>();   // key: "EXPENSE" / "INCOME"
    }

    private final Context ctx;
    private final Object lock = new Object();
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private volatile Snap snap;

    private MasterCache(Context ctx) {
        this.ctx = ctx;
    }

    // ── Read API ─────────────────────────────────────────────────────
    public void preload() {
        io.execute(this::snap);
    }

    public List<Book> books() {
        return snap().books;
    }

    public List<String> paymentTypes() {
        return new ArrayList<>(snap().pays);
    }

    public String defaultPaymentType() {
        return snap().defPay;
    }

    public List<Cat> categories(String type, int bookId) {
        List<Cat> l = snap().cats.get(type + "|" + bookId);
        return l == null ? Collections.emptyList() : l;
    }

    public List<Sub> subs(int categoryId) {
        List<Sub> l = snap().subs.get(categoryId);
        return l == null ? Collections.emptyList() : l;
    }

    public List<Field> customFields(String type) {
        List<Field> l = snap().fields.get(type);
        return l == null ? Collections.emptyList() : l;
    }

    /**
     * Re-reads everything from SQLite and rewrites the file. Call from a background thread.
     */
    public void reloadNow() {
        Snap s = build();
        if (s == null) return;           // keep the previous good snapshot
        synchronized (lock) {
            snap = s;
            writeFile(s);
        }
    }


    /**
     * Main page order = most recently used book first. Call after a transaction is saved in that book.
     */
    public void onBookUsed(int bookId) {
        snap();   // make sure the cache is loaded
        io.execute(() -> {
            synchronized (lock) {
                Snap cur = snap;
                if (cur == null) return;
                int idx = -1;
                for (int i = 0; i < cur.books.size(); i++) {
                    if (cur.books.get(i).id() == bookId) {
                        idx = i;
                        break;
                    }
                }
                if (idx <= 0) return;                        // unknown, or already first
                Snap n = new Snap();
                n.books.add(cur.books.get(idx));
                for (int i = 0; i < cur.books.size(); i++)
                    if (i != idx) n.books.add(cur.books.get(i));
                n.pays.addAll(cur.pays);
                n.defPay = cur.defPay;
                n.cats.putAll(cur.cats);
                n.subs.putAll(cur.subs);
                n.fields.putAll(cur.fields);
                snap = n;
                writeFile(n);
            }
        });
    }

    // ── Internals ────────────────────────────────────────────────────
    private Snap snap() {
        Snap s = snap;
        if (s != null) return s;
        synchronized (lock) {
            if (snap == null) {
                Snap r = readFile();
                if (r == null) {            // first run / corrupt file only
                    r = build();
                    if (r == null)
                        return new Snap();     // build failed: serve empty now, retry on the next call
                    writeFile(r);
                }
                snap = r;
            }
            return snap;
        }
    }

    private Snap build() {
        Snap s = new Snap();
        try {
            CategoryDao cd = new CategoryDao(ctx);
            for (CashBook b : new CashBookDao(ctx).findAll()) {
                s.books.add(new Book(b.getId(), b.getName()));
                for (String type : TYPES) {
                    List<Cat> list = new ArrayList<>();
                    for (Category c : cd.findByType(type, b.getId()))
                        list.add(new Cat(c.getId(), c.getName()));
                    s.cats.put(type + "|" + b.getId(), list);
                }
            }
            SQLiteDatabase db = LocalDB.getInstance(ctx).getReadableDatabase();
            try (Cursor c = db.rawQuery("SELECT category_id, id, name FROM sub_categories ORDER BY name", null)) {
                while (c.moveToNext()) {
                    s.subs.computeIfAbsent(c.getInt(0), k -> new ArrayList<>())
                            .add(new Sub(c.getInt(1), c.getString(2)));
                }
            }
            try (Cursor c = db.rawQuery("SELECT name, is_default FROM payment_types ORDER BY name", null)) {
                while (c.moveToNext()) {
                    s.pays.add(c.getString(0));
                    if (c.getInt(1) == 1 && s.defPay == null) s.defPay = c.getString(0);
                }
            }
            ColumnDefinitionDao cdd = new ColumnDefinitionDao(ctx);
            for (String type : TYPES) {
                List<Field> list = new ArrayList<>();
                for (ColumnDefinition cddd : cdd.findByType(type))
                    list.add(new Field(cddd.getColKey(), cddd.getColName()));
                s.fields.put(type, list);
            }
        } catch (Exception e) {
            android.util.Log.e("MasterCache", "build failed", e);
            return null;                 // never cache or persist a half-built snapshot
        }
        return s;
    }

    private void writeFile(Snap s) {
        try {
            JSONObject root = new JSONObject().put("v", 1);
            JSONArray ba = new JSONArray();
            for (Book b : s.books) ba.put(new JSONArray().put(b.id()).put(b.name()));
            root.put("books", ba);
            root.put("pays", new JSONArray(s.pays));
            root.put("def", s.defPay == null ? "" : s.defPay);
            JSONObject co = new JSONObject();
            for (Map.Entry<String, List<Cat>> e : s.cats.entrySet()) {
                JSONArray a = new JSONArray();
                for (Cat c : e.getValue()) a.put(new JSONArray().put(c.id()).put(c.name()));
                co.put(e.getKey(), a);
            }
            root.put("cats", co);
            JSONObject so = new JSONObject();
            for (Map.Entry<Integer, List<Sub>> e : s.subs.entrySet()) {
                JSONArray a = new JSONArray();
                for (Sub x : e.getValue()) a.put(new JSONArray().put(x.id()).put(x.name()));
                so.put(String.valueOf(e.getKey()), a);
            }
            root.put("subs", so);
            JSONObject fo = new JSONObject();
            for (Map.Entry<String, List<Field>> e : s.fields.entrySet()) {
                JSONArray a = new JSONArray();
                for (Field f : e.getValue()) a.put(new JSONArray().put(f.key()).put(f.name()));
                fo.put(e.getKey(), a);
            }
            root.put("fields", fo);

            File tmp = new File(ctx.getFilesDir(), FILE + ".tmp");
            File dst = new File(ctx.getFilesDir(), FILE);
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(root.toString().getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            if (!tmp.renameTo(dst)) {
                dst.delete();
                tmp.renameTo(dst);
            }
        } catch (Exception ignored) {
        }
    }

    private Snap readFile() {
        File f = new File(ctx.getFilesDir(), FILE);
        if (!f.exists()) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream((int) f.length());
            byte[] b = new byte[16 * 1024];
            int r;
            while ((r = in.read(b)) > 0) buf.write(b, 0, r);
            JSONObject root = null;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                root = new JSONObject(buf.toString(StandardCharsets.UTF_8));
            }
            if (root.optInt("v") != 1) return null;

            Snap s = new Snap();
            JSONArray ba = root.getJSONArray("books");
            for (int i = 0; i < ba.length(); i++) {
                JSONArray a = ba.getJSONArray(i);
                s.books.add(new Book(a.getInt(0), a.getString(1)));
            }
            JSONArray pa = root.getJSONArray("pays");
            for (int i = 0; i < pa.length(); i++) s.pays.add(pa.getString(i));
            String def = root.optString("def", "");
            s.defPay = def.isEmpty() ? null : def;

            JSONObject co = root.getJSONObject("cats");
            for (Iterator<String> it = co.keys(); it.hasNext(); ) {
                String key = it.next();
                JSONArray arr = co.getJSONArray(key);
                List<Cat> list = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) {
                    JSONArray a = arr.getJSONArray(i);
                    list.add(new Cat(a.getInt(0), a.getString(1)));
                }
                s.cats.put(key, list);
            }
            JSONObject so = root.getJSONObject("subs");
            for (Iterator<String> it = so.keys(); it.hasNext(); ) {
                String key = it.next();
                JSONArray arr = so.getJSONArray(key);
                List<Sub> list = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) {
                    JSONArray a = arr.getJSONArray(i);
                    list.add(new Sub(a.getInt(0), a.getString(1)));
                }
                s.subs.put(Integer.parseInt(key), list);
            }
            JSONObject fo = root.optJSONObject("fields");
            if (fo == null) return null;              // file from an older build -> rebuild once
            for (Iterator<String> it = fo.keys(); it.hasNext(); ) {
                String key = it.next();
                JSONArray arr = fo.getJSONArray(key);
                List<Field> list = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) {
                    JSONArray a = arr.getJSONArray(i);
                    list.add(new Field(a.getString(0), a.getString(1)));
                }
                s.fields.put(key, list);
            }
            return s;
        } catch (Exception corrupt) {
            return null;
        }
    }
}