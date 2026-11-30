package com.topplayer.tv;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Turns the answers of an Xtream Codes panel (player_api.php) into import rows.
 * The big lists (live, films, series) are read as a stream; the answer for one series is small and read as a tree.
 * Pure Java apart from org.json.
 */
final class XtreamFeed {
  private XtreamFeed() {}

  /** Where the number of bytes read is kept, so the screen can show a percentage. */
  static final class Progress {
    volatile long done;
    volatile long total = 1;

    int percent() {
      return (int) Math.min(99, done * 100 / Math.max(1, total));
    }
  }

  private static JsonStream open(File f, Progress progress) throws IOException {
    final CountingInputStream in = new CountingInputStream(new FileInputStream(f));
    final long before = progress == null ? 0 : progress.done;
    java.io.Reader r = new InputStreamReader(in, StandardCharsets.UTF_8) {
      @Override
      public int read(char[] b, int off, int len) throws IOException {
        int n = super.read(b, off, len);
        if (progress != null) progress.done = before + in.count;
        return n;
      }
    };
    return new JsonStream(new java.io.BufferedReader(r, 1 << 16));
  }

  /** category_id -> category_name */
  static Map<String, String> categories(File f) throws IOException {
    Map<String, String> out = new HashMap<>();
    try (JsonStream js = open(f, null)) {
      js.beginArray();
      while (js.hasNext()) {
        js.beginObject();
        String id = null, name = null;
        while (js.hasNext()) {
          String n = js.nextName();
          if (n.equals("category_id")) id = js.nextScalar();
          else if (n.equals("category_name")) name = js.nextScalar();
          else js.nextScalar();
        }
        js.endObject();
        if (id != null && name != null) out.put(id, name.trim());
      }
      js.endArray();
    }
    return out;
  }

  private static String ext(String e, String fallback) {
    if (e == null) return fallback;
    String t = e.trim().toLowerCase();
    return t.matches("[a-z0-9]{2,5}") ? t : fallback;
  }

  private static boolean usable(String s) {
    return s != null && !s.trim().isEmpty();
  }

  /** @return false when the consumer stopped (the import failed), so the caller can stop reading */
  static boolean live(File f, Map<String, String> cats, XtreamAccount a, ImportCore core, Pipeline.Sink<ImportCore.Row> sink, Progress progress) throws IOException {
    try (JsonStream js = open(f, progress)) {
      js.beginArray();
      while (js.hasNext()) {
        js.beginObject();
        String name = null, id = null, icon = null, epg = null, cat = null;
        while (js.hasNext()) {
          String n = js.nextName();
          switch (n) {
            case "name": name = js.nextScalar(); break;
            case "stream_id": id = js.nextScalar(); break;
            case "stream_icon": icon = js.nextScalar(); break;
            case "epg_channel_id": epg = js.nextScalar(); break;
            case "category_id": cat = js.nextScalar(); break;
            default: js.nextScalar();
          }
        }
        js.endObject();
        if (!usable(name) || !usable(id)) continue;
        String grp = cat == null ? "" : cats.getOrDefault(cat, "");
        if (!sink.put(core.buildLive(name.trim(), icon, grp, a.liveUrl(id.trim()), epg))) return false;
      }
      js.endArray();
    }
    return true;
  }

  static boolean movies(File f, Map<String, String> cats, XtreamAccount a, ImportCore core, Pipeline.Sink<ImportCore.Row> sink, Progress progress) throws IOException {
    int latest = Calendar.getInstance().get(Calendar.YEAR) + 1;
    try (JsonStream js = open(f, progress)) {
      js.beginArray();
      while (js.hasNext()) {
        js.beginObject();
        String name = null, id = null, icon = null, cat = null, container = null, year = null;
        while (js.hasNext()) {
          String n = js.nextName();
          switch (n) {
            case "name": name = js.nextScalar(); break;
            case "stream_id": id = js.nextScalar(); break;
            case "stream_icon": icon = js.nextScalar(); break;
            case "category_id": cat = js.nextScalar(); break;
            case "container_extension": container = js.nextScalar(); break;
            case "year": year = js.nextScalar(); break;
            default: js.nextScalar();
          }
        }
        js.endObject();
        if (!usable(name) || !usable(id)) continue;
        int y = 0;
        if (year != null && year.trim().matches("(19|20)\\d\\d")) y = Integer.parseInt(year.trim());
        if (y == 0 || y > latest) y = Classifier.extractYear(name);
        String grp = cat == null ? "" : cats.getOrDefault(cat, "");
        String url = a.movieUrl(id.trim(), ext(container, "mp4"));
        if (!sink.put(core.buildMovie(name.trim(), icon, grp, url, y))) return false;
      }
      js.endArray();
    }
    return true;
  }

