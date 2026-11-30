package com.topplayer.tv;

import android.content.ContentValues;
import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;
import android.net.Uri;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Downloads and imports an M3U playlist into the database (live, films, series + episodes). */
public final class Importer {
  public interface Events {
    void emit(String name, JSONObject data);
  }

  private static final Set<Long> running = new HashSet<>();

  private Importer() {}

  /** Xtream Codes credentials embedded in a get.php style URL, or null. */
  public static final class Xtream {
    public String server, user, pass;

    public String api(String action) {
      return server + "/player_api.php?username=" + Uri.encode(user) + "&password=" + Uri.encode(pass)
          + (action == null ? "" : "&action=" + action);
    }

    public String xmltv() {
      return server + "/xmltv.php?username=" + Uri.encode(user) + "&password=" + Uri.encode(pass);
    }
  }

  public static Xtream xtream(String url) {
    XtreamAccount a = XtreamAccount.parse(url);
    if (a == null) return null;
    Xtream x = new Xtream();
    x.server = a.base;
    x.user = a.user;
    x.pass = a.pass;
    return x;
  }

  /** Playlist bundled in the APK (the test list). */
  static final String DEMO_URL = "asset:demo.m3u";

  static File localFile(Context ctx, long pid) {
    return new File(ctx.getFilesDir(), "playlist_" + pid + ".m3u");
  }

  public static boolean isRunning(long pid) {
    synchronized (running) {
      return running.contains(pid);
    }
  }

