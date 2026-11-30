package com.topplayer.tv;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.Map;

/**
 * Imports a playlist through the Xtream Codes API instead of a big .m3u file: first an account check, then the
 * categories and the three lists (live, films, series) as JSON files, which are read as a stream afterwards.
 * Series come as real series (episodes are fetched per series when it is opened), so there is nothing left to guess
 * from file names. Pure Java apart from org.json; any problem is an IOException so the caller can fall back to the .m3u.
 */
final class XtreamImporter {
  private XtreamImporter() {}

  /** The downloaded answers. */
  static final class Files {
    final File liveCats, vodCats, seriesCats, live, vod, series;

    Files(File dir, long pid) {
      String p = "xt_" + pid + "_";
      liveCats = new File(dir, p + "live_categories.json");
      vodCats = new File(dir, p + "vod_categories.json");
      seriesCats = new File(dir, p + "series_categories.json");
      live = new File(dir, p + "live_streams.json");
      vod = new File(dir, p + "vod_streams.json");
      series = new File(dir, p + "series.json");
    }

    void delete() {
      for (File f : new File[] {liveCats, vodCats, seriesCats, live, vod, series}) {
        f.delete();
        new File(f.getPath() + ".part").delete();
      }
    }
  }

  /**
   * Checks the account and downloads everything.
   * @param progress called with (bytes so far, 0) over all files together
   */
  static Files download(XtreamAccount a, String ua, File dir, long pid, Net.Progress progress) throws IOException {
    checkAccount(a, ua);
    final Files f = new Files(dir, pid);
    try {
      File[] files = {f.liveCats, f.vodCats, f.seriesCats, f.live, f.vod, f.series};
      String[] actions = {"get_live_categories", "get_vod_categories", "get_series_categories", "get_live_streams", "get_vod_streams", "get_series"};
      long before = 0;
      for (int i = 0; i < files.length; i++) {
        final long offset = before;
        Net.download(a.api(actions[i]), ua, files[i], progress == null ? null : (d, t) -> progress.onBytes(offset + d, 0));
        before += files[i].length();
        requireJsonArray(files[i], actions[i]);
      }
    } catch (IOException | RuntimeException e) {
      f.delete();
      throw e;
    }
    return f;
  }

  /** player_api.php without an action gives the account: it has to exist and be active. */
  static void checkAccount(XtreamAccount a, String ua) throws IOException {
    String body = Net.getString(a.api(null), ua);
    JSONObject r;
    try {
      r = new JSONObject(body);
    } catch (Exception e) {
      throw new IOException("Xtream API: unexpected answer");
    }
    JSONObject user = r.optJSONObject("user_info");
    if (user == null) throw new IOException("Xtream API: no account information");
    String auth = user.optString("auth", "1");
    if (auth.equals("0") || auth.equalsIgnoreCase("false")) {
      throw new IOException("Xtream API: login refused (" + user.optString("message", "auth 0") + ")");
    }
    String status = user.optString("status", "Active");
    if (!status.isEmpty() && !status.equalsIgnoreCase("Active")) {
      throw new IOException("Xtream API: account " + status);
    }
  }

  /** A panel that does not know an action may answer with an object or a web page instead of a list. */
  private static void requireJsonArray(File f, String action) throws IOException {
    try (java.io.InputStream in = new java.io.FileInputStream(f)) {
      int c;
      while ((c = in.read()) >= 0) {
        if (c == ' ' || c == '\n' || c == '\r' || c == '\t' || c == 0xEF || c == 0xBB || c == 0xBF) continue;
        if (c == '[') return;
        throw new IOException("Xtream API: " + action + " did not return a list");
      }
      throw new IOException("Xtream API: " + action + " was empty");
    }
  }

  /**
   * Reads the downloaded lists into rows, in the order live, films, series.
   * @return false when the consumer stopped early
   */
  static boolean feed(Files f, XtreamAccount a, ImportCore core, Pipeline.Sink<ImportCore.Row> sink, XtreamFeed.Progress progress) throws IOException {
    progress.total = Math.max(1, f.live.length() + f.vod.length() + f.series.length());
    Map<String, String> liveCats = XtreamFeed.categories(f.liveCats);
    if (!XtreamFeed.live(f.live, liveCats, a, core, sink, progress)) return false;
    Map<String, String> vodCats = XtreamFeed.categories(f.vodCats);
    if (!XtreamFeed.movies(f.vod, vodCats, a, core, sink, progress)) return false;
    Map<String, String> seriesCats = XtreamFeed.categories(f.seriesCats);
    return XtreamFeed.series(f.series, seriesCats, core, sink, progress);
  }
}
