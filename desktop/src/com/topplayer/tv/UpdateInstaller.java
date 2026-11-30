package com.topplayer.tv;

import java.io.File;

/** The TV installs APK updates; the desktop app is updated with a new installer instead. */
final class UpdateInstaller {
  private UpdateInstaller() {}

  static void install(Object ctx, File apk) {
    throw new UnsupportedOperationException("Updates come as a new installer on this computer");
  }
}
