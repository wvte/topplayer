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
  private static final int WS_CAPTION = 0x00C00000;
  private static final int WS_THICKFRAME = 0x00040000;
  private static final int SWP_NOZORDER = 0x0004;
  private static final int SWP_FRAMECHANGED = 0x0020;
  private static final int SWP_NOOWNERZORDER = 0x0200;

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
    WinUser.HMONITOR mon = u.MonitorFromWindow(hwnd, WinUser.MONITOR_DEFAULTTONEAREST);
    WinUser.MONITORINFO mi = new WinUser.MONITORINFO();
    u.GetMonitorInfo(mon, mi);
    RECT m = mi.rcMonitor;
    u.SetWindowLong(hwnd, WinUser.GWL_STYLE, savedStyle & ~(WS_CAPTION | WS_THICKFRAME));
    u.SetWindowPos(hwnd, null, m.left, m.top, m.right - m.left, m.bottom - m.top, SWP_NOZORDER | SWP_NOOWNERZORDER | SWP_FRAMECHANGED);
    active = true;
    return true;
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
