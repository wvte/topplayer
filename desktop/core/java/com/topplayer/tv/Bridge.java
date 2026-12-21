package com.topplayer.tv;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.webkit.JavascriptInterface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** JavaScript <-> native bridge. All requests are async: TPN.request(id, method, json) -> TP.resolve(id, ok, json). */
public final class Bridge {
  private final MainActivity act;
  private final Db db;
  private final Handler ui = new Handler(Looper.getMainLooper());
  private final java.util.concurrent.atomic.AtomicBoolean updating = new java.util.concurrent.atomic.AtomicBoolean();
  // Who runs a request decides what can hold up what:
  //  control: player, sleep timer and app commands (close, background); never wait behind anything else
  //  net:     requests that ask the provider (episodes, film info, updates); a slow provider holds only these
  //  writer:  writes, one at a time (they wait while an import holds the database)
  //  pool:    everything else (lists, search, guide): reads, which go on during an import
  private final ExecutorService pool = Executors.newFixedThreadPool(6, named("tp-read"));
  private final ExecutorService control = Executors.newSingleThreadExecutor(named("tp-control"));
  private final ExecutorService net = Executors.newFixedThreadPool(4, named("tp-net"));
  private static final java.util.Set<String> NET = new java.util.HashSet<>(java.util.Arrays.asList(
      "series.get", "xt.series", "xt.movie", "update.check", "app.info"));
  // Requests that write wait here, in order, one at a time. While an import (or the guide) holds the database for
  // writing they have to wait; on their own queue they no longer take the threads that reading and playing need,
  // so the lists stay on screen and channels play during a refresh.
  private final ExecutorService writer = Executors.newSingleThreadExecutor(named("tp-write"));
  private static final java.util.Set<String> WRITES = new java.util.HashSet<>(java.util.Arrays.asList(
      "fav.toggle", "fav.order", "progress.save", "progress.hide", "progress.watched", "progress.clear",
      "recent.add", "history.clear", "pl.update", "pl.order"));
  private final ExecutorService importer = Executors.newSingleThreadExecutor(named("tp-import"));
  private final SharedPreferences prefs;
  final VideoPlayer player;
  private SetupServer server;
  private long sleepEndsAt;
  private final Runnable sleepWarn = () -> emitSimple("sleep.warning", "seconds", Math.max(0, (sleepEndsAt - System.currentTimeMillis()) / 1000));
  private final Runnable sleepFire = () -> {
    sleepEndsAt = 0;
    emitSimple("sleep.fire", "at", System.currentTimeMillis());
  };

  Bridge(MainActivity act, VideoPlayer player) {
    this.act = act;
    this.player = player;
    this.db = Db.get(act);
    this.prefs = act.getSharedPreferences("topplayer", Context.MODE_PRIVATE);
    Power.logLast(act);
  }

  // ------------------------------------------------------------------ JS entry points

