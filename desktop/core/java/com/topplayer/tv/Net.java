package com.topplayer.tv;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.zip.GZIPInputStream;

/** Small HTTP helpers: redirects (also http<->https), gzip, custom user agent. */
public final class Net {
  public static final String DEFAULT_UA = "VLC/3.0.20 LibVLC/3.0.20";

  public interface Progress {
    void onBytes(long done, long total);
  }

  private Net() {}

  public static HttpURLConnection open(String url, String ua, String referer) throws IOException {
    String current = url;
    for (int i = 0; i < 8; i++) {
      HttpURLConnection c = (HttpURLConnection) new URL(current).openConnection();
      c.setInstanceFollowRedirects(false);
      c.setConnectTimeout(20000);
      c.setReadTimeout(45000);
      c.setRequestProperty("User-Agent", ua == null || ua.isEmpty() ? DEFAULT_UA : ua);
      c.setRequestProperty("Accept", "*/*");
      c.setRequestProperty("Accept-Encoding", "gzip");
      if (referer != null && !referer.isEmpty()) c.setRequestProperty("Referer", referer);
      int code = c.getResponseCode();
      if (code >= 300 && code < 400 && code != 304) {
        String loc = c.getHeaderField("Location");
        c.disconnect();
        if (loc == null) throw new IOException("Redirect without location");
        current = new URL(new URL(current), loc).toString();
        continue;
      }
      if (code >= 400) {
        c.disconnect();
        throw new IOException("HTTP " + code);
      }
      return c;
    }
    throw new IOException("Too many redirects");
  }

  /** Wraps the stream and transparently gunzips when the payload is gzip (header or magic bytes). */
  public static InputStream decoded(InputStream raw) throws IOException {
    BufferedInputStream in = new BufferedInputStream(raw, 65536);
    in.mark(4);
    int b1 = in.read();
    int b2 = in.read();
    in.reset();
    if (b1 == 0x1f && b2 == 0x8b) return new BufferedInputStream(new GZIPInputStream(in, 65536), 65536);
    return in;
  }

  public static void download(String url, String ua, File target, Progress p) throws IOException {
    HttpURLConnection c = open(url, ua, null);
    long total = c.getContentLengthLong();
    File tmp = new File(target.getPath() + ".part");
    try (InputStream raw = c.getInputStream(); InputStream in = decoded(raw); OutputStream out = new FileOutputStream(tmp)) {
      byte[] buf = new byte[65536];
      long done = 0;
      long lastReport = 0;
      int n;
      while ((n = in.read(buf)) > 0) {
        out.write(buf, 0, n);
        done += n;
        if (p != null && done - lastReport > 512 * 1024) {
          lastReport = done;
          p.onBytes(done, total);
        }
      }
      if (done == 0) throw new IOException("Empty response");
    } finally {
      c.disconnect();
    }
    if (target.exists()) target.delete();
    if (!tmp.renameTo(target)) throw new IOException("Could not store download");
  }

  public static String getString(String url, String ua) throws IOException {
    HttpURLConnection c = open(url, ua, null);
    try (InputStream in = decoded(c.getInputStream())) {
      java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
      byte[] buf = new byte[32768];
      int n;
      while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
      return bo.toString("UTF-8");
    } finally {
      c.disconnect();
    }
  }
}
