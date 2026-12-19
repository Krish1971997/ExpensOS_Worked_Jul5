package com.expenseos.cache;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import com.expenseos.db.LocalDB;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * In-memory + file cache for the widget (and any fast screen):
 * - keyword -> category/sub-category suggestions (keyword_mappings)
 * - past descriptions (distinct transaction notes, newest first)
 * Reads never touch SQLite after the first load; the file is read once per process.
 * Writers (DAOs, sync, restore) keep it current through the on*() / invalidate*() methods.
 */
public final class SuggestionCache {

    private static final String FILE = "suggest_cache_v2.json";   // v1 files may hold an empty notes list
    private static final int MAX_NOTES = 5000;
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static SuggestionCache instance;

    public static synchronized SuggestionCache get(Context ctx) {
        if (instance == null) instance = new SuggestionCache(ctx.getApplicationContext());
        return instance;
    }

    /**
     * What the widget / entry screen needs to show "💡 Category ▸ Sub".
     */
    public static final class KeywordHit {
        public final int mappingId, categoryId, subCategoryId;   // subCategoryId = 0 when none
        public final String keyword, categoryName, subCategoryName;

        KeywordHit(Kw k) {
            mappingId = k.id;
            categoryId = k.catId;
            subCategoryId = k.subId;
            keyword = k.keyword;
            categoryName = k.catName;
            subCategoryName = k.subName;
        }
    }

    private static final class Kw {
        int id, catId, subId, bookId;      // subId / bookId 0 = none / all books
        String keyword, type, catName, subName;
    }

    private static final class Note {
        String text, lower, ts;
        int count;

        Note(String text, String ts, int count) {
            this.text = text;
            this.lower = text.toLowerCase(Locale.ROOT);
            this.ts = ts == null ? "" : ts;
            this.count = count;
        }
    }

    private final Context ctx;
    private final Object lock = new Object();
    private final ScheduledExecutorService io = Executors.newSingleThreadScheduledExecutor();

    private boolean loaded;
    private List<Kw> kws = new ArrayList<>();
    private final Map<String, Note> noteMap = new HashMap<>();
    private List<Note> sorted = new ArrayList<>();
    private boolean orderDirty = true;
    private boolean saveQueued, kwReloadQueued;

    private SuggestionCache(Context ctx) {
        this.ctx = ctx;
    }

    // ── Public read API (fast, no SQLite) ────────────────────────────

    /**
     * Loads the cache in the background, e.g. from the widget's onEnabled/onUpdate.
     */
    public void preload() {
        io.execute(this::ensureLoaded);
    }

    /**
     * App start: show the cache immediately, then refresh from SQLite in the background (self-heal).
     */
    public void warmUp() {
        io.execute(() -> {
            ensureLoaded();
            rebuildAllNow();
        });
    }

    /**
     * Keyword -> category suggestion. Longest matching keyword wins.
     * bookId <= 0 means "any book".
     */
    public KeywordHit suggestKeyword(String note, String type, int bookId) {
        if (note == null) return null;
        String n = note.trim().toLowerCase(Locale.ROOT);
        if (n.length() < 3) return null;
        ensureLoaded();
        synchronized (lock) {
            Kw best = null;
            for (Kw k : kws) {
                if (k.keyword.isEmpty() || !n.contains(k.keyword))
                    continue;   // keyword must be inside the description
                if (type != null && (k.type == null || !k.type.equalsIgnoreCase(type))) continue;
                if (k.bookId > 0 && k.bookId != bookId) continue;   // another book's mapping
                if (best == null
                        || k.keyword.length() > best.keyword.length()
                        || (k.keyword.length() == best.keyword.length() && k.bookId > 0 && best.bookId == 0)) {
                    best = k;
                }
            }
            return best == null ? null : new KeywordHit(best);
        }
    }

    /**
     * Past descriptions containing the query: prefix matches first, newest first.
     */
    public List<String> suggestNotes(String query, int limit) {
        List<String> out = new ArrayList<>();
        if (query == null || query.trim().isEmpty() || limit <= 0) return out;
        String q = query.trim().toLowerCase(Locale.ROOT);
        ensureLoaded();
        synchronized (lock) {
            ensureSortedLocked();
            for (Note n : sorted) {
                if (n.lower.startsWith(q) && !n.lower.equals(q)) {
                    out.add(n.text);
                    if (out.size() >= limit) return out;
                }
            }
            for (Note n : sorted) {
                if (!n.lower.startsWith(q) && n.lower.contains(q)) {
                    out.add(n.text);
                    if (out.size() >= limit) return out;
                }
            }
        }
        return out;
    }

    // ── Write hooks (call these when data changes) ───────────────────

    public void onNoteAdded(String note, LocalDateTime when) {
        String t = clean(note);
        if (t == null) return;
        ensureLoaded();
        synchronized (lock) {
            addNoteLocked(t, when == null ? now() : when.format(TS));
        }
        scheduleSave();
    }