  @JavascriptInterface
  public void request(final int id, final String method, final String json) {
    ExecutorService ex = WRITES.contains(method) ? writer
        : NET.contains(method) ? net
        : (method.startsWith("player.") || method.startsWith("sleep.") || method.startsWith("app.")) ? control
        : pool;
    final long queued = System.currentTimeMillis();
    // black box: a request still busy after 15 s writes down what every part of the app is doing at that moment
    final java.util.concurrent.atomic.AtomicBoolean finished = new java.util.concurrent.atomic.AtomicBoolean();
    final Runnable dog = () -> { if (!finished.get()) stuck(method); };
    ui.postDelayed(dog, 15000);
    ex.execute(() -> {
      boolean ok = true;
      String res;
      long started = System.currentTimeMillis();
      try {
        Object r = handle(method, json == null || json.isEmpty() ? new JSONObject() : new JSONObject(json));
        res = r == null ? "null" : (r instanceof String ? JSONObject.quote((String) r) : r.toString());
      } catch (Throwable t) {
        ok = false;
        res = JSONObject.quote(t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
      }
      finished.set(true);
      ui.removeCallbacks(dog);
      long end = System.currentTimeMillis();
      if (end - queued > 2500 || !ok) Log.add((ok ? "" : "fout: ") + method + " · wachtte " + (started - queued) / 1000.0 + " s, duurde " + (end - started) / 1000.0 + " s" + (ok ? "" : " · " + res));
      final String js = "TP.resolve(" + id + "," + ok + "," + res + ")";
      ui.post(() -> act.eval(js));
    });
  }

  private static java.util.concurrent.ThreadFactory named(String name) {
    final java.util.concurrent.atomic.AtomicInteger n = new java.util.concurrent.atomic.AtomicInteger();
    return r -> {
      Thread t = new Thread(r, name + "-" + n.incrementAndGet());
      t.setDaemon(true);
      return t;
    };
  }

  private long lastDump;

  /** Writes to the log where each of the app's own threads is (at most once a minute). */
  private void stuck(String method) {
    long now = System.currentTimeMillis();
    if (now - lastDump < 60000) {
      Log.add("hangt al 15 s: " + method);
      return;
    }
    lastDump = now;
    StringBuilder b = new StringBuilder("hangt al 15 s: " + method + " · waar de app op dat moment is:");
    for (Map.Entry<Thread, StackTraceElement[]> en : Thread.getAllStackTraces().entrySet()) {
      Thread t = en.getKey();
      if (!t.getName().startsWith("tp-") && !t.getName().startsWith("import-") && !t.getName().equals("main")) continue;
      if (t.getState() == Thread.State.WAITING && en.getValue().length > 0 && en.getValue()[0].getClassName().contains("LockSupport")
          && isIdlePoolThread(en.getValue())) continue;
      b.append("\n").append(t.getName()).append(" (").append(t.getState()).append(")");
      int shown = 0;
      for (StackTraceElement f : en.getValue()) {
        String c = f.getClassName();
        if (c.startsWith("java.") || c.startsWith("sun.") || c.startsWith("jdk.") || c.startsWith("dalvik.")) continue;
        b.append(" < ").append(c.substring(c.lastIndexOf('.') + 1)).append('.').append(f.getMethodName()).append(':').append(f.getLineNumber());
        if (++shown == 4) break;
      }
    }
    Log.add(b.toString());
  }

  /** A pool thread that is only waiting for work. */
  private static boolean isIdlePoolThread(StackTraceElement[] st) {
    for (StackTraceElement f : st) if (f.getMethodName().equals("getTask")) return true;
    return false;
  }

  @JavascriptInterface
  public String prefsGet() {
    return prefs.getString("settings", "{}");
  }

  @JavascriptInterface
  public void prefsSet(String json) {
    prefs.edit().putString("settings", json).apply();
  }

  @JavascriptInterface
  public String stateGet() {
    return prefs.getString("state", "{}");
  }

  @JavascriptInterface
  public void stateSet(String json) {
    prefs.edit().putString("state", json).apply();
  }

  @JavascriptInterface
  public void log(String s) {
    android.util.Log.i("Topplayer", s);
  }

  // ------------------------------------------------------------------ events

  void emit(String name, JSONObject data) {
    if (data != null && (name.equals("import.done") || name.equals("epg.done")) && !data.optBoolean("ok", true))
      Log.add((name.equals("epg.done") ? "tv gids" : "playlist " + data.optLong("pid")) + " mislukt: " + data.optString("error", "?"));
    if (data != null && name.equals("import.done") && data.has("api_error")) Log.add("playlist " + data.optLong("pid") + ": Xtream API mislukt (" + data.optString("api_error") + "), m3u gebruikt");
    final String js = "TP.event(" + JSONObject.quote(name) + "," + (data == null ? "{}" : data.toString()) + ")";
    if (Looper.myLooper() == Looper.getMainLooper()) act.eval(js);
    else ui.post(() -> act.eval(js));
  }

  private void emitSimple(String name, String k, Object v) {
    try {
      JSONObject o = new JSONObject();
      o.put(k, v);
      emit(name, o);
    } catch (Exception ignored) {
    }
  }

  private static JSONObject updateJson(Updater.Info i) throws Exception {
    JSONObject o = new JSONObject();
    o.put("available", Updater.isNewer(i, BuildInfo.CODE));
    o.put("current", BuildInfo.VERSION);
    o.put("code", i.code);
    o.put("name", i.name);
    o.put("size", i.size);
    o.put("notes", i.notes);
    return o;
  }

  private <T> T onUi(Callable<T> c) throws Exception {
    if (Looper.myLooper() == Looper.getMainLooper()) return c.call();
    FutureTask<T> f = new FutureTask<>(c);
    ui.post(f);
    return f.get(5, TimeUnit.SECONDS);
  }

  private void onUiAsync(Runnable r) {
    ui.post(r);
  }

  // ------------------------------------------------------------------ dispatcher

  private Object handle(String m, final JSONObject a) throws Exception {
    switch (m) {
      // --- app
      case "app.log":
        return Log.lines();
      case "app.info": {
        migrateDemo();
        JSONObject o = new JSONObject();
        o.put("version", BuildInfo.VERSION);
        o.put("sdk", Build.VERSION.SDK_INT);
        o.put("device", Build.MANUFACTURER + " " + Build.MODEL);
        o.put("ip", SetupServer.ip());
        return o;
      }
      case "update.check": {
        Updater.Info i = Updater.check(Updater.MANIFEST_URL);
        return updateJson(i);
      }
      case "update.install": {
        if (Build.VERSION.SDK_INT >= 26 && !act.getPackageManager().canRequestPackageInstalls()) {
          JSONObject r = new JSONObject();
          r.put("status", "permission");
          try {
            android.content.Intent it = new android.content.Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                android.net.Uri.parse("package:" + act.getPackageName()));
            onUiAsync(() -> act.startActivity(it));
            r.put("opened", true);
          } catch (Exception e) {
            r.put("opened", false);
          }
          return r;
        }
        if (!updating.compareAndSet(false, true)) throw new IllegalStateException("Update is already running");
        try {
          Updater.Info i = Updater.check(Updater.MANIFEST_URL);
          JSONObject r = new JSONObject();
          if (!Updater.isNewer(i, BuildInfo.CODE)) {
            r.put("status", "uptodate");
            return r;
          }
          java.io.File f = Updater.download(i, new java.io.File(act.getCacheDir(), "update"), (done, total) -> {
            try {
              JSONObject o = new JSONObject();
              o.put("done", done);
              o.put("total", total);
              emit("update.progress", o);
            } catch (Exception ignored) {
            }
          });
          UpdateInstaller.install(act, f);
          r.put("status", "installing");
          return r;
        } finally {
          updating.set(false);
        }
      }
      case "app.exit":
        Log.add("app afsluiten");
        // really closes the app (the screen goes away); a refresh that is still running is not cut off but
        // finishes in the background (see onDestroy), so the next start does not have to begin again
        // really closed: the screen goes and then the process ends, so the next start is always a clean one (a
        // refresh that was running is thrown away safely: it was building a copy, the list in use stays as it was).
        // First the saves that are still queued (where you stopped in the film), for at most 3 seconds.
        try {
          writer.submit(() -> {}).get(3, TimeUnit.SECONDS);
        } catch (Exception e) {
          Log.add("afsluiten: opslaan nog niet klaar na 3 s");
        }
        onUiAsync(() -> {
          player.release();
          act.finishAndRemoveTask();
          ui.postDelayed(() -> android.os.Process.killProcess(android.os.Process.myPid()), 800);
        });
        return null;
      case "app.background":
        onUiAsync(() -> act.moveTaskToBack(true));
        return null;
      case "app.keepScreenOn":
        onUiAsync(() -> {
          if (a.optBoolean("on")) act.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
          else act.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        });
        return null;
      case "app.webBg": {
        final String c = a.optString("color", "");
        onUiAsync(() -> {
          int col = android.graphics.Color.TRANSPARENT;
          try {
            if (c.startsWith("#")) col = android.graphics.Color.parseColor(c);
          } catch (Exception ignored) {
          }
          act.web.setBackgroundColor(col);
        });
        return null;
      }
      case "app.textInput":
        act.textMode = a.optBoolean("on");
        if (a.optBoolean("on")) {
          onUiAsync(() -> {
            act.web.requestFocus();
            InputMethodManager imm = (InputMethodManager) act.getSystemService(Context.INPUT_METHOD_SERVICE);
            imm.showSoftInput(act.web, InputMethodManager.SHOW_IMPLICIT);
          });
        } else {
          onUiAsync(() -> {
            InputMethodManager imm = (InputMethodManager) act.getSystemService(Context.INPUT_METHOD_SERVICE);
            imm.hideSoftInputFromWindow(act.web.getWindowToken(), 0);
          });
        }
        return null;

      // --- playlists
      case "pl.list": {
        JSONArray pls = db.playlists();
        for (int i = 0; i < pls.length(); i++) {
          JSONObject p = pls.getJSONObject(i);
          p.put("running", Importer.isRunning(p.getLong("id")));
          p.put("xtream", Importer.xtream(p.optString("url")) != null);
        }
        return pls;
      }
      case "pl.add": {
        long id = db.addPlaylist(a);
        refreshAsync(id, a.optBoolean("epg", true));
        return id;
      }
      case "pl.addDemo": {
        JSONObject p = new JSONObject();
        p.put("name", a.optString("name", "Topplayer testlijst"));
        p.put("url", Importer.DEMO_URL);
        p.put("auto_hours", 0);
        long id = db.addPlaylist(p);
        refreshAsync(id, false);
        return id;
      }
      case "relay.poll": {
        // Internet relay through ntfy.sh: the phone posts the playlist link to a random topic, the TV polls it.
        String topic = a.getString("topic");
        if (!topic.matches("[A-Za-z0-9_-]{10,64}")) throw new IllegalArgumentException("bad topic");
        String body = Net.getString("https://ntfy.sh/" + topic + "/json?poll=1&since=" + a.optString("since", "all"), "Topplayer");
        JSONArray out = new JSONArray();
        for (String line : body.split("\n")) {
          line = line.trim();
          if (line.isEmpty()) continue;
          try {
            JSONObject o = new JSONObject(line);
            if (!"message".equals(o.optString("event"))) continue;
            JSONObject msg = new JSONObject();
            msg.put("id", o.optString("id"));
            msg.put("time", o.optLong("time"));
            msg.put("message", o.optString("message"));
            msg.put("title", o.optString("title"));
            out.put(msg);
          } catch (Exception ignored) {
          }
        }
        return out;
      }
      case "pl.update":
        db.updatePlaylist(a.getLong("id"), a);
        return null;
      case "pl.delete":
        db.deletePlaylist(a.getLong("id"));
        Importer.localFile(act, a.getLong("id")).delete();
        return null;
      case "pl.refresh":
        refreshAsync(a.getLong("id"), true);
        return null;
      case "pl.autoRefresh": {
        JSONArray pls = db.playlists();
        long now = System.currentTimeMillis();
        int n = 0;
        for (int i = 0; i < pls.length(); i++) {
          JSONObject p = pls.getJSONObject(i);
          int hours = p.optInt("auto_hours", 24);
          if (p.optInt("enabled", 1) == 0 || hours <= 0) continue;
          if (now - p.optLong("last_refresh") > hours * 3600_000L) {
            // an attempt that was cut off (app closed halfway) is not started again on every launch: the list that
            // is there keeps working, and the next try waits a few hours
            String tryKey = "pl_try_" + p.getLong("id");
            String lastTry = db.kvGet(tryKey);
            boolean hasContent = p.optInt("n_live") + p.optInt("n_movie") + p.optInt("n_series") > 0;
            if (hasContent && lastTry != null && now - Long.parseLong(lastTry) < 4 * 3600_000L) continue;
            db.kvSet(tryKey, String.valueOf(now));
            refreshAsync(p.getLong("id"), false);
            n++;
          }
        }
        String last = db.kvGet("epg_updated");
        long epgAge = last == null ? Long.MAX_VALUE : now - Long.parseLong(last);
        if (n > 0 || epgAge > 12 * 3600_000L) importer.execute(this::epgNow);
        return n;
      }
      case "epg.refresh":
        importer.execute(this::epgNow);
        return null;
      case "epg.status": {
        JSONObject o = new JSONObject();
        o.put("running", EpgImporter.isRunning());
        o.put("updated", db.kvGet("epg_updated"));
        // counting the whole guide is slow on a TV: the importer keeps the number
        String cnt = db.kvGet("epg_count");
        o.put("count", cnt != null ? Long.parseLong(cnt) : EpgImporter.isRunning() ? 0 : db.scalar("SELECT COUNT(*) FROM epg"));
        return o;
      }

      // --- content
      case "groups":
        return db.groups(a.getString("kind"), a.optBoolean("all"));
      case "groups.pref":
        db.setGroupPref(a.getString("kind"), a.getString("name"), a);
        return null;
      case "groups.order":
        db.setGroupOrder(a.getString("kind"), a.getJSONArray("names"));
        return null;
      case "groups.resetOrder":
        db.resetGroupOrder(a.getString("kind"));
        return null;
      case "live.list":
        return db.liveList(a.optString("group"), a.optString("sort"), a.optBoolean("unlocked"), a.optInt("offset"),
            a.optInt("limit", 5000));
      case "live.byKeys":
        return db.liveByKeys(a.getJSONArray("keys"));
      case "movie.list": {
        JSONObject o = new JSONObject();
        o.put("items", db.movieList(a.optString("group"), a.optString("sort"), a.optBoolean("unlocked"), a.optInt("offset"),
            a.optInt("limit", 60)));
        if (a.optBoolean("count")) o.put("total", db.movieCount(a.optString("group"), a.optBoolean("unlocked")));
        return o;
      }
      case "movie.get":
        return db.movie(a.getString("k"));
      case "series.list": {
        JSONObject o = new JSONObject();
        o.put("items", db.seriesList(a.optString("group"), a.optString("sort"), a.optBoolean("unlocked"), a.optInt("offset"),
            a.optInt("limit", 60)));
        if (a.optBoolean("count")) o.put("total", db.seriesCount(a.optString("group"), a.optBoolean("unlocked")));
        return o;
      }
      case "series.get": {
        String k = a.getString("k");
        String episodesError = null;
        try {
          Xtream.ensureEpisodes(act, db, k);
        } catch (Exception e) {
          episodesError = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
          android.util.Log.w("Topplayer", "episodes of " + k + ": " + e);
        }
        JSONObject s = db.series(k);
        if (s != null && s.optJSONArray("episodes").length() == 0) {
          // fetched but not saved yet (the database is busy with an import): show them from memory
          JSONArray mem = Xtream.memoryEpisodes(db, k);
          if (mem != null) { s.put("episodes", mem); episodesError = null; }
        }
        if (s != null && episodesError != null && s.optJSONArray("episodes").length() == 0) s.put("xt_error", episodesError);
        return s;
      }
      case "episode.get":
        return db.episode(a.getString("k"));
      case "search":
        return db.search(a.getString("q"), a.optBoolean("unlocked"), a.optInt("limit", 40));
      case "xt.movie":
        return Xtream.movieInfo(act, db, a.getString("k"));
      case "xt.series":
        return Xtream.seriesInfo(act, db, a.getString("k"));

      // --- favourites / progress / recents
      case "fav.list":
        return db.favList(a.getString("kind"), a.optBoolean("unlocked"));
      case "fav.keys":
        return db.favKeys();
      case "fav.toggle":
        return db.favToggle(a.getString("kind"), a.getString("k"), a.optString("title"), a.optString("logo"));
      case "fav.order":
        db.favOrder(a.getString("kind"), a.getJSONArray("keys"));
        return null;
      case "progress.save":
        db.saveProgress(a);
        return null;
      case "progress.get":
        return db.progress(a.getString("k"));
      case "progress.hide":
        db.hideProgress(a.optString("k"), a.optString("series_k"));
        return null;
      case "progress.watched":
        db.setWatched(a.getString("k"), a.optBoolean("done", true), a.optJSONObject("meta"));
        return null;
      case "continue":
        return db.continueList(a.optInt("limit", 20), a.optBoolean("unlocked"));
      case "recent.add":
        db.addRecent(a.getString("k"), a.optString("title"), a.optString("logo"));
        return null;
      case "recent.list":
        return db.recents(a.optInt("limit", 20), a.optBoolean("unlocked"));
      case "history.list":
        return db.historyList();
      case "progress.clear": {
        JSONObject r = new JSONObject();
        r.put("removed", db.clearProgress(a.optString("scope", "one"), a.optString("series_k"), a.optString("k")));
        return r;
      }
      case "history.clear":
        db.clearHistory();
        return null;
      case "epg.nowNext":
        return db.nowNext(a.getJSONArray("chans"), a.optLong("now", System.currentTimeMillis()));
      case "epg.programmes":
        return db.programmes(a.getString("chan"), a.getLong("from"), a.getLong("to"));
      case "epg.guide":
        return db.guide(a.getJSONArray("chans"), a.getLong("from"), a.getLong("to"));

      // --- player (main thread)
      case "player.play":
        onUi(() -> {
          player.play(a);
          return null;
        });
        return null;
      case "player.stop":
        onUi(() -> {
          player.stop();
          return null;
        });
        return null;
      case "player.pause":
        onUiAsync(player::pause);
        return null;
      case "player.resume":
        onUiAsync(player::resume);
        return null;
      case "player.toggle":
        onUiAsync(player::toggle);
        return null;
      case "player.seekTo":
        onUiAsync(() -> player.seekTo(a.optLong("ms")));
        return null;
      case "player.seekBy":
        onUiAsync(() -> player.seekBy(a.optLong("ms")));
        return null;
      case "player.speed":
        onUiAsync(() -> player.setSpeed((float) a.optDouble("speed", 1)));
        return null;
      case "player.aspect":
        onUiAsync(() -> player.setAspect(a.optString("mode", "fit"), (float) a.optDouble("zoom", 1)));
        return null;
      case "player.rect":
        onUiAsync(() -> act.setVideoRect(a.optInt("x"), a.optInt("y"), a.optInt("w"), a.optInt("h"), a.optBoolean("visible", true)));
        return null;
      case "player.tracks":
        return onUi(player::tracks);
      case "player.select":
        onUiAsync(() -> player.selectTrack(a.optString("type"), a.optString("id")));
        return null;
      case "player.configure":
        onUiAsync(() -> player.configure(a));
        return null;

      // --- sleep timer
      case "sleep.set": {
        final long minutes = a.optLong("minutes");
        final long warn = a.optLong("warn", 60);
        onUi(() -> {
          ui.removeCallbacks(sleepWarn);
          ui.removeCallbacks(sleepFire);
          if (minutes <= 0) {
            sleepEndsAt = 0;
          } else {
            long ms = minutes * 60_000L;
            sleepEndsAt = System.currentTimeMillis() + ms;
            if (warn > 0 && ms > warn * 1000) ui.postDelayed(sleepWarn, ms - warn * 1000);
            ui.postDelayed(sleepFire, ms);
          }
          return null;
        });
        return sleepEndsAt;
      }
      case "img.prefetch": {
        JSONArray arr = a.optJSONArray("urls");
        if (arr != null && act.images != null) {
          java.util.ArrayList<String> urls = new java.util.ArrayList<>();
          for (int i = 0; i < arr.length() && i < 80; i++) urls.add(arr.optString(i));
          act.images.prefetch(urls);
        }
        return null;
      }
      case "sleep.status":
        return sleepEndsAt;
      // putting the TV in standby when the timer ends (needs one permission, see Power)
      case "sleep.tvStatus":
        return Power.status(act);
      case "sleep.tvSetup":
        return onUi(() -> Power.setup(act, a.optString("how", "")));
      case "sleep.tvOff":
        return onUi(() -> Power.off(act));

      // --- phone setup server
      case "server.start": {
        if (server == null) server = new SetupServer(act, this::handleServer);
        int port = server.start();
        JSONObject o = new JSONObject();
        o.put("port", port);
        o.put("ip", SetupServer.ip());
        o.put("token", server.token());
        return o;
      }
      case "server.stop":
        if (server != null) server.stop();
        return null;
      case "backup.export": {
        JSONObject o = db.exportBackup();
        o.put("settings", withoutSecrets(new JSONObject(prefs.getString("settings", "{}"))));
        return o;
      }
      default:
        throw new IllegalArgumentException("Unknown method " + m);
    }
  }

