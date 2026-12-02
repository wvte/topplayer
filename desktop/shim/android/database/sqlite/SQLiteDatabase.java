package android.database.sqlite;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.SQLException;

import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteOpenMode;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Android's SQLiteDatabase on top of SQLite over JDBC, with the same behaviour the TV code counts on:
 * <ul>
 * <li>one connection writes; a transaction holds it for its whole length and other writers wait their turn;</li>
 * <li>reads outside a transaction use their own connections (write-ahead log), so lists stay readable while an import
 * writes, and they see what is committed;</li>
 * <li>a thread inside its own transaction reads on the writing connection and sees its own changes;</li>
 * <li>nested transactions: the whole fails when one level was not marked successful.</li>
 * </ul>
 */
public final class SQLiteDatabase {
  public static final int CONFLICT_NONE = 0;
  public static final int CONFLICT_ROLLBACK = 1;
  public static final int CONFLICT_ABORT = 2;
  public static final int CONFLICT_FAIL = 3;
  public static final int CONFLICT_IGNORE = 4;
  public static final int CONFLICT_REPLACE = 5;
  private static final String[] CONFLICT = {"", " OR ROLLBACK", " OR ABORT", " OR FAIL", " OR IGNORE", " OR REPLACE"};
  private static final int MAX_READERS = 8;

  private final String path;
  private final Conn primary;
  private final ReentrantLock writeLock = new ReentrantLock(true);
  private final LinkedBlockingQueue<Conn> idleReaders = new LinkedBlockingQueue<>();
  private final AtomicInteger readers = new AtomicInteger();
  private final ThreadLocal<Tx> tx = new ThreadLocal<>();
  private volatile boolean open = true;

  /** A connection and its prepared statements (the most recent ones are kept). */
  static final class Conn {
    final Connection c;
    final LinkedHashMap<String, PreparedStatement> cache = new LinkedHashMap<String, PreparedStatement>(64, 0.75f, true) {
      @Override protected boolean removeEldestEntry(Map.Entry<String, PreparedStatement> e) {
        if (size() <= 80) return false;
        try { e.getValue().close(); } catch (Exception ignored) {}
        return true;
      }
    };

    Conn(Connection c) { this.c = c; }

    PreparedStatement prepare(String sql) throws java.sql.SQLException {
      PreparedStatement ps = cache.get(sql);
      if (ps == null || ps.isClosed()) {
        ps = c.prepareStatement(sql);
        cache.put(sql, ps);
      }
      return ps;
    }

    void forget(String sql) {
      PreparedStatement ps = cache.remove(sql);
      if (ps != null) try { ps.close(); } catch (Exception ignored) {}
    }
  }

  private static final class Tx {
    final ArrayList<Boolean> marked = new ArrayList<>();
    boolean failed;
  }

  SQLiteDatabase(String path) {
    this.path = path;
    try {
      SQLiteConfig cfg = new SQLiteConfig();
      cfg.setJournalMode(SQLiteConfig.JournalMode.WAL);
      cfg.setSynchronous(SQLiteConfig.SynchronousMode.NORMAL);
      cfg.setBusyTimeout(600_000);
      cfg.setOpenMode(SQLiteOpenMode.NOMUTEX);
      primary = new Conn(cfg.createConnection("jdbc:sqlite:" + path));
    } catch (java.sql.SQLException e) {
      throw new SQLException("Cannot open database " + path + ": " + e.getMessage(), e);
    }
  }

  // ---------------------------------------------------------------- connections

  private Conn takeReader() {
    Conn c = idleReaders.poll();
    if (c != null) return c;
    if (readers.incrementAndGet() <= MAX_READERS) {
      try {
        SQLiteConfig cfg = new SQLiteConfig();
        cfg.setBusyTimeout(600_000);
        cfg.setOpenMode(SQLiteOpenMode.NOMUTEX);
        cfg.setReadOnly(true);
        cfg.setCacheSize(-1024); // 1 MB each (SQLite's default is 2 MB)
        return new Conn(cfg.createConnection("jdbc:sqlite:" + path));
      } catch (java.sql.SQLException e) {
        readers.decrementAndGet();
        throw new SQLException("Cannot open a read connection: " + e.getMessage(), e);
      }
    }
    readers.decrementAndGet();
    try {
      c = idleReaders.poll(10, TimeUnit.MINUTES);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new SQLException("Interrupted while waiting for the database");
    }
    if (c == null) throw new SQLException("No free database connection");
    return c;
  }

