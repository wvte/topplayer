package com.topplayer.tv;

import org.json.JSONObject;

/**
 * Computers have no "turn the TV off": the sleep timer stops or closes the app there. The Android version
 * (app/java/.../Power.java) puts the TV in standby; this stand-in keeps the shared Bridge compiling.
 */
final class Power {
  private Power() {}

  static JSONObject status(Object c) throws Exception {
    return new JSONObject().put("ok", false).put("accessibility", false).put("admin", false).put("canAccessibility", false).put("canAdmin", false).put("sdk", 0);
  }

  static boolean off(Object c) { return false; }

  static String setup(Object a, String how) { return ""; }

  static void logLast(Object c) {}
}
