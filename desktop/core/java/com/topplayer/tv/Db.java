package com.topplayer.tv;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** All persistent data: playlists, imported content, favourites, progress, recents and EPG. */
public final class Db extends SQLiteOpenHelper {
  private static final int VERSION = 3;
  private static Db instance;

  public static synchronized Db get(Context c) {
    if (instance == null) instance = new Db(c.getApplicationContext());
    return instance;
  }

  private Db(Context c) {
    super(c, "topplayer.db", null, VERSION);
    setWriteAheadLoggingEnabled(true);
  }

  @Override
  public void onCreate(SQLiteDatabase db) {
    db.execSQL("CREATE TABLE playlists(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT, url TEXT, ua TEXT, epg_url TEXT,"
        + " auto_hours INTEGER DEFAULT 24, last_refresh INTEGER DEFAULT 0, enabled INTEGER DEFAULT 1,"
        + " n_live INTEGER DEFAULT 0, n_movie INTEGER DEFAULT 0, n_series INTEGER DEFAULT 0, header_epg TEXT,"
        + " status TEXT, sort INTEGER DEFAULT 0, xt_api INTEGER DEFAULT 1, source TEXT)");
    db.execSQL("CREATE TABLE live(id INTEGER PRIMARY KEY, pid INTEGER, k TEXT, num INTEGER, name TEXT, sname TEXT, logo TEXT,"
        + " grp TEXT, url TEXT, epg TEXT, ua TEXT, ref TEXT, ord INTEGER)");
    db.execSQL("CREATE INDEX live_grp ON live(grp, ord)");
    db.execSQL("CREATE INDEX live_k ON live(k)");
    db.execSQL("CREATE INDEX live_pid ON live(pid)");
    db.execSQL("CREATE TABLE movie(id INTEGER PRIMARY KEY, pid INTEGER, k TEXT, name TEXT, sname TEXT, year INTEGER, logo TEXT,"
        + " grp TEXT, url TEXT, ua TEXT, ref TEXT, ord INTEGER)");
    db.execSQL("CREATE INDEX movie_grp ON movie(grp, ord)");
    db.execSQL("CREATE INDEX movie_k ON movie(k)");
    db.execSQL("CREATE INDEX movie_pid ON movie(pid)");
    db.execSQL("CREATE TABLE series(id INTEGER PRIMARY KEY, pid INTEGER, k TEXT, name TEXT, sname TEXT, logo TEXT, grp TEXT,"
        + " ord INTEGER, n_eps INTEGER DEFAULT 0, n_seasons INTEGER DEFAULT 0, xt_id INTEGER DEFAULT 0, xt_sync INTEGER DEFAULT 0)");
    db.execSQL("CREATE INDEX series_grp ON series(grp, ord)");
    db.execSQL("CREATE INDEX series_k ON series(k)");
    db.execSQL("CREATE INDEX series_pid ON series(pid)");
    db.execSQL("CREATE TABLE episode(id INTEGER PRIMARY KEY, pid INTEGER, series_id INTEGER, k TEXT, season INTEGER, ep INTEGER,"
        + " name TEXT, url TEXT, logo TEXT, ua TEXT, ref TEXT, ord INTEGER)");
    db.execSQL("CREATE INDEX episode_series ON episode(series_id, season, ep)");
    db.execSQL("CREATE INDEX episode_k ON episode(k)");
    db.execSQL("CREATE INDEX episode_pid ON episode(pid)");
    db.execSQL("CREATE TABLE grp(pid INTEGER, kind TEXT, name TEXT, ord INTEGER, n INTEGER)");
    db.execSQL("CREATE INDEX grp_kind ON grp(kind)");
    db.execSQL("CREATE TABLE grp_pref(kind TEXT, name TEXT, hidden INTEGER DEFAULT 0, locked INTEGER DEFAULT 0, ord INTEGER,"
        + " PRIMARY KEY(kind, name))");
    db.execSQL("CREATE TABLE fav(kind TEXT, k TEXT, title TEXT, logo TEXT, added INTEGER, ord INTEGER, PRIMARY KEY(kind, k))");
    db.execSQL("CREATE TABLE progress(k TEXT PRIMARY KEY, kind TEXT, title TEXT, sub TEXT, logo TEXT, series_k TEXT,"
        + " season INTEGER, ep INTEGER, pos INTEGER, dur INTEGER, updated INTEGER, done INTEGER DEFAULT 0, hidden INTEGER DEFAULT 0)");
    db.execSQL("CREATE INDEX progress_series ON progress(series_k)");
    db.execSQL("CREATE TABLE recent(k TEXT PRIMARY KEY, title TEXT, logo TEXT, at INTEGER)");
    db.execSQL("CREATE TABLE epg(chan TEXT, start INTEGER, stop INTEGER, title TEXT, descr TEXT)");
    db.execSQL("CREATE INDEX epg_cs ON epg(chan, start)");
    db.execSQL("CREATE TABLE kv(k TEXT PRIMARY KEY, v TEXT)");
    indexesV2(db);
  }

