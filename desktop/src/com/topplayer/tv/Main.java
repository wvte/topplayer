package com.topplayer.tv;

import java.io.File;

/**
 * Starts the desktop app (Windows, also Linux and macOS for testing): the same Java core as the TV app, the same web
 * interface in a JavaFX window, and VLC for the picture.
 */
public final class Main {
  private Main() {}

  public static void main(String[] args) {
    File data = folder("TOPPLAYER_HOME", dataBase(), "Topplayer");
    File cache = new File(cacheBase(data), "cache");
    android.content.Context.init(data, cache);
    javafx.application.Application.launch(DesktopApp.class, args);
  }

  static boolean windows() { return System.getProperty("os.name", "").toLowerCase().startsWith("windows"); }
  static boolean mac() { return System.getProperty("os.name", "").toLowerCase().startsWith("mac"); }

  private static File folder(String env, File base, String name) {
    String e = System.getenv(env);
    return e != null && !e.isEmpty() ? new File(e) : new File(base, name);
  }

  /** %APPDATA% on Windows, Application Support on a Mac, ~/.local/share elsewhere. */
  private static File dataBase() {
    String home = System.getProperty("user.home");
    if (windows()) {
      String a = System.getenv("APPDATA");
      return a != null ? new File(a) : new File(home, "AppData/Roaming");
    }
    if (mac()) return new File(home, "Library/Application Support");
    return new File(home, ".local/share");
  }

  /** %LOCALAPPDATA% on Windows (caches are not roamed), next to the data elsewhere. */
  private static File cacheBase(File data) {
    if (windows() && System.getenv("TOPPLAYER_HOME") == null) {
      String l = System.getenv("LOCALAPPDATA");
      if (l != null) return new File(l, "Topplayer");
    }
    return data;
  }

  /** The folder the app runs from (where ui/ and vlc/ are). */
  static File appDir() {
    String p = System.getProperty("topplayer.dir");
    if (p != null) return new File(p);
    try {
      File jar = new File(Main.class.getProtectionDomain().getCodeSource().getLocation().toURI());
      return jar.isFile() ? jar.getParentFile() : jar;
    } catch (Exception e) {
      return new File(".");
    }
  }
}
