package android.database.sqlite;

import android.content.Context;

/** Opens the database once: configure, then create or upgrade to the version the app expects. */
public abstract class SQLiteOpenHelper {
  private final Context ctx;
  private final String name;
  private final int version;
  private volatile SQLiteDatabase db;

  public SQLiteOpenHelper(Context ctx, String name, Object factory, int version) {
    this.ctx = ctx;
    this.name = name;
    this.version = version;
  }

  public void setWriteAheadLoggingEnabled(boolean on) {}

  /** No lock once open: a caller that holds another lock must never wait here (that froze the TV once). */
  public SQLiteDatabase getWritableDatabase() {
    SQLiteDatabase d0 = db;
    if (d0 != null) return d0;
    return openOnce();
  }

  private synchronized SQLiteDatabase openOnce() {
    if (db != null) return db;
    java.io.File f = ctx.getDatabasePath(name);
    f.getParentFile().mkdirs();
    SQLiteDatabase d = new SQLiteDatabase(f.getAbsolutePath());
    onConfigure(d);
    int v = d.getVersion();
    if (v != version) {
      d.beginTransaction();
      try {
        if (v == 0) onCreate(d);
        else if (v < version) onUpgrade(d, v, version);
        else onDowngrade(d, v, version);
        d.setVersion(version);
        d.setTransactionSuccessful();
      } finally {
        d.endTransaction();
      }
    }
    onOpen(d);
    db = d;
    return d;
  }

  public SQLiteDatabase getReadableDatabase() { return getWritableDatabase(); }

  public synchronized void close() {
    if (db != null) db.close();
    db = null;
  }

  public String getDatabaseName() { return name; }

  public void onConfigure(SQLiteDatabase db) {}
  public abstract void onCreate(SQLiteDatabase db);
  public abstract void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion);
  public void onDowngrade(SQLiteDatabase db, int oldVersion, int newVersion) {
    throw new android.database.SQLException("Cannot downgrade database from version " + oldVersion + " to " + newVersion);
  }
  public void onOpen(SQLiteDatabase db) {}
}
