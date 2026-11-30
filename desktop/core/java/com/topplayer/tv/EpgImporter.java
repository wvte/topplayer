package com.topplayer.tv;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;
import android.util.Xml;

import org.json.JSONArray;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** XMLTV guide import. Keeps a window of 12h back to 4 days ahead, only for channels we know. */
public final class EpgImporter {
  private static volatile boolean running;

  private EpgImporter() {}

  public static boolean isRunning() {
    return running;
  }

  public static List<String> sources(Db db) throws Exception {
    LinkedHashSet<String> urls = new LinkedHashSet<>();
    JSONArray pls = db.playlists();
    for (int i = 0; i < pls.length(); i++) {
      JSONObject p = pls.getJSONObject(i);
      if (p.optInt("enabled", 1) == 0) continue;
      String custom = p.optString("epg_url", "").trim();
      String header = p.optString("header_epg", "").trim();
      String src = !custom.isEmpty() ? custom : header;
      if (!src.isEmpty()) {
        for (String u : src.split(",")) if (!u.trim().isEmpty()) urls.add(u.trim());
      } else {
        Importer.Xtream x = Importer.xtream(p.optString("url"));
        if (x != null) urls.add(x.xmltv());
      }
    }
    return new ArrayList<>(urls);
  }

  public static void refresh(Context ctx, Importer.Events ev) {
    if (running) return;
    running = true;
    JSONObject done = new JSONObject();
    Db dbh = Db.get(ctx);
    try {
      List<String> urls = sources(dbh);
      if (urls.isEmpty()) {
        done.put("ok", false);
        done.put("error", "no-source");
        return;
      }
      // Our channel keys
      Set<String> ourKeys = new HashSet<>();
      Map<String, String> nameMap = new HashMap<>();
      try (Cursor c = dbh.getReadableDatabase().rawQuery("SELECT DISTINCT epg, name FROM live WHERE pid IN (SELECT id FROM playlists WHERE enabled=1)", null)) {
        while (c.moveToNext()) {
          String k = c.getString(0);
          if (k == null || k.isEmpty()) continue;
          ourKeys.add(k);
          String nk = Classifier.epgNameKey(c.getString(1));
          if (!nk.isEmpty() && !nameMap.containsKey(nk)) nameMap.put(nk, k);
          if (k.startsWith("n:")) nameMap.put(k.substring(2), k);
        }
      }
      long now = System.currentTimeMillis();
      long from = now - 12L * 3600_000L, to = now + 4L * 24 * 3600_000L;
      SQLiteDatabase db = dbh.getWritableDatabase();
      int total = 0;
      List<File> files = new ArrayList<>();
      int idx = 0;
      for (String u : urls) {
        File f = new File(ctx.getCacheDir(), "epg_" + (idx++) + ".xml");
        try {
          progress(ev, "download", u);
          Net.download(u, null, f, null);
          files.add(f);
        } catch (Exception e) {
          // try the next source
        }
      }
      if (files.isEmpty()) throw new IllegalStateException("EPG download failed");
      // The new guide is built in a copy (epg_stage), committed every few thousand programmes, while the old one stays
      // in use; then one short step swaps the tables. Other writes never wait for the whole guide (minutes on a TV).
      db.beginTransactionNonExclusive();
      try {
        dbh.createStage(db, "epg");
        db.setTransactionSuccessful();
      } finally {
        db.endTransaction();
      }
      try {
        final int[] pending = {0};
        db.beginTransactionNonExclusive();
        try {
          SQLiteStatement ins = db.compileStatement("INSERT INTO epg_stage(chan,start,stop,title,descr) VALUES(?,?,?,?,?)");
          Runnable step = () -> {
            if (++pending[0] < 3000) return;
            pending[0] = 0;
            db.setTransactionSuccessful();
            db.endTransaction();
            db.beginTransactionNonExclusive();
          };
          for (File f : files) {
            progress(ev, "parse", "");
            try (InputStream in = Net.decoded(new FileInputStream(f))) {
              total += parse(in, ourKeys, nameMap, from, to, ins, step);
            } catch (Exception e) {
              // a broken source should not kill the others
            }
            f.delete();
          }
          db.setTransactionSuccessful();
        } finally {
          db.endTransaction();
        }
        // the swap: the old guide goes, the new one takes its name and gets its indexes back
        List<String> indexes = new ArrayList<>();
        try (Cursor c = db.rawQuery("SELECT sql FROM sqlite_master WHERE type='index' AND tbl_name='epg' AND sql IS NOT NULL", null)) {
          while (c.moveToNext()) indexes.add(c.getString(0));
        }
        db.beginTransactionNonExclusive();
        try {
          db.execSQL("DROP TABLE epg");
          db.execSQL("ALTER TABLE epg_stage RENAME TO epg");
          for (String ix : indexes) db.execSQL(ix);
          db.setTransactionSuccessful();
        } finally {
          db.endTransaction();
        }
      } catch (Exception e) {
        try {
          db.execSQL("DROP TABLE IF EXISTS epg_stage");
        } catch (Exception ignored) {
        }
        throw e;
      }
      dbh.checkpoint();
      dbh.kvSet("epg_updated", String.valueOf(System.currentTimeMillis()));
      dbh.kvSet("epg_count", String.valueOf(total)); // the settings page shows it without counting the guide
      done.put("ok", true);
      done.put("programmes", total);
    } catch (Throwable t) {
      try {
        done.put("ok", false);
        done.put("error", String.valueOf(t.getMessage()));
      } catch (Exception ignored) {
      }
    } finally {
      running = false;
      ev.emit("epg.done", done);
    }
  }