  private void giveBack(Conn c) { idleReaders.offer(c); }

  private boolean inMyTransaction() {
    Tx t = tx.get();
    return t != null && !t.marked.isEmpty();
  }

  /** Runs on the writing connection, holding it (re-entrant within a transaction of this thread). */
  private <T> T write(SqlWork<T> w) {
    writeLock.lock();
    try {
      return w.run(primary);
    } catch (java.sql.SQLException e) {
      throw new SQLException(e.getMessage(), e);
    } finally {
      writeLock.unlock();
    }
  }

  private interface SqlWork<T> {
    T run(Conn c) throws java.sql.SQLException;
  }

  // ---------------------------------------------------------------- transactions

  public void beginTransaction() { beginTransactionNonExclusive(); }

  public void beginTransactionNonExclusive() {
    Tx t = tx.get();
    if (t == null) {
      t = new Tx();
      tx.set(t);
    }
    if (t.marked.isEmpty()) {
      writeLock.lock();
      try {
        exec(primary, "BEGIN IMMEDIATE");
      } catch (java.sql.SQLException e) {
        writeLock.unlock();
        throw new SQLException(e.getMessage(), e);
      }
      t.failed = false;
    }
    t.marked.add(false);
  }

  public void setTransactionSuccessful() {
    Tx t = tx.get();
    if (t == null || t.marked.isEmpty()) throw new IllegalStateException("no transaction pending");
    t.marked.set(t.marked.size() - 1, true);
  }

  public void endTransaction() {
    Tx t = tx.get();
    if (t == null || t.marked.isEmpty()) throw new IllegalStateException("no transaction pending");
    boolean ok = t.marked.remove(t.marked.size() - 1);
    if (!ok) t.failed = true;
    if (!t.marked.isEmpty()) return;
    try {
      exec(primary, t.failed ? "ROLLBACK" : "COMMIT");
    } catch (java.sql.SQLException e) {
      try { exec(primary, "ROLLBACK"); } catch (Exception ignored) {}
      throw new SQLException(e.getMessage(), e);
    } finally {
      tx.remove();
      writeLock.unlock();
    }
  }

  public boolean inTransaction() { return inMyTransaction(); }

  public boolean yieldIfContendedSafely() { return false; }

  private static void exec(Conn c, String sql) throws java.sql.SQLException {
    try (java.sql.Statement s = c.c.createStatement()) {
      s.execute(sql);
    }
  }

  // ---------------------------------------------------------------- statements

  static void bind(PreparedStatement ps, int i, Object v) throws java.sql.SQLException {
    if (v == null) ps.setNull(i, java.sql.Types.NULL);
    else if (v instanceof Long || v instanceof Integer || v instanceof Short || v instanceof Byte) ps.setLong(i, ((Number) v).longValue());
    else if (v instanceof Double || v instanceof Float) ps.setDouble(i, ((Number) v).doubleValue());
    else if (v instanceof Boolean) ps.setLong(i, (Boolean) v ? 1 : 0);
    else if (v instanceof byte[]) ps.setBytes(i, (byte[]) v);
    else ps.setString(i, v.toString());
  }

  /** Runs a statement on a connection with these arguments; a cached statement that broke is prepared once more. */
  static int update(Conn c, String sql, Object[] args) throws java.sql.SQLException {
    for (int attempt = 0; ; attempt++) {
      PreparedStatement ps = c.prepare(sql);
      try {
        ps.clearParameters();
        if (args != null) for (int i = 0; i < args.length; i++) bind(ps, i + 1, args[i]);
        if (ps.execute()) {
          try (ResultSet rs = ps.getResultSet()) { while (rs.next()) { /* a pragma's answer */ } }
          return 0;
        }
        return ps.getUpdateCount();
      } catch (java.sql.SQLException e) {
        c.forget(sql);
        if (attempt > 0 || !retryable(e)) throw e;
      }
    }
  }

