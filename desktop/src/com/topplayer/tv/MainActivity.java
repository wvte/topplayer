package com.topplayer.tv;

import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import javafx.application.Platform;
import javafx.concurrent.Worker;
import javafx.geometry.Rectangle2D;
import javafx.scene.Scene;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.input.KeyCombination;
import javafx.scene.layout.Background;
import javafx.scene.layout.BackgroundFill;
import javafx.scene.layout.Pane;
import javafx.scene.paint.Color;
import javafx.scene.shape.Rectangle;
import javafx.scene.web.WebEngine;
import javafx.scene.web.WebView;
import javafx.stage.FileChooser;
import javafx.stage.Screen;
import javafx.stage.Stage;
import netscape.javascript.JSObject;

/**
 * The desktop window, in the role the activity has on the TV: the web interface over a video area, and the few things
 * the bridge asks of the screen (run a script, place the video, keep the screen on, close).
 */
final class MainActivity extends android.content.Context {
  static final Color WALNUT = Color.web("#1c1611");

  final Stage stage;
  final Web web = new Web();
  volatile boolean textMode;
  ImageStore images; // the TV keeps posters itself; here the web view's own cache does that
  Bridge bridge;
  VideoPlayer player;
  private DeskTPN tpn;
  private WebView webView;
  private WebEngine engine;
  private Pane root;
  private final Pane videoBox = new Pane();
  private final ImageView videoView = new ImageView();
  private double dpr = 1;
  // the video area as the page asked (CSS pixels), or the whole window
  private boolean fullVideo = true;
  private double vx, vy, vw, vh;
  private final File windowFile;

  MainActivity(Stage stage) {
    this.stage = stage;
    this.windowFile = new File(getFilesDir(), "window.json");
  }

  void start() {
    Looper.setMain(Platform::runLater, Platform::isFxApplicationThread);
    android.content.Context.setAssets(new File(Main.appDir(), "assets"));

    webView = new WebView();
    webView.setContextMenuEnabled(false);
    webView.setPageFill(Color.TRANSPARENT);
    engine = webView.getEngine();
    engine.setUserAgent(engine.getUserAgent() + " Topplayer/" + BuildInfo.VERSION);
    engine.setOnError(e -> Log.add("pagina: " + e.getMessage()));
    listenToConsole();

    videoBox.setBackground(new Background(new BackgroundFill(Color.BLACK, null, null)));
    Rectangle clip = new Rectangle();
    clip.widthProperty().bind(videoBox.widthProperty());
    clip.heightProperty().bind(videoBox.heightProperty());
    videoBox.setClip(clip);
    videoBox.setVisible(false);
    videoView.setSmooth(true);
    videoView.setPreserveRatio(false);
    videoBox.getChildren().add(videoView);
    videoView.imageProperty().addListener((o, a, b) -> layoutVideo());

    root = new Pane() {
      @Override protected void layoutChildren() {
        double w = getWidth(), h = getHeight();
        webView.resizeRelocate(0, 0, w, h);
        if (fullVideo) videoBox.resizeRelocate(0, 0, w, h);
        else videoBox.resizeRelocate(vx, vy, vw, vh);
        layoutVideo();
      }
    };
    root.setBackground(new Background(new BackgroundFill(WALNUT, null, null)));
    root.getChildren().addAll(videoBox, webView);

    player = new VideoPlayer(this, videoView, (name, data) -> bridge.emit(name, data));
    bridge = new Bridge(this, player);
    tpn = new DeskTPN(this, bridge);

    engine.getLoadWorker().stateProperty().addListener((o, a, s) -> {
      if (s == Worker.State.SUCCEEDED) installBridge();
      else if (s == Worker.State.FAILED) Log.add("pagina laden mislukt: " + engine.getLoadWorker().getException());
    });

    Scene scene = new Scene(root, 1280, 780, WALNUT);
    stage.setScene(scene);
    stage.setTitle("Topplayer");
    stage.setMinWidth(900);
    stage.setMinHeight(540);
    stage.setFullScreenExitHint("");
    stage.setFullScreenExitKeyCombination(KeyCombination.NO_MATCH);
    try {
      for (int s : new int[] {256, 64, 32, 16}) {
        File f = new File(Main.appDir(), "icons/icon-" + s + ".png");
        if (f.exists()) stage.getIcons().add(new Image(f.toURI().toString()));
      }
    } catch (Exception ignored) {
    }
    restoreWindow();
    stage.fullScreenProperty().addListener((o, was, now) -> emitSimple("app.fullscreen", "{\"on\":" + now + "}"));
    // full screen on Windows: when the window gets the focus back (Alt+Tab, a click) or comes back from the taskbar,
    // full screen is checked and put back if Windows or JavaFX changed it meanwhile
    stage.focusedProperty().addListener((o, was, now) -> { if (now) Platform.runLater(this::checkFullScreen); });
    stage.iconifiedProperty().addListener((o, was, now) -> { if (!now) Platform.runLater(this::checkFullScreen); });
    // minimised: the page stops a small live picture nobody sees (a film or full screen channel keeps playing)
    stage.iconifiedProperty().addListener((o, was, now) -> emitSimple("app.window", "{\"visible\":" + !now + "}"));
    stage.setOnCloseRequest(e -> {
      e.consume();
      close();
    });
    stage.show();

    selfTest();
        File ui = new File(Main.appDir(), "ui/index.html");
    engine.load(ui.toURI().toString());
    webView.requestFocus();
  }