  /** v2: indexes that keep big playlists (100k+ items) fast to page through and sort. */
  private static void indexesV2(SQLiteDatabase db) {
    for (String t : new String[] {"live", "movie", "series"}) {
      db.execSQL("DROP INDEX IF EXISTS " + t + "_pid");
      db.execSQL("CREATE INDEX IF NOT EXISTS " + t + "_pid_ord ON " + t + "(pid, ord)");
      db.execSQL("DROP INDEX IF EXISTS " + t + "_grp");
      db.execSQL("CREATE INDEX IF NOT EXISTS " + t + "_grp_ord ON " + t + "(grp, pid, ord)");
    }
    db.execSQL("CREATE INDEX IF NOT EXISTS movie_sname ON movie(sname COLLATE NOCASE)");
    db.execSQL("CREATE INDEX IF NOT EXISTS movie_year ON movie(year DESC, ord)");
    db.execSQL("CREATE INDEX IF NOT EXISTS series_sname ON series(sname COLLATE NOCASE)");
  }

  /**
   * Secondary indexes of the big content tables: the set onCreate / indexesV2 leave behind. An import drops them,
   * inserts all rows and builds them again at the end. Keeping five indexes up to date while inserting 300k rows took
   * 4.96 s; inserting first and building the indexes afterwards took 1.69 s (measured, SQLite 3.45).
   */
  private static final String[][] CONTENT_INDEXES = {
    {"live_k", "live(k)"},
    {"live_pid_ord", "live(pid, ord)"},
    {"live_grp_ord", "live(grp, pid, ord)"},
    {"movie_k", "movie(k)"},
    {"movie_pid_ord", "movie(pid, ord)"},
    {"movie_grp_ord", "movie(grp, pid, ord)"},
    {"movie_sname", "movie(sname COLLATE NOCASE)"},
    {"movie_year", "movie(year DESC, ord)"},
    {"series_k", "series(k)"},
    {"series_pid_ord", "series(pid, ord)"},
    {"series_grp_ord", "series(grp, pid, ord)"},
    {"series_sname", "series(sname COLLATE NOCASE)"},
    {"episode_series", "episode(series_id, season, ep)"},
    {"episode_k", "episode(k)"},
    {"episode_pid", "episode(pid)"},
  };

  @Override
  public void onConfigure(SQLiteDatabase db) {
    // the write-ahead log is cut back to this size after a checkpoint, so it cannot stay hundreds of MB after a big
    // import (a large log has to be read through after the app was killed, which kept the screen black at start)
    pragma(db, "PRAGMA journal_size_limit=16777216");
  }

  private static void pragma(SQLiteDatabase db, String sql) {
    try (Cursor c = db.rawQuery(sql, null)) {
      c.moveToFirst();
    } catch (Exception ignored) {
      // a pragma that is not supported changes nothing
    }
  }

  /** Writes the log into the database file and empties it (after an import). */
  void checkpoint() {
    pragma(getWritableDatabase(), "PRAGMA wal_checkpoint(TRUNCATE)");
  }

  /**
   * An empty copy of a table, NAME_stage, with the same columns (INTEGER PRIMARY KEY included) and no indexes. An
   * import fills it in small steps and swaps it in at the end; a copy left by an import that was cut off is replaced.
   */
  void createStage(SQLiteDatabase db, String table) {
    String ddl = null;
    try (Cursor c = db.rawQuery("SELECT sql FROM sqlite_master WHERE type='table' AND name=?", new String[] {table})) {
      if (c.moveToFirst()) ddl = c.getString(0);
    }
    if (ddl == null) throw new IllegalStateException("table " + table + " missing");
    String stage = ddl.replaceFirst("(?i)^CREATE TABLE\\s+[\"`]?" + table + "[\"`]?\\s*\\(", "CREATE TABLE " + table + "_stage(");
    if (stage.equals(ddl)) throw new IllegalStateException("cannot copy table " + table);
    db.execSQL("DROP TABLE IF EXISTS " + table + "_stage");
    db.execSQL(stage);
  }

  /** The columns of a table as a comma list, without "id" when asked (so the rows get new ids). */
  String columnList(SQLiteDatabase db, String table, boolean withoutId) {
    StringBuilder b = new StringBuilder();
    try (Cursor c = db.rawQuery("PRAGMA table_info(" + table + ")", null)) {
      while (c.moveToNext()) {
        String name = c.getString(c.getColumnIndexOrThrow("name"));
        if (withoutId && name.equals("id")) continue;
        if (b.length() > 0) b.append(',');
        b.append(name);
      }
    }
    return b.toString();
  }

  void dropContentIndexes(SQLiteDatabase db) {
    for (String[] ix : CONTENT_INDEXES) db.execSQL("DROP INDEX IF EXISTS " + ix[0]);
  }

  void createContentIndexes(SQLiteDatabase db) {
    for (String[] ix : CONTENT_INDEXES) db.execSQL("CREATE INDEX IF NOT EXISTS " + ix[0] + " ON " + ix[1]);
  }

  @Override
  public void onUpgrade(SQLiteDatabase db, int oldV, int newV) {
    if (oldV < 2) indexesV2(db);
    if (oldV < 3) {
      // v3: series that come from the Xtream API (xt_id, xt_sync = when the episodes were fetched), per playlist
      // switch for the API (xt_api) and how the playlist was imported (source)
      db.execSQL("ALTER TABLE series ADD COLUMN xt_id INTEGER DEFAULT 0");
      db.execSQL("ALTER TABLE series ADD COLUMN xt_sync INTEGER DEFAULT 0");
      db.execSQL("ALTER TABLE playlists ADD COLUMN xt_api INTEGER DEFAULT 1");
      db.execSQL("ALTER TABLE playlists ADD COLUMN source TEXT");
    }
  }

