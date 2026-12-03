package com.topplayer.tv;

import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinDef.HWND;
import com.sun.jna.platform.win32.WinDef.RECT;
import com.sun.jna.platform.win32.WinUser;
import com.sun.jna.ptr.IntByReference;

/**
 * Full screen on Windows the way browsers and video players do it: the window loses its title bar and frame and
 * covers its screen, but stays a normal window. JavaFX's own full screen minimises the window as soon as another
 * window gets the focus (also one on a second screen), so the picture was gone.
 */
final class Borderless {
  // the whole frame of a normal window (title bar, menu, borders, minimise and maximise), like Windows' own guidance
  // for switching a window to full screen: without it the taskbar treats the window as full screen and stays behind
  private static final int WS_OVERLAPPEDWINDOW = 0x00CF0000;
  private static final int SWP_NOZORDER = 0x0004;
  private static final int SWP_FRAMECHANGED = 0x0020;
  private static final int SWP_NOOWNERZORDER = 0x0200;
  private static final HWND HWND_TOP = new HWND(com.sun.jna.Pointer.createConstant(0));

  private HWND hwnd;
  private int savedStyle;
  private RECT saved;
  private boolean active;

  boolean isActive() { return active; }

  /** The visible window of this app with this title. */
  private static HWND find(String title) {
    final int pid = (int) ProcessHandle.current().pid();
    final HWND[] found = new HWND[1];
    User32.INSTANCE.EnumWindows((h, data) -> {
      IntByReference p = new IntByReference();
      User32.INSTANCE.GetWindowThreadProcessId(h, p);
      if (p.getValue() == pid && User32.INSTANCE.IsWindowVisible(h)) {
        char[] buf = new char[256];
        int n = User32.INSTANCE.GetWindowText(h, buf, buf.length);
        if (title.equals(new String(buf, 0, Math.max(0, n)))) {
          found[0] = h;
          return false;
        }
      }
      return true;
    }, null);
    return found[0];
  }

  /** Frame off, over the whole screen the window is on. False when the window was not found. */
  boolean enter(String title) {
    if (active) return true;
    hwnd = find(title);
    if (hwnd == null) return false;
    User32 u = User32.INSTANCE;
    savedStyle = u.GetWindowLong(hwnd, WinUser.GWL_STYLE);
    saved = new RECT();
    u.GetWindowRect(hwnd, saved);
    active = true;
    apply();
    return true;
  }

  /** Frame off and the window over its whole screen, on top. */
  private void apply() {
    User32 u = User32.INSTANCE;
    WinUser.HMONITOR mon = u.MonitorFromWindow(hwnd, WinUser.MONITOR_DEFAULTTONEAREST);
    WinUser.MONITORINFO mi = new WinUser.MONITORINFO();
    u.GetMonitorInfo(mon, mi);
    RECT m = mi.rcMonitor;
    u.SetWindowLong(hwnd, WinUser.GWL_STYLE, savedStyle & ~WS_OVERLAPPEDWINDOW);
    u.SetWindowPos(hwnd, HWND_TOP, m.left, m.top, m.right - m.left, m.bottom - m.top, SWP_NOOWNERZORDER | SWP_FRAMECHANGED);
  }

  /**
   * The window got the focus back (Alt+Tab, a click): if anything changed its frame or size meanwhile, full screen is
   * put back. Returns what it found, for the log.
   */
  String reassert() {
    if (!active || hwnd == null) return "";
    User32 u = User32.INSTANCE;
    int style = u.GetWindowLong(hwnd, WinUser.GWL_STYLE);
    RECT r = new RECT();
    u.GetWindowRect(hwnd, r);
    WinUser.MONITORINFO mi = new WinUser.MONITORINFO();
    u.GetMonitorInfo(u.MonitorFromWindow(hwnd, WinUser.MONITOR_DEFAULTTONEAREST), mi);
    RECT m = mi.rcMonitor;
    boolean ok = (style & WS_OVERLAPPEDWINDOW) == 0;
    boolean covers = r.left == m.left && r.top == m.top && r.right == m.right && r.bottom == m.bottom;
    if (ok && covers) return "ok";
    apply();
    return "hersteld (frame " + !ok + ", grootte " + !covers + ")";
  }

  /** Frame back, where and as big as the window was. */
  void leave() {
    if (!active) return;
    active = false;
    User32 u = User32.INSTANCE;
    u.SetWindowLong(hwnd, WinUser.GWL_STYLE, savedStyle);
    u.SetWindowPos(hwnd, null, saved.left, saved.top, saved.right - saved.left, saved.bottom - saved.top, SWP_NOZORDER | SWP_NOOWNERZORDER | SWP_FRAMECHANGED);
  }
}
