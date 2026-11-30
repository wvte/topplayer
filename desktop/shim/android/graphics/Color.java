package android.graphics;

public final class Color {
  public static final int TRANSPARENT = 0;
  public static final int BLACK = 0xFF000000;

  /** "#rrggbb" or "#aarrggbb" to ARGB. */
  public static int parseColor(String s) {
    if (s == null || !s.startsWith("#")) throw new IllegalArgumentException("Unknown color");
    long v = Long.parseLong(s.substring(1), 16);
    if (s.length() == 7) v |= 0xFF000000L;
    else if (s.length() != 9) throw new IllegalArgumentException("Unknown color");
    return (int) v;
  }
}
