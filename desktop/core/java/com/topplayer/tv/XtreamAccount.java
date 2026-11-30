package com.topplayer.tv;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;

/**
 * An Xtream Codes account found in a playlist link such as
 * http://host:port/get.php?username=U&password=P&type=m3u&output=ts, and the addresses built from it.
 * Pure Java.
 */
final class XtreamAccount {
  /** scheme://host[:port][/prefix], no trailing slash */
  final String base;
  final String user;
  final String pass;
  /** "ts" or "m3u8": what the playlist link asked for, used for live streams */
  final String liveExt;

  private XtreamAccount(String base, String user, String pass, String liveExt) {
    this.base = base;
    this.user = user;
    this.pass = pass;
    this.liveExt = liveExt;
  }

  /** @return the account, or null when the link is not an Xtream link */
  static XtreamAccount parse(String url) {
    if (url == null) return null;
    String u = url.trim();
    int scheme = u.indexOf("://");
    if (scheme <= 0) return null;
    int hash = u.indexOf('#');
    if (hash >= 0) u = u.substring(0, hash);
    int q = u.indexOf('?');
    String query = q >= 0 ? u.substring(q + 1) : "";
    String beforeQuery = q >= 0 ? u.substring(0, q) : u;
    int pathStart = beforeQuery.indexOf('/', scheme + 3);
    String authority = pathStart >= 0 ? beforeQuery.substring(0, pathStart) : beforeQuery;
    String path = pathStart >= 0 ? beforeQuery.substring(pathStart) : "";
    if (!(path.endsWith("/get.php") || path.endsWith("/player_api.php"))) return null;
    String user = param(query, "username");
    String pass = param(query, "password");
    if (user == null || pass == null || user.isEmpty()) return null;
    String prefix = path.substring(0, path.lastIndexOf('/'));
    String out = param(query, "output");
    String ext = out != null && (out.equalsIgnoreCase("m3u8") || out.equalsIgnoreCase("hls")) ? "m3u8" : "ts";
    return new XtreamAccount(authority + prefix, user, pass, ext);
  }

  private static String param(String query, String name) {
    for (String kv : query.split("&")) {
      int i = kv.indexOf('=');
      String k = i >= 0 ? kv.substring(0, i) : kv;
      if (!k.equals(name)) continue;
      String v = i >= 0 ? kv.substring(i + 1) : "";
      try {
        return URLDecoder.decode(v, "UTF-8");
      } catch (UnsupportedEncodingException | IllegalArgumentException e) {
        return v;
      }
    }
    return null;
  }

  /** Percent-encodes everything except letters, digits and - . _ ~ (safe in a path segment and in a query value). */
  static String enc(String s) {
    StringBuilder sb = new StringBuilder();
    byte[] bytes;
    try {
      bytes = s.getBytes("UTF-8");
    } catch (UnsupportedEncodingException e) {
      throw new IllegalStateException(e);
    }
    for (byte b : bytes) {
      int c = b & 0xff;
      if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '.' || c == '_' || c == '~') {
        sb.append((char) c);
      } else {
        sb.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16))).append(Character.toUpperCase(Character.forDigit(c & 15, 16)));
      }
    }
    return sb.toString();
  }

  /** player_api.php address; action null gives the account info. */
  String api(String action) {
    return base + "/player_api.php?username=" + enc(user) + "&password=" + enc(pass) + (action == null ? "" : "&action=" + action);
  }

  String xmltv() {
    return base + "/xmltv.php?username=" + enc(user) + "&password=" + enc(pass);
  }

  String liveUrl(String streamId) {
    return base + "/live/" + enc(user) + "/" + enc(pass) + "/" + streamId + "." + liveExt;
  }

  String movieUrl(String streamId, String ext) {
    return base + "/movie/" + enc(user) + "/" + enc(pass) + "/" + streamId + "." + ext;
  }

  String seriesUrl(String episodeId, String ext) {
    return base + "/series/" + enc(user) + "/" + enc(pass) + "/" + episodeId + "." + ext;
  }
}