  private static boolean retryable(java.sql.SQLException e) {
    String m = String.valueOf(e.getMessage());
    return m.contains("SQLITE_SCHEMA") || m.contains("closed") || m.contains("misuse");
  }

  static long lastRowId(Conn c) throws java.sql.SQLException {
    PreparedStatement ps = c.prepare("SELECT last_insert_rowid()");
    try (ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : -1;
    }
  }

  static Cursor select(Conn c, String sql, Object[] args) throws java.sql.SQLException {
    for (int attempt = 0; ; attempt++) {
      PreparedStatement ps = c.prepare(sql);
      try {
        ps.clearParameters();
        if (args != null) for (int i = 0; i < args.length; i++) bind(ps, i + 1, args[i]);
        if (!ps.execute()) return new RowCursor(new String[0], new ArrayList<>());
        try (ResultSet rs = ps.getResultSet()) {
          ResultSetMetaData md = rs.getMetaData();
          int n = md.getColumnCount();
          String[] cols = new String[n];
          for (int i = 0; i < n; i++) cols[i] = md.getColumnLabel(i + 1);
          List<Object[]> rows = new ArrayList<>();
          while (rs.next()) {
            Object[] row = new Object[n];
            for (int i = 0; i < n; i++) {
              Object o = rs.getObject(i + 1);
              if (o instanceof Integer) o = ((Integer) o).longValue();
              else if (o instanceof Float) o = ((Float) o).doubleValue();
              row[i] = o;
            }
            rows.add(row);
          }
          return new RowCursor(cols, rows);
        }
      } catch (java.sql.SQLException e) {
        c.forget(sql);
        if (attempt > 0 || !retryable(e)) throw e;
      }
    }
  }

  private static boolean isRead(String sql) {
    String s = sql.trim();
    int n = Math.min(6, s.length());
    String head = s.substring(0, n).toUpperCase(java.util.Locale.ROOT);
    return head.startsWith("SELECT") || head.startsWith("WITH");
  }

  public Cursor rawQuery(String sql, String[] args) {
    if (inMyTransaction() || !isRead(sql)) return write(c -> select(c, sql, args));
    Conn c = takeReader();
    try {
      return select(c, sql, args);
    } catch (java.sql.SQLException e) {
      throw new SQLException(e.getMessage() + " (" + sql + ")", e);
    } finally {
      giveBack(c);
    }
  }

  public void execSQL(String sql) {
    write(c -> update(c, sql, null));
  }

  public void execSQL(String sql, Object[] args) {
    write(c -> update(c, sql, args));
  }

  public SQLiteStatement compileStatement(String sql) { return new SQLiteStatement(this, sql); }

  int runUpdate(String sql, Object[] args) { return write(c -> update(c, sql, args)); }

  long runInsert(String sql, Object[] args) {
    return write(c -> update(c, sql, args) > 0 ? lastRowId(c) : -1L);
  }

  Cursor runSelect(String sql, Object[] args) {
    if (inMyTransaction()) return write(c -> select(c, sql, args));
    Conn c = takeReader();
    try {
      return select(c, sql, args);
    } catch (java.sql.SQLException e) {
      throw new SQLException(e.getMessage(), e);
    } finally {
      giveBack(c);
    }
  }

  public long insert(String table, String nullColumnHack, ContentValues values) {
    try {
      return insertWithOnConflict(table, nullColumnHack, values, CONFLICT_NONE);
    } catch (SQLException e) {
      return -1;
    }
  }

  public long insertOrThrow(String table, String nullColumnHack, ContentValues values) {
    return insertWithOnConflict(table, nullColumnHack, values, CONFLICT_NONE);
  }

  public long replace(String table, String nullColumnHack, ContentValues values) {
    try {
      return insertWithOnConflict(table, nullColumnHack, values, CONFLICT_REPLACE);
    } catch (SQLException e) {
      return -1;
    }
  }

