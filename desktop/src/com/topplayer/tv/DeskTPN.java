package com.topplayer.tv;

import org.json.JSONObject;

import javafx.application.Platform;

/**
 * What the page calls as window.TPN on the desktop. Everything goes to the TV's bridge, except what only a computer
 * does differently: full screen, files through the system's dialogs, no Android updates, and what the device is.
 */
public final class DeskTPN {
  private final MainActivity act;
  private final Bridge bridge;

  DeskTPN(MainActivity act, Bridge bridge) {
    this.act = act;
    this.bridge = bridge;
  }

  public void request(Object id, String method, String json) {
    int i = id instanceof Number ? ((Number) id).intValue() : Integer.parseInt(String.valueOf(id));
    switch (method) {
      case "app.info":
        resolve(i, info());
        return;
      case "update.check":
        resolve(i, "{\"available\":false,\"current\":" + JSONObject.quote(BuildInfo.VERSION) + ",\"code\":0,\"name\":\"\",\"size\":0,\"notes\":\"\"}");
        return;
      case "update.install":
        resolve(i, "{\"status\":\"uptodate\"}");
        return;
      case "app.fullscreen": {
        // {"on": true|false} sets it, without "on" it switches
        Boolean on = null;
        try {
          JSONObject a = new JSONObject(json == null || json.isEmpty() ? "{}" : json);
          if (a.has("on")) on = a.getBoolean("on");
        } catch (Exception ignored) {
        }
        final Boolean want = on;
        Platform.runLater(() -> act.setFullScreen(want));
        resolve(i, "null");
        return;
      }
      case "app.haptic":
      case "app.airplay":
      case "app.pip":
      case "app.orientation":
      case "server.start":
      case "server.stop":
        resolve(i, "null");
        return;
      case "player.volume": {
        int v = 100;
        try {
          v = new JSONObject(json == null || json.isEmpty() ? "{}" : json).optInt("volume", 100);
        } catch (Exception ignored) {
        }
        act.player.setVolumePercent(v);
        resolve(i, "null");
        return;
      }
      case "backup.share":
        act.saveBackup();
        resolve(i, "null");
        return;
      case "backup.pick":
        act.pickBackup();
        resolve(i, "null");
        return;
      default:
        bridge.request(i, method, json);
    }
  }

  private String info() {
    JSONObject o = new JSONObject();
    o.put("version", BuildInfo.VERSION);
    o.put("sdk", 0);
    String os = System.getProperty("os.name", "") + " " + System.getProperty("os.version", "");
    o.put("device", os.trim() + " · Java " + System.getProperty("java.version", "?"));
    o.put("ip", "");
    o.put("platform", Main.windows() ? "windows" : Main.mac() ? "mac" : "linux");
    return o.toString();
  }

  private void resolve(int id, String json) {
    act.eval("TP.resolve(" + id + ",true," + json + ")");
  }

  public String prefsGet() { return bridge.prefsGet(); }
  public void prefsSet(String s) { bridge.prefsSet(s); }
  public String stateGet() { return bridge.stateGet(); }
  public void stateSet(String s) { bridge.stateSet(s); }
  public void log(String s) { System.out.println("page: " + s); if (s != null && s.startsWith("fout")) Log.add("pagina: " + s); }
}