  /** The page is loaded: hand it the bridge (TPN) and tell it, like the TV app does before the page starts. */
  private void installBridge() {
    try {
      JSObject win = (JSObject) engine.executeScript("window");
      win.setMember("TPN", tpn);
      Object r = engine.executeScript("window.devicePixelRatio || 1");
      if (r instanceof Number) dpr = Math.max(0.5, ((Number) r).doubleValue());
      engine.executeScript("window.onerror = function (m, s, l) { try { TPN.log('fout: ' + m + ' @' + l); } catch (e) {} };"
          + "['warn', 'error'].forEach(function (k) { var o = console[k]; console[k] = function () {"
          + " try { TPN.log((k === 'error' ? 'fout: ' : 'let op: ') + Array.prototype.map.call(arguments, function (a) {"
          + " return a && a.stack ? a.stack : String(a); }).join(' ')); } catch (e) {} if (o) o.apply(console, arguments); }; });"
          + "window.dispatchEvent(new Event('tpn-ready'))");
      webView.requestFocus();
    } catch (Exception e) {
      Log.add("bridge: " + e);
    }
    // for testing: TOPPLAYER_DEBUG_JS is run every few seconds and its answer printed
    String dbg = System.getenv("TOPPLAYER_DEBUG_JS");
    if (dbg != null && !dbg.isEmpty() && !debugging) {
      debugging = true;
      android.os.Handler h = new android.os.Handler(Looper.getMainLooper());
      Runnable[] r = new Runnable[1];
      r[0] = () -> {
        try {
          System.out.println("debug: " + engine.executeScript(dbg));
        } catch (Exception e) {
          System.out.println("debug error: " + e);
        }
        h.postDelayed(r[0], 4000);
      };
      h.postDelayed(r[0], 3000);
    }
  }

  private boolean debugging;

  /** The page's console and script errors in the app's log (Settings > About > Log). */
  private void listenToConsole() {
    try {
      Class<?> l = Class.forName("com.sun.javafx.webkit.WebConsoleListener");
      Class<?> iface = l;
      Object proxy = java.lang.reflect.Proxy.newProxyInstance(l.getClassLoader(), new Class<?>[] {iface}, (p, m, args) -> {
        if ("messageAdded".equals(m.getName()) && args != null && args.length >= 2) {
          String msg = String.valueOf(args[1]);
          if (msg.contains("rror")) Log.add("pagina: " + msg + " @" + (args.length > 2 ? args[2] : ""));
          System.out.println("page: " + msg);
        }
        return null;
      });
      l.getMethod("setDefaultListener", iface).invoke(null, proxy);
    } catch (Throwable ignored) {
      // not available in this JavaFX: the page's own onerror still reports
    }
  }

