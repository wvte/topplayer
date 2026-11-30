package android.net;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/** Only Uri.encode is used: percent-encoding like Android's (spaces as %20, not +). */
public final class Uri {
  private final String s;
  private Uri(String s) { this.s = s; }
  public static Uri parse(String s) { return new Uri(s); }
  @Override public String toString() { return s; }

  public static String encode(String s) {
    if (s == null) return null;
    // Android leaves letters, digits and _-!.~'()* as they are
    return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20").replace("%7E", "~").replace("%21", "!")
        .replace("%27", "'").replace("%28", "(").replace("%29", ")");
  }
}
