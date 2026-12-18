package com.dualstack.lab;

import android.content.ContentValues;
import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import java.util.*;
import static com.dualstack.lab.TransferLog.*;

/** Serial, local-only transfer history. Diagnostics must also be readable when storage fills up. */
final class TransferHistory extends SQLiteOpenHelper {
    private boolean storageIssue;
    private final LinkedHashMap<String, Entry> pending = new LinkedHashMap<>();
    TransferHistory(Context context, String name) { super(context, name, null, 1); }
    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE history(id TEXT PRIMARY KEY, started INTEGER, action TEXT, state TEXT, name TEXT,"
                + " source TEXT, target TEXT, stage TEXT, routes TEXT, summary TEXT, error TEXT, elapsed INTEGER,"
                + " bytes INTEGER, previous TEXT, environment TEXT)");
    }
    @Override public void onUpgrade(SQLiteDatabase db, int from, int to) { }
    @Override public void onOpen(SQLiteDatabase db) {
        super.onOpen(db);
        db.execSQL("UPDATE history SET state=?,summary=? WHERE state=?",
                new Object[]{INTERRUPTED, "应用退出时未记录完成结果，请核对两侧文件", RUNNING});
    }
    void save(Entry row) {
        try {
            SQLiteDatabase db = getWritableDatabase();
            ContentValues data = new ContentValues();
            data.put("id", row.id()); data.put("started", row.started()); data.put("action", row.action());
            data.put("state", row.state()); data.put("name", row.name()); data.put("source", row.source());
            data.put("target", row.target()); data.put("stage", row.stage()); data.put("routes", row.routes());
            data.put("summary", row.summary()); data.put("error", row.error()); data.put("elapsed", row.elapsed());
            data.put("bytes", row.bytes()); data.put("previous", row.previous()); data.put("environment", row.environment());
            db.beginTransaction();
            try {
                if (db.replaceOrThrow("history", null, data) < 0) throw new IllegalStateException("日志写入失败");
                db.execSQL("DELETE FROM history WHERE rowid IN (SELECT rowid FROM history ORDER BY started DESC, rowid DESC LIMIT -1 OFFSET " + LIMIT + ")");
                db.setTransactionSuccessful();
            } finally { db.endTransaction(); }
            pending.remove(row.id());
        } catch (RuntimeException unavailable) {
            storageIssue = true;
            pending.put(row.id(), row);
            while (pending.size() > 20) pending.remove(pending.keySet().iterator().next());
        }
    }
    Entries entries() {
        Map<String, Entry> rows = new LinkedHashMap<>();
        try (var cursor = getWritableDatabase().rawQuery("SELECT * FROM history ORDER BY started DESC, rowid DESC LIMIT " + LIMIT, null)) {
            while (cursor.moveToNext()) {
                Entry row = new Entry(cursor.getString(0), cursor.getLong(1), cursor.getString(2), cursor.getString(3),
                        cursor.getString(4), cursor.getString(5), cursor.getString(6), cursor.getString(7), cursor.getString(8),
                        cursor.getString(9), cursor.getString(10), cursor.getLong(11), cursor.getLong(12),
                        cursor.getString(13), cursor.getString(14));
                rows.put(row.id(), row);
            }
        } catch (RuntimeException unavailable) { storageIssue = true; }
        rows.putAll(pending);
        List<Entry> result = new ArrayList<>(rows.values());
        result.sort(Comparator.comparingLong(Entry::started).reversed());
        return new Entries(List.copyOf(result.subList(0, Math.min(LIMIT, result.size()))), storageIssue);
    }
    void clear() {
        getWritableDatabase().delete("history", null, null);
        pending.clear();
        storageIssue = false;
    }
}