  /**
   * For the build machine: TOPPLAYER_SNAPSHOTS="20,40" saves a picture of the window (interface and video) after that
   * many seconds into TOPPLAYER_HOME, TOPPLAYER_QUIT_AFTER closes the app.
   */
  private void selfTest() {
    android.os.Handler h = new android.os.Handler(Looper.getMainLooper());
    String snaps = System.getenv("TOPPLAYER_SNAPSHOTS");
    if (snaps != null) {
      for (String t : snaps.split(",")) {
        try {
          final int sec = Integer.parseInt(t.trim());
          h.postDelayed(() -> snapshot(new File(getDatabasePath("snap-" + sec + ".png").getPath())), sec * 1000L);
        } catch (NumberFormatException ignored) {
        }
      }
    }
    String quit = System.getenv("TOPPLAYER_QUIT_AFTER");
    if (quit != null) {
      try {
        h.postDelayed(() -> {
          try {
            java.nio.file.Files.write(getDatabasePath("log.txt").toPath(),
                String.join("\n", toStrings(Log.lines())).getBytes(StandardCharsets.UTF_8));
          } catch (Exception ignored) {
          }
          Runtime.getRuntime().halt(0);
        }, Long.parseLong(quit.trim()) * 1000L);
      } catch (NumberFormatException ignored) {
      }
    }
  }

  private static java.util.List<String> toStrings(JSONArray a) {
    java.util.List<String> out = new java.util.ArrayList<>();
    for (int i = 0; i < a.length(); i++) out.add(a.optString(i));
    return out;
  }

