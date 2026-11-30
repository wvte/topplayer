package com.topplayer.tv;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.security.MessageDigest;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * In-app updates, the part without Android: reads version.json, downloads the APK and checks it.
 * The install itself is in UpdateInstaller. The URL comes from this file, never from the UI.
 */
public final class Updater {
  public static final String MANIFEST_URL =
      "https://raw.githubusercontent.com/wvte/topplayer/claude/hopeful-hopper-3aqk5u/downloads/version.json";
  private static final String UA = "Topplayer-updater";

  /** Tests talk to a local http server; the app itself only accepts https. */
  static boolean allowInsecure = false;

  public static final class Info {
    public int code;
    public String name = "";
    public String url = "";
    public String sha256 = "";
    public long size;
    public String notes = "";
  }

  private Updater() {}

  public static Info parse(String json) throws IOException {
    try {
      JSONObject o = new JSONObject(json);
      Info i = new Info();
      i.code = o.getInt("code");
      i.name = o.optString("name");
      i.url = o.getString("url");
      i.sha256 = o.getString("sha256").trim().toLowerCase();
      i.size = o.optLong("size");
      i.notes = o.optString("notes");
      if (i.code <= 0 || !i.sha256.matches("[0-9a-f]{64}")) throw new IOException("Invalid update info");
      requireSecure(i.url);
      return i;
    } catch (JSONException e) {
      throw new IOException("Invalid update info");
    }
  }

  private static void requireSecure(String url) throws IOException {
    String proto = new URL(url).getProtocol();
    if (!proto.equals("https") && !(allowInsecure && proto.equals("http"))) throw new IOException("Update link must be https");
  }

  public static Info check(String manifestUrl) throws IOException {
    requireSecure(manifestUrl);
    return parse(Net.getString(manifestUrl, UA));
  }

  public static boolean isNewer(Info i, int currentCode) {
    return i != null && i.code > currentCode;
  }

  public static String sha256(File f) throws IOException {
    try (InputStream in = new FileInputStream(f)) {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      byte[] buf = new byte[65536];
      int n;
      while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
      StringBuilder sb = new StringBuilder();
      for (byte b : md.digest()) sb.append(String.format("%02x", b));
      return sb.toString();
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IOException(e);
    }
  }

  /** Downloads the APK into dir and returns it only when the checksum (and size, if known) match. */
  public static File download(Info i, File dir, Net.Progress p) throws IOException {
    requireSecure(i.url);
    if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("No room for the update");
    File target = new File(dir, "Topplayer-" + i.code + ".apk");
    Net.download(i.url, UA, target, p);
    try {
      if (i.size > 0 && target.length() != i.size) throw new IOException("Download incomplete");
      if (!sha256(target).equals(i.sha256)) throw new IOException("Checksum does not match, update refused");
    } catch (IOException e) {
      target.delete();
      throw e;
    }
    if (p != null) p.onBytes(target.length(), target.length());
    return target;
  }
}
