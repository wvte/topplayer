package com.topplayer.tv;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;

/**
 * Small least recently used file cache for downloaded images. Pure Java (no Android) so it can be tested.
 * A file is named after the hash of its URL plus an extension that says what it is (found by looking at the bytes).
 */
final class DiskCache {
  private static final String[] EXTS = {"jpg", "png", "webp", "gif", "svg", "img"};
  private static final long TOUCH_AFTER_MS = 3600 * 1000;
  private static final long STALE_TMP_MS = 10 * 60 * 1000;

  private final File dir;
  private final long maxBytes;
  private int writes;

  DiskCache(File dir, long maxBytes) {
    this.dir = dir;
    this.maxBytes = maxBytes;
    dir.mkdirs();
  }

  static String keyFor(String url) {
    try {
      byte[] d = MessageDigest.getInstance("SHA-1").digest(url.getBytes(StandardCharsets.UTF_8));
      StringBuilder sb = new StringBuilder(40);
      for (byte b : d) sb.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
      return sb.toString();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  /** What kind of image these bytes are, as a file extension; "img" when unknown. */
  static String sniffExt(byte[] d) {
    int n = d.length;
    if (n >= 3 && (d[0] & 0xff) == 0xFF && (d[1] & 0xff) == 0xD8 && (d[2] & 0xff) == 0xFF) return "jpg";
    if (n >= 4 && (d[0] & 0xff) == 0x89 && d[1] == 'P' && d[2] == 'N' && d[3] == 'G') return "png";
    if (n >= 4 && d[0] == 'G' && d[1] == 'I' && d[2] == 'F' && d[3] == '8') return "gif";
    if (n >= 12 && d[0] == 'R' && d[1] == 'I' && d[2] == 'F' && d[3] == 'F' && d[8] == 'W' && d[9] == 'E' && d[10] == 'B' && d[11] == 'P') return "webp";
    String head = new String(d, 0, Math.min(n, 300), StandardCharsets.UTF_8);
    if (head.contains("<svg")) return "svg";
    return "img";
  }

  static String mimeForExt(String ext) {
    switch (ext) {
      case "jpg": return "image/jpeg";
      case "png": return "image/png";
      case "webp": return "image/webp";
      case "gif": return "image/gif";
      case "svg": return "image/svg+xml";
      default: return "image/jpeg"; // the browser looks at the bytes anyway
    }
  }

  static String extOf(File f) {
    String n = f.getName();
    return n.substring(n.lastIndexOf('.') + 1);
  }

  /** The cached file for this key, or null. */
  File find(String key) {
    for (String ext : EXTS) {
      File f = new File(dir, key + "." + ext);
      if (f.isFile()) {
        if (System.currentTimeMillis() - f.lastModified() > TOUCH_AFTER_MS) f.setLastModified(System.currentTimeMillis());
        return f;
      }
    }
    return null;
  }

  /** Stores the bytes (written to a temp file first, so a half written file is never served). */
  File put(String key, byte[] data) throws IOException {
    String ext = sniffExt(data);
    File tmp = File.createTempFile("img", ".tmp", dir);
    try (FileOutputStream out = new FileOutputStream(tmp)) {
      out.write(data);
    }
    File target = new File(dir, key + "." + ext);
    if (target.exists()) target.delete();
    if (!tmp.renameTo(target)) {
      tmp.delete();
      throw new IOException("could not store image");
    }
    if (++writes % 40 == 0) trim();
    return target;
  }

  /** Removes the least recently used files until the cache is below 80 percent of its limit. */
  synchronized void trim() {
    File[] files = dir.listFiles();
    if (files == null) return;
    long total = 0;
    long now = System.currentTimeMillis();
    int count = 0;
    File[] keep = new File[files.length];
    for (File f : files) {
      if (!f.isFile()) continue;
      if (f.getName().endsWith(".tmp")) {
        if (now - f.lastModified() > STALE_TMP_MS) f.delete();
        continue;
      }
      total += f.length();
      keep[count++] = f;
    }
    if (total <= maxBytes) return;
    File[] list = Arrays.copyOf(keep, count);
    Arrays.sort(list, new Comparator<File>() {
      @Override
      public int compare(File a, File b) {
        return Long.compare(a.lastModified(), b.lastModified());
      }
    });
    long goal = (long) (maxBytes * 0.8);
    for (File f : list) {
      if (total <= goal) break;
      long len = f.length();
      if (f.delete()) total -= len;
    }
  }
}