  public static void refresh(Context ctx, long pid, Events ev) {
    synchronized (running) {
      if (!running.add(pid)) return;
    }
    Db db = Db.get(ctx);
    JSONObject done = new JSONObject();
    final long started = System.nanoTime();
    try {
      done.put("pid", pid);
      JSONObject pl = db.playlist(pid);
      if (pl == null) throw new IllegalStateException("Playlist not found");
      String url = pl.optString("url");
      String ua = pl.optString("ua");
      long[] timing = new long[2]; // parse ms, index ms
      int[] counts = null;
      String source = "m3u";
      long downloaded = started;

      // An Xtream link: ask the panel for real lists and real series (nothing to guess from names). If anything
      // goes wrong the plain playlist below still works, so the import never gets worse than before.
      XtreamAccount xtream = url.startsWith("local:") || url.startsWith("asset:") ? null : XtreamAccount.parse(url);
      if (xtream != null && pl.optInt("xt_api", 1) != 0) {
        XtreamImporter.Files files = null;
        try {
          progress(ev, pid, "download", 0, 0);
          files = XtreamImporter.download(xtream, ua, ctx.getCacheDir(), pid, (d, t) -> progress(ev, pid, "download", d, t));
          downloaded = System.nanoTime();
          progress(ev, pid, "parse", 0, 0);
          counts = importXtream(db, pid, xtream, files, ev, timing);
          source = "xtream";
        } catch (Throwable t) {
          counts = null;
          android.util.Log.w("Topplayer", "Xtream API import failed, using the playlist instead: " + t);
          try {
            done.put("api_error", t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
          } catch (Exception ignored) {
          }
        } finally {
          if (files != null) files.delete();
        }
      }

      if (counts == null) {
        File file;
        if (url.startsWith("local:")) {
          file = localFile(ctx, pid);
          if (!file.exists()) throw new IllegalStateException("Local playlist file missing");
        } else if (url.startsWith("asset:")) {
          file = new File(ctx.getCacheDir(), "playlist_" + pid + ".m3u");
          try (java.io.InputStream in = ctx.getAssets().open(url.substring(6)); java.io.OutputStream out = new java.io.FileOutputStream(file)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
          }
        } else {
          file = new File(ctx.getCacheDir(), "playlist_" + pid + ".m3u");
          progress(ev, pid, "download", 0, 0);
          Net.download(url, ua, file, (d, t) -> progress(ev, pid, "download", d, t));
        }
        downloaded = System.nanoTime();
        progress(ev, pid, "parse", 0, 0);
        timing = new long[2];
        counts = importFile(db, pid, file, ev, timing);
      }
      done.put("source", source);
      done.put("ms_download", (downloaded - started) / 1000000);
      done.put("ms_parse", timing[0]);
      done.put("ms_index", timing[1]);
      done.put("ms_total", (System.nanoTime() - started) / 1000000);
      android.util.Log.i("Topplayer", "import " + pid + " via " + source + ": " + counts[0] + " live, " + counts[1] + " movies, " + counts[2] + " series, "
          + counts[3] + " episodes; download " + done.optLong("ms_download") + " ms, parse " + timing[0] + " ms, indexes " + timing[1] + " ms");
      done.put("ok", true);
      done.put("live", counts[0]);
      done.put("movie", counts[1]);
      done.put("series", counts[2]);
      done.put("episodes", counts[3]);
    } catch (Throwable t) {
      String msg = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
      try {
        done.put("ok", false);
        done.put("error", msg);
      } catch (Exception ignored) {
      }
      ContentValues cv = new ContentValues();
      cv.put("status", "error: " + msg);
      db.getWritableDatabase().update("playlists", cv, "id=?", new String[] {String.valueOf(pid)});
    } finally {
      synchronized (running) {
        running.remove(pid);
      }
    }
    ev.emit("import.done", done);
  }

  private static void progress(Events ev, long pid, String phase, long a, long b) {
    try {
      JSONObject o = new JSONObject();
      o.put("pid", pid);
      o.put("phase", phase);
      o.put("done", a);
      o.put("total", b);
      ev.emit("import.progress", o);
    } catch (Exception ignored) {
    }
  }

  private static void progressParse(Events ev, long pid, long items, int percent) {
    try {
      JSONObject o = new JSONObject();
      o.put("pid", pid);
      o.put("phase", "parse");
      o.put("done", items);
      o.put("total", 0);
      o.put("percent", percent);
      ev.emit("import.progress", o);
    } catch (Exception ignored) {
    }
  }

  /** Where the rows come from: reads them (on the helper thread) and says how far it is. */
  interface Feeder {
    void feed(Pipeline.Sink<ImportCore.Row> sink, ImportCore core, String[] headerEpg) throws Exception;

    int percent();
  }

  /** Import from a downloaded .m3u file. */
  static int[] importFile(Db dbh, long pid, final File file, Events ev, long[] timing) throws Exception {
    final long fileSize = Math.max(1, file.length());
    final CountingInputStream[] counted = new CountingInputStream[1];
    Feeder feeder = new Feeder() {
      @Override
      public void feed(final Pipeline.Sink<ImportCore.Row> sink, final ImportCore core, final String[] headerEpg) throws Exception {
        counted[0] = new CountingInputStream(new FileInputStream(file));
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(counted[0], StandardCharsets.UTF_8), 1 << 16)) {
          M3uParser.parse(reader, new M3uParser.Callback() {
            @Override
            public void onHeader(Map<String, String> h) {
              String e = h.get("url-tvg");
              if (e == null || e.isEmpty()) e = h.get("x-tvg-url");
              if (e == null || e.isEmpty()) e = h.get("tvg-url");
              if (e != null && !e.isEmpty()) headerEpg[0] = e;
            }

            @Override
            public boolean onEntry(M3uParser.Entry e) {
              return sink.put(core.build(e));
            }
          });
        }
      }

      @Override
      public int percent() {
        CountingInputStream c = counted[0];
        return c == null ? 0 : (int) Math.min(99, c.count * 100 / fileSize);
      }
    };
    return importInto(dbh, pid, ev, timing, "m3u", feeder);
  }

  /** Import from the downloaded answers of the Xtream API. */
  static int[] importXtream(Db dbh, long pid, final XtreamAccount account, final XtreamImporter.Files files, Events ev, long[] timing) throws Exception {
    final XtreamFeed.Progress progress = new XtreamFeed.Progress();
    Feeder feeder = new Feeder() {
      @Override
      public void feed(Pipeline.Sink<ImportCore.Row> sink, ImportCore core, String[] headerEpg) throws Exception {
        XtreamImporter.feed(files, account, core, sink, progress);
      }

      @Override
      public int percent() {
        return progress.percent();
      }
    };
    return importInto(dbh, pid, ev, timing, "xtream", feeder);
  }

  private static final String[] CONTENT = {"live", "movie", "series", "episode", "grp"};
  /** Rows per small transaction while the new list is built: other writes wait at most for one such step. */
  private static final int CHUNK = 3000;

  /**
   * Builds the new list next to the one in use and swaps it in at the end.
   * 1. The rows go into empty copies of the tables (live_stage ...), committed every few thousand rows. The lists on
   *    screen keep working from the old rows, and other writes (where you are in a film, favourites, episodes of a
   *    series) only wait for one small step instead of the whole import, which on a TV can take minutes.
   * 2. One short transaction swaps the rows of this playlist: delete the old ones, copy the new ones, rebuild the
   *    indexes. If anything fails before that, the old list simply stays.
   */
  private static int[] importInto(Db dbh, long pid, Events ev, long[] timing, String source, final Feeder feeder) throws Exception {
    final SQLiteDatabase db = dbh.getWritableDatabase();
    final int[] counts = new int[4];
    final String[] headerEpg = {""};
    final long parseStart = System.nanoTime();
    db.beginTransactionNonExclusive();
    try {
      for (String t : CONTENT) dbh.createStage(db, t);
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
    // series get their final id now (above every id in use), so the episodes keep pointing at the right series
    final long[] nextSeriesId = {dbh.scalar("SELECT COALESCE(MAX(id),0)+1 FROM series")};
    try {
      final int[] pending = {0};
      db.beginTransactionNonExclusive();
      try {
        final SQLiteStatement insLive = db.compileStatement(
            "INSERT INTO live_stage(pid,k,num,name,sname,logo,grp,url,epg,ua,ref,ord) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)");
        final SQLiteStatement insMovie = db.compileStatement(
            "INSERT INTO movie_stage(pid,k,name,sname,year,logo,grp,url,ua,ref,ord) VALUES(?,?,?,?,?,?,?,?,?,?,?)");
        final SQLiteStatement insSeries = db.compileStatement(
            "INSERT INTO series_stage(id,pid,k,name,sname,logo,grp,ord,xt_id) VALUES(?,?,?,?,?,?,?,?,?)");
        final SQLiteStatement insEp = db.compileStatement(
            "INSERT INTO episode_stage(pid,series_id,k,season,ep,name,url,logo,ua,ref,ord) VALUES(?,?,?,?,?,?,?,?,?,?,?)");

        final ImportCore core = new ImportCore();
        final ImportCore.Store store = new ImportCore.Store() {
          @Override
          public void insertLive(ImportCore.Row r) {
            insLive.clearBindings();
            insLive.bindLong(1, pid);
            insLive.bindString(2, r.key);
            insLive.bindLong(3, r.num);
            insLive.bindString(4, r.name);
            insLive.bindString(5, r.sname);
            insLive.bindString(6, r.logo);
            insLive.bindString(7, r.grp);
            insLive.bindString(8, r.url);
            insLive.bindString(9, r.epgKey);
            bindOpt(insLive, 10, r.ua);
            bindOpt(insLive, 11, r.ref);
            insLive.bindLong(12, r.ord);
            insLive.executeInsert();
          }

          @Override
          public void insertMovie(ImportCore.Row r) {
            insMovie.clearBindings();
            insMovie.bindLong(1, pid);
            insMovie.bindString(2, r.key);
            insMovie.bindString(3, r.name);
            insMovie.bindString(4, r.sname);
            insMovie.bindLong(5, r.year);
            insMovie.bindString(6, r.logo);
            insMovie.bindString(7, r.grp);
            insMovie.bindString(8, r.url);
            bindOpt(insMovie, 9, r.ua);
            bindOpt(insMovie, 10, r.ref);
            insMovie.bindLong(11, r.ord);
            insMovie.executeInsert();
          }

          @Override
          public long insertSeries(ImportCore.Row r) {
            long id = nextSeriesId[0]++;
            insSeries.clearBindings();
            insSeries.bindLong(1, id);
            insSeries.bindLong(2, pid);
            insSeries.bindString(3, r.seriesKey);
            insSeries.bindString(4, r.seriesName);
            insSeries.bindString(5, r.seriesNorm);
            insSeries.bindString(6, r.logo);
            insSeries.bindString(7, r.grp);
            insSeries.bindLong(8, r.ord);
            insSeries.bindLong(9, r.xtId);
            insSeries.executeInsert();
            return id;
          }

          @Override
          public void insertEpisode(ImportCore.Row r, long seriesId, String key, int episode, String title) {
            insEp.clearBindings();
            insEp.bindLong(1, pid);
            insEp.bindLong(2, seriesId);
            insEp.bindString(3, key);
            insEp.bindLong(4, r.season);
            insEp.bindLong(5, episode);
            insEp.bindString(6, title);
            insEp.bindString(7, r.url);
            insEp.bindString(8, r.logo);
            bindOpt(insEp, 9, r.ua);
            bindOpt(insEp, 10, r.ref);
            insEp.bindLong(11, r.ord);
            insEp.executeInsert();
          }
        };

        // One thread reads the rows while this thread (which owns the transaction) stores them.
        final String[] headerEpgRef = headerEpg;
        Pipeline.<ImportCore.Row>run(
            sink -> feeder.feed(sink, core, headerEpgRef),
            row -> {
              core.consume(row, store);
              if (row.ord % 2500 == 0 && row.ord > 0) progressParse(ev, pid, row.ord, feeder.percent());
              if (++pending[0] >= CHUNK) {
                // a small step is done: commit it, so a waiting write can go in between
                pending[0] = 0;
                db.setTransactionSuccessful();
                db.endTransaction();
                db.beginTransactionNonExclusive();
              }
            },
            512, 8);
        System.arraycopy(core.counts, 0, counts, 0, 4);
        // series stats
        SQLiteStatement upS = db.compileStatement("UPDATE series_stage SET n_eps=?, n_seasons=?, logo=CASE WHEN logo='' THEN ? ELSE logo END WHERE id=?");
        for (Map.Entry<Long, int[]> en : core.seriesStats.entrySet()) {
          upS.bindLong(1, en.getValue()[0]);
          upS.bindLong(2, core.seriesSeasons.get(en.getKey()).size());
          String l = core.seriesLogo.get(en.getKey());
          upS.bindString(3, l == null ? "" : l);
          upS.bindLong(4, en.getKey());
          upS.executeUpdateDelete();
        }
        SQLiteStatement insG = db.compileStatement("INSERT INTO grp_stage(pid,kind,name,ord,n) VALUES(?,?,?,?,?)");
        for (Map.Entry<String, int[]> en : core.groups.entrySet()) {
          int bar = en.getKey().indexOf('|');
          insG.bindLong(1, pid);
          insG.bindString(2, en.getKey().substring(0, bar));
          insG.bindString(3, en.getKey().substring(bar + 1));
          insG.bindLong(4, en.getValue()[0]);
          insG.bindLong(5, en.getValue()[1]);
          insG.executeInsert();
        }
        db.setTransactionSuccessful();
      } finally {
        db.endTransaction();
      }
      if (counts[0] + counts[1] + counts[2] + counts[3] == 0) throw new IllegalStateException("No channels found in playlist");

      // 2. the swap: short, and all or nothing
      long indexStart = System.nanoTime();
      progress(ev, pid, "index", 0, 0);
      db.beginTransactionNonExclusive();
      try {
        dbh.dropContentIndexes(db);
        String[] a = {String.valueOf(pid)};
        for (String t : CONTENT) db.delete(t, "pid=?", a);
        for (String t : CONTENT) {
          // new ids for everything except series, whose ids the episodes already use
          String cols = dbh.columnList(db, t, !t.equals("series"));
          db.execSQL("INSERT INTO " + t + "(" + cols + ") SELECT " + cols + " FROM " + t + "_stage");
        }
        ContentValues cv = new ContentValues();
        cv.put("n_live", counts[0]);
        cv.put("n_movie", counts[1]);
        cv.put("n_series", counts[2]);
        cv.put("last_refresh", System.currentTimeMillis());
        cv.put("header_epg", headerEpg[0]);
        cv.put("status", "ok");
        cv.put("source", source);
        db.update("playlists", cv, "id=?", a);
        dbh.createContentIndexes(db);
        for (String t : CONTENT) db.execSQL("DROP TABLE IF EXISTS " + t + "_stage");
        db.setTransactionSuccessful();
      } finally {
        db.endTransaction();
      }
      timing[0] = (indexStart - parseStart) / 1000000;
      timing[1] = (System.nanoTime() - indexStart) / 1000000;
    } catch (Exception e) {
      // the list in use was not touched; throw the half built copy away
      try {
        for (String t : CONTENT) db.execSQL("DROP TABLE IF EXISTS " + t + "_stage");
      } catch (Exception ignored) {
      }
      throw e;
    }
    dbh.checkpoint();
    return counts;
  }

  private static void bindOpt(SQLiteStatement s, int i, String v) {
    if (v == null || v.isEmpty()) s.bindNull(i);
    else s.bindString(i, v);
  }
}