  static boolean series(File f, Map<String, String> cats, ImportCore core, Pipeline.Sink<ImportCore.Row> sink, Progress progress) throws IOException {
    try (JsonStream js = open(f, progress)) {
      js.beginArray();
      while (js.hasNext()) {
        js.beginObject();
        String name = null, id = null, cover = null, cat = null;
        while (js.hasNext()) {
          String n = js.nextName();
          switch (n) {
            case "name": name = js.nextScalar(); break;
            case "series_id": id = js.nextScalar(); break;
            case "cover": cover = js.nextScalar(); break;
            case "category_id": cat = js.nextScalar(); break;
            default: js.nextScalar(); // plot, cast, backdrop_path (an array) ... are skipped
          }
        }
        js.endObject();
        if (!usable(name) || !usable(id)) continue;
        long xtId;
        try {
          xtId = Long.parseLong(id.trim());
        } catch (NumberFormatException e) {
          continue;
        }
        String grp = cat == null ? "" : cats.getOrDefault(cat, "");
        if (!sink.put(core.buildSeriesXt(name.trim(), cover, grp, xtId))) return false;
      }
      js.endArray();
    }
    return true;
  }

  // ---------------------------------------------------------------- one series (get_series_info)

  static final class Episode {
    int season;
    int number;
    String name;
    String url;
    String logo;
  }

  static final class SeriesInfo {
    final List<Episode> episodes = new ArrayList<>();
    /** What the detail screen shows besides the episode list (plot, cast, cover ...), same shape as before */
    JSONObject details = new JSONObject();
  }

  /**
   * Reads the answer of get_series_info: episodes either as an object per season or as an array of arrays.
   * Episodes with a season/number that was already seen are skipped (the app identifies an episode by that pair).
   */
  static SeriesInfo parseSeriesInfo(JSONObject r, XtreamAccount a) throws Exception {
    SeriesInfo out = new SeriesInfo();
    JSONObject info = r.optJSONObject("info");
    JSONObject details = new JSONObject();
    copy(info, details, "plot", null);
    copy(info, details, "cast", null);
    copy(info, details, "director", null);
    copy(info, details, "genre", null);
    copy(info, details, "releaseDate", "release_date");
    copy(info, details, "rating", null);
    copy(info, details, "cover", null);
    if (info != null) {
      JSONArray bd = info.optJSONArray("backdrop_path");
      if (bd != null && bd.length() > 0) details.put("backdrop", bd.optString(0));
    }
    JSONObject perEpisode = new JSONObject(); // "season|number" -> title, plot, duration, image
    Set<String> seen = new HashSet<>();
    Object episodes = r.opt("episodes");
    if (episodes instanceof JSONObject) {
      JSONObject em = (JSONObject) episodes;
      List<String> seasons = new ArrayList<>();
      for (Iterator<String> it = em.keys(); it.hasNext(); ) seasons.add(it.next());
      for (String key : seasons) addEpisodes(em.optJSONArray(key), parseIntSafe(key), a, out, perEpisode, seen);
    } else if (episodes instanceof JSONArray) {
      JSONArray ea = (JSONArray) episodes;
      for (int i = 0; i < ea.length(); i++) addEpisodes(ea.optJSONArray(i), 0, a, out, perEpisode, seen);
    }
    details.put("episodes", perEpisode);
    out.details = details;
    return out;
  }

  private static int parseIntSafe(String s) {
    try {
      return Integer.parseInt(s.trim());
    } catch (Exception e) {
      return 0;
    }
  }

  private static void addEpisodes(JSONArray arr, int seasonFromKey, XtreamAccount a, SeriesInfo out, JSONObject perEpisode, Set<String> seen) throws Exception {
    if (arr == null) return;
    for (int i = 0; i < arr.length(); i++) {
      JSONObject e = arr.optJSONObject(i);
      if (e == null) continue;
      String id = e.optString("id", "").trim();
      if (id.isEmpty() || id.equals("null")) continue;
      int season = e.has("season") ? e.optInt("season", seasonFromKey) : seasonFromKey;
      int number = e.optInt("episode_num", 0);
      if (number <= 0) number = i + 1;
      if (!seen.add(season + "|" + number)) continue;
      JSONObject ei = e.optJSONObject("info");
      Episode ep = new Episode();
      ep.season = season;
      ep.number = number;
      ep.name = e.optString("title", "");
      ep.url = a.seriesUrl(id, ext(e.optString("container_extension", ""), "mp4"));
      ep.logo = ei == null ? "" : ei.optString("movie_image", "");
      out.episodes.add(ep);
      JSONObject o = new JSONObject();
      o.put("title", ep.name);
      if (ei != null) {
        copy(ei, o, "plot", null);
        copy(ei, o, "duration", null);
        copy(ei, o, "duration_secs", null);
        copy(ei, o, "movie_image", null);
        copy(ei, o, "rating", null);
      }
      perEpisode.put(season + "|" + number, o);
    }
  }

  static void copy(JSONObject from, JSONObject to, String key, String alt) throws Exception {
    if (from == null) return;
    Object v = from.opt(key);
    if ((v == null || "".equals(v) || v == JSONObject.NULL) && alt != null) v = from.opt(alt);
    if (v != null && v != JSONObject.NULL && !"".equals(String.valueOf(v).trim())) to.put(key, v);
  }
}
