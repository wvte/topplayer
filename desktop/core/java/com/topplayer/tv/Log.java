package com.topplayer.tv;

import org.json.JSONArray;

/** A short log of what the app did (refreshes, slow or failed requests), shown in Settings > About. */
final class Log {
  private static final int MAX = 80;
  private static final java.util.ArrayDeque<String> LINES = new java.util.ArrayDeque<>();
  private static final java.text.SimpleDateFormat TIME = new java.text.SimpleDateFormat("dd-MM HH:mm:ss", java.util.Locale.ROOT);

  private Log() {}

  static synchronized void add(String s) {
    String line;
    synchronized (TIME) { line = TIME.format(new java.util.Date()) + "  " + s; }
    LINES.addFirst(line);
    while (LINES.size() > MAX) LINES.removeLast();
    android.util.Log.i("Topplayer", s);
  }

  static synchronized JSONArray lines() {
    JSONArray a = new JSONArray();
    for (String s : LINES) a.put(s);
    return a;
  }
}