  private static void progress(Importer.Events ev, String phase, String url) {
    try {
      JSONObject o = new JSONObject();
      o.put("phase", phase);
      ev.emit("epg.progress", o);
    } catch (Exception ignored) {
    }
  }

  static int parse(InputStream in, Set<String> ourKeys, Map<String, String> nameMap, long from, long to,
      SQLiteStatement ins, Runnable afterInsert) throws Exception {
    XmlPullParser p = Xml.newPullParser();
    p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false);
    p.setInput(in, null);
    Map<String, String> idMap = new HashMap<>();
    String curChannel = null;
    String progChan = null;
    long pStart = 0, pStop = 0;
    String title = null, desc = null;
    int count = 0;
    int ev = p.getEventType();
    while (ev != XmlPullParser.END_DOCUMENT) {
      if (ev == XmlPullParser.START_TAG) {
        String tag = p.getName();
        if ("channel".equals(tag)) {
          curChannel = p.getAttributeValue(null, "id");
          if (curChannel != null) {
            String low = curChannel.toLowerCase();
            if (ourKeys.contains(low)) idMap.put(curChannel, low);
          }
        } else if ("display-name".equals(tag) && curChannel != null && !idMap.containsKey(curChannel)) {
          String dn = p.nextText();
          String k = nameMap.get(Classifier.epgNameKey(dn));
          if (k != null) idMap.put(curChannel, k);
          String k2 = nameMap.get(Classifier.epgNameKey(curChannel));
          if (k == null && k2 != null) idMap.put(curChannel, k2);
        } else if ("programme".equals(tag)) {
          String ch = p.getAttributeValue(null, "channel");
          String key = ch == null ? null : idMap.get(ch);
          if (key == null && ch != null) {
            String low = ch.toLowerCase();
            if (ourKeys.contains(low)) key = low;
            else {
              String k = nameMap.get(Classifier.epgNameKey(ch));
              if (k != null) key = k;
            }
            if (key != null) idMap.put(ch, key);
            else idMap.put(ch, ""); // remember misses
          }
          if (key == null || key.isEmpty()) {
            skip(p);
          } else {
            pStart = parseTime(p.getAttributeValue(null, "start"));
            pStop = parseTime(p.getAttributeValue(null, "stop"));
            if (pStop <= 0) pStop = pStart + 3600_000L;
            if (pStart <= 0 || pStop < from || pStart > to) {
              skip(p);
            } else {
              progChan = key;
              title = null;
              desc = null;
            }
          }
        } else if (progChan != null && "title".equals(tag)) {
          String t = p.nextText();
          if (title == null) title = t;
        } else if (progChan != null && "desc".equals(tag)) {
          String d = p.nextText();
          if (desc == null) desc = d;
        }
      } else if (ev == XmlPullParser.END_TAG) {
        String tag = p.getName();
        if ("channel".equals(tag)) curChannel = null;
        else if ("programme".equals(tag) && progChan != null) {
          ins.clearBindings();
          ins.bindString(1, progChan);
          ins.bindLong(2, pStart);
          ins.bindLong(3, pStop);
          ins.bindString(4, title == null ? "" : title.trim());
          if (desc == null) ins.bindNull(5);
          else ins.bindString(5, desc.trim());
          ins.executeInsert();
          count++;
          afterInsert.run();
          progChan = null;
        }
      }
      ev = p.next();
    }
    return count;
  }

  private static void skip(XmlPullParser p) throws Exception {
    int depth = 1;
    while (depth != 0) {
      int e = p.next();
      if (e == XmlPullParser.START_TAG) depth++;
      else if (e == XmlPullParser.END_TAG) depth--;
      else if (e == XmlPullParser.END_DOCUMENT) return;
    }
  }

  /** XMLTV time "20241006213000 +0200" (offset optional) to epoch millis. */
  static long parseTime(String s) {
    if (s == null) return 0;
    s = s.trim();
    if (s.length() < 12) return 0;
    try {
      int y = Integer.parseInt(s.substring(0, 4));
      int mo = Integer.parseInt(s.substring(4, 6));
      int d = Integer.parseInt(s.substring(6, 8));
      int h = Integer.parseInt(s.substring(8, 10));
      int mi = Integer.parseInt(s.substring(10, 12));
      int se = s.length() >= 14 && Character.isDigit(s.charAt(12)) ? Integer.parseInt(s.substring(12, 14)) : 0;
      long days = daysFromCivil(y, mo, d);
      long epoch = ((days * 24 + h) * 60 + mi) * 60 + se;
      int sp = s.indexOf(' ');
      String off = sp > 0 ? s.substring(sp + 1).trim() : (s.length() > 14 ? s.substring(14).trim() : "");
      if (off.length() >= 5 && (off.charAt(0) == '+' || off.charAt(0) == '-')) {
        int oh = Integer.parseInt(off.substring(1, 3));
        int om = Integer.parseInt(off.substring(3, 5));
        int sec = oh * 3600 + om * 60;
        epoch += off.charAt(0) == '+' ? -sec : sec;
      }
      return epoch * 1000L;
    } catch (Exception e) {
      return 0;
    }
  }

  static long daysFromCivil(int y, int m, int d) {
    y -= m <= 2 ? 1 : 0;
    long era = (y >= 0 ? y : y - 399) / 400;
    long yoe = y - era * 400;
    long doy = (153L * (m + (m > 2 ? -3 : 9)) + 2) / 5 + d - 1;
    long doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    return era * 146097 + doe - 719468;
  }
}