  /** The PIN never goes into a backup file (anyone who can read the file could unlock the parental lock). */
  static JSONObject withoutSecrets(JSONObject settings) {
    settings.remove("pin");
    return settings;
  }

  /** Restored settings must not be able to change or remove the PIN that is set on this TV. */
  private JSONObject mergeSettings(JSONObject restored) throws Exception {
    JSONObject current = new JSONObject(prefs.getString("settings", "{}"));
    withoutSecrets(restored);
    restored.remove("lockSettings");
    for (String key : new String[] {"pin", "lockSettings"}) {
      if (current.has(key)) restored.put(key, current.get(key));
    }
    return restored;
  }

  private static boolean demoChecked;

  /** Test lists added by 1.0.1 were copied to a local file with dead Google links; point them at the bundled list. */
  private void migrateDemo() {
    if (demoChecked) return;
    demoChecked = true;
    try {
      JSONArray pls = db.playlists();
      for (int i = 0; i < pls.length(); i++) {
        JSONObject pl = pls.getJSONObject(i);
        long id = pl.getLong("id");
        if (!pl.optString("url").startsWith("local:")) continue;
        java.io.File f = Importer.localFile(act, id);
        if (!f.exists() || f.length() > 64 * 1024) continue;
        byte[] raw = new byte[(int) f.length()];
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
          int off = 0;
          while (off < raw.length) {
            int n = in.read(raw, off, raw.length - off);
            if (n < 0) break;
            off += n;
          }
        }
        String txt = new String(raw, "UTF-8");
        if (!txt.contains("gtv-videos-bucket")) continue;
        JSONObject up = new JSONObject();
        up.put("url", Importer.DEMO_URL);
        db.updatePlaylist(id, up);
        f.delete();
        refreshAsync(id, false);
      }
    } catch (Exception ignored) {
    }
  }

  private void refreshAsync(long id, boolean epgAfter) {
    // until it really starts (the guide may still be loading) the page says it is waiting
    try {
      JSONObject q = new JSONObject();
      q.put("pid", id);
      q.put("phase", EpgImporter.isRunning() ? "queued-epg" : "queued");
      emit("import.progress", q);
    } catch (Exception ignored) {
    }
    Log.add("playlist " + id + " verversen: in de wachtrij" + (EpgImporter.isRunning() ? " (tv gids laadt nog)" : ""));
    importer.execute(() -> {
      long t0 = System.currentTimeMillis();
      Log.add("playlist " + id + " verversen: gestart");
      Importer.refresh(act, id, this::emit);
      Log.add("playlist " + id + " verversen: klaar na " + (System.currentTimeMillis() - t0) / 1000 + " s");
      if (epgAfter) epgNow();
    });
  }

  private void epgNow() {
    long t0 = System.currentTimeMillis();
    Log.add("tv gids: gestart");
    EpgImporter.refresh(act, this::emit);
    Log.add("tv gids: klaar na " + (System.currentTimeMillis() - t0) / 1000 + " s");
  }

  /** Requests coming from the phone web page. */
  private JSONObject handleServer(String path, String body, Map<String, String> headers) throws Exception {
    JSONObject res = new JSONObject();
    switch (path) {
      case "/api/info": {
        res.put("ok", true);
        res.put("app", "Topplayer");
        res.put("version", BuildInfo.VERSION);
        res.put("device", Build.MODEL);
        res.put("lang", new JSONObject(prefs.getString("settings", "{}")).optString("lang", "nl"));
        JSONArray pls = db.playlists();
        JSONArray names = new JSONArray();
        for (int i = 0; i < pls.length(); i++) names.put(pls.getJSONObject(i).optString("name"));
        res.put("playlists", names);
        return res;
      }
      case "/api/playlist": {
        JSONObject p = new JSONObject(body);
        String url = p.optString("url").trim();
        if (!url.startsWith("http://") && !url.startsWith("https://")) throw new IllegalArgumentException("bad-url");
        if (p.optString("name").trim().isEmpty()) p.put("name", "Playlist");
        long id = db.addPlaylist(p);
        refreshAsync(id, true);
        JSONObject ev = new JSONObject();
        ev.put("pid", id);
        ev.put("name", p.optString("name"));
        emit("server.added", ev);
        res.put("ok", true);
        res.put("id", id);
        return res;
      }
      case "/api/playlist-file": {
        String name = headers.containsKey("x-name") ? java.net.URLDecoder.decode(headers.get("x-name"), "UTF-8") : "Playlist";
        JSONObject p = new JSONObject();
        p.put("name", name.isEmpty() ? "Playlist" : name);
        p.put("url", "local:file");
        p.put("auto_hours", 0);
        long id = db.addPlaylist(p);
        JSONObject up = new JSONObject();
        up.put("url", "local:" + id);
        db.updatePlaylist(id, up);
        File src = new File(headers.get("x-file"));
        copy(src, Importer.localFile(act, id));
        src.delete();
        refreshAsync(id, true);
        JSONObject ev = new JSONObject();
        ev.put("pid", id);
        ev.put("name", p.optString("name"));
        emit("server.added", ev);
        res.put("ok", true);
        res.put("id", id);
        return res;
      }
      case "/api/backup": {
        JSONObject o = db.exportBackup();
        o.put("settings", withoutSecrets(new JSONObject(prefs.getString("settings", "{}"))));
        o.put("app", "Topplayer");
        o.put("version", BuildInfo.VERSION);
        return o;
      }
      case "/api/restore": {
        JSONObject o = new JSONObject(body);
        if (!"Topplayer".equals(o.optString("app"))) throw new IllegalArgumentException("not-a-backup");
        db.importBackup(o);
        JSONObject s = o.optJSONObject("settings");
        if (s != null) prefs.edit().putString("settings", mergeSettings(s).toString()).apply();
        JSONArray pls = db.playlists();
        for (int i = 0; i < pls.length(); i++) {
          JSONObject p = pls.getJSONObject(i);
          if (p.optLong("last_refresh") == 0) refreshAsync(p.getLong("id"), i == pls.length() - 1);
        }
        emit("server.restored", new JSONObject());
        res.put("ok", true);
        return res;
      }
      default:
        throw new IllegalArgumentException("unknown");
    }
  }

  private static void copy(File from, File to) throws Exception {
    try (InputStream in = new FileInputStream(from); OutputStream out = new FileOutputStream(to)) {
      byte[] b = new byte[65536];
      int n;
      while ((n = in.read(b)) > 0) out.write(b, 0, n);
    }
  }

  void onDestroy() {
    if (server != null) server.stop();
    pool.shutdownNow();
    net.shutdownNow();
    control.shutdownNow();
    writer.shutdown();
    importer.shutdown(); // lets a running refresh finish instead of throwing it away
  }

  /** Keeps a reference so unused-import lint stays quiet when debugging. */
  static String keysOf(JSONObject o) {
    StringBuilder b = new StringBuilder();
    for (Iterator<String> it = o.keys(); it.hasNext(); ) b.append(it.next()).append(',');
    return b.toString();
  }
}