  // ---------------------------------------------------------------- helpers

  static JSONObject row(Cursor c) throws JSONException {
    JSONObject o = new JSONObject();
    int n = c.getColumnCount();
    for (int i = 0; i < n; i++) {
      String name = c.getColumnName(i);
      switch (c.getType(i)) {
        case Cursor.FIELD_TYPE_NULL:
          break;
        case Cursor.FIELD_TYPE_INTEGER:
          o.put(name, c.getLong(i));
          break;
        case Cursor.FIELD_TYPE_FLOAT:
          o.put(name, c.getDouble(i));
          break;
        default:
          o.put(name, c.getString(i));
      }
    }
    return o;
  }

  JSONArray query(String sql, Object... args) throws JSONException {
    String[] a = new String[args.length];
    for (int i = 0; i < args.length; i++) a[i] = args[i] == null ? null : String.valueOf(args[i]);
    JSONArray out = new JSONArray();
    try (Cursor c = getReadableDatabase().rawQuery(sql, a)) {
      while (c.moveToNext()) out.put(row(c));
    }
    return out;
  }

  JSONObject one(String sql, Object... args) throws JSONException {
    JSONArray a = query(sql, args);
    return a.length() > 0 ? a.getJSONObject(0) : null;
  }

  long scalar(String sql, Object... args) {
    String[] a = new String[args.length];
    for (int i = 0; i < args.length; i++) a[i] = String.valueOf(args[i]);
    try (Cursor c = getReadableDatabase().rawQuery(sql, a)) {
      return c.moveToFirst() ? c.getLong(0) : 0;
    }
  }

  public String kvGet(String k) {
    try (Cursor c = getReadableDatabase().rawQuery("SELECT v FROM kv WHERE k=?", new String[] {k})) {
      return c.moveToFirst() ? c.getString(0) : null;
    }
  }

