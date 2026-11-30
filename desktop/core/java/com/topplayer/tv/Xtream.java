package com.topplayer.tv;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Optional extras for playlists that come from an Xtream Codes panel (get.php links): plot, cast,
 * rating, backdrops and episode titles. Everything is best effort and cached.
 */
final class Xtream {
  private static final Pattern MOVIE_ID = Pattern.compile("/movie/[^/]+/[^/]+/(\\d+)");
  private static final long DAY = 24 * 3600_000L;

  private Xtream() {}

  static JSONObject movieInfo(Context ctx, Db db, String key) throws Exception {
    JSONObject m = db.movie(key);
    if (m == null) return null;
    Importer.Xtream x = Importer.xtream(m.optString("purl"));
    Matcher mm = MOVIE_ID.matcher(m.optString("url"));
    if (x == null || !mm.find()) return null;
    String id = mm.group(1);
    String cacheKey = "xt:m:" + m.optLong("pid") + ":" + id;
    JSONObject cached = cached(db, cacheKey, 7 * DAY);
    if (cached != null) return cached;
    String json = Net.getString(x.api("get_vod_info") + "&vod_id=" + id, m.optString("pua"));
    JSONObject r = new JSONObject(json);
    JSONObject info = r.optJSONObject("info");
    if (info == null) return null;
    JSONObject out = new JSONObject();
    copy(info, out, "plot", "description");
    copy(info, out, "cast", "actors");
    copy(info, out, "director", null);
    copy(info, out, "genre", null);
    copy(info, out, "releasedate", "release_date");
    copy(info, out, "duration", null);
    copy(info, out, "duration_secs", null);
    copy(info, out, "rating", null);
    copy(info, out, "country", null);
    copy(info, out, "movie_image", "cover_big");
    JSONArray bd = info.optJSONArray("backdrop_path");
    if (bd != null && bd.length() > 0) out.put("backdrop", bd.optString(0));
    store(db, cacheKey, out);
    return out;
  }

  private static final String SERIES_ROW = "SELECT series.id, series.k, series.name, series.pid, series.xt_id, series.xt_sync,"
      + " playlists.url AS purl, playlists.ua AS pua FROM series JOIN playlists ON playlists.id=series.pid"
      + " WHERE series.k=? AND playlists.enabled=1 ORDER BY series.pid, series.ord LIMIT 1";

  /**
   * A series that came from the Xtream API is just a name until it is opened. This fetches its episodes
   * (get_series_info) the first time and again after twelve hours, and keeps them in the episode table.
   * If the panel cannot be reached, episodes fetched earlier are kept; without any, the error is thrown.
   */
  static void ensureEpisodes(Context ctx, Db db, String key) throws Exception {
    if (MEM_EPS.containsKey(key)) return; // fetched a moment ago, still waiting to be saved
    JSONObject s = db.one(SERIES_ROW, key);
    if (s == null || s.optLong("xt_id") <= 0) return;
    if (!needsEpisodes(db, s)) return;
    synchronized (Xtream.class) {
      s = db.one(SERIES_ROW, key); // another thread may have fetched them while we waited
      if (s == null || !needsEpisodes(db, s)) return;
      boolean have = db.scalar("SELECT COUNT(*) FROM episode WHERE series_id=?", s.getLong("id")) > 0;
      try {
        fetchEpisodes(db, s);
      } catch (Exception e) {
        if (!have) throw e;
      }
    }
  }

  private static boolean needsEpisodes(Db db, JSONObject s) throws Exception {
    boolean have = db.scalar("SELECT COUNT(*) FROM episode WHERE series_id=?", s.getLong("id")) > 0;
    return !have || System.currentTimeMillis() - s.optLong("xt_sync") > 12 * 3600_000L;
  }

  private static void fetchEpisodes(Db db, JSONObject s) throws Exception {
    XtreamAccount a = XtreamAccount.parse(s.optString("purl"));
    if (a == null) return;
    String json = Net.getString(a.api("get_series_info") + "&series_id=" + s.getLong("xt_id"), s.optString("pua"));
    XtreamFeed.SeriesInfo info = XtreamFeed.parseSeriesInfo(new JSONObject(json), a);
    if (info.episodes.isEmpty()) return; // nothing yet: ask again next time
    final String key = s.getString("k");
    final String base = key.startsWith("S|") ? key.substring(2) : key;
    final long pid = s.getLong("pid");
    // same shape the detail screen already knows (plot, cover, per episode info) is stored below, so it needs no second request
    JSONArray mem = new JSONArray();
    int o = 0;
    for (XtreamFeed.Episode e : info.episodes) {
      JSONObject r = new JSONObject();
      r.put("k", "E|" + base + "|" + e.season + "|" + e.number);
      r.put("season", e.season);
      r.put("ep", e.number);
      r.put("name", e.name);
      r.put("url", e.url);
      r.put("logo", e.logo);
      r.put("ord", o++);
      mem.put(r);
    }
    MEM_EPS.put(key, mem);
    SAVER.execute(() -> {
      try {
        saveEpisodes(db, key, pid, base, info);
      } catch (Exception e) {
        android.util.Log.w("Topplayer", "saving episodes of " + key + ": " + e);
      }
      MEM_EPS.remove(key);
    });
    store(db, "xt:s:" + s.getLong("pid") + ":" + key, info.details);
  }

