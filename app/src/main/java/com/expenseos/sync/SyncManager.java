package com.expenseos.sync;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.CursorWindow;
import android.database.sqlite.SQLiteCursor;
import android.database.sqlite.SQLiteDatabase;

import com.expenseos.cache.SuggestionCache;
import com.expenseos.dao.LocalDatabase;
import com.expenseos.util.ConsoleLogger;
import com.expenseos.util.DBConnection;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Types;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Central sync engine — mirrors the web app's NeonSyncService.sync():
 * push/pull EVERY table (not just transactions), filtered by updated_at
 * when a fromDate is supplied (used by the scheduler's incremental sync),
 * or unfiltered (full sync) when fromDate is null (manual "Sync" button).
 * <p>
 * IMPORTANT: confirm the Postgres enum type name below matches your DB
 * (`SELECT typname FROM pg_type WHERE typcategory='E';`). NeonSyncService.java
 * casts as `txn_type` — that's what ENUM_CAST is set to. If your DB actually
 * uses `transaction_type`, change the constant below (one place).
 */
public class SyncManager {

    private static final String ENUM_CAST = "txn_type"; // <-- confirm against your DB, see note above

    public interface SyncCallback {
        default void onProgress(String message) {
        }

        void onComplete(boolean success, String summary);
    }

    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static SyncManager instance;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final android.os.Handler mainHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final ConsoleLogger log = ConsoleLogger.get();

    public static SyncManager get() {
        if (instance == null) instance = new SyncManager();
        return instance;
    }

    // ════════════════════════════════════════════════════════════════════
    // PUSH (local → cloud)
    // ════════════════════════════════════════════════════════════════════

    /**
     * Full push — every row in every table, no date filter. Used by the manual Sync button.
     */
    public void syncToCloud(Context ctx, SyncCallback cb) {
        syncToCloud(ctx, null, cb);
    }

    /**
     * Incremental push — only rows with updated_at >= fromDate. Used by the scheduler.
     */
    public void syncToCloud(Context ctx, LocalDateTime fromDate, SyncCallback cb) {
        executor.execute(() -> {
            log.info("═══ PUSH TO CLOUD STARTED " + (fromDate != null ? "(since " + fromDate + ")" : "(full)") + " ═══");
            DBConnection.getInstance().configureFromAppConfig(ctx);
            SQLiteDatabase local = LocalDatabase.get(ctx).getWritableDatabase();
            String fromStr = fromDate != null ? fromDate.format(TS_FMT) : null;

            int totalRows = 0;
            try (ConnLease lease = new ConnLease(ctx)) {
                Connection remote = lease.conn;
                ensureRemoteSchema(remote);         // while still autocommit, so a later rollback can't undo it
                prepareCloudKey(ctx, remote);        // sets up / verifies the passbook encryption key
                remote.setAutoCommit(false);
                try {
                    backfillTombstones(local);
                    // Parent tables first (FK order), then children.
                    log.info("Starting cash_books push...");
                    totalRows += pushCashBooks(local, remote, fromStr);
                    log.info("Finished cash_books push...");

                    log.info("Starting categories push...");
                    totalRows += pushCategories(local, remote, fromStr);

                    log.info("Starting sub_categories push...");
                    totalRows += pushSubCategories(local, remote, fromStr);

                    log.info("Starting column_definitions push...");
                    totalRows += pushColumnDefinitions(local, remote, fromStr);

                    log.info("Starting transactions push...");
                    totalRows += pushTransactions(local, remote, fromStr);

                    log.info("Starting transaction_custom_values push...");
                    totalRows += pushTransactionCustomValues(local, remote, fromStr);

                    log.info("Starting transaction_audit_log push...");
                    totalRows += pushTransactionAuditLog(local, remote, fromStr);

                    log.info("Starting transaction_receipt push...");
                    totalRows += pushTransactionReceipts(local, remote, fromStr);

                    log.info("Starting backup_history push...");
                    totalRows += pushBackupHistory(local, remote, fromStr);

                    log.info("Starting budgets push...");
                    totalRows += pushBudgets(local, remote, fromStr);

                    log.info("Starting budget_categories push...");
                    totalRows += pushBudgetCategories(local, remote, fromStr);

                    log.info("Starting schedulers push...");
                    totalRows += pushSchedulers(local, remote, fromStr);

                    log.info("Starting scheduler_log push...");
                    totalRows += pushSchedulerLog(local, remote, fromStr);

                    log.info("Starting payment_types push...");
                    totalRows += pushPaymentTypes(local, remote, fromStr);

                    log.info("Starting keyword_mappings push...");
                    totalRows += pushKeywordMappings(local, remote, fromStr);

                    log.info("Starting events push...");
                    totalRows += pushEvents(local, remote, fromStr);

                    log.info("Starting reminders push...");
                    totalRows += pushReminders(local, remote, fromStr);

                    log.info("Starting event_reminders push...");
                    totalRows += pushEventReminders(local, remote, fromStr);

                    log.info("Starting tasks push...");
                    totalRows += pushTasks(local, remote, fromStr);

                    log.info("Starting task_events push...");
                    totalRows += pushTaskEvents(local, remote, fromStr);

                    log.info("Starting task_alarms push...");
                    totalRows += pushTaskAlarms(local, remote, fromStr);

                    log.info("Starting budget_allocation_template push...");
                    totalRows += pushBudgetAllocationTemplate(local, remote, fromStr);

                    log.info("Starting recycle_bin push...");
                    totalRows += pushRecycleBin(local, remote, fromStr);

                    log.info("Starting deleted_records push...");
                    totalRows += pushDeletedRecords(local, remote, fromStr);
                    totalRows += applyTombstonesRemote(local, remote, fromStr);

                    totalRows += optional(remote, "settlement_links", () -> pushSettlementLinks(local, remote));
                    totalRows += optional(remote, "passbook_entries", () -> pushPassbookEntries(local, remote));
                    totalRows += optional(remote, "ai_chat_messages", () -> pushAiChatMessages(local, remote));
                    totalRows += optional(remote, "import_log", () -> pushImportLog(local, remote));
                    totalRows += optional(remote, "card_mappings", () -> pushCardMappings(local, remote));

                    remote.commit();
                    String summary = "Pushed " + totalRows + " rows across all tables";
                    log.success("═══ PUSH DONE — " + summary + " ═══");
                    post(cb, summary, true, summary);
                } catch (Exception ex) {
                    remote.rollback();
                    log.error("Push failed, rolled back: " + ex.getMessage());
                    post(cb, "Push failed", false, ex.getMessage());
                }
            } catch (Exception e) {
                log.error("Push connection failed: " + e.getMessage());
                post(cb, "Push failed", false, e.getMessage());
            }
        });
    }

    // ════════════════════════════════════════════════════════════════════
    // PULL (cloud → local)
    // ════════════════════════════════════════════════════════════════════

    /**
     * Full pull — every row in every table, no date filter. Used by the manual Sync button.
     */
    public void fetchFromCloud(Context ctx, SyncCallback cb) {
        fetchFromCloud(ctx, null, cb);
    }

    /**
     * Incremental pull — only rows with updated_at >= fromDate. Used by the scheduler.
     */
    public void fetchFromCloud(Context ctx, LocalDateTime fromDate, SyncCallback cb) {
        executor.execute(() -> {
            log.info("═══ PULL FROM CLOUD STARTED " + (fromDate != null ? "(since " + fromDate + ")" : "(full)") + " ═══");
            DBConnection.getInstance().configureFromAppConfig(ctx);
            SQLiteDatabase local = LocalDatabase.get(ctx).getWritableDatabase();
            String fromStr = fromDate != null ? fromDate.format(TS_FMT) : null;

            log.info("Fetched date From : " + fromStr);
            int totalRows = 0;
            try (ConnLease lease = new ConnLease(ctx)) {
                Connection remote = lease.conn;
                ensureRemoteSchema(remote);
                prepareCloudKey(ctx, remote);
                backfillTombstones(local);
                totalRows += pullCashBooks(remote, local, fromStr);
                totalRows += pullCategories(remote, local, fromStr);
                totalRows += pullSubCategories(remote, local, fromStr);
                totalRows += pullColumnDefinitions(remote, local, fromStr);
                totalRows += pullTransactions(remote, local, fromStr);
                totalRows += pullTransactionCustomValues(remote, local, fromStr);
                totalRows += pullTransactionAuditLog(remote, local, fromStr);
                totalRows += pullTransactionReceipts(remote, local, fromStr);
                totalRows += pullBackupHistory(remote, local, fromStr);
                totalRows += pullBudgets(remote, local, fromStr);
                totalRows += pullBudgetCategories(remote, local, fromStr);
                totalRows += pullSchedulers(remote, local, fromStr);
                totalRows += pullSchedulerLog(remote, local, fromStr);

                totalRows += pullPaymentTypes(remote, local, fromStr);
                totalRows += pullKeywordMappings(remote, local, fromStr);
                totalRows += pullEvents(remote, local, fromStr);
                totalRows += pullReminders(remote, local, fromStr);
                totalRows += pullEventReminders(remote, local, fromStr);
                totalRows += pullTasks(remote, local, fromStr);
                totalRows += pullTaskEvents(remote, local, fromStr);
                totalRows += pullTaskAlarms(remote, local, fromStr);
                totalRows += pullBudgetAllocationTemplate(remote, local, fromStr);
                totalRows += pullRecycleBin(remote, local, fromStr);
                totalRows += pullDeletedRecords(remote, local, fromStr);
                totalRows += applyTombstonesLocal(local);

                try {
                    totalRows += pullSettlementLinks(remote, local);
                } catch (Exception e) {
                    log.warn("pullSettlementLinks skipped/failed: " + e.getMessage());
                }

                try {
                    totalRows += pullPassbookEntries(remote, local);
                } catch (Exception e) {
                    log.warn("pullPassbookEntries skipped/failed: " + e.getMessage());
                }

                try {
                    totalRows += pullAiChatMessages(remote, local);
                } catch (Exception e) {
                    log.warn("pullAiChatMessages skipped/failed: " + e.getMessage());
                }

                try {
                    totalRows += pullImportLog(remote, local);
                } catch (Exception e) {
                    log.warn("pullImportLog skipped/failed: " + e.getMessage());
                }

                try {
                    totalRows += pullCardMappings(remote, local);
                } catch (Exception e) {
                    log.warn("pullCardMappings skipped/failed: " + e.getMessage());
                }

                com.expenseos.db.LocalDB.getInstance(ctx).resyncSequences(
                        "cash_books", "categories", "sub_categories", "column_definitions",
                        "transactions", "transaction_custom_values", "deleted_records",
                        "transaction_audit_log", "transaction_receipts", "schedulers",
                        "scheduler_log", "budgets", "budget_categories", "payment_types",
                        "keyword_mappings", "events", "reminders", "event_reminders", "tasks",
                        "task_events", "task_alarms", "recycle_bin", "budget_allocation_template",
                        "settlement_links", "passbook_entries", "ai_chat_messages"
                );

                SuggestionCache.get(ctx).rebuildAllAsync();   // pulled rows bypass the DAOs
                String summary = "Pulled " + totalRows + " rows across all tables";
                log.success("═══ PULL DONE — " + summary + " ═══");
                post(cb, summary, true, summary);
            } catch (Exception e) {
                log.error("Pull failed: " + e.getMessage());

                try {
                    Cursor c = com.expenseos.db.LocalDB.getInstance(ctx).getWritableDatabase().rawQuery("PRAGMA foreign_key_check;", null);
                    if (c.moveToFirst()) {
                        do {
                            // Table Name, Row ID, Parent Table Name, Missing Index
                            String childTable = c.getString(0);
                            String rowId = c.getString(1);
                            String parentTable = c.getString(2);

                            log.error("FK_DEBUG --> ❌ FK Mismatch in Table: [" + childTable +
                                    "] | Row ID: [" + rowId +
                                    "] | Missing Parent Table: [" + parentTable + "]");
                        } while (c.moveToNext());
                    } else {
                        log.error("FK_DEBUG --> No FK violations found by PRAGMA check.");
                    }
                    c.close();
                } catch (Exception fkEx) {
                    log.error("FK_DEBUG --> Error running FK check: " + fkEx.getMessage());
                }
                post(cb, "Pull failed", false, e.getMessage());
            }
        });
    }


    // ════════════════════════════════════════════════════════════════════
    // Shared cloud connection (reused by Test Connection + scheduler push/pull)
    // ════════════════════════════════════════════════════════════════════

    private static Connection sharedConn;           // guarded by SyncManager.class
    private static final int CONNECT_RETRIES = 3;

    private static synchronized void closeShared() {
        if (sharedConn != null) {
            try {
                sharedConn.close();
            } catch (Exception ignored) {
            }
            sharedConn = null;
        }
    }

    /**
     * Returns the cached connection if it is still alive (e.g. the one opened by
     * Test Connection). Otherwise opens a new one, retrying a few times because
     * Neon's compute may be suspended and the first attempt often just wakes it up.
     */
    private Connection acquireConnection(Context ctx) throws Exception {
        synchronized (SyncManager.class) {
            if (sharedConn != null) {
                try {
                    if (!sharedConn.isClosed() && sharedConn.isValid(5)) {
                        log.info("Reusing existing cloud connection");
                        return sharedConn;
                    }
                } catch (Exception ignored) {
                }
                log.warn("Cached cloud connection is dead — reconnecting");
                closeShared();
            }
        }

        DBConnection.getInstance().configureFromAppConfig(ctx);
        Exception last = null;
        for (int attempt = 1; attempt <= CONNECT_RETRIES; attempt++) {
            try {
                Connection c = DBConnection.getInstance().getConnection();
                if (c != null && c.isValid(10)) {
                    synchronized (SyncManager.class) {
                        sharedConn = c;
                    }
                    log.info("Cloud connection opened (attempt " + attempt + ")");
                    return c;
                }
            } catch (Exception e) {
                last = e;
                log.warn("Connect attempt " + attempt + "/" + CONNECT_RETRIES + " failed: " + e.getMessage());
            }
            if (attempt < CONNECT_RETRIES) Thread.sleep(3000L * attempt);   // 3s, 6s
        }
        throw last != null ? last : new Exception("Unable to connect to cloud DB");
    }

    /**
     * try-with-resources wrapper: hands out the shared connection but does NOT close it.
     * On close it resets the connection state, and discards it only if it is broken.
     */
    private final class ConnLease implements AutoCloseable {
        final Connection conn;

        ConnLease(Context ctx) throws Exception {
            this.conn = acquireConnection(ctx);
        }

        @Override
        public void close() {
            try {
                if (!conn.getAutoCommit()) conn.rollback();   // no-op after a successful commit
                conn.setAutoCommit(true);
            } catch (Exception e) {
                log.warn("Cloud connection unusable after sync — discarding: " + e.getMessage());
                closeShared();
            }
        }
    }

    // ── TEST CONNECTION ─────────────────────────────────────────────────
    public void testConnection(Context ctx, SyncCallback cb) {
        executor.execute(() -> {
            log.info("Testing connection to Neon PostgreSQL...");
            DBConnection.getInstance().configureFromAppConfig(ctx);
            String err = DBConnection.getInstance().testConnection();
            if (err == null) {
                // Keep a live connection so scheduler push/pull can reuse it
                try {
                    closeShared();
                    Connection c = DBConnection.getInstance().getConnection();
                    synchronized (SyncManager.class) {
                        sharedConn = c;
                    }
                    log.info("Test connection kept for reuse by scheduler push/pull");
                } catch (Exception e) {
                    log.warn("Could not cache test connection: " + e.getMessage());
                }
                log.success("Connection successful!");
                post(cb, "Connected", true, "Connection successful!");
            } else {
                log.error("Connection failed: " + err);
                post(cb, "Failed", false, err);
            }
        });
    }

    // ════════════════════════════════════════════════════════════════════
    // PUSH — per table (local SQLite → remote Postgres upsert)
    // ════════════════════════════════════════════════════════════════════

    private int pushCashBooks(SQLiteDatabase local, Connection remote, String fromStr) throws Exception {
        String sel = "SELECT id, name, description, created_at, updated_at, is_active FROM cash_books"
                + (fromStr != null ? " WHERE updated_at>=?" : "");

        // SQL Values Order:
        // 1: id
        // 2: name
        // 3: description
        // 4: created_at (timestamp)
        // 5: updated_at (timestamp)
        // 6: is_active  (boolean)
        String sql = "INSERT INTO cash_books (id, name, description, created_at, updated_at, is_active) "
                + "VALUES (?, ?, ?, ?::timestamp, ?::timestamp, ?) ON CONFLICT (id) DO UPDATE SET "
                + "name=EXCLUDED.name, "
                + "description=EXCLUDED.description, "
                + "created_at=EXCLUDED.created_at, "
                + "updated_at=EXCLUDED.updated_at, "
                + "is_active=EXCLUDED.is_active";

        try (Cursor c = rawQuery(local, sel, fromStr); PreparedStatement ps = remote.prepareStatement(sql)) {
            int n = 0;
            while (c.moveToNext()) {
                ps.setLong(1, c.getLong(0));                                 // 1: id
                ps.setString(2, c.getString(1));                               // 2: name
                ps.setString(3, c.getString(2));                               // 3: description
                ps.setString(4, c.getString(3));                               // 4: created_at -> ?::timestamp
                ps.setString(5, c.getString(4));                               // 5: updated_at -> ?::timestamp
                ps.setBoolean(6, !c.isNull(5) && c.getInt(5) == 1);      // 6: is_active  -> boolean (NULL-ah irundha inactive-ah treat pannunga)
                ps.executeUpdate();
                n++;
            }
            log.info("cash_books: pushed " + n);
            return n;
        }
    }

    private int pushCategories(SQLiteDatabase local, Connection remote, String fromStr) throws Exception {
        String sel = "SELECT id, name, type, created_at, updated_at, book_id FROM categories"
                + (fromStr != null ? " WHERE updated_at>=?" : "");

        String sql = "INSERT INTO categories (id, name, type, created_at, updated_at, book_id) "
                + "VALUES (?, ?, ?::txn_type, ?::timestamp, ?::timestamp, ?) ON CONFLICT (id) DO UPDATE SET "
                + "name=EXCLUDED.name, "
                + "type=EXCLUDED.type, "
                + "created_at=EXCLUDED.created_at, "
                + "updated_at=EXCLUDED.updated_at, "
                + "book_id=EXCLUDED.book_id";

        try (Cursor c = rawQuery(local, sel, fromStr); PreparedStatement ps = remote.prepareStatement(sql)) {
            int n = 0;
            while (c.moveToNext()) {
                ps.setLong(1, c.getLong(0));            // id
                ps.setString(2, c.getString(1));          // name
                ps.setString(3, c.getString(2));          // type

                // created_at handling
                String createdAt = c.getString(3);
                if (createdAt == null || createdAt.trim().isEmpty()) {
                    ps.setNull(4, java.sql.Types.TIMESTAMP);
                } else {
                    ps.setString(4, createdAt);
                }

                // updated_at handling
                String updatedAt = c.getString(4);
                if (updatedAt == null || updatedAt.trim().isEmpty()) {
                    ps.setNull(5, java.sql.Types.TIMESTAMP);
                } else {
                    ps.setString(5, updatedAt);
                }

                if (c.isNull(5)) {
                    ps.setNull(6, java.sql.Types.BIGINT);
                } else {
                    ps.setLong(6, c.getLong(5));
                }

                ps.executeUpdate();
                n++;
            }
            log.info("categories: pushed " + n);
            return n;
        }
    }

    private int pushSubCategories(SQLiteDatabase local, Connection remote, String fromStr) throws Exception {
        String sel = "SELECT id, category_id, name, created_at, updated_at FROM sub_categories"
                + (fromStr != null ? " WHERE updated_at>=?" : "");

        String sql = "INSERT INTO sub_categories (sub_categories_id, category_id, name, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?::timestamp, ?::timestamp) ON CONFLICT (sub_categories_id) DO UPDATE SET "
                + "category_id=EXCLUDED.category_id, "
                + "name=EXCLUDED.name, "
//                + "is_active=EXCLUDED.is_active, "
                + "created_at=EXCLUDED.created_at, "
                + "updated_at=EXCLUDED.updated_at";

        try (Cursor c = rawQuery(local, sel, fromStr); PreparedStatement ps = remote.prepareStatement(sql)) {
            int n = 0;
            while (c.moveToNext()) {
                ps.setLong(1, c.getLong(0));        // id
                ps.setLong(2, c.getLong(1));        // category_id
                ps.setString(3, c.getString(2));      // name
//                ps.setBoolean(4, c.getInt(3) == 1);   // is_active
                ps.setString(4, c.getString(3));      // created_at
                ps.setString(5, c.getString(4));      // updated_at

                ps.executeUpdate();
                n++;
            }
            log.info("sub_categories: pushed " + n);
            return n;
        }
    }

    private int pushColumnDefinitions(SQLiteDatabase local, Connection remote, String fromStr) throws Exception { //cash_book_id
        String sel = "SELECT id, col_name, col_key, type, created_at, updated_at FROM column_definitions"
                + (fromStr != null ? " WHERE updated_at>=?" : "");

        String sql = "INSERT INTO column_definitions (id, col_name, col_key, type, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?::txn_type, ?::timestamp, ?::timestamp) ON CONFLICT (id) DO UPDATE SET "
//                + "cash_book_id=EXCLUDED.cash_book_id, "
                + "col_name=EXCLUDED.col_name, "
                + "col_key=EXCLUDED.col_key, "
                + "type=EXCLUDED.type, "
                + "created_at=EXCLUDED.created_at, "
                + "updated_at=EXCLUDED.updated_at";

        try (Cursor c = rawQuery(local, sel, fromStr); PreparedStatement ps = remote.prepareStatement(sql)) {
            int n = 0;
            while (c.moveToNext()) {
                ps.setLong(1, c.getLong(0));        // id
//                ps.setLong(2, c.getLong(1));        // cash_book_id
                ps.setString(2, c.getString(1));      // column_name
                ps.setString(3, c.getString(2));      // column_type
                ps.setString(4, c.getString(3));      // type
//                ps.setBoolean(5, c.getInt(4) == 1);   // is_required
//                ps.setInt(6, c.getInt(5));          // sort_order
                ps.setString(5, c.getString(4));      // created_at
                ps.setString(6, c.getString(5));      // updated_at

                ps.executeUpdate();
                n++;
            }
            log.info("column_definitions: pushed " + n);
            return n;
        }
    }

    private int pushTransactions(SQLiteDatabase local, Connection remote, String fromStr) throws Exception {
        String sel = "SELECT id, book_id, category_id, sub_categories_id, amount, type, txn_datetime, note, created_at, updated_at, payment_type FROM transactions"
                + (fromStr != null ? " WHERE updated_at>=?" : "");

        String sql = "INSERT INTO transactions (id, book_id, category_id, sub_categories_id, amount, type, txn_datetime, note, created_at, updated_at, payment_type) "
                + "VALUES (?, ?, ?, ?, ?, ?::txn_type, ?::timestamp, ?, ?::timestamp, ?::timestamp, ?) ON CONFLICT (id) DO UPDATE SET "
                + "book_id=EXCLUDED.book_id, "
                + "category_id=EXCLUDED.category_id, "
                + "sub_categories_id=EXCLUDED.sub_categories_id, "
                + "amount=EXCLUDED.amount, "
                + "type=EXCLUDED.type, "
                + "txn_datetime=EXCLUDED.txn_datetime, "
                + "note=EXCLUDED.note, "
                + "created_at=EXCLUDED.created_at, "
                + "updated_at=EXCLUDED.updated_at, "
                + "payment_type=EXCLUDED.payment_type";

        // Speed Optimization: Turn off AutoCommit for batch insertion
        boolean originalAutoCommit = remote.getAutoCommit();
        remote.setAutoCommit(false);

        try (Cursor c = rawQuery(local, sel, fromStr); PreparedStatement ps = remote.prepareStatement(sql)) {
            int n = 0;
            int batchSize = 0;

            while (c.moveToNext()) {
                ps.setLong(1, c.getLong(0));        // 1: id

                // Nullable book_id
                if (c.isNull(1)) ps.setNull(2, java.sql.Types.BIGINT);
                else ps.setLong(2, c.getLong(1));   // 2: book_id

                // Nullable category_id
                if (c.isNull(2)) ps.setNull(3, java.sql.Types.BIGINT);
                else ps.setLong(3, c.getLong(2));   // 3: category_id

                // Nullable sub_categories_id
                if (c.isNull(3)) ps.setNull(4, java.sql.Types.BIGINT);
                else ps.setLong(4, c.getLong(3));   // 4: sub_categories_id

                ps.setDouble(5, c.getDouble(4));    // 5: amount
                ps.setString(6, c.getString(5));      // 6: type
                ps.setString(7, c.getString(6));      // 7: txn_datetime
                ps.setString(8, c.getString(7));      // 8: note
                ps.setString(9, c.getString(8));      // 9: created_at
                ps.setString(10, c.getString(9));     // 10: updated_at
                ps.setString(11, c.getString(10));    // 11: payment_type

                // Individual update-க்கு பதிலாக Batch-ல் சேர்க்கிறோம்
                ps.addBatch();
                n++;
                batchSize++;

                // 200 records சேர்ந்தவுடன் ஒருமுறை Network-ல் அனுப்புகிறோம்
                if (batchSize % 200 == 0) {
                    ps.executeBatch();
                    remote.commit();
                    batchSize = 0;
                }
            }

            // எஞ்சிய records இருந்தால் push செய்தல்
            if (batchSize > 0) {
                ps.executeBatch();
                remote.commit();
            }

            log.info("transactions: pushed " + n);

            // Mark the rows we just pushed as synced, otherwise the local
            // `synced` flag never changes and the UI keeps showing the
            // amber "unsynced" dot even after a successful push.
            if (fromStr != null)
                local.execSQL("UPDATE transactions SET synced=1 WHERE updated_at>=?", new Object[]{fromStr});
            else local.execSQL("UPDATE transactions SET synced=1");

            return n;
        } catch (Exception e) {
            remote.rollback();
            throw e;
        } finally {
            remote.setAutoCommit(originalAutoCommit);
        }
    }

    private int pushTransactionCustomValues(SQLiteDatabase local, Connection remote, String fromStr) throws Exception {
        String sel = "SELECT id, transaction_id, col_def_id, value, created_at, updated_at FROM transaction_custom_values"
                + (fromStr != null ? " WHERE updated_at>=?" : "");

        String sql = "INSERT INTO transaction_custom_values (id, transaction_id, col_def_id, value, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, ?::timestamp, ?::timestamp) ON CONFLICT (id) DO UPDATE SET "
                + "transaction_id=EXCLUDED.transaction_id, "
                + "col_def_id=EXCLUDED.col_def_id, "
                + "value=EXCLUDED.value, "
                + "created_at=EXCLUDED.created_at, "
                + "updated_at=EXCLUDED.updated_at";

        try (Cursor c = rawQuery(local, sel, fromStr); PreparedStatement ps = remote.prepareStatement(sql)) {
            int n = 0;
            while (c.moveToNext()) {
                ps.setLong(1, c.getLong(0));        // id
                ps.setLong(2, c.getLong(1));        // transaction_id
                ps.setLong(3, c.getLong(2));        // column_def_id
                ps.setString(4, c.getString(3));      // value_text
                ps.setString(5, c.getString(4));      // created_at
                ps.setString(6, c.getString(5));      // updated_at

                ps.executeUpdate();
                n++;
            }
            log.info("transaction_custom_values: pushed " + n);
            return n;
        }
    }

    private int pushTransactionAuditLog(SQLiteDatabase local, Connection remote, String fromStr) throws Exception {
        String sel = "SELECT id, transaction_id, action, changed_by, changed_at, field_name, old_value, "
                + "new_value, note, created_at, updated_at FROM transaction_audit_log"
                + (fromStr != null ? " WHERE updated_at>=?" : "");

        String sql = "INSERT INTO transaction_audit_log (id, transaction_id, action, changed_by, changed_at, "
                + "field_name, old_value, new_value, note, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, ?::timestamp, ?, ?, ?, ?, ?::timestamp, ?::timestamp) "
                + "ON CONFLICT (id) DO NOTHING";

        boolean originalAutoCommit = remote.getAutoCommit();
        remote.setAutoCommit(false);

        try (Cursor c = rawQuery(local, sel, fromStr); PreparedStatement ps = remote.prepareStatement(sql)) {
            int n = 0;
            int batchSize = 0;

            while (c.moveToNext()) {
                ps.setLong(1, c.getLong(0));
                ps.setLong(2, c.getLong(1));
                ps.setString(3, c.getString(2));
                ps.setString(4, c.getString(3));
                ps.setString(5, c.getString(4)); // changed_at -> ?::timestamp
                ps.setString(6, c.getString(5));
                ps.setString(7, c.getString(6));
                ps.setString(8, c.getString(7));
                ps.setString(9, c.getString(8));
                ps.setString(10, c.getString(9)); // created_at -> ?::timestamp
                ps.setString(11, c.getString(10)); // updated_at -> ?::timestamp

                ps.addBatch();
                n++;
                batchSize++;

                if (batchSize % 200 == 0) {
                    ps.executeBatch();
                    remote.commit();
                    batchSize = 0;
                }
            }

            if (batchSize > 0) {
                ps.executeBatch();
                remote.commit();
            }

            log.info("transaction_audit_log: pushed " + n);
            return n;
        } catch (Exception e) {
            remote.rollback();
            throw e;
        } finally {
            remote.setAutoCommit(originalAutoCommit);
        }
    }

    private int pushTransactionReceipts(SQLiteDatabase local, Connection remote, String fromStr) throws Exception {
        // 1. முதலில் ID-களை மட்டும் எடுக்கிறோம்
        // Only rows already uploaded to Supabase Storage; file bytes are never written to the cloud DB
        String idSel = "SELECT id FROM transaction_receipts WHERE storage_path IS NOT NULL"
                + (fromStr != null ? " AND updated_at>=?" : "");
        java.util.List<Long> receiptIds = new java.util.ArrayList<>();

        try (Cursor c = rawQuery(local, idSel, fromStr)) {
            while (c.moveToNext()) {
                receiptIds.add(c.getLong(0));
            }
        }

        if (receiptIds.isEmpty()) {
            log.info("transaction_receipts: pushed 0");
            return 0;
        }

        String sql = "INSERT INTO transaction_receipts (id, transaction_id, file_name, file_type, "
                + "file_size, storage_path, uploaded_at, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?::timestamp, ?::timestamp, ?::timestamp) "
                + "ON CONFLICT (id) DO UPDATE SET "
                + "transaction_id=EXCLUDED.transaction_id, file_name=EXCLUDED.file_name, "
                + "file_type=EXCLUDED.file_type, file_size=EXCLUDED.file_size, "
                + "storage_path=EXCLUDED.storage_path, "
                + "uploaded_at=EXCLUDED.uploaded_at, created_at=EXCLUDED.created_at, updated_at=EXCLUDED.updated_at";

        String singleSel = "SELECT id, transaction_id, file_name, file_type, file_size, storage_path, "
                + "uploaded_at, created_at, updated_at FROM transaction_receipts WHERE id = ?";

        boolean originalAutoCommit = remote.getAutoCommit();
        remote.setAutoCommit(false);

        int n = 0;
        try (PreparedStatement ps = remote.prepareStatement(sql)) {
            for (Long id : receiptIds) {
                try (Cursor c = local.rawQuery(singleSel, new String[]{String.valueOf(id)})) {
                    if (!c.moveToFirst()) continue;
                    ps.setLong(1, c.getLong(0));
                    ps.setLong(2, c.getLong(1));
                    ps.setString(3, c.getString(2));
                    ps.setString(4, c.getString(3));
                    if (c.isNull(4)) ps.setNull(5, Types.INTEGER);
                    else ps.setLong(5, c.getLong(4));
                    ps.setString(6, c.getString(5)); // storage_path
                    ps.setString(7, c.getString(6));
                    ps.setString(8, c.getString(7));
                    ps.setString(9, c.getString(8));
                    ps.executeUpdate();
                    n++;
                }
            }
            remote.commit();
            log.info("transaction_receipts: pushed " + n);
            return n;
        } catch (Exception e) {
            remote.rollback();
            throw e;
        } finally {
            remote.setAutoCommit(originalAutoCommit);
        }
    }

    private int pushBackupHistory(SQLiteDatabase local, Connection remote, String fromStr) throws Exception {
        String sel = "SELECT id, file_name, file_path, file_size_bytes, backup_type, status, description, "
                + "income_count, expense_count, created_at, backup_mode, external_id, updated_at FROM backup_history"
                + (fromStr != null ? " WHERE updated_at>=?" : "");

        String sql = "INSERT INTO backup_history (id, file_name, file_path, file_size_bytes, backup_type, status, "
                + "description, error_message, income_count, expense_count, created_at, completed_at, backupmode, "
                + "external_id, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?::timestamp, NULL, ?, ?, ?::timestamp) "
                + "ON CONFLICT (id) DO UPDATE SET "
                + "file_name=EXCLUDED.file_name, file_path=EXCLUDED.file_path, file_size_bytes=EXCLUDED.file_size_bytes, "
                + "backup_type=EXCLUDED.backup_type, status=EXCLUDED.status, description=EXCLUDED.description, "
                + "income_count=EXCLUDED.income_count, expense_count=EXCLUDED.expense_count, created_at=EXCLUDED.created_at, "
                + "backupmode=EXCLUDED.backupmode, external_id=EXCLUDED.external_id, updated_at=EXCLUDED.updated_at";

        boolean originalAutoCommit = remote.getAutoCommit();
        remote.setAutoCommit(false);

        try (Cursor c = rawQuery(local, sel, fromStr); PreparedStatement ps = remote.prepareStatement(sql)) {
            int n = 0;
            int batchSize = 0;

            while (c.moveToNext()) {
                ps.setLong(1, c.getLong(0));
                ps.setString(2, c.getString(1));
                ps.setString(3, c.getString(2));
                ps.setLong(4, c.getLong(3));
                ps.setString(5, c.getString(4));
                ps.setString(6, c.getString(5));
                ps.setString(7, c.getString(6));
                ps.setInt(8, c.getInt(7));        // income_count
                ps.setInt(9, c.getInt(8));        // expense_count
                ps.setString(10, c.getString(9)); // created_at -> ?::timestamp
                ps.setString(11, c.getString(10)); // backup_mode
                ps.setString(12, c.getString(11)); // external_id
                ps.setString(13, c.getString(12)); // updated_at -> ?::timestamp

                ps.addBatch();
                n++;
                batchSize++;

                if (batchSize % 200 == 0) {
                    ps.executeBatch();
                    remote.commit();
                    batchSize = 0;
                }
            }

            if (batchSize > 0) {
                ps.executeBatch();
                remote.commit();
            }

            log.info("backup_history: pushed " + n);
            return n;
        } catch (Exception e) {
            remote.rollback();
            throw e;
        } finally {
            remote.setAutoCommit(originalAutoCommit);
        }
    }

    private int pushBudgets(SQLiteDatabase local, Connection remote, String fromStr) throws Exception {
        String sel = "SELECT id, book_id, year, month, overall_limit, created_at, updated_at FROM budgets"
                + (fromStr != null ? " WHERE updated_at>=?" : "");

        // 💡 timestamp casting (?::timestamp) சேர்க்கப்பட்டுள்ளது
        String sql = "INSERT INTO budgets (id, book_id, year, month, overall_limit, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?::timestamp, ?::timestamp) "
                + "ON CONFLICT (id) DO UPDATE SET book_id=EXCLUDED.book_id, year=EXCLUDED.year, "
                + "month=EXCLUDED.month, overall_limit=EXCLUDED.overall_limit, created_at=EXCLUDED.created_at, updated_at=EXCLUDED.updated_at";

        boolean originalAutoCommit = remote.getAutoCommit();
        remote.setAutoCommit(false);

        try (Cursor c = rawQuery(local, sel, fromStr); PreparedStatement ps = remote.prepareStatement(sql)) {
            int n = 0;
            int batchSize = 0;

            while (c.moveToNext()) {
                ps.setLong(1, c.getLong(0));
                ps.setLong(2, c.getLong(1));
                ps.setInt(3, c.getInt(2));
                ps.setInt(4, c.getInt(3));
                ps.setDouble(5, c.getDouble(4));
                ps.setString(6, c.getString(5)); // created_at -> ?::timestamp
                ps.setString(7, c.getString(6)); // updated_at -> ?::timestamp

                ps.addBatch();
                n++;
                batchSize++;

                if (batchSize % 200 == 0) {
                    ps.executeBatch();
                    remote.commit();
                    batchSize = 0;
                }
            }

            if (batchSize > 0) {
                ps.executeBatch();
                remote.commit();
            }

            log.info("budgets: pushed " + n);
            return n;
        } catch (Exception e) {
            remote.rollback();
            throw e;
        } finally {
            remote.setAutoCommit(originalAutoCommit);
        }
    }

    private int pushBudgetCategories(SQLiteDatabase local, Connection remote, String fromStr) throws Exception {
        String sel = "SELECT id, budget_id, category_id, cat_limit, alert_pct, created_at, updated_at FROM budget_categories"
                + (fromStr != null ? " WHERE updated_at>=?" : "");

        // 💡 timestamp casting (?::timestamp) சேர்க்கப்பட்டுள்ளது
        String sql = "INSERT INTO budget_categories (id, budget_id, category_id, cat_limit, alert_pct, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?::timestamp, ?::timestamp) "
                + "ON CONFLICT (id) DO UPDATE SET budget_id=EXCLUDED.budget_id, "
                + "category_id=EXCLUDED.category_id, cat_limit=EXCLUDED.cat_limit, alert_pct=EXCLUDED.alert_pct, "
                + "created_at=EXCLUDED.created_at, updated_at=EXCLUDED.updated_at";

        boolean originalAutoCommit = remote.getAutoCommit();
        remote.setAutoCommit(false);

        try (Cursor c = rawQuery(local, sel, fromStr); PreparedStatement ps = remote.prepareStatement(sql)) {
            int n = 0;
            int batchSize = 0;

            while (c.moveToNext()) {
                ps.setLong(1, c.getLong(0));
                ps.setLong(2, c.getLong(1));
                ps.setLong(3, c.getLong(2));
                ps.setDouble(4, c.getDouble(3));
                ps.setInt(5, c.getInt(4));
                ps.setString(6, c.getString(5)); // created_at -> ?::timestamp
                ps.setString(7, c.getString(6)); // updated_at -> ?::timestamp

                ps.addBatch();
                n++;
                batchSize++;

                if (batchSize % 200 == 0) {
                    ps.executeBatch();
                    remote.commit();
                    batchSize = 0;
                }
            }

            if (batchSize > 0) {
                ps.executeBatch();
                remote.commit();
            }

            log.info("budget_categories: pushed " + n);
            return n;
        } catch (Exception e) {
            remote.rollback();
            throw e;
        } finally {
            remote.setAutoCommit(originalAutoCommit);
        }
    }

    private int pushSchedulers(SQLiteDatabase local, Connection remote, String fromStr) throws Exception {
        String sel = "SELECT id, name, display_name, enabled, repeat_type, repeat_days, run_hour, run_minute, "
                + "last_run_at, last_run_status, last_run_msg, next_run_at, created_at, updated_at, consecutive_failures FROM schedulers"
                + (fromStr != null ? " WHERE updated_at>=?" : "");

        // 💡 timestamp casting (?::timestamp) சேர்க்கப்பட்டுள்ளது
        String sql = "INSERT INTO schedulers (id, name, display_name, enabled, repeat_type, repeat_days, run_hour, "
                + "run_minute, last_run_at, last_run_status, last_run_msg, next_run_at, created_at, updated_at, consecutive_failures) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::timestamp, ?, ?, ?::timestamp, ?::timestamp, ?::timestamp, ?) "
                + "ON CONFLICT (id) DO UPDATE SET name=EXCLUDED.name, "
                + "display_name=EXCLUDED.display_name, enabled=EXCLUDED.enabled, repeat_type=EXCLUDED.repeat_type, "
                + "repeat_days=EXCLUDED.repeat_days, run_hour=EXCLUDED.run_hour, run_minute=EXCLUDED.run_minute, "
                + "last_run_at=EXCLUDED.last_run_at, last_run_status=EXCLUDED.last_run_status, "
                + "last_run_msg=EXCLUDED.last_run_msg, next_run_at=EXCLUDED.next_run_at, created_at=EXCLUDED.created_at, "
                + "updated_at=EXCLUDED.updated_at, consecutive_failures=EXCLUDED.consecutive_failures";

        boolean originalAutoCommit = remote.getAutoCommit();
        remote.setAutoCommit(false);

        try (Cursor c = rawQuery(local, sel, fromStr); PreparedStatement ps = remote.prepareStatement(sql)) {
            int n = 0;
            int batchSize = 0;

            while (c.moveToNext()) {
                ps.setLong(1, c.getLong(0));
                ps.setString(2, c.getString(1));
                ps.setString(3, c.getString(2));
                ps.setBoolean(4, c.getInt(3) == 1);
                ps.setString(5, c.getString(4));
                ps.setString(6, c.getString(5));
                ps.setInt(7, c.getInt(6));
                ps.setInt(8, c.getInt(7));
                ps.setString(9, c.getString(8));   // last_run_at -> ?::timestamp
                ps.setString(10, c.getString(9));  // last_run_status
                ps.setString(11, c.getString(10)); // last_run_msg
                ps.setString(12, c.getString(11)); // next_run_at -> ?::timestamp
                ps.setString(13, c.getString(12)); // created_at -> ?::timestamp
                ps.setString(14, c.getString(13)); // updated_at -> ?::timestamp
                ps.setInt(15, c.getInt(14));        // consecutive_failures

                ps.addBatch();
                n++;
                batchSize++;

                if (batchSize % 200 == 0) {
                    ps.executeBatch();
                    remote.commit();
                    batchSize = 0;
                }
            }

            if (batchSize > 0) {
                ps.executeBatch();
                remote.commit();
            }

            log.info("schedulers: pushed " + n);
            return n;
        } catch (Exception e) {
            remote.rollback();
            throw e;
        } finally {
            remote.setAutoCommit(originalAutoCommit);
        }
    }

    private int pushSchedulerLog(SQLiteDatabase local, Connection remote, String fromStr) throws Exception {
        String sel = "SELECT id, scheduler_id, started_at, finished_at, status, message, rows_synced, created_at, "
                + "updated_at FROM scheduler_log" + (fromStr != null ? " WHERE updated_at>=?" : "");

        String sql = "INSERT INTO scheduler_log (id, scheduler_id, started_at, finished_at, status, message, "
                + "rows_synced, created_at, updated_at) "
                + "VALUES (?, ?, ?::timestamp, ?::timestamp, ?, ?, ?, ?::timestamp, ?::timestamp) "
                + "ON CONFLICT (id) DO UPDATE SET "
                + "scheduler_id=EXCLUDED.scheduler_id, started_at=EXCLUDED.started_at, finished_at=EXCLUDED.finished_at, "
                + "status=EXCLUDED.status, message=EXCLUDED.message, rows_synced=EXCLUDED.rows_synced, "
                + "created_at=EXCLUDED.created_at, updated_at=EXCLUDED.updated_at";

        boolean originalAutoCommit = remote.getAutoCommit();
        remote.setAutoCommit(false);

        try (Cursor c = rawQuery(local, sel, fromStr); PreparedStatement ps = remote.prepareStatement(sql)) {
            int n = 0;
            int batchSize = 0;

            while (c.moveToNext()) {
                ps.setLong(1, c.getLong(0));
                ps.setLong(2, c.getLong(1));
                ps.setString(3, c.getString(2)); // started_at -> ?::timestamp
                ps.setString(4, c.getString(3)); // finished_at -> ?::timestamp
                ps.setString(5, c.getString(4));
                ps.setString(6, c.getString(5));
                ps.setInt(7, c.getInt(6));
                ps.setString(8, c.getString(7)); // created_at -> ?::timestamp
                ps.setString(9, c.getString(8)); // updated_at -> ?::timestamp

                ps.addBatch();
                n++;
                batchSize++;

                if (batchSize % 200 == 0) {
                    ps.executeBatch();
                    remote.commit();
                    batchSize = 0;
                }
            }

            if (batchSize > 0) {
                ps.executeBatch();
                remote.commit();
            }

            log.info("scheduler_log: pushed " + n);
            return n;
        } catch (Exception e) {
            remote.rollback();
            throw e;
        } finally {
            remote.setAutoCommit(originalAutoCommit);
        }
    }

    // ════════════════════════════════════════════════════════════════════
    // PUSH — newly-added tables (were missing sync coverage entirely)
    // ════════════════════════════════════════════════════════════════════

    private int pushPaymentTypes(SQLiteDatabase local, Connection remote, String fromStr) throws Exception {
        String sel = "SELECT id, name, is_default, created_at, updated_at FROM payment_types"
                + (fromStr != null ? " WHERE updated_at>=?" : "");
        String sql = "INSERT INTO payment_types (id, name, is_default, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?::timestamp, ?::timestamp) ON CONFLICT (id) DO UPDATE SET "
                + "name=EXCLUDED.name, is_default=EXCLUDED.is_default, "
                + "created_at=EXCLUDED.created_at, updated_at=EXCLUDED.updated_at";
        try (Cursor c = rawQuery(local, sel, fromStr); PreparedStatement ps = remote.prepareStatement(sql)) {
            int n = 0;
            while (c.moveToNext()) {
                ps.setLong(1, c.getLong(0));
                ps.setString(2, c.getString(1));
                ps.setBoolean(3, c.getInt(2) == 1);
                ps.setString(4, c.getString(3));
                ps.setString(5, c.getString(4));
                ps.executeUpdate();
                n++;
            }
            log.info("payment_types: pushed " + n);
            return n;
        }
    }

    private int pushKeywordMappings(SQLiteDatabase local, Connection remote, String fromStr) throws Exception {
        String sel = "SELECT id, keyword, type, category_id, sub_category_id, book_id, created_at, updated_at FROM keyword_mappings"
                + (fromStr != null ? " WHERE updated_at>=?" : "");
        String sql = "INSERT INTO keyword_mappings (id, keyword, type, category_id, sub_category_id, book_id, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?::timestamp, ?::timestamp) ON CONFLICT (id) DO UPDATE SET "
                + "keyword=EXCLUDED.keyword, type=EXCLUDED.type, category_id=EXCLUDED.category_id, "
                + "sub_category_id=EXCLUDED.sub_category_id, book_id=EXCLUDED.book_id, "
                + "created_at=EXCLUDED.created_at, updated_at=EXCLUDED.updated_at";
        try (Cursor c = rawQuery(local, sel, fromStr); PreparedStatement ps = remote.prepareStatement(sql)) {
            int n = 0;
            while (c.moveToNext()) {
                ps.setLong(1, c.getLong(0));
                ps.setString(2, c.getString(1));
                ps.setString(3, c.getString(2));
                ps.setLong(4, c.getLong(3));
                if (c.isNull(4)) ps.setNull(5, java.sql.Types.BIGINT);
                else ps.setLong(5, c.getLong(4));
                if (c.isNull(5)) ps.setNull(6, java.sql.Types.BIGINT);
                else ps.setLong(6, c.getLong(5));
                ps.setString(7, c.getString(6));
                ps.setString(8, c.getString(7));
                ps.executeUpdate();
                n++;
            }
            log.info("keyword_mappings: pushed " + n);
            return n;
        }
    }

    private int pushEvents(SQLiteDatabase local, Connection remote, String fromStr) throws Exception {
        String sel = "SELECT id, name, offset_direction, offset_days, header, created_at, updated_at FROM events"
                + (fromStr != null ? " WHERE updated_at>=?" : "");
        String sql = "INSERT INTO events (id, name, offset_direction, offset_days, header, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?::timestamp, ?::timestamp) ON CONFLICT (id) DO UPDATE SET "
                + "name=EXCLUDED.name, offset_direction=EXCLUDED.offset_direction, offset_days=EXCLUDED.offset_days, "
                + "header=EXCLUDED.header, created_at=EXCLUDED.created_at, updated_at=EXCLUDED.updated_at";
        try (Cursor c = rawQuery(local, sel, fromStr); PreparedStatement ps = remote.prepareStatement(sql)) {
            int n = 0;
            while (c.moveToNext()) {
                ps.setLong(1, c.getLong(0));
                ps.setString(2, c.getString(1));
                ps.setString(3, c.getString(2));
                ps.setInt(4, c.getInt(3));
                ps.setString(5, c.getString(4));
                ps.setString(6, safeTs(c.getString(5)));   // created_at
                ps.setString(7, safeTs(c.getString(6)));   // updated_at
                ps.executeUpdate();
                n++;
            }
            log.info("events: pushed " + n);
            return n;
        }
    }

    /**
     * Guards against corrupt TEXT date values (e.g. a literal "datetime('now')"
     * string that got written instead of an actual evaluated timestamp) so a
     * bad row doesn't fail the whole batch with a Postgres ::timestamp cast error.
     */
    private static final DateTimeFormatter LOCAL_TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private String safeTs(String v) {
        if (v == null) return LocalDateTime.now().format(LOCAL_TS_FMT);
        try {
            LocalDateTime.parse(v, LOCAL_TS_FMT);
            return v;
        } catch (Exception e) {
            log.warn("Bad timestamp value \"" + v + "\" — substituting now()");
            return LocalDateTime.now().format(LOCAL_TS_FMT);
        }
    }

    private int pushReminders(SQLiteDatabase local, Connection remote, String fromStr) throws Exception {
        String sel = "SELECT id, name, offset_value, offset_unit, time_hour, time_minute, created_at, updated_at FROM reminders"
                + (fromStr != null ? " WHERE updated_at>=?" : "");
        String sql = "INSERT INTO reminders (id, name, offset_value, offset_unit, time_hour, time_minute, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?::timestamp, ?::timestamp) ON CONFLICT (id) DO UPDATE SET "
                + "name=EXCLUDED.name, offset_value=EXCLUDED.offset_value, offset_unit=EXCLUDED.offset_unit, "
                + "time_hour=EXCLUDED.time_hour, time_minute=EXCLUDED.time_minute, "
                + "created_at=EXCLUDED.created_at, updated_at=EXCLUDED.updated_at";
        try (Cursor c = rawQuery(local, sel, fromStr); PreparedStatement ps = remote.prepareStatement(sql)) {
            int n = 0;
            while (c.moveToNext()) {
                ps.setLong(1, c.getLong(0));
                ps.setString(2, c.getString(1));
                ps.setInt(3, c.getInt(2));
                ps.setString(4, c.getString(3));
                ps.setInt(5, c.getInt(4));
                ps.setInt(6, c.getInt(5));
                ps.setString(7, c.getString(6));
                ps.setString(8, c.getString(7));
                ps.executeUpdate();
                n++;
            }
            log.info("reminders: pushed " + n);
            return n;
        }
    }

    private int pushEventReminders(SQLiteDatabase local, Connection remote, String fromStr) throws Exception {
        String sel = "SELECT id, event_id, reminder_id, type, created_at, updated_at FROM event_reminders"
                + (fromStr != null ? " WHERE updated_at>=?" : "");
        String sql = "INSERT INTO event_reminders (id, event_id, reminder_id, type, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, ?::timestamp, ?::timestamp) ON CONFLICT (id) DO UPDATE SET "
                + "event_id=EXCLUDED.event_id, reminder_id=EXCLUDED.reminder_id, type=EXCLUDED.type, "
                + "created_at=EXCLUDED.created_at, updated_at=EXCLUDED.updated_at";
        try (Cursor c = rawQuery(local, sel, fromStr); PreparedStatement ps = remote.prepareStatement(sql)) {
            int n = 0;
            while (c.moveToNext()) {
                ps.setLong(1, c.getLong(0));
                ps.setLong(2, c.getLong(1));
                ps.setLong(3, c.getLong(2));
                ps.setString(4, c.getString(3));
                ps.setString(5, c.getString(4));
                ps.setString(6, c.getString(5));
                ps.executeUpdate();
                n++;
            }
            log.info("event_reminders: pushed " + n);
            return n;
        }
    }

    private int pushTasks(SQLiteDatabase local, Connection remote, String fromStr) throws Exception {
        String sel = "SELECT id, name, task_datetime, description, color, google_event_id, created_at, updated_at FROM tasks"
                + (fromStr != null ? " WHERE updated_at>=?" : "");
        String sql = "INSERT INTO tasks (id, name, task_datetime, description, color, google_event_id, created_at, updated_at) "
                + "VALUES (?, ?, ?::timestamp, ?, ?, ?, ?::timestamp, ?::timestamp) ON CONFLICT (id) DO UPDATE SET "
                + "name=EXCLUDED.name, task_datetime=EXCLUDED.task_datetime, description=EXCLUDED.description, "
                + "color=EXCLUDED.color, google_event_id=EXCLUDED.google_event_id, "
                + "created_at=EXCLUDED.created_at, updated_at=EXCLUDED.updated_at";
        try (Cursor c = rawQuery(local, sel, fromStr); PreparedStatement ps = remote.prepareStatement(sql)) {
            int n = 0;
            while (c.moveToNext()) {
                ps.setLong(1, c.getLong(0));
                ps.setString(2, c.getString(1));
                ps.setString(3, c.getString(2));
                ps.setString(4, c.getString(3));
                ps.setString(5, c.getString(4));
                ps.setString(6, c.getString(5));
                ps.setString(7, c.getString(6));
                ps.setString(8, c.getString(7));
                ps.executeUpdate();
                n++;
            }
            log.info("tasks: pushed " + n);
            return n;
        }
    }

    private int pushTaskEvents(SQLiteDatabase local, Connection remote, String fromStr) throws Exception {
        String sel = "SELECT id, task_id, event_id, created_at, updated_at FROM task_events"
                + (fromStr != null ? " WHERE updated_at>=?" : "");
        String sql = "INSERT INTO task_events (id, task_id, event_id, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?::timestamp, ?::timestamp) ON CONFLICT (id) DO UPDATE SET "
                + "task_id=EXCLUDED.task_id, event_id=EXCLUDED.event_id, "
                + "created_at=EXCLUDED.created_at, updated_at=EXCLUDED.updated_at";
        try (Cursor c = rawQuery(local, sel, fromStr); PreparedStatement ps = remote.prepareStatement(sql)) {
            int n = 0;
            while (c.moveToNext()) {
                ps.setLong(1, c.getLong(0));
                ps.setLong(2, c.getLong(1));
                ps.setLong(3, c.getLong(2));
                ps.setString(4, c.getString(3));
                ps.setString(5, c.getString(4));
                ps.executeUpdate();
                n++;
            }
            log.info("task_events: pushed " + n);
            return n;
        }
    }

    private int pushTaskAlarms(SQLiteDatabase local, Connection remote, String fromStr) throws Exception {
        String sel = "SELECT id, task_id, event_reminder_id, request_code, trigger_at, type, created_at, updated_at FROM task_alarms"
                + (fromStr != null ? " WHERE updated_at>=?" : "");
        String sql = "INSERT INTO task_alarms (id, task_id, event_reminder_id, request_code, trigger_at, type, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, ?::timestamp, ?, ?::timestamp, ?::timestamp) ON CONFLICT (id) DO UPDATE SET "
                + "task_id=EXCLUDED.task_id, event_reminder_id=EXCLUDED.event_reminder_id, "
                + "request_code=EXCLUDED.request_code, trigger_at=EXCLUDED.trigger_at, type=EXCLUDED.type, "
                + "created_at=EXCLUDED.created_at, updated_at=EXCLUDED.updated_at";
        try (Cursor c = rawQuery(local, sel, fromStr); PreparedStatement ps = remote.prepareStatement(sql)) {
            int n = 0;
            while (c.moveToNext()) {
                ps.setLong(1, c.getLong(0));
                ps.setLong(2, c.getLong(1));
                ps.setLong(3, c.getLong(2));
                ps.setInt(4, c.getInt(3));
                ps.setString(5, c.getString(4));
                ps.setString(6, c.getString(5));
                ps.setString(7, c.getString(6));
                ps.setString(8, c.getString(7));
                ps.executeUpdate();
                n++;
            }
            log.info("task_alarms: pushed " + n);
            return n;
        }
    }

    /**
     * No created_at column locally — filtered by updated_at only.
     */
    private int pushBudgetAllocationTemplate(SQLiteDatabase local, Connection remote, String fromStr) throws Exception {
        String sel = "SELECT id, book_id, category_id, percent, default_overall_limit, updated_at FROM budget_allocation_template"
                + (fromStr != null ? " WHERE updated_at>=?" : "");
        String sql = "INSERT INTO budget_allocation_template (id, book_id, category_id, percent, default_overall_limit, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?::timestamp) ON CONFLICT (id) DO UPDATE SET "
                + "book_id=EXCLUDED.book_id, category_id=EXCLUDED.category_id, percent=EXCLUDED.percent, "
                + "default_overall_limit=EXCLUDED.default_overall_limit, updated_at=EXCLUDED.updated_at";
        try (Cursor c = rawQuery(local, sel, fromStr); PreparedStatement ps = remote.prepareStatement(sql)) {
            int n = 0;
            while (c.moveToNext()) {
                ps.setLong(1, c.getLong(0));
                ps.setLong(2, c.getLong(1));
                ps.setLong(3, c.getLong(2));
                ps.setDouble(4, c.getDouble(3));
                if (c.isNull(4)) ps.setNull(5, java.sql.Types.DOUBLE);
                else ps.setDouble(5, c.getDouble(4));
                ps.setString(6, c.getString(5));
                ps.executeUpdate();
                n++;
            }
            log.info("budget_allocation_template: pushed " + n);
            return n;
        }
    }

    /**
     * No updated_at column locally — filtered by deleted_at instead.
     */
    private int pushRecycleBin(SQLiteDatabase local, Connection remote, String fromStr) throws Exception {
        String sel = "SELECT id, table_name, record_id, book_id, record_json, deleted_at FROM recycle_bin"
                + (fromStr != null ? " WHERE deleted_at>=?" : "");
        String sql = "INSERT INTO recycle_bin (id, table_name, record_id, book_id, record_json, deleted_at) "
                + "VALUES (?, ?, ?, ?, ?, ?::timestamp) ON CONFLICT (id) DO UPDATE SET "
                + "table_name=EXCLUDED.table_name, record_id=EXCLUDED.record_id, book_id=EXCLUDED.book_id, "
                + "record_json=EXCLUDED.record_json, deleted_at=EXCLUDED.deleted_at";
        try (Cursor c = rawQueryBigWindow(local, sel, fromStr); PreparedStatement ps = remote.prepareStatement(sql)) {
            int n = 0;
            while (c.moveToNext()) {
                ps.setLong(1, c.getLong(0));
                ps.setString(2, c.getString(1));
                ps.setLong(3, c.getLong(2));
                if (c.isNull(3)) ps.setNull(4, java.sql.Types.BIGINT);
                else ps.setLong(4, c.getLong(3));
                ps.setString(5, c.getString(4));
                ps.setString(6, c.getString(5));
                ps.executeUpdate();
                n++;
            }
            log.info("recycle_bin: pushed " + n);
            return n;
        }
    }

    /**
     * Same as rawQuery() but with a larger CursorWindow (default 2MB blows up
     * on recycle_bin.record_json rows that embed big JSON snapshots).
     */
    private Cursor rawQueryBigWindow(SQLiteDatabase db, String sql, String fromStr) {
        SQLiteCursor cursor = (SQLiteCursor) rawQuery(db, sql, fromStr);
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            cursor.setWindow(new CursorWindow("bigWindow", 50L * 1024 * 1024)); // 50MB
        } else {
            try {
                java.lang.reflect.Field field = CursorWindow.class.getDeclaredField("sCursorWindowSize");
                field.setAccessible(true);
                field.set(null, 50 * 1024 * 1024);
            } catch (Exception ignored) {
            }
        }
        return cursor;
    }

    /**
     * No updated_at column locally — filtered by deleted_at instead.
     */
    private int pushDeletedRecords(SQLiteDatabase local, Connection remote, String fromStr) throws Exception {
        String sel = "SELECT id, table_name, record_id, deleted_at FROM deleted_records"
                + (fromStr != null ? " WHERE deleted_at>=?" : "");

        String sql = "INSERT INTO deleted_records (table_name, record_id, deleted_at) "
                + "VALUES (?, ?, ?::timestamp) ON CONFLICT (table_name, record_id) DO UPDATE SET "
                + "deleted_at=EXCLUDED.deleted_at";

        try (Cursor c = rawQuery(local, sel, fromStr); PreparedStatement ps = remote.prepareStatement(sql)) {
            int n = 0;
            while (c.moveToNext()) {
                ps.setString(1, c.getString(1));  // table_name
                ps.setLong(2, c.getLong(2));      // record_id
                ps.setString(3, c.getString(3));  // deleted_at
                ps.executeUpdate();
                n++;
            }
            log.info("deleted_records: pushed " + n);
            return n;
        }
    }

    // ════════════════════════════════════════════════════════════════════
    // PULL — per table (remote Postgres → local SQLite replace-into)
    // ════════════════════════════════════════════════════════════════════

    private int pullCashBooks(Connection remote, SQLiteDatabase local, String fromStr) throws Exception {
        String sql = "SELECT id, name, description, created_at, is_active, updated_at FROM cash_books"
                + (fromStr != null ? " WHERE updated_at>=?" : "");
        int n = 0;
        try (PreparedStatement ps = prep(remote, sql, fromStr); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ContentValues cv = new ContentValues();
                cv.put("id", rs.getInt("id"));
                cv.put("name", rs.getString("name"));
                cv.put("description", rs.getString("description"));
                cv.put("created_at", strTs(rs, "created_at"));
                cv.put("is_active", rs.getBoolean("is_active") ? 1 : 0);
                cv.put("updated_at", strTs(rs, "updated_at"));
                local.insertWithOnConflict("cash_books", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                n++;
            }
        }
        log.info("cash_books: pulled " + n);
        return n;
    }

    private int pullCategories(Connection remote, SQLiteDatabase local, String fromStr) throws Exception {
        String sql = "SELECT id, name, type, created_at, updated_at, book_id FROM categories"
                + (fromStr != null ? " WHERE updated_at>=?" : "");
        int n = 0;
        try (PreparedStatement ps = prep(remote, sql, fromStr); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ContentValues cv = new ContentValues();
                cv.put("id", rs.getInt("id"));
                cv.put("name", rs.getString("name"));
                cv.put("type", rs.getString("type"));
                cv.put("created_at", strTs(rs, "created_at"));
                cv.put("updated_at", strTs(rs, "updated_at"));
                int bookId = rs.getInt("book_id");
                if (rs.wasNull()) cv.putNull("book_id");
                else cv.put("book_id", bookId);
                local.insertWithOnConflict("categories", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                n++;
            }
        }
        log.info("categories: pulled " + n);
        return n;
    }

    private int pullSubCategories(Connection remote, SQLiteDatabase local, String fromStr) throws Exception {
        String sql = "SELECT sub_categories_id, name, category_id, created_at, updated_at FROM sub_categories"
                + (fromStr != null ? " WHERE updated_at>=?" : "");
        int n = 0;
        try (PreparedStatement ps = prep(remote, sql, fromStr); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ContentValues cv = new ContentValues();
                cv.put("id", rs.getInt("sub_categories_id"));
                cv.put("name", rs.getString("name"));
                cv.put("category_id", rs.getInt("category_id"));
                cv.put("created_at", strTs(rs, "created_at"));
                cv.put("updated_at", strTs(rs, "updated_at"));
                local.insertWithOnConflict("sub_categories", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                n++;
            }
        }
        log.info("sub_categories: pulled " + n);
        return n;
    }

    private int pullColumnDefinitions(Connection remote, SQLiteDatabase local, String fromStr) throws Exception {
        String sql = "SELECT id, col_name, col_key, type, created_at, updated_at FROM column_definitions"
                + (fromStr != null ? " WHERE updated_at>=?" : "");
        int n = 0;
        try (PreparedStatement ps = prep(remote, sql, fromStr); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ContentValues cv = new ContentValues();
                cv.put("id", rs.getInt("id"));
                cv.put("col_name", rs.getString("col_name"));
                cv.put("col_key", rs.getString("col_key"));
                cv.put("type", rs.getString("type"));
                cv.put("created_at", strTs(rs, "created_at"));
                cv.put("updated_at", strTs(rs, "updated_at"));
                local.insertWithOnConflict("column_definitions", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                n++;
            }
        }
        log.info("column_definitions: pulled " + n);
        return n;
    }

    private int pullTransactions(Connection remote, SQLiteDatabase local, String fromStr) throws Exception {
        String sql = "SELECT id, type, txn_datetime, amount, category_id, note, created_at, updated_at, "
                + "sub_categories_id, book_id, payment_type FROM transactions" + (fromStr != null ? " WHERE updated_at>=? Order by id" : " Order by id");
        int n = 0;
        log.info("Transactions : fromStr ==>> " + fromStr);
        try (PreparedStatement ps = prep(remote, sql, fromStr); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ContentValues cv = new ContentValues();
                cv.put("id", rs.getInt("id"));
                cv.put("type", rs.getString("type"));
                cv.put("txn_datetime", strTs(rs, "txn_datetime"));
                cv.put("amount", rs.getBigDecimal("amount").toPlainString());
                cv.put("category_id", rs.getInt("category_id"));
                cv.put("note", rs.getString("note"));
                cv.put("created_at", strTs(rs, "created_at"));
                cv.put("updated_at", strTs(rs, "updated_at"));
                int subCat = rs.getInt("sub_categories_id");
                if (rs.wasNull()) cv.putNull("sub_categories_id");
                else cv.put("sub_categories_id", subCat);
                cv.put("book_id", rs.getInt("book_id"));
                cv.put("payment_type", rs.getString("payment_type"));
                cv.put("synced", 1);
//                local.insertWithOnConflict("transactions", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                try {
                    // Normal Insert/Replace
                    local.insertWithOnConflict("transactions", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                } catch (Exception e) {
                    // 🚨 பிழை தரும் குறிப்பிட்ட Record-ன் விவரங்களை Log-ல் அச்சிடும்:
                    log.error("FAILED_ROW --> ==========================================");
                    log.error("FAILED_ROW --> ❌ Foreign Key Failed for Transaction ID: " + cv.get("id"));
                    log.error("FAILED_ROW -->    -> cash_book_id : " + cv.get("cash_book_id"));
                    log.error("FAILED_ROW -->    -> category_id  : " + cv.get("category_id"));
                    log.error("FAILED_ROW -->    -> amount       : " + cv.get("amount"));
                    log.error("FAILED_ROW --> ==========================================");

                    // பிழையைக் காட்டிய பிறகு மேலதிக தகவலுக்கு இந்த Exception-ஐ throw செய்யலாம்
                    throw e;
                }
//                log.info("transaction id : " + rs.getInt("id"));
                n++;
            }
        } catch (Exception e) {
            log.error("Transaction insert error : " + e.getMessage());
        }
        log.info("transactions: pulled " + n);
        return n;
    }

    private int pullTransactionCustomValues(Connection remote, SQLiteDatabase local, String fromStr) throws Exception {
        String sql = "SELECT id, transaction_id, col_def_id, value, created_at, updated_at FROM transaction_custom_values"
                + (fromStr != null ? " WHERE updated_at>=?" : "");
        int n = 0;
        try (PreparedStatement ps = prep(remote, sql, fromStr); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ContentValues cv = new ContentValues();
                cv.put("id", rs.getInt("id"));
                cv.put("transaction_id", rs.getInt("transaction_id"));
                cv.put("col_def_id", rs.getInt("col_def_id"));
                cv.put("value", rs.getString("value"));
                cv.put("created_at", strTs(rs, "created_at"));
                cv.put("updated_at", strTs(rs, "updated_at"));
                local.insertWithOnConflict("transaction_custom_values", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                n++;
            }
        }
        log.info("transaction_custom_values: pulled " + n);
        return n;
    }

    private int pullTransactionAuditLog(Connection remote, SQLiteDatabase local, String fromStr) throws Exception {
        String sql = "SELECT id, transaction_id, action, changed_by, changed_at, field_name, old_value, new_value, "
                + "note, created_at, updated_at FROM transaction_audit_log" + (fromStr != null ? " WHERE updated_at>=?" : "");
        int n = 0;
        try (PreparedStatement ps = prep(remote, sql, fromStr); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ContentValues cv = new ContentValues();
                cv.put("id", rs.getInt("id"));
                cv.put("transaction_id", rs.getInt("transaction_id"));
                cv.put("action", rs.getString("action"));
                cv.put("changed_by", rs.getString("changed_by"));
                cv.put("changed_at", strTs(rs, "changed_at"));
                cv.put("field_name", rs.getString("field_name"));
                cv.put("old_value", rs.getString("old_value"));
                cv.put("new_value", rs.getString("new_value"));
                cv.put("note", rs.getString("note"));
                cv.put("created_at", strTs(rs, "created_at"));
                cv.put("updated_at", strTs(rs, "updated_at"));
                local.insertWithOnConflict("transaction_audit_log", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                n++;
            }
        }
        log.info("transaction_audit_log: pulled " + n);
        return n;
    }

    private int pullTransactionReceipts(Connection remote, SQLiteDatabase local, String fromStr) throws Exception {
        // file_data is only returned for legacy rows that have no storage_path yet
        String sql = "SELECT id, transaction_id, file_name, file_type, "
                + "CASE WHEN storage_path IS NULL THEN file_data END AS file_data, "
                + "file_size, storage_path, uploaded_at, created_at, updated_at "
                + "FROM transaction_receipts" + (fromStr != null ? " WHERE updated_at>=?" : "");
        int n = 0;
        try (PreparedStatement ps = prep(remote, sql, fromStr); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String path = rs.getString("storage_path");
                byte[] data = rs.getBytes("file_data");
                // Nothing usable in the cloud row; skip so a local copy is never overwritten with NULL
                if (path == null && data == null) continue;
                ContentValues cv = new ContentValues();
                cv.put("id", rs.getInt("id"));
                cv.put("transaction_id", rs.getInt("transaction_id"));
                cv.put("file_name", rs.getString("file_name"));
                cv.put("file_type", rs.getString("file_type"));
                cv.put("file_data", data);
                cv.put("storage_path", path);
                cv.put("file_size", rs.getLong("file_size"));
                cv.put("uploaded_at", strTs(rs, "uploaded_at"));
                cv.put("created_at", strTs(rs, "created_at"));
                cv.put("updated_at", strTs(rs, "updated_at"));
                local.insertWithOnConflict("transaction_receipts", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                n++;
            }
        }
        log.info("transaction_receipts: pulled " + n);
        return n;
    }

    private int pullBackupHistory(Connection remote, SQLiteDatabase local, String fromStr) throws Exception {
        String sql = "SELECT id, file_name, file_path, file_size_bytes, backup_type, status, description, "
                + "income_count, expense_count, created_at, backupmode, external_id, updated_at FROM backup_history"
                + (fromStr != null ? " WHERE updated_at>=?" : "");
        int n = 0;
        try (PreparedStatement ps = prep(remote, sql, fromStr); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ContentValues cv = new ContentValues();
                cv.put("id", rs.getInt("id"));
                cv.put("file_name", rs.getString("file_name"));
                cv.put("file_path", rs.getString("file_path"));
                cv.put("file_size_bytes", rs.getLong("file_size_bytes"));
                cv.put("backup_type", rs.getString("backup_type"));
                cv.put("status", rs.getString("status"));
                cv.put("description", rs.getString("description"));
                cv.put("income_count", rs.getInt("income_count"));
                cv.put("expense_count", rs.getInt("expense_count"));
                cv.put("created_at", strTs(rs, "created_at"));
                cv.put("backup_mode", rs.getString("backupmode"));
                cv.put("external_id", rs.getString("external_id"));
                cv.put("updated_at", strTs(rs, "updated_at"));
                local.insertWithOnConflict("backup_history", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                n++;
            }
        }
        log.info("backup_history: pulled " + n);
        return n;
    }

    private int pullBudgets(Connection remote, SQLiteDatabase local, String fromStr) throws Exception {
        String sql = "SELECT id, book_id, year, month, overall_limit, created_at, updated_at FROM budgets"
                + (fromStr != null ? " WHERE updated_at>=?" : "");
        int n = 0;
        try (PreparedStatement ps = prep(remote, sql, fromStr); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ContentValues cv = new ContentValues();
                cv.put("id", rs.getInt("id"));
                cv.put("book_id", rs.getInt("book_id"));
                cv.put("year", rs.getInt("year"));
                cv.put("month", rs.getInt("month"));
                cv.put("overall_limit", rs.getDouble("overall_limit"));
                cv.put("created_at", strTs(rs, "created_at"));
                cv.put("updated_at", strTs(rs, "updated_at"));
                local.insertWithOnConflict("budgets", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                n++;
            }
        }
        log.info("budgets: pulled " + n);
        return n;
    }

    private int pullBudgetCategories(Connection remote, SQLiteDatabase local, String fromStr) throws Exception {
        String sql = "SELECT id, budget_id, category_id, cat_limit, alert_pct, created_at, updated_at FROM budget_categories"
                + (fromStr != null ? " WHERE updated_at>=?" : "");
        int n = 0;
        try (PreparedStatement ps = prep(remote, sql, fromStr); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ContentValues cv = new ContentValues();
                cv.put("id", rs.getInt("id"));
                cv.put("budget_id", rs.getInt("budget_id"));
                cv.put("category_id", rs.getInt("category_id"));
                cv.put("cat_limit", rs.getDouble("cat_limit"));
                cv.put("alert_pct", rs.getInt("alert_pct"));
                cv.put("created_at", strTs(rs, "created_at"));
                cv.put("updated_at", strTs(rs, "updated_at"));
                local.insertWithOnConflict("budget_categories", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                n++;
            }
        }
        log.info("budget_categories: pulled " + n);
        return n;
    }

    private int pullSchedulers(Connection remote, SQLiteDatabase local, String fromStr) throws Exception {
        String sql = "SELECT id, name, display_name, enabled, repeat_type, repeat_days, run_hour, run_minute, "
                + "last_run_at, last_run_status, last_run_msg, next_run_at, created_at, updated_at, consecutive_failures FROM schedulers"
                + (fromStr != null ? " WHERE updated_at>=?" : "");
        int n = 0;
        try (PreparedStatement ps = prep(remote, sql, fromStr); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ContentValues cv = new ContentValues();
                cv.put("id", rs.getInt("id"));
                cv.put("name", rs.getString("name"));
                cv.put("display_name", rs.getString("display_name"));
                cv.put("enabled", rs.getBoolean("enabled") ? 1 : 0);
                cv.put("repeat_type", rs.getString("repeat_type"));
                cv.put("repeat_days", rs.getString("repeat_days"));
                cv.put("run_hour", rs.getInt("run_hour"));
                cv.put("run_minute", rs.getInt("run_minute"));
                cv.put("last_run_at", strTs(rs, "last_run_at"));
                cv.put("last_run_status", rs.getString("last_run_status"));
                cv.put("last_run_msg", rs.getString("last_run_msg"));
                cv.put("next_run_at", strTs(rs, "next_run_at"));
                cv.put("created_at", strTs(rs, "created_at"));
                cv.put("updated_at", strTs(rs, "updated_at"));
                cv.put("consecutive_failures", rs.getInt("consecutive_failures"));
                local.insertWithOnConflict("schedulers", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                n++;
            }
        }
        log.info("schedulers: pulled " + n);
        return n;
    }

    private int pullSchedulerLog(Connection remote, SQLiteDatabase local, String fromStr) throws Exception {
        String sql = "SELECT id, scheduler_id, started_at, finished_at, status, message, rows_synced, created_at, "
                + "updated_at FROM scheduler_log" + (fromStr != null ? " WHERE updated_at>=?" : "");
        int n = 0;
        try (PreparedStatement ps = prep(remote, sql, fromStr); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ContentValues cv = new ContentValues();
                cv.put("id", rs.getInt("id"));
                cv.put("scheduler_id", rs.getInt("scheduler_id"));
                cv.put("started_at", strTs(rs, "started_at"));
                cv.put("finished_at", strTs(rs, "finished_at"));
                cv.put("status", rs.getString("status"));
                cv.put("message", rs.getString("message"));
                cv.put("rows_synced", rs.getInt("rows_synced"));
                cv.put("created_at", strTs(rs, "created_at"));
                cv.put("updated_at", strTs(rs, "updated_at"));
                local.insertWithOnConflict("scheduler_log", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                n++;
            }
        }
        log.info("scheduler_log: pulled " + n);
        return n;
    }

    // ════════════════════════════════════════════════════════════════════
    // PULL — newly-added tables (were missing sync coverage entirely)
    // ════════════════════════════════════════════════════════════════════

    private int pullPaymentTypes(Connection remote, SQLiteDatabase local, String fromStr) throws Exception {
        String sql = "SELECT id, name, is_default, created_at, updated_at FROM payment_types"
                + (fromStr != null ? " WHERE updated_at>=?" : "");
        int n = 0;
        try (PreparedStatement ps = prep(remote, sql, fromStr); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ContentValues cv = new ContentValues();
                cv.put("id", rs.getInt("id"));
                cv.put("name", rs.getString("name"));
                cv.put("is_default", rs.getBoolean("is_default") ? 1 : 0);
                cv.put("created_at", strTs(rs, "created_at"));
                cv.put("updated_at", strTs(rs, "updated_at"));
                local.insertWithOnConflict("payment_types", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                n++;
            }
        }
        log.info("payment_types: pulled " + n);
        return n;
    }

    private int pullKeywordMappings(Connection remote, SQLiteDatabase local, String fromStr) throws Exception {
        String sql = "SELECT id, keyword, type, category_id, sub_category_id, book_id, created_at, updated_at FROM keyword_mappings"
                + (fromStr != null ? " WHERE updated_at>=?" : "");
        int n = 0;
        try (PreparedStatement ps = prep(remote, sql, fromStr); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ContentValues cv = new ContentValues();
                cv.put("id", rs.getInt("id"));
                cv.put("keyword", rs.getString("keyword"));
                cv.put("type", rs.getString("type"));
                cv.put("category_id", rs.getInt("category_id"));
                int subCat = rs.getInt("sub_category_id");
                if (rs.wasNull()) cv.putNull("sub_category_id");
                else cv.put("sub_category_id", subCat);
                int bookId = rs.getInt("book_id");
                if (rs.wasNull()) cv.putNull("book_id");
                else cv.put("book_id", bookId);
                cv.put("created_at", strTs(rs, "created_at"));
                cv.put("updated_at", strTs(rs, "updated_at"));
                local.insertWithOnConflict("keyword_mappings", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                n++;
            }
        }
        log.info("keyword_mappings: pulled " + n);
        return n;
    }

    private int pullEvents(Connection remote, SQLiteDatabase local, String fromStr) throws Exception {
        String sql = "SELECT id, name, offset_direction, offset_days, header, created_at, updated_at FROM events"
                + (fromStr != null ? " WHERE updated_at>=?" : "");
        int n = 0;
        try (PreparedStatement ps = prep(remote, sql, fromStr); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ContentValues cv = new ContentValues();
                cv.put("id", rs.getInt("id"));
                cv.put("name", rs.getString("name"));
                cv.put("offset_direction", rs.getString("offset_direction"));
                cv.put("offset_days", rs.getInt("offset_days"));
                cv.put("header", rs.getString("header"));
                cv.put("created_at", strTs(rs, "created_at"));
                cv.put("updated_at", strTs(rs, "updated_at"));
                local.insertWithOnConflict("events", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                n++;
            }
        }
        log.info("events: pulled " + n);
        return n;
    }

    private int pullReminders(Connection remote, SQLiteDatabase local, String fromStr) throws Exception {
        String sql = "SELECT id, name, offset_value, offset_unit, time_hour, time_minute, created_at, updated_at FROM reminders"
                + (fromStr != null ? " WHERE updated_at>=?" : "");
        int n = 0;
        try (PreparedStatement ps = prep(remote, sql, fromStr); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ContentValues cv = new ContentValues();
                cv.put("id", rs.getInt("id"));
                cv.put("name", rs.getString("name"));
                cv.put("offset_value", rs.getInt("offset_value"));
                cv.put("offset_unit", rs.getString("offset_unit"));
                cv.put("time_hour", rs.getInt("time_hour"));
                cv.put("time_minute", rs.getInt("time_minute"));
                cv.put("created_at", strTs(rs, "created_at"));
                cv.put("updated_at", strTs(rs, "updated_at"));
                local.insertWithOnConflict("reminders", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                n++;
            }
        }
        log.info("reminders: pulled " + n);
        return n;
    }

    private int pullEventReminders(Connection remote, SQLiteDatabase local, String fromStr) throws Exception {
        String sql = "SELECT id, event_id, reminder_id, type, created_at, updated_at FROM event_reminders"
                + (fromStr != null ? " WHERE updated_at>=?" : "");
        int n = 0;
        try (PreparedStatement ps = prep(remote, sql, fromStr); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ContentValues cv = new ContentValues();
                cv.put("id", rs.getInt("id"));
                cv.put("event_id", rs.getInt("event_id"));
                cv.put("reminder_id", rs.getInt("reminder_id"));
                cv.put("type", rs.getString("type"));
                cv.put("created_at", strTs(rs, "created_at"));
                cv.put("updated_at", strTs(rs, "updated_at"));
                local.insertWithOnConflict("event_reminders", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                n++;
            }
        }
        log.info("event_reminders: pulled " + n);
        return n;
    }

    private int pullTasks(Connection remote, SQLiteDatabase local, String fromStr) throws Exception {
        String sql = "SELECT id, name, task_datetime, description, color, google_event_id, created_at, updated_at FROM tasks"
                + (fromStr != null ? " WHERE updated_at>=?" : "");
        int n = 0;
        try (PreparedStatement ps = prep(remote, sql, fromStr); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ContentValues cv = new ContentValues();
                cv.put("id", rs.getInt("id"));
                cv.put("name", rs.getString("name"));
                cv.put("task_datetime", strTs(rs, "task_datetime"));
                cv.put("description", rs.getString("description"));
                cv.put("color", rs.getString("color"));
                cv.put("google_event_id", rs.getString("google_event_id"));
                cv.put("created_at", strTs(rs, "created_at"));
                cv.put("updated_at", strTs(rs, "updated_at"));
                cv.put("synced", 1);
                local.insertWithOnConflict("tasks", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                n++;
            }
        }
        log.info("tasks: pulled " + n);
        return n;
    }

    private int pullTaskEvents(Connection remote, SQLiteDatabase local, String fromStr) throws Exception {
        String sql = "SELECT id, task_id, event_id, created_at, updated_at FROM task_events"
                + (fromStr != null ? " WHERE updated_at>=?" : "");
        int n = 0;
        try (PreparedStatement ps = prep(remote, sql, fromStr); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ContentValues cv = new ContentValues();
                cv.put("id", rs.getInt("id"));
                cv.put("task_id", rs.getInt("task_id"));
                cv.put("event_id", rs.getInt("event_id"));
                cv.put("created_at", strTs(rs, "created_at"));
                cv.put("updated_at", strTs(rs, "updated_at"));
                local.insertWithOnConflict("task_events", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                n++;
            }
        }
        log.info("task_events: pulled " + n);
        return n;
    }

    private int pullTaskAlarms(Connection remote, SQLiteDatabase local, String fromStr) throws Exception {
        String sql = "SELECT id, task_id, event_reminder_id, request_code, trigger_at, type, created_at, updated_at FROM task_alarms"
                + (fromStr != null ? " WHERE updated_at>=?" : "");
        int n = 0;
        try (PreparedStatement ps = prep(remote, sql, fromStr); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ContentValues cv = new ContentValues();
                cv.put("id", rs.getInt("id"));
                cv.put("task_id", rs.getInt("task_id"));
                cv.put("event_reminder_id", rs.getInt("event_reminder_id"));
                cv.put("request_code", rs.getInt("request_code"));
                cv.put("trigger_at", strTs(rs, "trigger_at"));
                cv.put("type", rs.getString("type"));
                cv.put("created_at", strTs(rs, "created_at"));
                cv.put("updated_at", strTs(rs, "updated_at"));
                local.insertWithOnConflict("task_alarms", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                n++;
            }
        }
        log.info("task_alarms: pulled " + n);
        return n;
    }

    /**
     * No created_at column — filtered by updated_at only.
     */
    private int pullBudgetAllocationTemplate(Connection remote, SQLiteDatabase local, String fromStr) throws Exception {
        String sql = "SELECT id, book_id, category_id, percent, default_overall_limit, updated_at FROM budget_allocation_template"
                + (fromStr != null ? " WHERE updated_at>=?" : "");
        int n = 0;
        try (PreparedStatement ps = prep(remote, sql, fromStr); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ContentValues cv = new ContentValues();
                cv.put("id", rs.getInt("id"));
                cv.put("book_id", rs.getInt("book_id"));
                cv.put("category_id", rs.getInt("category_id"));
                cv.put("percent", rs.getDouble("percent"));
                double defLimit = rs.getDouble("default_overall_limit");
                if (rs.wasNull()) cv.putNull("default_overall_limit");
                else cv.put("default_overall_limit", defLimit);
                cv.put("updated_at", strTs(rs, "updated_at"));
                local.insertWithOnConflict("budget_allocation_template", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                n++;
            }
        }
        log.info("budget_allocation_template: pulled " + n);
        return n;
    }

    /**
     * No updated_at column — filtered by deleted_at instead.
     */
    private int pullRecycleBin(Connection remote, SQLiteDatabase local, String fromStr) throws Exception {
        String sql = "SELECT id, table_name, record_id, book_id, record_json, deleted_at FROM recycle_bin"
                + (fromStr != null ? " WHERE deleted_at>=?" : "");
        int n = 0;
        try (PreparedStatement ps = prep(remote, sql, fromStr); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ContentValues cv = new ContentValues();
                cv.put("id", rs.getInt("id"));
                cv.put("table_name", rs.getString("table_name"));
                cv.put("record_id", rs.getInt("record_id"));
                int bookId = rs.getInt("book_id");
                if (rs.wasNull()) cv.putNull("book_id");
                else cv.put("book_id", bookId);
                cv.put("record_json", rs.getString("record_json"));
                cv.put("deleted_at", strTs(rs, "deleted_at"));
                local.insertWithOnConflict("recycle_bin", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                n++;
            }
        }
        log.info("recycle_bin: pulled " + n);
        return n;
    }

    /**
     * No updated_at column — filtered by deleted_at instead.
     */
    private int pullDeletedRecords(Connection remote, SQLiteDatabase local, String fromStr) throws Exception {
        String sql = "SELECT id, table_name, record_id, deleted_at FROM deleted_records"
                + (fromStr != null ? " WHERE deleted_at>=?" : "");
        int n = 0;
        try (PreparedStatement ps = prep(remote, sql, fromStr); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ContentValues cv = new ContentValues();
                cv.put("id", rs.getInt("id"));
                cv.put("table_name", rs.getString("table_name"));
                cv.put("record_id", rs.getInt("record_id"));
                cv.put("deleted_at", strTs(rs, "deleted_at"));
                cv.put("synced", 1);
                local.insertWithOnConflict("deleted_records", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                n++;
            }
        }
        log.info("deleted_records: pulled " + n);
        return n;
    }

    private int pushSettlementLinks(SQLiteDatabase local, Connection remote) throws Exception {
        String sel = "SELECT id, settlement_txn_id, linked_txn_id, amount, created_at FROM settlement_links";
        String sql = "INSERT INTO settlement_links (id, settlement_txn_id, linked_txn_id, amount, created_at) "
                + "VALUES (?, ?, ?, ?, ?::timestamp) ON CONFLICT (id) DO UPDATE SET "
                + "settlement_txn_id=EXCLUDED.settlement_txn_id, linked_txn_id=EXCLUDED.linked_txn_id, "
                + "amount=EXCLUDED.amount, created_at=EXCLUDED.created_at";
        try (Cursor c = rawQuery(local, sel, null); PreparedStatement ps = remote.prepareStatement(sql)) {
            int n = 0;
            while (c.moveToNext()) {
                ps.setLong(1, c.getLong(0));
                ps.setLong(2, c.getLong(1));
                ps.setLong(3, c.getLong(2));
                ps.setDouble(4, c.getDouble(3));
                ps.setString(5, safeTs(c.getString(4)));
                ps.executeUpdate();
                n++;
            }
            log.info("settlement_links: pushed " + n);
            return n;
        }
    }

    private int pullSettlementLinks(Connection remote, SQLiteDatabase local) throws Exception {
        String sql = "SELECT id, settlement_txn_id, linked_txn_id, amount, created_at FROM settlement_links";
        int n = 0;
        try (PreparedStatement ps = prep(remote, sql, null); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ContentValues cv = new ContentValues();
                cv.put("id", rs.getInt("id"));
                cv.put("settlement_txn_id", rs.getInt("settlement_txn_id"));
                cv.put("linked_txn_id", rs.getInt("linked_txn_id"));
                cv.put("amount", rs.getDouble("amount"));
                cv.put("created_at", strTs(rs, "created_at"));
                local.insertWithOnConflict("settlement_links", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                n++;
            }
        }
        log.info("settlement_links: pulled " + n);
        return n;
    }

    private int pushPassbookEntries(SQLiteDatabase local, Connection remote) throws Exception {
        String sel = "SELECT sms_id, type, amount, sender, raw_body, remark, payment_type, timestamp_millis, copied FROM passbook_entries";
        String sql = "INSERT INTO passbook_entries (sms_id, type, amount, sender, raw_body, remark, payment_type, timestamp_millis, copied) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (sms_id) DO UPDATE SET "
                + "type=EXCLUDED.type, amount=EXCLUDED.amount, sender=EXCLUDED.sender, raw_body=EXCLUDED.raw_body, "
                + "remark=EXCLUDED.remark, payment_type=EXCLUDED.payment_type, timestamp_millis=EXCLUDED.timestamp_millis, "
                + "copied=EXCLUDED.copied";
        log.info("Starting passbook_entries push...");
        if (!CloudKeyring.isCloudReady()) {      // passphrase not verified against the cloud: never upload bank SMS data
            log.warn("passbook_entries NOT synced — " + CloudKeyring.lastError());
            return 0;
        }
        PassbookVault.encryptPending(local);     // every local row is ciphertext before it leaves the phone
        try (Cursor c = rawQuery(local, sel, null); PreparedStatement ps = remote.prepareStatement(sql)) {
            int n = 0;
            int pending = 0;
            while (c.moveToNext()) {
                ps.setLong(1, c.getLong(0));
                ps.setString(2, c.getString(1));     // already ciphertext: copied as-is
                ps.setString(3, c.getString(2));
                ps.setString(4, c.getString(3));
                ps.setString(5, c.getString(4));
                ps.setString(6, c.getString(5));
                ps.setString(7, c.getString(6));
                ps.setLong(8, c.getLong(7));
                ps.setInt(9, c.getInt(8));
                ps.addBatch();
                n++;
                if (++pending >= 200) {
                    ps.executeBatch();
                    pending = 0;
                }
            }
            if (pending > 0) ps.executeBatch();
            log.info("passbook_entries: pushed " + n);
            return n;
        }
    }

    private int pullPassbookEntries(Connection remote, SQLiteDatabase local) throws Exception {
        if (!CloudKeyring.isCloudReady()) {
            log.warn("passbook_entries NOT pulled — " + CloudKeyring.lastError());
            return 0;
        }
        String sql = "SELECT sms_id, type, amount, sender, raw_body, remark, payment_type, timestamp_millis, copied FROM passbook_entries";
        int n = 0;
        try (PreparedStatement ps = prep(remote, sql, null); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ContentValues cv = new ContentValues();
                cv.put("sms_id", rs.getLong("sms_id"));
                cv.put("type", rs.getString("type"));              // ciphertext is stored as-is; only the UI decrypts
                cv.put("amount", rs.getString("amount"));
                cv.put("sender", rs.getString("sender"));
                cv.put("raw_body", rs.getString("raw_body"));
                cv.put("remark", rs.getString("remark"));
                cv.put("payment_type", rs.getString("payment_type"));
                cv.put("timestamp_millis", rs.getLong("timestamp_millis"));
                cv.put("copied", rs.getInt("copied"));
                local.insertWithOnConflict("passbook_entries", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                n++;
            }
        }
        PassbookVault.encryptPending(local);     // old plaintext rows still in the cloud get encrypted on the phone
        log.info("passbook_entries: pulled " + n);
        return n;
    }

    private int pushAiChatMessages(SQLiteDatabase local, Connection remote) throws Exception {
        String sel = "SELECT id, role, content, attachment_path, attachment_name, chart_path, provider, created_at, session_id FROM ai_chat_messages";
        String sql = "INSERT INTO ai_chat_messages (id, role, content, attachment_path, attachment_name, chart_path, provider, created_at, session_id) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?::timestamp, ?) ON CONFLICT (id) DO UPDATE SET "
                + "role=EXCLUDED.role, content=EXCLUDED.content, attachment_path=EXCLUDED.attachment_path, "
                + "attachment_name=EXCLUDED.attachment_name, chart_path=EXCLUDED.chart_path, "
                + "provider=EXCLUDED.provider, created_at=EXCLUDED.created_at, session_id=EXCLUDED.session_id";
        try (Cursor c = rawQuery(local, sel, null); PreparedStatement ps = remote.prepareStatement(sql)) {
            int n = 0;
            while (c.moveToNext()) {
                ps.setLong(1, c.getLong(0));
                ps.setString(2, c.getString(1));
                ps.setString(3, c.getString(2));
                ps.setString(4, c.getString(3));
                ps.setString(5, c.getString(4));
                ps.setString(6, c.getString(5));
                ps.setString(7, c.getString(6));
                ps.setString(8, safeTs(c.getString(7)));
                ps.setString(9, c.getString(8) != null ? c.getString(8) : "default");
                ps.executeUpdate();
                n++;
            }
            log.info("ai_chat_messages: pushed " + n);
            return n;
        }
    }

    private int pullAiChatMessages(Connection remote, SQLiteDatabase local) throws Exception {
        String sql = "SELECT id, role, content, attachment_path, attachment_name, chart_path, provider, created_at, session_id FROM ai_chat_messages";
        int n = 0;
        try (PreparedStatement ps = prep(remote, sql, null); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ContentValues cv = new ContentValues();
                cv.put("id", rs.getInt("id"));
                cv.put("role", rs.getString("role"));
                cv.put("content", rs.getString("content"));
                cv.put("attachment_path", rs.getString("attachment_path"));
                cv.put("attachment_name", rs.getString("attachment_name"));
                cv.put("chart_path", rs.getString("chart_path"));
                cv.put("provider", rs.getString("provider"));
                cv.put("created_at", strTs(rs, "created_at"));
                String sessId = rs.getString("session_id");
                cv.put("session_id", sessId != null ? sessId : "default");
                local.insertWithOnConflict("ai_chat_messages", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                n++;
            }
        }
        log.info("ai_chat_messages: pulled " + n);
        return n;
    }

    private int pushImportLog(SQLiteDatabase local, Connection remote) throws Exception {
        String sel = "SELECT id, imported_at, action, total_rows, success_count, failed_count, status, message "
                + "FROM import_log ORDER BY id DESC LIMIT 500";
        String sql = "INSERT INTO import_log (id, imported_at, action, total_rows, success_count, failed_count, status, message) "
                + "VALUES (?, ?::timestamp, ?, ?, ?, ?, ?, ?) ON CONFLICT (id) DO UPDATE SET "
                + "imported_at=EXCLUDED.imported_at, action=EXCLUDED.action, total_rows=EXCLUDED.total_rows, "
                + "success_count=EXCLUDED.success_count, failed_count=EXCLUDED.failed_count, "
                + "status=EXCLUDED.status, message=EXCLUDED.message";
        try (Cursor c = rawQuery(local, sel, null); PreparedStatement ps = remote.prepareStatement(sql)) {
            int n = 0;
            while (c.moveToNext()) {
                ps.setLong(1, c.getLong(0));
                ps.setString(2, safeTs(c.getString(1)));
                ps.setString(3, c.getString(2));
                ps.setInt(4, c.getInt(3));
                ps.setInt(5, c.getInt(4));
                ps.setInt(6, c.getInt(5));
                ps.setString(7, c.getString(6));
                ps.setString(8, c.getString(7));
                ps.executeUpdate();
                n++;
            }
            log.info("import_log: pushed " + n);
            return n;
        }
    }

    private int pullImportLog(Connection remote, SQLiteDatabase local) throws Exception {
        String sql = "SELECT id, imported_at, action, total_rows, success_count, failed_count, status, message "
                + "FROM import_log ORDER BY id DESC LIMIT 500";
        int n = 0;
        try (PreparedStatement ps = prep(remote, sql, null); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ContentValues cv = new ContentValues();
                cv.put("id", rs.getLong("id"));
                cv.put("imported_at", strTs(rs, "imported_at"));
                cv.put("action", rs.getString("action"));
                cv.put("total_rows", rs.getInt("total_rows"));
                cv.put("success_count", rs.getInt("success_count"));
                cv.put("failed_count", rs.getInt("failed_count"));
                cv.put("status", rs.getString("status"));
                cv.put("message", rs.getString("message"));
                local.insertWithOnConflict("import_log", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                n++;
            }
        }
        log.info("import_log: pulled " + n);
        return n;
    }

    private int pushCardMappings(SQLiteDatabase local, Connection remote) throws Exception {
        String sel = "SELECT last4, payment_type FROM card_mappings";
        String sql = "INSERT INTO card_mappings (last4, payment_type) VALUES (?, ?) "
                + "ON CONFLICT (last4) DO UPDATE SET payment_type=EXCLUDED.payment_type";
        try (Cursor c = rawQuery(local, sel, null); PreparedStatement ps = remote.prepareStatement(sql)) {
            int n = 0;
            while (c.moveToNext()) {
                ps.setString(1, c.getString(0));
                ps.setString(2, c.getString(1));
                ps.executeUpdate();
                n++;
            }
            log.info("card_mappings: pushed " + n);
            return n;
        }
    }

    private int pullCardMappings(Connection remote, SQLiteDatabase local) throws Exception {
        String sql = "SELECT last4, payment_type FROM card_mappings";
        int n = 0;
        try (PreparedStatement ps = prep(remote, sql, null); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ContentValues cv = new ContentValues();
                cv.put("last4", rs.getString("last4"));
                cv.put("payment_type", rs.getString("payment_type"));
                local.insertWithOnConflict("card_mappings", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                n++;
            }
        }
        log.info("card_mappings: pulled " + n);
        return n;
    }

    // ════════════════════════════════════════════════════════════════════
    // Helpers
    // ════════════════════════════════════════════════════════════════════

    private Cursor rawQuery(SQLiteDatabase db, String sql, String fromStr) {
        return fromStr != null ? db.rawQuery(sql, new String[]{fromStr}) : db.rawQuery(sql, null);
    }

    private PreparedStatement prep(Connection conn, String sql, String fromStr) throws Exception {
        PreparedStatement ps = conn.prepareStatement(sql);
        if (fromStr != null) ps.setTimestamp(1, java.sql.Timestamp.valueOf(fromStr));
        return ps;
    }

    /**
     * Postgres timestamp → "yyyy-MM-dd HH:mm:ss" string, null-safe.
     */
    private String strTs(ResultSet rs, String col) throws Exception {
        java.sql.Timestamp ts = rs.getTimestamp(col);
        if (ts == null) return null;
        String s = ts.toString();
        return s.length() > 19 ? s.substring(0, 19) : s;
    }

    private void post(SyncCallback cb, String progress, boolean ok, String summary) {
        if (cb == null) return;
        mainHandler.post(() -> {
            cb.onProgress(progress);
            cb.onComplete(ok, summary);
        });
    }

    /**
     * Restores everything from cloud WITHOUT requiring an active book first —
     * used from MainActivity (book list) on a fresh install / after uninstall.
     * Simply a full (no fromDate) pull.
     */
