package android.database.sqlite;

import android.database.Cursor;

import java.io.Closeable;
import java.util.ArrayList;

/** A statement compiled once and run many times with new values (the import's inserts). */
public final class SQLiteStatement implements Closeable {
  private final SQLiteDatabase db;
  private final String sql;
  private final ArrayList<Object> args = new ArrayList<>();

  SQLiteStatement(SQLiteDatabase db, String sql) {
    this.db = db;
    this.sql = sql;
  }

  private void set(int index, Object v) {
    while (args.size() < index) args.add(null);
    args.set(index - 1, v);
  }

  public void bindLong(int index, long v) { set(index, v); }
  public void bindDouble(int index, double v) { set(index, v); }
  public void bindString(int index, String v) { if (v == null) throw new IllegalArgumentException("the bind value at index " + index + " is null"); set(index, v); }
  public void bindBlob(int index, byte[] v) { set(index, v); }
  public void bindNull(int index) { set(index, null); }
  public void clearBindings() { args.clear(); }

  public void bindAllArgsAsStrings(String[] a) {
    clearBindings();
    if (a != null) for (int i = 0; i < a.length; i++) set(i + 1, a[i]);
  }

  public void execute() { db.runUpdate(sql, args.toArray()); }
  public int executeUpdateDelete() { return db.runUpdate(sql, args.toArray()); }
  public long executeInsert() { return db.runInsert(sql, args.toArray()); }

  public long simpleQueryForLong() {
    try (Cursor c = db.runSelect(sql, args.toArray())) {
      if (!c.moveToFirst()) throw new android.database.SQLException("query returned no rows");
      return c.getLong(0);
    }
  }

  public String simpleQueryForString() {
    try (Cursor c = db.runSelect(sql, args.toArray())) {
      if (!c.moveToFirst()) throw new android.database.SQLException("query returned no rows");
      return c.getString(0);
    }
  }

  @Override public void close() {}
}
