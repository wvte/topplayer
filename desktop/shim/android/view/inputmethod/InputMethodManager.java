package android.view.inputmethod;

/** A desktop has a real keyboard: nothing to show or hide. */
public final class InputMethodManager {
  public static final int SHOW_IMPLICIT = 1;
  public boolean showSoftInput(Object view, int flags) { return true; }
  public boolean hideSoftInputFromWindow(Object token, int flags) { return true; }
}
