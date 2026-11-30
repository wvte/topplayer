package com.topplayer.tv;

/** Keeps the computer awake while something plays: Windows' SetThreadExecutionState on the window's thread. */
final class Awake {
  private static final int ES_CONTINUOUS = 0x80000000;
  private static final int ES_SYSTEM_REQUIRED = 0x00000001;
  private static final int ES_DISPLAY_REQUIRED = 0x00000002;
  private static Boolean current;

  private Awake() {}

  static synchronized void set(boolean on) {
    if (!Main.windows() || Boolean.valueOf(on).equals(current)) return;
    current = on;
    try {
      int flags = on ? ES_CONTINUOUS | ES_SYSTEM_REQUIRED | ES_DISPLAY_REQUIRED : ES_CONTINUOUS;
      com.sun.jna.platform.win32.Kernel32.INSTANCE.SetThreadExecutionState(flags);
    } catch (Throwable ignored) {
      // without JNA the screen saver may come; nothing breaks
    }
  }
}