  public void kvSet(String k, String v) {
    ContentValues cv = new ContentValues();
    cv.put("k", k);
    cv.put("v", v);
    getWritableDatabase().insertWithOnConflict("kv", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
  }

  /** Entry user agent, falling back to the playlist's user agent. */
  static String ua(String t) {
    return "COALESCE(NULLIF(" + t + ".ua,''),(SELECT ua FROM playlists WHERE playlists.id=" + t + ".pid)) AS ua";
  }

  static final String UA_LIVE = ua("live");

  static String kindTable(String kind) {
    switch (kind) {
      case "live": return "live";
      case "movie": return "movie";
      case "series": return "series";
      default: throw new IllegalArgumentException("kind " + kind);
    }
  }

  /** SQL fragment that hides content from hidden (and, unless unlocked, locked) groups and disabled playlists. */
  String visible(String table, String kind, boolean unlocked) {
    return visible(table, kind, unlocked, false);
  }

  /**
   * WHERE clause for enabled playlists and not hidden/locked groups. The group check is only added when such groups
   * exist (it costs a lookup per row). sortIndex=true stops SQLite from using the pid index so a sort index can be used.
   */
  String visible(String table, String kind, boolean unlocked, boolean sortIndex) {
    String lockCond = unlocked ? "hidden=1" : "(hidden=1 OR locked=1)";
    String w = " " + (sortIndex ? "+" : "") + table + ".pid IN (SELECT id FROM playlists WHERE enabled=1) ";
    if (scalar("SELECT COUNT(*) FROM grp_pref WHERE kind=? AND " + lockCond, kind) > 0) {
      w += "AND " + table + ".grp NOT IN (SELECT name FROM grp_pref WHERE kind='" + kind + "' AND " + lockCond + ") ";
    }
    return w;
  }

  static boolean indexedSort(String group, String sort) {
    return (group == null || group.isEmpty()) && ("az".equals(sort) || "za".equals(sort) || "year".equals(sort) || "new".equals(sort));
  }

  // ---------------------------------------------------------------- playlists

  public JSONArray playlists() throws JSONException {
    return query("SELECT * FROM playlists ORDER BY sort, id");
  }

  public JSONObject playlist(long id) throws JSONException {
    return one("SELECT * FROM playlists WHERE id=?", id);
  }

  public long addPlaylist(JSONObject p) {
    ContentValues cv = new ContentValues();
    cv.put("name", p.optString("name", "Playlist"));
    cv.put("url", p.optString("url").trim());
    cv.put("ua", p.optString("ua", ""));
    cv.put("epg_url", p.optString("epg_url", ""));
    cv.put("auto_hours", p.optInt("auto_hours", 24));
    cv.put("status", "new");
    cv.put("sort", (int) scalar("SELECT COALESCE(MAX(sort),0)+1 FROM playlists"));
    return getWritableDatabase().insert("playlists", null, cv);
  }

  public void updatePlaylist(long id, JSONObject p) {
    ContentValues cv = new ContentValues();
    String[] strs = {"name", "url", "ua", "epg_url"};
    for (String s : strs) if (p.has(s)) cv.put(s, p.optString(s));
    if (p.has("auto_hours")) cv.put("auto_hours", p.optInt("auto_hours"));
    if (p.has("enabled")) cv.put("enabled", p.optBoolean("enabled", true) ? 1 : 0);
    if (p.has("xt_api")) cv.put("xt_api", p.optBoolean("xt_api", true) ? 1 : 0);
    if (cv.size() > 0) getWritableDatabase().update("playlists", cv, "id=?", new String[] {String.valueOf(id)});
  }

  public void deletePlaylist(long id) {
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransactionNonExclusive();
    try {
      String[] a = {String.valueOf(id)};
      for (String t : new String[] {"live", "movie", "series", "episode", "grp"}) db.delete(t, "pid=?", a);
      db.delete("playlists", "id=?", a);
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
  }

  // ---------------------------------------------------------------- groups

  public JSONArray groups(String kind, boolean includeHidden) throws JSONException {
    String sql = "SELECT g.name AS name, SUM(g.n) AS n, MIN(g.ord) AS o, COALESCE(p.hidden,0) AS hidden,"
        + " COALESCE(p.locked,0) AS locked, p.ord AS pord FROM grp g"
        + " LEFT JOIN grp_pref p ON p.kind=g.kind AND p.name=g.name"
        + " WHERE g.kind=? AND g.pid IN (SELECT id FROM playlists WHERE enabled=1)"
        + (includeHidden ? "" : " AND COALESCE(p.hidden,0)=0")
        + " GROUP BY g.name ORDER BY CASE WHEN p.ord IS NULL THEN 1 ELSE 0 END, p.ord, o";
    return query(sql, kind);
  }

  public void setGroupPref(String kind, String name, JSONObject prefs) {
    SQLiteDatabase db = getWritableDatabase();
    ContentValues cv = new ContentValues();
    cv.put("kind", kind);
    cv.put("name", name);
    db.insertWithOnConflict("grp_pref", null, cv, SQLiteDatabase.CONFLICT_IGNORE);
    ContentValues up = new ContentValues();
    if (prefs.has("hidden")) up.put("hidden", prefs.optBoolean("hidden") ? 1 : 0);
    if (prefs.has("locked")) up.put("locked", prefs.optBoolean("locked") ? 1 : 0);
    if (up.size() > 0) db.update("grp_pref", up, "kind=? AND name=?", new String[] {kind, name});
  }

  public void setGroupOrder(String kind, JSONArray names) throws JSONException {
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransactionNonExclusive();
    try {
      for (int i = 0; i < names.length(); i++) {
        String n = names.getString(i);
        ContentValues cv = new ContentValues();
        cv.put("kind", kind);
        cv.put("name", n);
        db.insertWithOnConflict("grp_pref", null, cv, SQLiteDatabase.CONFLICT_IGNORE);
        ContentValues up = new ContentValues();
        up.put("ord", i);
        db.update("grp_pref", up, "kind=? AND name=?", new String[] {kind, n});
      }
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
  }

  public void resetGroupOrder(String kind) {
    ContentValues up = new ContentValues();
    up.putNull("ord");
    getWritableDatabase().update("grp_pref", up, "kind=?", new String[] {kind});
  }

  static String orderBy(String table, String sort) {
    switch (sort == null ? "" : sort) {
      case "az": return " ORDER BY " + table + ".sname COLLATE NOCASE ASC";
      case "za": return " ORDER BY " + table + ".sname COLLATE NOCASE DESC";
      case "num": return " ORDER BY CASE WHEN " + table + ".num>0 THEN 0 ELSE 1 END, " + table + ".num, " + table + ".ord";
      case "year": return " ORDER BY " + table + ".year DESC, " + table + ".ord";
      case "new": return " ORDER BY " + table + ".id DESC";
      default: return " ORDER BY " + table + ".pid, " + table + ".ord";
    }
  }

  // ---------------------------------------------------------------- live

  public JSONArray liveList(String group, String sort, boolean unlocked, int offset, int limit) throws JSONException {
    String where = visible("live", "live", unlocked);
    List<Object> args = new ArrayList<>();
    if (group != null && !group.isEmpty()) {
      where += " AND live.grp=?";
      args.add(group);
    }
    args.add(limit);
    args.add(offset);
    return query("SELECT id,k,num,name,logo,grp,url,epg," + UA_LIVE + ",ref FROM live WHERE" + where
        + orderBy("live", sort == null || sort.isEmpty() ? "" : sort) + " LIMIT ? OFFSET ?", args.toArray());
  }

  public JSONArray liveByKeys(JSONArray keys) throws JSONException {
    JSONArray out = new JSONArray();
    for (int i = 0; i < keys.length(); i++) {
      JSONObject o = one("SELECT id,k,num,name,logo,grp,url,epg," + UA_LIVE + ",ref FROM live WHERE k=? AND pid IN"
          + " (SELECT id FROM playlists WHERE enabled=1) ORDER BY pid, ord LIMIT 1", keys.getString(i));
      if (o != null) out.put(o);
    }
    return out;
  }

  // ---------------------------------------------------------------- movies & series

  public JSONArray movieList(String group, String sort, boolean unlocked, int offset, int limit) throws JSONException {
    String where = visible("movie", "movie", unlocked, indexedSort(group, sort));
    List<Object> args = new ArrayList<>();
    if (group != null && !group.isEmpty()) {
      where += " AND movie.grp=?";
      args.add(group);
    }
    args.add(limit);
    args.add(offset);
    return query("SELECT id,k,name,year,logo,grp FROM movie WHERE" + where + orderBy("movie", sort)
        + " LIMIT ? OFFSET ?", args.toArray());
  }

  public long movieCount(String group, boolean unlocked) {
    String where = visible("movie", "movie", unlocked);
    if (group != null && !group.isEmpty()) return scalar("SELECT COUNT(*) FROM movie WHERE" + where + " AND movie.grp=?", group);
    return scalar("SELECT COUNT(*) FROM movie WHERE" + where);
  }

  public JSONObject movie(String key) throws JSONException {
    return one("SELECT movie.*, " + ua("movie") + ", playlists.url AS purl, playlists.ua AS pua FROM movie JOIN playlists ON playlists.id=movie.pid"
        + " WHERE movie.k=? AND playlists.enabled=1 ORDER BY movie.pid, movie.ord LIMIT 1", key);
  }

  public JSONArray seriesList(String group, String sort, boolean unlocked, int offset, int limit) throws JSONException {
    String where = visible("series", "series", unlocked, indexedSort(group, "year".equals(sort) ? "" : sort));
    List<Object> args = new ArrayList<>();
    if (group != null && !group.isEmpty()) {
      where += " AND series.grp=?";
      args.add(group);
    }
    args.add(limit);
    args.add(offset);
    String order = "year".equals(sort) ? orderBy("series", "") : orderBy("series", sort);
    return query("SELECT id,k,name,logo,grp,n_eps,n_seasons FROM series WHERE" + where + order
        + " LIMIT ? OFFSET ?", args.toArray());
  }

  public long seriesCount(String group, boolean unlocked) {
    String where = visible("series", "series", unlocked);
    if (group != null && !group.isEmpty()) return scalar("SELECT COUNT(*) FROM series WHERE" + where + " AND series.grp=?", group);
    return scalar("SELECT COUNT(*) FROM series WHERE" + where);
  }

  public JSONObject series(String key) throws JSONException {
    JSONObject s = one("SELECT series.*, playlists.url AS purl, playlists.ua AS pua FROM series JOIN playlists ON playlists.id=series.pid"
        + " WHERE series.k=? AND playlists.enabled=1 ORDER BY series.pid, series.ord LIMIT 1", key);
    if (s == null) return null;
    JSONArray eps = query("SELECT id,k,season,ep,name,url,logo," + ua("episode") + ",ref FROM episode WHERE series_id=? ORDER BY season, ep, ord",
        s.getLong("id"));
    // attach progress
    JSONArray prog = query("SELECT k,pos,dur,done,updated FROM progress WHERE series_k=?", key);
    JSONObject pm = new JSONObject();
    for (int i = 0; i < prog.length(); i++) pm.put(prog.getJSONObject(i).getString("k"), prog.getJSONObject(i));
    for (int i = 0; i < eps.length(); i++) {
      JSONObject e = eps.getJSONObject(i);
      JSONObject p = pm.optJSONObject(e.getString("k"));
      if (p != null) e.put("progress", p);
    }
    s.put("episodes", eps);
    return s;
  }

  // ---------------------------------------------------------------- search

  public JSONObject search(String q, boolean unlocked, int limit) throws JSONException {
    String n = Classifier.normalize(q);
    JSONObject out = new JSONObject();
    if (n.isEmpty()) return out;
    String like = "%" + n.replace("%", "").replace("_", "") + "%";
    String starts = n + "%";
    out.put("live", query("SELECT id,k,num,name,logo,grp,url,epg," + UA_LIVE + ",ref FROM live WHERE" + visible("live", "live", unlocked)
        + " AND sname LIKE ? GROUP BY k ORDER BY CASE WHEN sname LIKE ? THEN 0 ELSE 1 END, length(sname) LIMIT ?", like, starts, limit));
    out.put("movie", query("SELECT id,k,name,year,logo,grp FROM movie WHERE" + visible("movie", "movie", unlocked)
        + " AND sname LIKE ? GROUP BY k ORDER BY CASE WHEN sname LIKE ? THEN 0 ELSE 1 END, year DESC LIMIT ?", like, starts, limit));
    out.put("series", query("SELECT id,k,name,logo,grp,n_eps,n_seasons FROM series WHERE" + visible("series", "series", unlocked)
        + " AND sname LIKE ? GROUP BY k ORDER BY CASE WHEN sname LIKE ? THEN 0 ELSE 1 END, length(sname) LIMIT ?", like, starts, limit));
    return out;
  }

  // ---------------------------------------------------------------- parental lock helpers

  /** Locked group names for a kind, or an empty set when the PIN was entered (unlocked) or nothing is locked. */
  java.util.Set<String> lockedGroups(String kind, boolean unlocked) {
    java.util.HashSet<String> out = new java.util.HashSet<>();
    if (unlocked) return out;
    try (Cursor c = getReadableDatabase().rawQuery("SELECT name FROM grp_pref WHERE kind=? AND locked=1", new String[] {kind})) {
      while (c.moveToNext()) out.add(c.getString(0));
    }
    return out;
  }

  /** Is the film / series with this key in a locked group? Only used for lists that are not filtered by SQL. */
  boolean inLockedGroup(String table, String k, java.util.Set<String> locked) throws JSONException {
    if (locked.isEmpty() || k == null || k.isEmpty()) return false;
    JSONObject g = one("SELECT grp FROM " + kindTable(table) + " WHERE k=? LIMIT 1", k);
    return g != null && locked.contains(g.optString("grp"));
  }

  // ---------------------------------------------------------------- favourites

  public JSONArray favList(String kind, boolean unlocked) throws JSONException {
    JSONArray favs = query("SELECT kind,k,title,logo,added,ord FROM fav WHERE kind=? ORDER BY ord, added", kind);
    java.util.Set<String> locked = lockedGroups(kind, unlocked);
    JSONArray out = new JSONArray();
    // enrich with current data so playback uses fresh URLs
    for (int i = 0; i < favs.length(); i++) {
      JSONObject f = favs.getJSONObject(i);
      JSONObject cur = null;
      String k = f.getString("k");
      if (kind.equals("live")) {
        cur = one("SELECT id,k,num,name,logo,grp,url,epg," + UA_LIVE + ",ref FROM live WHERE k=? AND pid IN (SELECT id FROM playlists WHERE enabled=1) ORDER BY pid, ord LIMIT 1", k);
      } else if (kind.equals("movie")) {
        cur = one("SELECT id,k,name,year,logo,grp FROM movie WHERE k=? AND pid IN (SELECT id FROM playlists WHERE enabled=1) ORDER BY pid, ord LIMIT 1", k);
      } else if (kind.equals("series")) {
        cur = one("SELECT id,k,name,logo,grp,n_eps,n_seasons FROM series WHERE k=? AND pid IN (SELECT id FROM playlists WHERE enabled=1) ORDER BY pid, ord LIMIT 1", k);
      }
      if (cur != null) {
        if (locked.contains(cur.optString("grp"))) continue; // locked group: hidden until the PIN is entered
        cur.put("fav_ord", f.optLong("ord"));
        out.put(cur);
      } else {
        f.put("missing", true);
        f.put("name", f.optString("title"));
        out.put(f);
      }
    }
    return out;
  }

  public JSONObject favKeys() throws JSONException {
    JSONObject o = new JSONObject();
    try (Cursor c = getReadableDatabase().rawQuery("SELECT kind,k FROM fav", null)) {
      while (c.moveToNext()) o.put(c.getString(0) + "|" + c.getString(1), true);
    }
    return o;
  }

  public boolean favToggle(String kind, String k, String title, String logo) {
    SQLiteDatabase db = getWritableDatabase();
    int del = db.delete("fav", "kind=? AND k=?", new String[] {kind, k});
    if (del > 0) return false;
    ContentValues cv = new ContentValues();
    cv.put("kind", kind);
    cv.put("k", k);
    cv.put("title", title);
    cv.put("logo", logo);
    cv.put("added", System.currentTimeMillis());
    cv.put("ord", (int) scalar("SELECT COALESCE(MAX(ord),0)+1 FROM fav WHERE kind=?", kind));
    db.insertWithOnConflict("fav", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    return true;
  }

  public void favOrder(String kind, JSONArray keys) throws JSONException {
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransactionNonExclusive();
    try {
      for (int i = 0; i < keys.length(); i++) {
        ContentValues cv = new ContentValues();
        cv.put("ord", i);
        db.update("fav", cv, "kind=? AND k=?", new String[] {kind, keys.getString(i)});
      }
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
  }

  // ---------------------------------------------------------------- progress / continue watching

  /**
   * The time the app gave each save decides, so an older save never wins. Not synchronized: a lock on this object is
   * also the lock of getReadableDatabase(), and holding it while waiting to write blocked every read in the app
   * (and could deadlock with a thread that writes and reads). Saves come one at a time from the writer queue anyway.
   */
  public void saveProgress(JSONObject p) {
    long at = p.optLong("at", 0);
    if (at <= 0) at = System.currentTimeMillis();
    android.database.Cursor c = getReadableDatabase().rawQuery("SELECT updated FROM progress WHERE k=?", new String[] {p.optString("k")});
    try {
      if (c.moveToFirst() && c.getLong(0) > at) return;
    } finally {
      c.close();
    }
    ContentValues cv = new ContentValues();
    cv.put("k", p.optString("k"));
    cv.put("kind", p.optString("kind"));
    cv.put("title", p.optString("title"));
    cv.put("sub", p.optString("sub"));
    cv.put("logo", p.optString("logo"));
    cv.put("series_k", p.optString("series_k", null));
    cv.put("season", p.optInt("season"));
    cv.put("ep", p.optInt("ep"));
    cv.put("pos", p.optLong("pos"));
    cv.put("dur", p.optLong("dur"));
    cv.put("updated", at);
    cv.put("done", p.optBoolean("done") ? 1 : 0);
    cv.put("hidden", 0);
    getWritableDatabase().insertWithOnConflict("progress", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
  }

  public JSONObject progress(String k) throws JSONException {
    return one("SELECT * FROM progress WHERE k=?", k);
  }

  public void hideProgress(String k, String seriesK) {
    ContentValues cv = new ContentValues();
    cv.put("hidden", 1);
    if (seriesK != null && !seriesK.isEmpty()) {
      getWritableDatabase().update("progress", cv, "series_k=?", new String[] {seriesK});
    } else {
      getWritableDatabase().update("progress", cv, "k=?", new String[] {k});
    }
  }

  public void setWatched(String k, boolean done, JSONObject meta) {
    JSONObject p = meta == null ? new JSONObject() : meta;
    try {
      JSONObject old = progress(k);
      if (old != null) {
        for (String f : new String[] {"kind", "title", "sub", "logo", "series_k", "season", "ep", "dur"}) {
          if (!p.has(f) && old.has(f)) p.put(f, old.get(f));
        }
      }
      p.put("k", k);
      p.put("pos", 0);
      p.put("done", done);
    } catch (JSONException ignored) {
    }
    saveProgress(p);
  }

  /**
   * Continue watching: unfinished films/episodes, plus "next episode" entries for series where the
   * last watched episode was finished and a following episode exists.
   */
  public JSONArray continueList(int limit, boolean unlocked) throws JSONException {
    java.util.Set<String> lockedMovies = lockedGroups("movie", unlocked);
    java.util.Set<String> lockedSeries = lockedGroups("series", unlocked);
    JSONArray raw = query("SELECT * FROM progress WHERE hidden=0 ORDER BY updated DESC LIMIT 200");
    JSONArray out = new JSONArray();
    java.util.HashSet<String> seenSeries = new java.util.HashSet<>();
    for (int i = 0; i < raw.length() && out.length() < limit; i++) {
      JSONObject p = raw.getJSONObject(i);
      String sk = p.optString("series_k", "");
      if (!sk.isEmpty()) {
        if (!seenSeries.add(sk)) continue;
        if (inLockedGroup("series", sk, lockedSeries)) continue;
        if (p.optLong("done") == 1 || (p.optLong("dur") > 0 && p.optLong("pos") > p.optLong("dur") * 0.95)) {
          // find next episode
          JSONObject s = one("SELECT id,logo,name FROM series WHERE k=? AND pid IN (SELECT id FROM playlists WHERE enabled=1) ORDER BY pid, ord LIMIT 1", sk);
          if (s == null) continue;
          JSONObject next = one("SELECT k,season,ep,name,logo FROM episode WHERE series_id=? AND (season>? OR (season=? AND ep>?))"
              + " ORDER BY season, ep LIMIT 1", s.getLong("id"), p.optInt("season"), p.optInt("season"), p.optInt("ep"));
          if (next == null) continue;
          JSONObject np = progress(next.getString("k"));
          JSONObject item = new JSONObject();
          item.put("k", next.getString("k"));
          item.put("kind", "episode");
          item.put("series_k", sk);
          item.put("title", s.optString("name"));
          item.put("season", next.optInt("season"));
          item.put("ep", next.optInt("ep"));
          item.put("sub", next.optString("name"));
          item.put("logo", s.optString("logo"));
          item.put("pos", np == null ? 0 : np.optLong("pos"));
          item.put("dur", np == null ? 0 : np.optLong("dur"));
          item.put("next", true);
          item.put("updated", p.optLong("updated"));
          out.put(item);
          continue;
        }
        out.put(p);
      } else {
        if (p.optLong("done") == 1) continue;
        long dur = p.optLong("dur"), pos = p.optLong("pos");
        if (dur > 0 && pos > dur * 0.95) continue;
        if (pos < 20000) continue;
        if (inLockedGroup("movie", p.optString("k"), lockedMovies)) continue;
        out.put(p);
      }
    }
    return out;
  }

  /** Resolves a playable episode by key (fresh URL). */
  public JSONObject episode(String k) throws JSONException {
    return one("SELECT episode.*, " + ua("episode") + ", series.k AS series_k, series.name AS series_name, series.logo AS series_logo"
        + " FROM episode JOIN series ON series.id=episode.series_id WHERE episode.k=? AND episode.pid IN"
        + " (SELECT id FROM playlists WHERE enabled=1) ORDER BY episode.pid, episode.ord LIMIT 1", k);
  }

  // ---------------------------------------------------------------- recents

  public void addRecent(String k, String title, String logo) {
    ContentValues cv = new ContentValues();
    cv.put("k", k);
    cv.put("title", title);
    cv.put("logo", logo);
    cv.put("at", System.currentTimeMillis());
    SQLiteDatabase db = getWritableDatabase();
    db.insertWithOnConflict("recent", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    db.execSQL("DELETE FROM recent WHERE k NOT IN (SELECT k FROM recent ORDER BY at DESC LIMIT 40)");
  }

  public JSONArray recents(int limit, boolean unlocked) throws JSONException {
    JSONArray keys = new JSONArray();
    try (Cursor c = getReadableDatabase().rawQuery("SELECT k FROM recent ORDER BY at DESC LIMIT " + limit, null)) {
      while (c.moveToNext()) keys.put(c.getString(0));
    }
    JSONArray all = liveByKeys(keys);
    java.util.Set<String> locked = lockedGroups("live", unlocked);
    if (locked.isEmpty()) return all;
    JSONArray out = new JSONArray();
    for (int i = 0; i < all.length(); i++) {
      if (!locked.contains(all.getJSONObject(i).optString("grp"))) out.put(all.getJSONObject(i));
    }
    return out;
  }

  /** What has been watched: one row per series (with episode count) and one per film. */
  public JSONObject historyList() throws JSONException {
    JSONObject out = new JSONObject();
    out.put("series", query("SELECT series_k AS k, MAX(title) AS title, MAX(logo) AS logo, COUNT(*) AS n, MAX(updated) AS updated"
        + " FROM progress WHERE series_k IS NOT NULL AND series_k<>'' GROUP BY series_k ORDER BY updated DESC"));
    out.put("movies", query("SELECT k, title, logo, pos, dur, done, updated FROM progress"
        + " WHERE series_k IS NULL OR series_k='' ORDER BY updated DESC"));
    return out;
  }

  /** Deletes watch progress. scope: all | series | movies | one (series_k or k given). Returns rows removed. */
  public int clearProgress(String scope, String seriesK, String k) {
    SQLiteDatabase db = getWritableDatabase();
    switch (scope) {
      case "all":
        return db.delete("progress", null, null);
      case "series":
        return db.delete("progress", "series_k IS NOT NULL AND series_k<>''", null);
      case "movies":
        return db.delete("progress", "series_k IS NULL OR series_k=''", null);
      default:
        if (seriesK != null && !seriesK.isEmpty()) return db.delete("progress", "series_k=?", new String[] {seriesK});
        if (k != null && !k.isEmpty()) return db.delete("progress", "k=?", new String[] {k});
        return 0;
    }
  }

  public void clearHistory() {
    SQLiteDatabase db = getWritableDatabase();
    db.delete("recent", null, null);
    db.delete("progress", null, null);
  }

  // ---------------------------------------------------------------- EPG

  public JSONObject nowNext(JSONArray chans, long now) throws JSONException {
    JSONObject out = new JSONObject();
    SQLiteDatabase db = getReadableDatabase();
    for (int i = 0; i < chans.length(); i++) {
      String ch = chans.optString(i);
      if (ch == null || ch.isEmpty() || out.has(ch)) continue;
      JSONArray arr = new JSONArray();
      try (Cursor c = db.rawQuery("SELECT start,stop,title,descr FROM epg WHERE chan=? AND stop>? ORDER BY start LIMIT 2",
          new String[] {ch, String.valueOf(now)})) {
        while (c.moveToNext()) arr.put(row(c));
      }
      if (arr.length() > 0) out.put(ch, arr);
    }
    return out;
  }

  public JSONArray programmes(String chan, long from, long to) throws JSONException {
    return query("SELECT start,stop,title,descr FROM epg WHERE chan=? AND stop>? AND start<? ORDER BY start", chan, from, to);
  }

  /** Programmes for many channels in one go (TV guide grid). */
  public JSONObject guide(JSONArray chans, long from, long to) throws JSONException {
    JSONObject out = new JSONObject();
    for (int i = 0; i < chans.length(); i++) {
      String ch = chans.optString(i);
      if (ch.isEmpty() || out.has(ch)) continue;
      out.put(ch, query("SELECT start,stop,title FROM epg WHERE chan=? AND stop>? AND start<? ORDER BY start", ch, from, to));
    }
    return out;
  }

  public JSONArray epgChannelKeys() {
    JSONArray a = new JSONArray();
    try (Cursor c = getReadableDatabase().rawQuery("SELECT DISTINCT epg FROM live WHERE epg IS NOT NULL AND epg<>''", null)) {
      while (c.moveToNext()) a.put(c.getString(0));
    }
    return a;
  }

  // ---------------------------------------------------------------- backup

  public JSONObject exportBackup() throws JSONException {
    JSONObject o = new JSONObject();
    o.put("playlists", query("SELECT name,url,ua,epg_url,auto_hours,enabled FROM playlists ORDER BY sort,id"));
    o.put("fav", query("SELECT * FROM fav"));
    o.put("progress", query("SELECT * FROM progress"));
    o.put("recent", query("SELECT * FROM recent"));
    o.put("grp_pref", query("SELECT * FROM grp_pref"));
    return o;
  }

  private static final java.util.Map<String, java.util.Set<String>> BACKUP_COLUMNS = new java.util.HashMap<>();

  static {
    BACKUP_COLUMNS.put("fav", cols("kind", "k", "title", "logo", "added", "ord"));
    BACKUP_COLUMNS.put("progress", cols("k", "kind", "title", "sub", "logo", "series_k", "season", "ep", "pos", "dur", "updated", "done", "hidden"));
    BACKUP_COLUMNS.put("recent", cols("k", "title", "logo", "at"));
    BACKUP_COLUMNS.put("grp_pref", cols("kind", "name", "hidden", "locked", "ord"));
  }

  private static java.util.Set<String> cols(String... names) {
    return new java.util.HashSet<>(java.util.Arrays.asList(names));
  }

  public void importBackup(JSONObject o) throws JSONException {
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransactionNonExclusive();
    try {
      String[][] tables = {{"fav", "fav"}, {"progress", "progress"}, {"recent", "recent"}, {"grp_pref", "grp_pref"}};
      for (String[] t : tables) {
        JSONArray rows = o.optJSONArray(t[0]);
        if (rows == null) continue;
        java.util.Set<String> allowed = BACKUP_COLUMNS.get(t[1]);
        for (int i = 0; i < rows.length(); i++) {
          JSONObject r = rows.getJSONObject(i);
          ContentValues cv = new ContentValues();
          java.util.Iterator<String> it = r.keys();
          while (it.hasNext()) {
            String key = it.next();
            // Column names go straight into SQL, so only known columns are accepted from a backup file.
            if (!allowed.contains(key)) continue;
            Object v = r.get(key);
            if (v instanceof Number) cv.put(key, ((Number) v).longValue());
            else if (v == JSONObject.NULL) cv.putNull(key);
            else cv.put(key, String.valueOf(v));
          }
          db.insertWithOnConflict(t[1], null, cv, SQLiteDatabase.CONFLICT_REPLACE);
        }
      }
      JSONArray pls = o.optJSONArray("playlists");
      if (pls != null) {
        for (int i = 0; i < pls.length(); i++) {
          JSONObject p = pls.getJSONObject(i);
          if (scalar("SELECT COUNT(*) FROM playlists WHERE url=?", p.optString("url")) == 0) addPlaylist(p);
        }
      }
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
  }
}