  private static void saveEpisodes(Db db, String key, long pid, String base, XtreamFeed.SeriesInfo info) {
    android.database.sqlite.SQLiteDatabase w = db.getWritableDatabase();
    w.beginTransactionNonExclusive();
    try {
      // looked up again here: a refresh that finished in the meantime gave the series a new row
      long id = db.scalar("SELECT COALESCE(MAX(id),0) FROM series WHERE k=? AND pid=?", key, pid);
      if (id <= 0) return;
      w.delete("episode", "series_id=?", new String[] {String.valueOf(id)});
      android.database.sqlite.SQLiteStatement ins = w.compileStatement(
          "INSERT INTO episode(pid,series_id,k,season,ep,name,url,logo,ua,ref,ord) VALUES(?,?,?,?,?,?,?,?,NULL,NULL,?)");
      java.util.HashSet<Integer> seasons = new java.util.HashSet<>();
      int ord = 0;
      for (XtreamFeed.Episode e : info.episodes) {
        ins.clearBindings();
        ins.bindLong(1, pid);
        ins.bindLong(2, id);
        ins.bindString(3, "E|" + base + "|" + e.season + "|" + e.number);
        ins.bindLong(4, e.season);
        ins.bindLong(5, e.number);
        ins.bindString(6, e.name);
        ins.bindString(7, e.url);
        ins.bindString(8, e.logo);
        ins.bindLong(9, ord++);
        ins.executeInsert();
        seasons.add(e.season);
      }
      android.content.ContentValues cv = new android.content.ContentValues();
      cv.put("n_eps", info.episodes.size());
      cv.put("n_seasons", seasons.size());
      cv.put("xt_sync", System.currentTimeMillis());
      w.update("series", cv, "id=?", new String[] {String.valueOf(id)});
      w.setTransactionSuccessful();
    } finally {
      w.endTransaction();
    }
  }

  static JSONObject seriesInfo(Context ctx, Db db, String key) throws Exception {
    JSONObject s = db.one("SELECT series.name, series.pid, series.xt_id, playlists.url AS purl, playlists.ua AS pua FROM series"
        + " JOIN playlists ON playlists.id=series.pid WHERE series.k=? ORDER BY series.pid LIMIT 1", key);
    if (s == null) return null;
    Importer.Xtream x = Importer.xtream(s.optString("purl"));
    if (x == null) return null;
    long pid = s.optLong("pid");
    String cacheKey = "xt:s:" + pid + ":" + key;
    if (s.optLong("xt_id") > 0) {
      // from the API: the id is known, no guessing by name
      try {
        ensureEpisodes(ctx, db, key);
      } catch (Exception ignored) {
        // the detail screen shows what is there
      }
      return cached(db, cacheKey, 7 * DAY);
    }
    JSONObject cached = cached(db, cacheKey, 2 * DAY);
    if (cached != null) return cached;

    // Series list (cached on disk for a day)
    File f = new File(ctx.getCacheDir(), "xt_series_" + pid + ".json");
    if (!f.exists() || System.currentTimeMillis() - f.lastModified() > DAY) {
      Net.download(x.api("get_series"), s.optString("pua"), f, null);
    }
    JSONArray list = new JSONArray(readFile(f));
    String want = matchKey(s.optString("name"));
    String seriesId = null;
    JSONObject hit = null;
    for (int pass = 0; pass < 2 && seriesId == null; pass++) {
      for (int i = 0; i < list.length(); i++) {
        JSONObject o = list.optJSONObject(i);
        if (o == null) continue;
        String k = matchKey(o.optString("name"));
        if (pass == 0 ? k.equals(want) : (k.startsWith(want) || want.startsWith(k)) && Math.min(k.length(), want.length()) > 3) {
          seriesId = o.optString("series_id");
          hit = o;
          break;
        }
      }
    }
    if (seriesId == null) return null;
    String json = Net.getString(x.api("get_series_info") + "&series_id=" + seriesId, s.optString("pua"));
    JSONObject r = new JSONObject(json);
    JSONObject info = r.optJSONObject("info");
    JSONObject out = new JSONObject();
    JSONObject src = info != null ? info : hit;
    copy(src, out, "plot", null);
    copy(src, out, "cast", null);
    copy(src, out, "director", null);
    copy(src, out, "genre", null);
    copy(src, out, "releaseDate", "release_date");
    copy(src, out, "rating", null);
    copy(src, out, "cover", null);
    JSONArray bd = src.optJSONArray("backdrop_path");
    if (bd != null && bd.length() > 0) out.put("backdrop", bd.optString(0));
    JSONObject eps = new JSONObject();
    Object episodes = r.opt("episodes");
    if (episodes instanceof JSONObject) {
      JSONObject em = (JSONObject) episodes;
      for (java.util.Iterator<String> it = em.keys(); it.hasNext(); ) {
        String season = it.next();
        addEpisodes(em.optJSONArray(season), eps);
      }
    } else if (episodes instanceof JSONArray) {
      JSONArray ea = (JSONArray) episodes;
      for (int i = 0; i < ea.length(); i++) addEpisodes(ea.optJSONArray(i), eps);
    }
    out.put("episodes", eps);
    store(db, cacheKey, out);
    return out;
  }