  private void snapshot(File f) {
    try {
      javafx.scene.image.WritableImage img = root.getScene().snapshot(null);
      int w = (int) img.getWidth(), h = (int) img.getHeight();
      java.awt.image.BufferedImage b = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB);
      int[] px = new int[w * h];
      img.getPixelReader().getPixels(0, 0, w, h, javafx.scene.image.PixelFormat.getIntArgbInstance(), px, 0, w);
      b.setRGB(0, 0, w, h, px, 0, w);
      javax.imageio.ImageIO.write(b, "png", f);
      System.out.println("snapshot: " + f);
    } catch (Exception e) {
      System.out.println("snapshot failed: " + e);
    }
  }

  // ---------------------------------------------------------------- what the bridge asks

  void eval(String js) {
    Runnable r = () -> {
      try {
        engine.executeScript(js);
      } catch (Exception e) {
        Log.add("script: " + e.getMessage());
      }
    };
    if (Platform.isFxApplicationThread()) r.run();
    else Platform.runLater(r);
  }

  /** Coordinates come in device pixels (as on the TV); the window works in CSS pixels. */
  void setVideoRect(int x, int y, int w, int h, boolean visible) {
    if (w <= 0 || h <= 0) {
      fullVideo = true;
    } else {
      fullVideo = false;
      vx = x / dpr;
      vy = y / dpr;
      vw = w / dpr;
      vh = h / dpr;
    }
    root.requestLayout();
  }

  /** The last frame of the stream before goes; the next stream sets its own picture. */
  void clearPicture() {
    if (Platform.isFxApplicationThread()) videoView.setImage(null);
    else Platform.runLater(() -> videoView.setImage(null));
  }

  void showVideo(boolean on) {
    if (Platform.isFxApplicationThread()) videoBox.setVisible(on);
    else Platform.runLater(() -> videoBox.setVisible(on));
  }

  /** Fits the picture in its area: fit (bars), fill (cropped), zoom, or stretch. */
  void layoutVideo() {
    Image img = videoView.getImage();
    double bw = videoBox.getWidth(), bh = videoBox.getHeight();
    if (img == null || img.getWidth() <= 0 || img.getHeight() <= 0 || bw <= 0 || bh <= 0) return;
    double iw = img.getWidth() * player.sar(), ih = img.getHeight();
    String mode = player.aspect();
    double sx, sy;
    if ("stretch".equals(mode)) {
      sx = bw / iw;
      sy = bh / ih;
    } else {
      double s = "fill".equals(mode) || "zoom".equals(mode) ? Math.max(bw / iw, bh / ih) : Math.min(bw / iw, bh / ih);
      if ("zoom".equals(mode)) s *= player.zoom();
      sx = sy = s;
    }
    double w = iw * sx, h = ih * sy;
    videoView.setFitWidth(w);
    videoView.setFitHeight(h);
    videoView.relocate((bw - w) / 2, (bh - h) / 2);
  }

  void runLayout() {
    if (Platform.isFxApplicationThread()) layoutVideo();
    else Platform.runLater(this::layoutVideo);
  }

  void finishAndRemoveTask() {
    saveWindow();
    stage.hide();
  }

  void moveTaskToBack(boolean b) { stage.setIconified(true); }

  void toggleFullScreen() { setFullScreen(null); }

  /** Full screen on or off (null: the other way round). The page hears of every change (button, Esc, F11). */
  void setFullScreen(Boolean on) {
    if (Main.windows()) {
      windowsFullScreen(on);
      return;
    }
    boolean want = on == null ? !stage.isFullScreen() : on;
    if (want != stage.isFullScreen()) stage.setFullScreen(want);
    webView.requestFocus();
  }

  private final Borderless borderless = new Borderless();
  private boolean wasMaximized;

  private void checkFullScreen() {
    if (!borderless.isActive()) return;
    try {
      String r = borderless.reassert();
      if (!"ok".equals(r) && !r.isEmpty()) Log.add("volledig scherm: " + r);
    } catch (Throwable t) {
      Log.add("volledig scherm controle: " + t);
    }
  }

  /** Windows: borderless full screen (stays when you work on another screen); JavaFX's own only if that fails. */
  private void windowsFullScreen(Boolean on) {
    boolean isOn = borderless.isActive() || stage.isFullScreen();
    boolean want = on == null ? !isOn : on;
    if (want == isOn) {
      webView.requestFocus();
      return;
    }
    if (want) {
      wasMaximized = stage.isMaximized();
      if (wasMaximized) stage.setMaximized(false);
      Platform.runLater(() -> {
        boolean ok = false;
        try {
          ok = borderless.enter(stage.getTitle());
        } catch (Throwable t) {
          Log.add("volledig scherm: " + t);
        }
        if (ok) {
          emitSimple("app.fullscreen", "{\"on\":true}");
        } else {
          Log.add("volledig scherm: venster niet gevonden, Java's eigen volledig scherm gebruikt");
          stage.setFullScreen(true);
        }
        webView.requestFocus();
      });
    } else if (borderless.isActive()) {
      try {
        borderless.leave();
      } catch (Throwable t) {
        Log.add("volledig scherm uit: " + t);
      }
      if (wasMaximized) stage.setMaximized(true);
      emitSimple("app.fullscreen", "{\"on\":false}");
      webView.requestFocus();
    } else {
      stage.setFullScreen(false);
    }
  }

  Win getWindow() { return new Win(); }

  Pm getPackageManager() { return new Pm(); }

  /** The window's close button: the page saves where it was, then the app closes the way the TV app does. */
  private boolean closing;

  void close() {
    if (closing) return;
    closing = true;
    saveWindow();
    try {
      bridge.emit("app.pause", new JSONObject());
      bridge.emit("app.stop", new JSONObject());
    } catch (Exception ignored) {
    }
    android.os.Handler h = new android.os.Handler(Looper.getMainLooper());
    h.postDelayed(() -> bridge.request(-1, "app.exit", "{}"), 400);
    // never hang on closing
    h.postDelayed(() -> Runtime.getRuntime().halt(0), 6000);
  }

  void onStop() {
    try {
      player.release();
    } catch (Exception ignored) {
    }
  }

  // ---------------------------------------------------------------- backup with the system's file dialogs

  void saveBackup() {
    Platform.runLater(() -> {
      FileChooser fc = new FileChooser();
      fc.setTitle("Back-up opslaan");
      fc.setInitialFileName("Topplayer-backup-" + new java.text.SimpleDateFormat("yyyy-MM-dd").format(new java.util.Date()) + ".json");
      fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("Topplayer back-up", "*.json"));
      File f = fc.showSaveDialog(stage);
      if (f == null) {
        emitSimple("backup.done", "{\"ok\":false,\"cancelled\":true}");
        return;
      }
      new Thread(() -> {
        try {
          JSONObject o = Db.get(this).exportBackup();
          o.put("settings", Bridge.withoutSecrets(new JSONObject(tpn.prefsGet())));
          o.put("app", "Topplayer");
          o.put("version", BuildInfo.VERSION);
          Files.write(f.toPath(), o.toString(2).getBytes(StandardCharsets.UTF_8));
          emitSimple("backup.done", "{\"ok\":true}");
        } catch (Exception e) {
          emitSimple("backup.done", "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}");
        }
      }, "tp-backup").start();
    });
  }

  void pickBackup() {
    Platform.runLater(() -> {
      FileChooser fc = new FileChooser();
      fc.setTitle("Back-up terugzetten");
      fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("Topplayer back-up", "*.json", "*.txt"));
      File f = fc.showOpenDialog(stage);
      if (f == null) return;
      new Thread(() -> {
        try {
          JSONObject o = new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
          if (!"Topplayer".equals(o.optString("app"))) throw new IllegalArgumentException("Dit is geen Topplayer back-up");
          Db db = Db.get(this);
          db.importBackup(o);
          JSONObject restored = o.optJSONObject("settings");
          if (restored != null) {
            JSONObject current = new JSONObject(tpn.prefsGet());
            Bridge.withoutSecrets(restored);
            restored.remove("lockSettings");
            for (String key : new String[] {"pin", "lockSettings"}) if (current.has(key)) restored.put(key, current.get(key));
            tpn.prefsSet(restored.toString());
          }
          JSONArray pls = db.playlists();
          for (int i = 0; i < pls.length(); i++) {
            JSONObject p = pls.getJSONObject(i);
            if (p.optLong("last_refresh") == 0) bridge.request(-1, "pl.refresh", "{\"id\":" + p.getLong("id") + "}");
          }
          Log.add("back-up teruggezet");
          Platform.runLater(() -> engine.reload());
        } catch (Exception e) {
          Log.add("back-up terugzetten mislukt: " + e.getMessage());
          emitSimple("backup.restored", "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}");
        }
      }, "tp-restore").start();
    });
  }

  private void emitSimple(String name, String json) {
    eval("TP.event(" + JSONObject.quote(name) + "," + json + ")");
  }

  // ---------------------------------------------------------------- window position

  private void restoreWindow() {
    try {
      if (!windowFile.exists()) {
        stage.centerOnScreen();
        return;
      }
      JSONObject o = new JSONObject(new String(Files.readAllBytes(windowFile.toPath()), StandardCharsets.UTF_8));
      double x = o.getDouble("x"), y = o.getDouble("y"), w = o.getDouble("w"), h = o.getDouble("h");
      // only where a screen still is
      boolean onScreen = false;
      for (Screen s : Screen.getScreens()) {
        Rectangle2D b = s.getVisualBounds();
        if (b.intersects(x, y, Math.max(1, w), Math.max(1, h))) onScreen = true;
      }
      if (onScreen) {
        stage.setX(x);
        stage.setY(y);
        stage.setWidth(Math.max(900, w));
        stage.setHeight(Math.max(540, h));
      }
      stage.setMaximized(o.optBoolean("max"));
    } catch (Exception e) {
      stage.centerOnScreen();
    }
  }

  private void saveWindow() {
    try {
      if (stage.isFullScreen() || borderless.isActive()) return;
      JSONObject o = new JSONObject();
      o.put("x", stage.getX());
      o.put("y", stage.getY());
      o.put("w", stage.getWidth());
      o.put("h", stage.getHeight());
      o.put("max", stage.isMaximized());
      Files.write(windowFile.toPath(), o.toString().getBytes(StandardCharsets.UTF_8));
    } catch (Exception ignored) {
    }
  }

  // ---------------------------------------------------------------- small stand-ins for the TV's views

  /** The web view as the bridge sees it on the TV. */
  final class Web {
    void setBackgroundColor(int argb) {
      if ((argb >>> 24) == 0) {
        webView.setPageFill(Color.TRANSPARENT);
      } else {
        Color c = Color.rgb((argb >> 16) & 255, (argb >> 8) & 255, argb & 255);
        webView.setPageFill(c);
        root.setBackground(new Background(new BackgroundFill(c, null, null)));
      }
    }

    void requestFocus() { webView.requestFocus(); }

    Object getWindowToken() { return null; }
  }

  /** Keeping the screen on while something plays (Windows: no screen saver or sleep). */
  static final class Win {
    void addFlags(int f) { Awake.set(true); }
    void clearFlags(int f) { Awake.set(false); }
  }

  static final class Pm {
    boolean canRequestPackageInstalls() { return false; }
  }
}
