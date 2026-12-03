package com.topplayer.tv;

import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.List;

import javafx.scene.image.ImageView;
import uk.co.caprica.vlcj.factory.MediaPlayerFactory;
import uk.co.caprica.vlcj.javafx.videosurface.ImageViewVideoSurface;
import uk.co.caprica.vlcj.media.AudioTrackInfo;
import uk.co.caprica.vlcj.media.TextTrackInfo;
import uk.co.caprica.vlcj.media.TrackType;
import uk.co.caprica.vlcj.media.VideoTrackInfo;
import uk.co.caprica.vlcj.player.base.MediaPlayer;
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter;
import uk.co.caprica.vlcj.player.base.TrackDescription;
import uk.co.caprica.vlcj.player.embedded.EmbeddedMediaPlayer;

/**
 * The desktop player: VLC (vlcj) drawing into the window, with the same commands and events the TV's player has, so
 * the bridge and the page do not know the difference. Like the iPhone app: a refused start is tried again, and an
 * error says what the server answered.
 */
public final class VideoPlayer {
  public interface Events {
    void emit(String name, JSONObject data);
  }

  private static final String DEFAULT_UA = "VLC/3.0.20 LibVLC/3.0.20";

  private final MainActivity act;
  private final ImageView view;
  private final Events events;
  private final Handler h = new Handler(Looper.getMainLooper());
  private volatile MediaPlayerFactory factory;
  private volatile EmbeddedMediaPlayer mp;
  /** VLC is opened and closed here, never on the window's thread (opening it takes a moment). */
  private final java.util.concurrent.ExecutorService vlcThread = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
    Thread t = new Thread(r, "tp-vlc");
    t.setDaemon(true);
    return t;
  });
  private String vlcProblem;

  private String url, ua, referer;
  private boolean live;
  private long startMs;
  private String bufferMode = "normal";
  private volatile String aspect = "fit";
  private volatile float zoom = 1f;
  private volatile double sar = 1;
  private float speed = 1f;
  private boolean ticking;
  private int retries;
  private int refusals;
  private boolean started;
  private long startedAt, lastProgress, lastPos = -1, bufferingSince;
  private boolean failed;
  private boolean userPaused;
  private volatile boolean playingNow;
  /** The app's own volume as the slider shows it, 0 to 100. */
  private volatile int volume = 100;

  /**
   * Slider to VLC: an even curve where every step sounds like the same change, the loudness going with the square of
   * the slider (75 is about -5 dB, 50 about -12, 25 about -24, 10 about -40, 2 about -68). VLC itself cubes the value
   * it gets, so it gets 100 times the slider to the power 2/3.
   */
  static int vlcVolume(int slider) {
    if (slider <= 0) return 0;
    return (int) Math.max(1, Math.round(100 * Math.pow(Math.min(100, slider) / 100.0, 2.0 / 3.0)));
  }
  private volatile String lastState = "";
  private volatile long length;
  private int generation; // grows with every new stream: late events of an old one are ignored

  public VideoPlayer(MainActivity act, ImageView view, Events events) {
    this.act = act;
    this.view = view;
    this.events = events;
  }

  // ------------------------------------------------------------------ VLC

  private boolean ensurePlayer() {
    if (mp != null) return true;
    if (vlcProblem != null) return false;
    try {
      File vlc = new File(Main.appDir(), "vlc");
      if (vlc.isDirectory()) {
        String p = System.getProperty("jna.library.path");
        System.setProperty("jna.library.path", vlc.getAbsolutePath() + (p == null || p.isEmpty() ? "" : File.pathSeparator + p));
      }
      java.util.List<String> args = new java.util.ArrayList<>(java.util.Arrays.asList("--no-video-title-show", "--no-snapshot-preview", "--no-stats"));
      // Windows: DirectSound turns the sound down inside the app itself. VLC's default output (WASAPI) sets the app's
      // slider in Windows' volume mixer instead, so the two were one; now the mixer stays as you set it.
      // If DirectSound cannot start (no sound device that supports it), WASAPI takes over: sound before all.
      if (Main.windows()) args.add("--aout=directsound,mmdevice");
      String logTo = System.getenv("TOPPLAYER_VLC_LOG");
      if (logTo != null && !logTo.isEmpty()) {
        // for finding out why a stream does not play: VLC's own log in a file
        args.addAll(java.util.Arrays.asList("--file-logging", "--logfile=" + logTo, "--log-verbose=2"));
      } else {
        args.add("--quiet");
      }
      factory = new MediaPlayerFactory(args);
      try {
        factory.application().setUserAgent("Topplayer", DEFAULT_UA); // the name Windows shows for the app's sound
      } catch (Throwable ignored) {
      }
      mp = factory.mediaPlayers().newEmbeddedMediaPlayer();
      mp.videoSurface().set(new ImageViewVideoSurface(view));
      mp.events().addMediaPlayerEventListener(listener);
      return true;
    } catch (Throwable t) {
      vlcProblem = String.valueOf(t.getMessage());
      Log.add("VLC kon niet starten: " + vlcProblem);
      return false;
    }
  }

  private final MediaPlayerEventAdapter listener = new MediaPlayerEventAdapter() {
    @Override public void opening(MediaPlayer p) { if (!started) emitState("buffering", false); }

    @Override public void buffering(MediaPlayer p, float cache) {
      if (cache < 100f) {
        if (bufferingSince == 0) bufferingSince = System.currentTimeMillis();
        if (!started && !"buffering".equals(lastState)) emitState("buffering", false);
      } else {
        bufferingSince = 0;
        // the buffer is full again: the spinner goes
        if ("buffering".equals(lastState)) emitState("ready", playingNow);
      }
    }

    @Override public void playing(MediaPlayer p) {
      retries = 0;
      playingNow = true;
      // VLC's audio output only exists once a stream plays: the volume is (re)applied now
      p.submit(() -> p.audio().setVolume(vlcVolume(volume)));
      emitState("ready", true);
      h.postDelayed(VideoPlayer.this::sendTracks, 800);
    }

    @Override public void paused(MediaPlayer p) {
      playingNow = false;
      emitState("ready", false);
    }

    @Override public void lengthChanged(MediaPlayer p, long len) { length = len; }

    @Override public void finished(MediaPlayer p) {
      final int gen = generation;
      final long at = lastPos, len = length;
      h.post(() -> {
        if (gen != generation || url == null) return;
        if (live) {
          retryLater("ended");
        } else if (len > 0 && at >= 0 && at < len - 30000 && at < len * 0.97) {
          // VLC says "the end" when a stream breaks off: that is no end of the film, so it is a failure (and the
          // place stays where it was, not marked as watched)
          Log.add("afspelen: stream stopte bij " + at / 1000 + " van " + len / 1000 + " s");
          fail("VLC");
        } else {
          emitState("ended", false);
          events.emit("player.ended", new JSONObject());
        }
      });
    }

    @Override public void error(MediaPlayer p) {
      final int gen = generation;
      h.post(() -> {
        if (gen != generation || url == null || failed) return;
        if (live && retries < 8) retryLater("error");
        else fail("VLC");
      });
    }

    @Override public void timeChanged(MediaPlayer p, long t) {
      if (lastPos >= 0 && t > lastPos) {
        started = true;
        lastProgress = System.currentTimeMillis();
        if ("buffering".equals(lastState)) emitState("ready", playingNow);
      }
      lastPos = t;
    }

    @Override public void videoOutput(MediaPlayer p, int n) {
      if (n <= 0) return;
      final int gen = generation;
      // asking VLC from inside its own event would block it: ask on another thread
      p.submit(() -> {
        try {
          java.awt.Dimension d = p.video().videoDimension();
          List<VideoTrackInfo> v = p.media().info().videoTracks();
          double s = 1;
          for (VideoTrackInfo i : v) {
            if (i.sampleAspectRatio() > 0 && i.sampleAspectRatioBase() > 0) s = (double) i.sampleAspectRatio() / i.sampleAspectRatioBase();
          }
          sar = s > 0.2 && s < 5 ? s : 1;
          if (d != null && d.width > 0 && gen == generation) {
            JSONObject o = new JSONObject();
            o.put("w", d.width);
            o.put("h", d.height);
            events.emit("player.video", o);
          }
          act.runLayout();
        } catch (Exception ignored) {
        }
      });
    }

    @Override public void elementaryStreamAdded(MediaPlayer p, TrackType type, int id) {
      h.removeCallbacks(tracksLater);
      h.postDelayed(tracksLater, 600);
    }
  };

  private final Runnable tracksLater = this::sendTracks;

  private void sendTracks() {
    if (mp == null || url == null) return;
    mp.submit(() -> events.emit("player.tracks", tracks()));
  }

  // ------------------------------------------------------------------ commands (main thread)

  public void configure(JSONObject o) {
    bufferMode = o.optString("buffer", bufferMode);
  }

  public void play(JSONObject o) {
    url = o.optString("url");
    ua = o.optString("ua", "");
    referer = o.optString("ref", "");
    live = o.optBoolean("live", false);
    startMs = o.optLong("start", 0);
    if (o.has("volume")) volume = Math.max(0, Math.min(100, o.optInt("volume", 100)));
    aspect = o.optString("aspect", aspect);
    zoom = 1f;
    sar = 1;
    retries = 0;
    refusals = 0;
    configure(o);
    begin();
  }

  private void begin() {
    h.removeCallbacks(letGo);
    generation++;
    failed = false;
    started = false;
    userPaused = false;
    lastPos = -1;
    bufferingSince = 0;
    startedAt = lastProgress = System.currentTimeMillis();
    playingNow = false;
    length = 0;
    act.clearPicture(); // never a frame of the stream before
    act.showVideo(true);
    final String u = url;
    final long at = startMs;
    final String[] opts = options(at);
    final int gen = generation;
    emitState("buffering", false);
    startTicks();
    vlcThread.execute(() -> {
      if (!ensurePlayer()) {
        h.post(() -> { if (gen == generation) error("TP-VLC", "VLC ontbreekt of start niet: " + vlcProblem, ""); });
        return;
      }
      if (gen != generation) return; // stopped or replaced while VLC opened
      final EmbeddedMediaPlayer p = mp;
      p.submit(() -> {
        p.controls().stop();
        p.media().play(u, opts);
        if (speed != 1f) p.controls().setRate(speed);
      });
    });
  }

  private String[] options(long at) {
    int cache = "low".equals(bufferMode) ? 1000 : "high".equals(bufferMode) ? 6000 : live ? 3000 : 2000;
    java.util.ArrayList<String> o = new java.util.ArrayList<>();
    o.add(":network-caching=" + cache);
    o.add(":http-user-agent=" + (ua == null || ua.isEmpty() ? DEFAULT_UA : ua));
    if (referer != null && !referer.isEmpty()) o.add(":http-referrer=" + referer);
    if (live) o.add(":http-reconnect");
    if (!live && at > 0) o.add(":start-time=" + (at / 1000.0));
    return o.toArray(new String[0]);
  }

  public void stop() {
    generation++;
    stopTicks();
    url = null;
    act.showVideo(false);
    act.clearPicture(); // the last frame (8 MB for HD) is not kept around
    if (mp != null) mp.submit(() -> mp.controls().stop());
    emitState("idle", false);
    h.removeCallbacks(letGo);
    h.postDelayed(letGo, 3 * 60_000);
  }

  /** Nothing played for a few minutes: VLC is closed (its memory and threads go); the next play opens it again. */
  private final Runnable letGo = () -> vlcThread.execute(() -> {
    if (url != null || mp == null) return;
    final EmbeddedMediaPlayer p = mp;
    final MediaPlayerFactory f = factory;
    mp = null;
    factory = null;
    try {
      p.release();
      f.release();
    } catch (Throwable ignored) {
    }
  });

  public void release() {
    stop();
    try {
      if (mp != null) mp.release();
      if (factory != null) factory.release();
    } catch (Exception ignored) {
    }
    mp = null;
    factory = null;
  }

  public void pause() {
    userPaused = true;
    if (mp != null) mp.submit(() -> mp.controls().setPause(true));
  }

  public void resume() {
    userPaused = false;
    lastProgress = System.currentTimeMillis();
    if (mp != null) mp.submit(() -> mp.controls().setPause(false));
  }

  public void toggle() {
    userPaused = !userPaused;
    lastProgress = System.currentTimeMillis();
    if (mp != null) mp.submit(() -> mp.controls().pause());
  }

  public void seekTo(long ms) {
    lastProgress = System.currentTimeMillis();
    if (mp != null && !live) mp.submit(() -> mp.controls().setTime(Math.max(0, ms)));
  }

  public void seekBy(long ms) {
    lastProgress = System.currentTimeMillis();
    if (mp != null && !live) mp.submit(() -> mp.controls().skipTime(ms));
  }

  public void setSpeed(float s) {
    speed = s;
    if (mp != null) mp.submit(() -> mp.controls().setRate(s));
  }

  public void setVolume(float v) { setVolumePercent(Math.round(v * 100)); }

  /** 0 to 100, at once if something plays and for everything that plays next. */
  public void setVolumePercent(int v) {
    volume = Math.max(0, Math.min(100, v));
    final EmbeddedMediaPlayer p = mp;
    if (p != null) p.submit(() -> p.audio().setVolume(vlcVolume(volume)));
  }

  public void setAspect(String mode, float z) {
    aspect = mode == null ? "fit" : mode;
    zoom = z > 0 ? z : 1f;
    act.runLayout();
  }

  public boolean isActive() { return url != null; }

  String aspect() { return aspect; }
  float zoom() { return zoom; }
  double sar() { return sar; }

  // ------------------------------------------------------------------ tracks

  public JSONObject tracks() {
    JSONObject out = new JSONObject();
    JSONArray audio = new JSONArray(), text = new JSONArray();
    try {
      if (mp != null) {
        List<AudioTrackInfo> ai = mp.media().info().audioTracks();
        int cur = mp.audio().track();
        for (TrackDescription d : mp.audio().trackDescriptions()) {
          if (d.id() < 0) continue;
          JSONObject o = new JSONObject();
          o.put("id", String.valueOf(d.id()));
          String lang = "";
          int ch = 0;
          String codec = "";
          for (AudioTrackInfo i : ai) {
            if (i.id() == d.id()) {
              lang = i.language() == null ? "" : i.language();
              ch = i.channels();
              codec = i.codecName() == null ? "" : i.codecName();
            }
          }
          o.put("lang", lang);
          o.put("label", d.description() == null ? "" : d.description());
          o.put("codec", codec);
          o.put("channels", ch);
          o.put("selected", d.id() == cur);
          audio.put(o);
        }
        List<TextTrackInfo> ti = mp.media().info().textTracks();
        int sub = mp.subpictures().track();
        for (TrackDescription d : mp.subpictures().trackDescriptions()) {
          if (d.id() < 0) continue;
          JSONObject o = new JSONObject();
          o.put("id", String.valueOf(d.id()));
          String lang = "";
          for (TextTrackInfo i : ti) if (i.id() == d.id()) lang = i.language() == null ? "" : i.language();
          o.put("lang", lang);
          o.put("label", d.description() == null ? "" : d.description());
          o.put("codec", "");
          o.put("forced", false);
          o.put("selected", d.id() == sub);
          text.put(o);
        }
        out.put("textOff", sub < 0);
      }
      out.put("videoAuto", true);
    } catch (Exception ignored) {
    }
    out.put("audio", audio);
    out.put("text", text);
    out.put("video", new JSONArray());
    return out;
  }

  public void selectTrack(String type, String id) {
    if (mp == null) return;
    mp.submit(() -> {
      try {
        if ("audio".equals(type)) {
          if (id != null && id.matches("-?\\d+")) mp.audio().setTrack(Integer.parseInt(id));
        } else if ("text".equals(type)) {
          if (id == null || id.isEmpty() || "off".equals(id)) mp.subpictures().setTrack(-1);
          else if (id.matches("-?\\d+")) mp.subpictures().setTrack(Integer.parseInt(id));
        }
        events.emit("player.tracks", tracks());
      } catch (Exception ignored) {
      }
    });
  }

  // ------------------------------------------------------------------ time, watchdog, errors

  private final Runnable tick = new Runnable() {
    @Override public void run() {
      if (!ticking) return;
      try {
        if (mp != null && url != null) {
          JSONObject o = new JSONObject();
          long pos = Math.max(0, mp.status().time());
          long dur = live ? 0 : Math.max(0, mp.status().length());
          o.put("pos", pos);
          o.put("dur", dur);
          o.put("buf", pos);
          o.put("playing", mp.status().isPlaying());
          o.put("live", live);
          events.emit("player.time", o);
          watch();
        }
      } catch (Exception ignored) {
      }
      h.postDelayed(this, 1000);
    }
  };

  /** No picture within a while, or a picture that stopped: try again (live) or say what is wrong. */
  private void watch() {
    if (failed || url == null) return;
    long now = System.currentTimeMillis();
    if (!started) {
      if (now - startedAt > (live ? 20000 : 25000)) fail("START");
      return;
    }
    if (live && bufferingSince > 0 && now - bufferingSince > 15000) {
      bufferingSince = 0;
      retryLater("stall");
    } else if (!live && !userPaused && now - lastProgress > 45000) {
      fail("STALL");
    }
  }

  private void startTicks() {
    if (ticking) return;
    ticking = true;
    h.postDelayed(tick, 1000);
  }

  private void stopTicks() {
    ticking = false;
    h.removeCallbacks(tick);
  }

  private void retryLater(String why) {
    retries++;
    long delay = Math.min(10000, 1000L * (1 << Math.min(retries, 4)));
    try {
      JSONObject o = new JSONObject();
      o.put("code", -1);
      o.put("name", "RETRY");
      o.put("msg", why);
      o.put("retry", true);
      o.put("attempt", retries);
      events.emit("player.error", o);
    } catch (Exception ignored) {
    }
    final int gen = generation;
    h.postDelayed(() -> {
      if (gen != generation || url == null) return;
      startMs = 0;
      int keep = retries;
      begin();
      retries = keep;
    }, delay);
  }

  /** Asks the server what it says, then either tries again a little later (it is busy) or ends with a code. */
  private void fail(String reason) {
    if (failed) return;
    failed = true;
    final String u = url;
    final int gen = generation;
    new Thread(() -> {
      Probe p = probe(u, ua == null || ua.isEmpty() ? DEFAULT_UA : ua, referer);
      h.post(() -> {
        if (gen != generation || url == null) return;
        if (p.status > 0 && !started && (p.status == 403 || p.status == 429 || p.status == 458 || p.status == 509 || p.status == 512 || p.status >= 500) && refusals < 2) {
          refusals++;
          long wait = refusals == 1 ? 3000 : 6000;
          Log.add("afspelen: server zegt HTTP " + p.status + ", over " + wait / 1000 + " s opnieuw (" + refusals + "/2)");
          if (mp != null) mp.submit(() -> mp.controls().stop());
          try {
            JSONObject o = new JSONObject();
            o.put("code", -1);
            o.put("name", "");
            o.put("msg", "De server is nog bezet, even wachten");
            o.put("retry", true);
            o.put("attempt", refusals);
            events.emit("player.error", o);
          } catch (Exception ignored) {
          }
          h.postDelayed(() -> { if (gen == generation && url != null) begin(); }, wait);
          return;
        }
        String code;
        String msg;
        if (p.netError != null) {
          code = "TP-NET";
          msg = p.netError.contains("timed out") ? "De server reageert niet" : "Geen verbinding met de server";
        } else if (p.status >= 400) {
          code = "TP-" + p.status;
          switch (p.status) {
            case 401: case 403: msg = "De server weigert dit (te veel verbindingen of geen toegang)"; break;
            case 404: case 410: msg = "Dit bestaat niet (meer) op de server"; break;
            case 429: msg = "De server heeft het te druk"; break;
            default: msg = p.status >= 500 ? "Fout op de server" : "De server geeft een fout";
          }
        } else {
          code = "STALL".equals(reason) ? "TP-STALL" : "VLC".equals(reason) ? "TP-VLC" : "TP-START";
          msg = "STALL".equals(reason) ? "Het beeld bleef te lang stilstaan" : "De server stuurt wel iets, maar het beeld start niet";
        }
        String info = "VLC";
        String path = u.split("\\?")[0];
        int dot = path.lastIndexOf('.');
        if (dot > path.lastIndexOf('/')) info += " · " + path.substring(dot);
        if (p.status > 0) info += " · HTTP " + p.status;
        if (p.type != null && !p.type.isEmpty()) info += " · " + p.type.split(";")[0];
        try { info += " · " + new URL(u).getHost(); } catch (Exception ignored) {}
        Log.add("afspelen mislukt: " + code + " · " + info);
        if (mp != null) mp.submit(() -> mp.controls().stop());
        stopTicks();
        error(code, msg, info);
      });
    }, "tp-probe").start();
  }

  private void error(String code, String msg, String info) {
    try {
      JSONObject o = new JSONObject();
      o.put("code", code);
      o.put("name", code);
      o.put("msg", msg);
      o.put("info", info);
      o.put("engine", "vlc");
      o.put("fatal", true);
      o.put("retry", false);
      o.put("attempt", 0);
      events.emit("player.error", o);
    } catch (Exception ignored) {
    }
  }

  private static final class Probe {
    int status;
    String type;
    String netError;
  }

  /** The first kilobyte of the stream: does the server answer, and with what (straight from this computer). */
  private static Probe probe(String address, String agent, String ref) {
    Probe p = new Probe();
    try {
      String cur = address;
      for (int i = 0; i < 6; i++) {
        HttpURLConnection c = (HttpURLConnection) new URL(cur).openConnection();
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        c.setRequestProperty("User-Agent", agent);
        c.setRequestProperty("Range", "bytes=0-1023");
        if (ref != null && !ref.isEmpty()) c.setRequestProperty("Referer", ref);
        int code = c.getResponseCode();
        if (code >= 300 && code < 400 && c.getHeaderField("Location") != null) {
          cur = new URL(new URL(cur), c.getHeaderField("Location")).toString();
          c.disconnect();
          continue;
        }
        p.status = code;
        p.type = c.getContentType();
        try (InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream()) {
          if (in != null) in.read(new byte[1024]);
        } catch (Exception ignored) {
        }
        c.disconnect();
        return p;
      }
    } catch (Exception e) {
      p.netError = String.valueOf(e.getMessage());
    }
    return p;
  }

  private void emitState(String s, boolean playing) {
    lastState = s;
    try {
      JSONObject o = new JSONObject();
      o.put("state", s);
      o.put("playing", playing);
      o.put("live", live);
      events.emit("player.state", o);
    } catch (Exception ignored) {
    }
  }
}