  private static void addEpisodes(JSONArray arr, JSONObject eps) throws Exception {
    if (arr == null) return;
    for (int i = 0; i < arr.length(); i++) {
      JSONObject e = arr.optJSONObject(i);
      if (e == null) continue;
      int season = e.optInt("season");
      int num = e.optInt("episode_num");
      JSONObject o = new JSONObject();
      o.put("title", e.optString("title"));
      JSONObject info = e.optJSONObject("info");
      if (info != null) {
        copy(info, o, "plot", null);
        copy(info, o, "duration", null);
        copy(info, o, "duration_secs", null);
        copy(info, o, "movie_image", null);
        copy(info, o, "rating", null);
      }
      eps.put(season + "|" + num, o);
    }
  }

  static String matchKey(String name) {
    String n = name.replaceFirst("^\\s*[\\[(]?[A-Za-z]{2,3}[\\])]?\\s*[:|\\-]+\\s*", "");
    n = n.replaceAll("[\\(\\[]\\s*(?:19|20)\\d{2}\\s*[\\)\\]]", "");
    return Classifier.normalize(n).replace(" ", "");
  }

  private static void copy(JSONObject from, JSONObject to, String key, String alt) throws Exception {
    if (from == null) return;
    Object v = from.opt(key);
    if ((v == null || "".equals(v) || v == JSONObject.NULL) && alt != null) v = from.opt(alt);
    if (v != null && v != JSONObject.NULL && !"".equals(String.valueOf(v).trim())) to.put(key, v);
  }

  // Writes wait while an import holds the database. Film and series info and fetched episodes are therefore kept in
  // memory first and saved one by one on SAVER, so the detail page shows them at once instead of after the import.
  private static final java.util.concurrent.ExecutorService SAVER = java.util.concurrent.Executors.newSingleThreadExecutor();
  private static final java.util.Map<String, JSONObject> MEM_KV = new java.util.concurrent.ConcurrentHashMap<>();
  private static final java.util.Map<String, JSONArray> MEM_EPS = new java.util.concurrent.ConcurrentHashMap<>();

  /** Episodes fetched for a series that are not in the database yet, with the progress already watched. */
  static JSONArray memoryEpisodes(Db db, String key) {
    JSONArray mem = MEM_EPS.get(key);
    if (mem == null) return null;
    try {
      JSONArray out = new JSONArray();
      JSONArray prog = db.query("SELECT k,pos,dur,done,updated FROM progress WHERE series_k=?", key);
      JSONObject pm = new JSONObject();
      for (int i = 0; i < prog.length(); i++) pm.put(prog.getJSONObject(i).getString("k"), prog.getJSONObject(i));
      for (int i = 0; i < mem.length(); i++) {
        JSONObject e = new JSONObject(mem.getJSONObject(i).toString());
        JSONObject p = pm.optJSONObject(e.getString("k"));
        if (p != null) e.put("progress", p);
        out.put(e);
      }
      return out;
    } catch (Exception e) {
      return mem;
    }
  }

  private static JSONObject cached(Db db, String key, long maxAge) {
    JSONObject m = MEM_KV.get(key);
    if (m != null) return System.currentTimeMillis() - m.optLong("_at") > maxAge ? null : m;
    try {
      String v = db.kvGet(key);
      if (v == null) return null;
      JSONObject o = new JSONObject(v);
      if (System.currentTimeMillis() - o.optLong("_at") > maxAge) return null;
      return o;
    } catch (Exception e) {
      return null;
    }
  }

  private static void store(Db db, String key, JSONObject o) throws Exception {
    o.put("_at", System.currentTimeMillis());
    MEM_KV.put(key, o);
    final String v = o.toString();
    SAVER.execute(() -> {
      db.kvSet(key, v);
      MEM_KV.remove(key);
    });
  }

  private static String readFile(File f) throws Exception {
    try (InputStream in = new FileInputStream(f)) {
      java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
      byte[] b = new byte[65536];
      int n;
      while ((n = in.read(b)) > 0) bo.write(b, 0, n);
      return new String(bo.toByteArray(), StandardCharsets.UTF_8);
    }
  }

  static void unused(OutputStream o, FileOutputStream f) {}
}