    public void onNoteRemoved(String note) {
        String t = clean(note);
        if (t == null) return;
        ensureLoaded();
        synchronized (lock) {
            removeNoteLocked(t);
        }
        scheduleSave();
    }

    public void onNoteChanged(String oldNote, String newNote, LocalDateTime when) {
        String o = clean(oldNote), n = clean(newNote);
        if (o == null && n == null) return;
        ensureLoaded();
        synchronized (lock) {
            if (o != null && (!o.equals(n))) removeNoteLocked(o);
            if (n != null && (o == null || !o.equals(n)))
                addNoteLocked(n, when == null ? now() : when.format(TS));
        }
        scheduleSave();
    }

    /**
     * Keyword mapping or category / sub-category name changed: reload keywords (debounced).
     */
    public void invalidateKeywords() {
        synchronized (lock) {
            if (kwReloadQueued) return;
            kwReloadQueued = true;
        }
        io.schedule(() -> {
            synchronized (lock) {
                kwReloadQueued = false;
            }
            try {
                ensureLoaded();                // never mark the cache loaded while notes are still empty
                List<Kw> fresh = queryKeywords();
                synchronized (lock) {
                    kws = fresh;
                }
                scheduleSave();
                MasterCache.get(ctx).reloadNow();   // books / categories / payment types too
            } catch (Exception ignored) {
            }
        }, 400, TimeUnit.MILLISECONDS);
    }

    /**
     * Anything bulk changed (sync pull, restore, import): rebuild both parts from SQLite.
     */
    public void rebuildAllAsync() {
        io.schedule(this::rebuildAllNow, 400, TimeUnit.MILLISECONDS);
    }

    /**
     * Called from RecycleBinDao.put() for every delete.
     */
    public void onRecordRemoved(String table) {
        if ("keyword_mappings".equals(table) || "categories".equals(table) || "sub_categories".equals(table)
                || "cash_books".equals(table) || "payment_types".equals(table)
                || "column_definitions".equals(table)) {
            invalidateKeywords();
        }
    }

    // ── Internals ────────────────────────────────────────────────────

    private static String now() {
        return LocalDateTime.now().format(TS);
    }