  public long insertWithOnConflict(String table, String nullColumnHack, ContentValues values, int conflict) {
    StringBuilder sql = new StringBuilder("INSERT").append(CONFLICT[conflict]).append(" INTO ").append(table).append('(');
    List<Object> args = new ArrayList<>();
    if (values == null || values.size() == 0) {
      sql.append(nullColumnHack).append(") VALUES(NULL)");
    } else {
      StringBuilder q = new StringBuilder();
      for (Map.Entry<String, Object> e : values.valueSet()) {
        if (!args.isEmpty() || q.length() > 0) { sql.append(','); q.append(','); }
        sql.append(e.getKey());
        q.append('?');
        args.add(e.getValue());
      }
      sql.append(") VALUES(").append(q).append(')');
    }
    return runInsert(sql.toString(), args.toArray());
  }

  public int update(String table, ContentValues values, String where, String[] whereArgs) {
    return updateWithOnConflict(table, values, where, whereArgs, CONFLICT_NONE);
  }

  public int updateWithOnConflict(String table, ContentValues values, String where, String[] whereArgs, int conflict) {
    if (values == null || values.size() == 0) throw new IllegalArgumentException("Empty values");
    StringBuilder sql = new StringBuilder("UPDATE").append(CONFLICT[conflict]).append(' ').append(table).append(" SET ");
    List<Object> args = new ArrayList<>();
    for (Map.Entry<String, Object> e : values.valueSet()) {
      if (!args.isEmpty()) sql.append(',');
      sql.append(e.getKey()).append("=?");
      args.add(e.getValue());
    }
    if (where != null && !where.isEmpty()) sql.append(" WHERE ").append(where);
    if (whereArgs != null) for (String s : whereArgs) args.add(s);
    return runUpdate(sql.toString(), args.toArray());
  }

  public int delete(String table, String where, String[] whereArgs) {
    String sql = "DELETE FROM " + table + (where != null && !where.isEmpty() ? " WHERE " + where : "");
    return runUpdate(sql, whereArgs);
  }

  public Cursor query(String table, String[] columns, String selection, String[] selectionArgs, String groupBy,
                      String having, String orderBy) {
    return query(table, columns, selection, selectionArgs, groupBy, having, orderBy, null);
  }

  public Cursor query(String table, String[] columns, String selection, String[] selectionArgs, String groupBy,
                      String having, String orderBy, String limit) {
    StringBuilder sql = new StringBuilder("SELECT ");
    sql.append(columns == null || columns.length == 0 ? "*" : String.join(",", columns)).append(" FROM ").append(table);
    if (selection != null && !selection.isEmpty()) sql.append(" WHERE ").append(selection);
    if (groupBy != null && !groupBy.isEmpty()) sql.append(" GROUP BY ").append(groupBy);
    if (having != null && !having.isEmpty()) sql.append(" HAVING ").append(having);
    if (orderBy != null && !orderBy.isEmpty()) sql.append(" ORDER BY ").append(orderBy);
    if (limit != null && !limit.isEmpty()) sql.append(" LIMIT ").append(limit);
    return rawQuery(sql.toString(), selectionArgs);
  }

  // ---------------------------------------------------------------- the rest

  public int getVersion() {
    try (Cursor c = write(cn -> select(cn, "PRAGMA user_version", null))) {
      return c.moveToFirst() ? c.getInt(0) : 0;
    }
  }

  public void setVersion(int v) { execSQL("PRAGMA user_version=" + v); }
  public boolean enableWriteAheadLogging() { return true; }
  public void disableWriteAheadLogging() {}
  public void setForeignKeyConstraintsEnabled(boolean on) { execSQL("PRAGMA foreign_keys=" + (on ? "ON" : "OFF")); }
  public boolean isOpen() { return open; }
  public String getPath() { return path; }
  public boolean isReadOnly() { return false; }

  public void close() {
    open = false;
    writeLock.lock();
    try {
      try { primary.c.close(); } catch (Exception ignored) {}
      Conn c;
      while ((c = idleReaders.poll()) != null) try { c.c.close(); } catch (Exception ignored) {}
    } finally {
      writeLock.unlock();
    }
  }
}