//    public void restoreAllFromCloud(Context ctx, SyncCallback cb) {
//        fetchFromCloud(ctx, null, cb);
//    }
    public void restoreAllFromCloud(Context ctx, SyncCallback cb) {
        // Restore now goes through the Catalyst gateway (DB credentials stay in function env variables)
        CloudRestore.restoreAll(ctx, cb);
    }

    private static volatile boolean remoteSchemaReady = false;

    /**
     * Creates what the cloud needs. MUST run while the connection is still in autocommit.
     */
    private void ensureRemoteSchema(Connection remote) {
        if (remoteSchemaReady) return;
        String[] ddl = {
                "CREATE TABLE IF NOT EXISTS sync_meta (k VARCHAR(64) PRIMARY KEY, v TEXT NOT NULL)",
                // ciphertext is longer than the plain value, so these must be TEXT
                "ALTER TABLE passbook_entries ALTER COLUMN type TYPE TEXT USING type::text",
                "ALTER TABLE passbook_entries ALTER COLUMN amount TYPE TEXT USING amount::text",
                "ALTER TABLE passbook_entries ALTER COLUMN sender TYPE TEXT USING sender::text",
                "ALTER TABLE passbook_entries ALTER COLUMN raw_body TYPE TEXT USING raw_body::text",
                "ALTER TABLE passbook_entries ALTER COLUMN remark TYPE TEXT USING remark::text",
                "ALTER TABLE passbook_entries ALTER COLUMN payment_type TYPE TEXT USING payment_type::text",
                "CREATE TABLE IF NOT EXISTS import_log (id BIGINT PRIMARY KEY, imported_at TIMESTAMP, "
                        + "action TEXT, total_rows INTEGER, success_count INTEGER, failed_count INTEGER, "
                        + "status TEXT, message TEXT)",
                "CREATE TABLE IF NOT EXISTS card_mappings (last4 VARCHAR(8) PRIMARY KEY, payment_type TEXT NOT NULL)"
        };
        boolean allOk = true;
        for (String sql : ddl) {
            try (java.sql.Statement st = remote.createStatement()) {
                st.execute(sql);
            } catch (Exception e) {
                allOk = false;
                log.warn("Remote schema step failed (" + sql + "): " + e.getMessage());
            }
        }
        remoteSchemaReady = allOk;
    }

    /**
     * sync_meta access for CloudKeyring (salt + passphrase check live in the cloud).
     */
    private record JdbcMeta(Connection c) implements CloudKeyring.Meta {

        @Override
        public String get(String k) throws Exception {
            try (PreparedStatement ps = c.prepareStatement("SELECT v FROM sync_meta WHERE k=?")) {
                ps.setString(1, k);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getString(1) : null;
                }
            }
        }

        @Override
        public void putIfAbsent(String k, String v) throws Exception {
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO sync_meta(k, v) VALUES(?, ?) ON CONFLICT (k) DO NOTHING")) {
                ps.setString(1, k);
                ps.setString(2, v);
                ps.executeUpdate();
            }
        }
    }

    private void prepareCloudKey(Context ctx, Connection remote) {
        String err = CloudKeyring.prepare(new JdbcMeta(remote), CloudLock.get(ctx), CloudLock.getSalt(ctx));
        if (err == null) {
            if (CloudLock.getSalt(ctx) == null) CloudLock.setSalt(ctx, CloudKeyring.lastSalt());
        } else {
            log.warn("Cloud encryption not ready: " + err + " — passbook_entries will not sync");
            CloudLock.unlockLocal(ctx);      // the phone's own encrypted data must stay readable even when the cloud is not
        }
    }

    /**
     * Called from the Config dialog (background thread): creates/reads the shared salt and verifies the passphrase. Returns null on success.
     */
    public static String establishCloudKey(Context ctx, char[] pass) {
        try {
            DBConnection.getInstance().configureFromAppConfig(ctx);
            try (Connection remote = DBConnection.getInstance().getConnection()) {
                try (java.sql.Statement st = remote.createStatement()) {
                    st.execute("CREATE TABLE IF NOT EXISTS sync_meta (k VARCHAR(64) PRIMARY KEY, v TEXT NOT NULL)");
                }
                String err = CloudKeyring.prepare(new JdbcMeta(remote), pass, CloudLock.getSalt(ctx));
                if (err == null) CloudLock.setSalt(ctx, CloudKeyring.lastSalt());
                return err;
            }
        } catch (Exception e) {
            return "Could not reach the cloud database — connect to the internet and try again (" + e.getMessage() + ")";
        }
    }

    /**
     * Runs an optional table's push inside a savepoint so one failure can't abort the whole transaction.
     */
    private int optional(Connection remote, String label, java.util.concurrent.Callable<Integer> job) {
        java.sql.Savepoint sp = null;
        try {
            sp = remote.setSavepoint();
            int n = job.call();
            remote.releaseSavepoint(sp);
            return n;
        } catch (Exception e) {
            log.warn(label + " skipped/failed: " + e.getMessage());
            try {
                if (sp != null) remote.rollback(sp);
            } catch (Exception ignored) {
            }
            return 0;
        }
    }

    // ════════════════════════════════════════════════════════════════════
    // TOMBSTONES — make deletes stick in the cloud and on every device
    // ════════════════════════════════════════════════════════════════════

    /**
     * Children first. Also the whitelist for table_name coming from deleted_records.
     */
    private static final String[] DELETABLE_TABLES = {
            "transaction_receipts", "transactions", "sub_categories", "keyword_mappings",
            "budget_categories", "budgets", "categories", "column_definitions", "payment_types",
            "tasks", "events", "reminders", "cash_books", "recycle_bin"
    };

    /**
     * Column that tells whether a row was changed after it was deleted (null = no check).
     */
    private static String tsColumn(String table) {
        if ("recycle_bin".equals(table)) return "deleted_at";
        if ("transaction_receipts".equals(table)) return null;
        return "updated_at";
    }

    /**
     * Rows that point to the record being deleted. subPk = primary key column of sub_categories.
     */
    private static String[] childCleanup(String table, String subPk) {
        switch (table) {
            case "transactions":
                return new String[]{
                        "DELETE FROM transaction_custom_values WHERE transaction_id=?",
                        "DELETE FROM transaction_audit_log WHERE transaction_id=?",
                        "DELETE FROM transaction_receipts WHERE transaction_id=?"};
            case "categories":
                return new String[]{
                        "UPDATE transactions SET sub_categories_id=NULL WHERE sub_categories_id IN "
                                + "(SELECT " + subPk + " FROM sub_categories WHERE category_id=?)",
                        "UPDATE transactions SET category_id=NULL WHERE category_id=?",
                        "DELETE FROM sub_categories WHERE category_id=?",
                        "DELETE FROM budget_categories WHERE category_id=?",
                        "UPDATE keyword_mappings SET category_id=NULL WHERE category_id=?"};
            case "sub_categories":
                return new String[]{
                        "UPDATE transactions SET sub_categories_id=NULL WHERE sub_categories_id=?",
                        "UPDATE keyword_mappings SET sub_category_id=NULL WHERE sub_category_id=?"};
            case "column_definitions":
                return new String[]{"DELETE FROM transaction_custom_values WHERE col_def_id=?"};
            case "budgets":
                return new String[]{"DELETE FROM budget_categories WHERE budget_id=?"};
            case "events":
                return new String[]{"DELETE FROM event_reminders WHERE event_id=?",
                        "DELETE FROM task_events WHERE event_id=?"};
            case "reminders":
                return new String[]{"DELETE FROM event_reminders WHERE reminder_id=?"};
            case "tasks":
                return new String[]{"DELETE FROM task_events WHERE task_id=?",
                        "DELETE FROM task_alarms WHERE task_id=?"};
            default:
                return new String[0];
        }
    }

    /**
     * Older bin entries have no tombstone: create one when the source row is really gone.
     */
    private void backfillTombstones(SQLiteDatabase local) {
        String now = LocalDateTime.now().format(TS_FMT);
        for (String t : DELETABLE_TABLES) {
            if ("recycle_bin".equals(t)) continue;
            try {
                local.execSQL("INSERT OR IGNORE INTO deleted_records (table_name, record_id, deleted_at) "
                                + "SELECT r.table_name, r.record_id, ? FROM recycle_bin r WHERE r.table_name=? "
                                + "AND NOT EXISTS (SELECT 1 FROM " + t + " x WHERE x.id = r.record_id)",
                        new Object[]{now, t});
            } catch (Exception e) {
                log.warn("backfillTombstones(" + t + ") skipped: " + e.getMessage());
            }
        }
    }

    /**
     * {record_id, deleted_at} of every tombstone of one table.
     */
    private List<String[]> tombstones(SQLiteDatabase local, String table, String fromStr) {
        List<String[]> out = new ArrayList<>();
        String sql = "SELECT record_id, deleted_at FROM deleted_records WHERE table_name=?"
                + (fromStr != null ? " AND deleted_at>=?" : "");
        String[] args = fromStr != null ? new String[]{table, fromStr} : new String[]{table};
        String now = LocalDateTime.now().format(TS_FMT);
        try (Cursor c = local.rawQuery(sql, args)) {
            while (c.moveToNext()) {
                out.add(new String[]{String.valueOf(c.getLong(0)), c.isNull(1) ? now : c.getString(1)});
            }
        }
        return out;
    }

    private boolean localRowExists(SQLiteDatabase local, String table, int id) {
        try (Cursor c = local.rawQuery("SELECT 1 FROM " + table + " WHERE id=?",
                new String[]{String.valueOf(id)})) {
            return c.moveToFirst();
        } catch (Exception e) {
            return false;
        }
    }

    private int execId(Connection c, String sql, int id, String ts) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setInt(1, id);
            if (ts != null) ps.setString(2, ts);
            return ps.executeUpdate();
        }
    }

    /**
     * Runs one statement under its own savepoint, so a failure does not abort the push transaction.
     */
    private void execQuiet(Connection c, String sql, int id) {
        java.sql.Savepoint sp = null;
        try {
            sp = c.setSavepoint();
            execId(c, sql, id, null);
            c.releaseSavepoint(sp);
        } catch (Exception e) {
            try {
                if (sp != null) c.rollback(sp);
            } catch (Exception ignored) {
            }
            log.warn("tombstone cleanup skipped: " + e.getMessage());
        }
    }

    /**
     * Push side: delete in the cloud every record that was deleted here.
     */
    private int applyTombstonesRemote(SQLiteDatabase local, Connection remote, String fromStr) {
        int n = 0;
        for (String table : DELETABLE_TABLES) {
            String ts = tsColumn(table);
            String pk = "sub_categories".equals(table) ? "sub_categories_id" : "id";
            for (String[] t : tombstones(local, table, fromStr)) {
                int id = Integer.parseInt(t[0]);
                if (localRowExists(local, table, id)) continue;   // restored, or the id was reused
                java.sql.Savepoint sp = null;
                try {
                    sp = remote.setSavepoint();
                    for (String sql : childCleanup(table, "sub_categories_id"))
                        execQuiet(remote, sql, id);
                    String del = "DELETE FROM " + table + " WHERE " + pk + "=?"
                            + (ts != null ? " AND (" + ts + " IS NULL OR " + ts + " <= ?::timestamp)" : "");
                    int rows = execId(remote, del, id, ts != null ? t[1] : null);
                    if (rows > 0) {
                        remote.releaseSavepoint(sp);
                        n++;
                    } else {
                        remote.rollback(sp);   // nothing to delete, or changed after the delete: undo the cleanup
                    }
                } catch (Exception e) {
                    try {
                        if (sp != null) remote.rollback(sp);
                    } catch (Exception ignored) {
                    }
                    log.warn("cloud delete failed " + table + "#" + id + ": " + e.getMessage());
                }
            }
        }
        log.info("tombstones: deleted in cloud " + n);
        return n;
    }

    /**
     * Pull side: rows that the cloud sent back but were deleted here (or on another device).
     */
    private int applyTombstonesLocal(SQLiteDatabase local) {
        int n = 0;
        local.beginTransaction();
        try {
            for (String table : DELETABLE_TABLES) {
                String ts = tsColumn(table);
                for (String[] t : tombstones(local, table, null)) {
                    int id = Integer.parseInt(t[0]);
                    if (!shouldDeleteLocal(local, table, ts, id, t[1])) continue;
                    for (String sql : childCleanup(table, "id")) {
                        try {
                            local.execSQL(sql, new Object[]{id});
                        } catch (Exception ignored) {
                        }
                    }
                    try {
                        n += local.delete(table, "id=?", new String[]{String.valueOf(id)});
                    } catch (Exception e) {
                        log.warn("local delete failed " + table + "#" + id + ": " + e.getMessage());
                    }
                }
            }
            local.setTransactionSuccessful();
        } finally {
            local.endTransaction();
        }
        log.info("tombstones: removed locally " + n);
        return n;
    }

    /**
     * True when the row exists and was not changed after it was deleted.
     */
    private boolean shouldDeleteLocal(SQLiteDatabase local, String table, String ts, int id, String deletedAt) {
        if (ts != null) {
            try (Cursor c = local.rawQuery("SELECT " + ts + " FROM " + table + " WHERE id=?",
                    new String[]{String.valueOf(id)})) {
                if (!c.moveToFirst()) return false;
                String rowTs = c.isNull(0) ? null : c.getString(0);
                return rowTs == null || rowTs.compareTo(deletedAt) <= 0;
            } catch (Exception noTsColumn) {
                // fall through to the plain existence check
            }
        }
        return localRowExists(local, table, id);
    }

}