    private static String clean(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    private void ensureLoaded() {
        synchronized (lock) {
            if (loaded) return;
            if (!readFileLocked()) {
                try {            // first run / corrupt file only
                    kws = queryKeywords();
                    replaceNotesLocked(queryNotes());
                    scheduleSave();
                } catch (Exception e) {
                    android.util.Log.e("SuggestionCache", "first load failed", e);
                }
            } else if (noteMap.isEmpty()) {
                io.execute(this::rebuildAllNow);     // a file without any notes can't be right: refresh in background
            }
            loaded = true;
        }
    }

    private void rebuildAllNow() {
        try {
            MasterCache.get(ctx).reloadNow();
            List<Kw> k = queryKeywords();
            Map<String, Note> n = queryNotes();
            synchronized (lock) {
                kws = k;
                replaceNotesLocked(n);
                loaded = true;
            }
            scheduleSave();
        } catch (Exception e) {
            android.util.Log.e("SuggestionCache", "rebuild failed", e);
        }
    }

    private void replaceNotesLocked(Map<String, Note> fresh) {
        noteMap.clear();
        noteMap.putAll(fresh);
        orderDirty = true;
    }

    private void addNoteLocked(String text, String ts) {
        String key = text.toLowerCase(Locale.ROOT);
        Note n = noteMap.get(key);
        if (n == null) {
            noteMap.put(key, new Note(text, ts, 1));
        } else {
            n.count++;
            if (ts.compareTo(n.ts) > 0) {
                n.ts = ts;
                n.text = text;
            }
        }
        orderDirty = true;
    }

    private void removeNoteLocked(String text) {
        String key = text.toLowerCase(Locale.ROOT);
        Note n = noteMap.get(key);
        if (n == null) return;
        if (--n.count <= 0) noteMap.remove(key);
        orderDirty = true;
    }

    private void ensureSortedLocked() {
        if (!orderDirty) return;
        sorted = new ArrayList<>(noteMap.values());
        Collections.sort(sorted, (a, b) -> b.ts.compareTo(a.ts));
        orderDirty = false;
    }

    // ── SQLite (only for rebuilds) ───────────────────────────────────

    private List<Kw> queryKeywords() {
        SQLiteDatabase db = LocalDB.getInstance(ctx).getWritableDatabase();
        List<Kw> out = new ArrayList<>();
        String sql = "SELECT k.id, k.keyword, k.type, IFNULL(k.category_id,0), IFNULL(c.name,''), "
                + "IFNULL(k.sub_category_id,0), IFNULL(s.name,''), IFNULL(k.book_id,0) "
                + "FROM keyword_mappings k "
                + "JOIN categories c ON c.id = k.category_id "
                + "LEFT JOIN sub_categories s ON s.id = k.sub_category_id";
        try (Cursor c = db.rawQuery(sql, null)) {
            while (c.moveToNext()) {
                Kw k = new Kw();
                k.id = c.getInt(0);
                // same as KeywordMappingDao.suggest(): lower-case only, blank keywords are ignored
                String raw = c.isNull(1) ? "" : c.getString(1);
                k.keyword = raw.trim().isEmpty() ? "" : raw.toLowerCase(Locale.ROOT);
                k.type = c.getString(2);
                k.catId = c.getInt(3);
                k.catName = c.getString(4);
                k.subId = c.getInt(5);
                k.subName = c.getString(6);
                k.bookId = c.getInt(7);
                if (!k.keyword.isEmpty()) out.add(k);
            }
        }
        return out;
    }

    private Map<String, Note> queryNotes() {
        SQLiteDatabase db = LocalDB.getInstance(ctx).getWritableDatabase();
        Map<String, Note> out = new HashMap<>();
        String sql = "SELECT note, MAX(txn_datetime), COUNT(*) FROM transactions "
                + "WHERE note IS NOT NULL AND TRIM(note) <> '' "
                + "GROUP BY LOWER(TRIM(note)) ORDER BY MAX(txn_datetime) DESC LIMIT " + MAX_NOTES;
        try (Cursor c = db.rawQuery(sql, null)) {
            while (c.moveToNext()) {
                String text = c.getString(0).trim();
                out.put(text.toLowerCase(Locale.ROOT), new Note(text, c.getString(1), c.getInt(2)));
            }
        }
        return out;
    }

    // ── File persistence (atomic write, debounced) ───────────────────

    private void scheduleSave() {
        synchronized (lock) {
            if (saveQueued) return;
            saveQueued = true;
        }
        io.schedule(() -> {
            String json;
            synchronized (lock) {
                saveQueued = false;
                json = toJsonLocked();
            }
            writeFile(json);
        }, 300, TimeUnit.MILLISECONDS);
    }

    private String toJsonLocked() {
        try {
            JSONArray ka = new JSONArray();
            for (Kw k : kws) {
                ka.put(new JSONArray().put(k.id).put(k.keyword).put(k.type == null ? "" : k.type)
                        .put(k.catId).put(k.catName).put(k.subId).put(k.subName).put(k.bookId));
            }
            ensureSortedLocked();
            JSONArray na = new JSONArray();
            int max = Math.min(sorted.size(), MAX_NOTES);
            for (int i = 0; i < max; i++) {
                Note n = sorted.get(i);
                na.put(new JSONArray().put(n.text).put(n.ts).put(n.count));
            }
            return new JSONObject().put("v", 1).put("kw", ka).put("notes", na).toString();
        } catch (Exception e) {
            return null;
        }
    }

    private void writeFile(String json) {
        if (json == null) return;
        File tmp = new File(ctx.getFilesDir(), FILE + ".tmp");
        File dst = new File(ctx.getFilesDir(), FILE);
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(json.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        } catch (Exception e) {
            return;
        }
        if (!tmp.renameTo(dst)) {
            dst.delete();
            tmp.renameTo(dst);
        }
    }

    private boolean readFileLocked() {
        File f = new File(ctx.getFilesDir(), FILE);
        if (!f.exists()) return false;
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream((int) f.length());
            byte[] b = new byte[16 * 1024];
            int r;
            while ((r = in.read(b)) > 0) buf.write(b, 0, r);
            JSONObject root = new JSONObject(buf.toString(StandardCharsets.UTF_8));
            if (root.optInt("v") != 1) return false;

            List<Kw> ks = new ArrayList<>();
            JSONArray ka = root.getJSONArray("kw");
            for (int i = 0; i < ka.length(); i++) {
                JSONArray a = ka.getJSONArray(i);
                Kw k = new Kw();
                k.id = a.getInt(0);
                k.keyword = a.getString(1);
                k.type = a.getString(2);
                k.catId = a.getInt(3);
                k.catName = a.getString(4);
                k.subId = a.getInt(5);
                k.subName = a.getString(6);
                k.bookId = a.getInt(7);
                ks.add(k);
            }
            Map<String, Note> nm = new HashMap<>();
            JSONArray na = root.getJSONArray("notes");
            for (int i = 0; i < na.length(); i++) {
                JSONArray a = na.getJSONArray(i);
                Note n = new Note(a.getString(0), a.getString(1), a.getInt(2));
                nm.put(n.lower, n);
            }
            kws = ks;
            replaceNotesLocked(nm);
            return true;
        } catch (Exception corrupt) {
            return false;
        }
    }

    /**
     * Call after a cash book, category, sub-category, payment type or keyword is added / renamed.
     */
    public void onMastersChanged() {
        invalidateKeywords();
    }
}