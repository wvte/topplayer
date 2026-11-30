package com.topplayer.tv;

import java.io.BufferedReader;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/** Streaming, forgiving M3U / M3U8 (extended) playlist parser. Pure Java so it can be unit tested. */
public final class M3uParser {

  public static final class Entry {
    public String name = "";
    public String url = "";
    public String group = "";
    public String userAgent;
    public String referrer;
    /** True when created by an #EXTINF line (false when only #EXTGRP / #EXTVLCOPT came first). */
    boolean fromExtInf;
    public final Map<String, String> attrs = new HashMap<>();

    public String attr(String k) {
      String v = attrs.get(k);
      return v == null ? "" : v;
    }
  }

  public interface Callback {
    void onHeader(Map<String, String> attrs);

    /** Return false to abort parsing. */
    boolean onEntry(Entry e);
  }

  private M3uParser() {}

  public static int parse(BufferedReader reader, Callback cb) throws IOException {
    String line;
    Entry cur = null;
    int count = 0;
    boolean first = true;
    while ((line = reader.readLine()) != null) {
      if (first) {
        // Strip UTF-8 BOM.
        if (line.length() > 0 && line.charAt(0) == '﻿') line = line.substring(1);
        first = false;
      }
      line = line.trim();
      if (line.isEmpty()) continue;
      if (line.startsWith("#")) {
        String upper = line.length() > 12 ? line.substring(0, 12).toUpperCase() : line.toUpperCase();
        if (upper.startsWith("#EXTM3U")) {
          Map<String, String> h = new HashMap<>();
          parseAttributes(line.substring(7), 0, h);
          cb.onHeader(h);
        } else if (upper.startsWith("#EXTINF:")) {
          // #EXTVLCOPT / #EXTGRP lines may come before #EXTINF: keep what they set.
          Entry before = cur != null && !cur.fromExtInf ? cur : null;
          cur = new Entry();
          cur.fromExtInf = true;
          parseExtInf(line.substring(8), cur);
          if (before != null) {
            if (cur.userAgent == null) cur.userAgent = before.userAgent;
            if (cur.referrer == null) cur.referrer = before.referrer;
            if (cur.group.isEmpty()) cur.group = before.group;
          }
        } else if (upper.startsWith("#EXTGRP:")) {
          if (cur == null) cur = new Entry();
          if (cur.group.isEmpty()) cur.group = line.substring(8).trim();
        } else if (upper.startsWith("#EXTVLCOPT")) {
          if (cur == null) cur = new Entry();
          int eq = line.indexOf(':');
          String opt = eq >= 0 ? line.substring(eq + 1).trim() : "";
          String lo = opt.toLowerCase();
          if (lo.startsWith("http-user-agent=")) cur.userAgent = stripQuotes(opt.substring(16));
          else if (lo.startsWith("http-referrer=")) cur.referrer = stripQuotes(opt.substring(14));
          else if (lo.startsWith("http-referer=")) cur.referrer = stripQuotes(opt.substring(13));
        }
        continue;
      }
      // A URL line.
      if (cur == null) {
        cur = new Entry();
        cur.name = line;
      }
      String url = line;
      // Kodi style "url|User-Agent=...&Referer=..."
      int pipe = url.indexOf('|');
      if (pipe > 0) {
        String opts = url.substring(pipe + 1);
        url = url.substring(0, pipe);
        for (String kv : opts.split("&")) {
          int eq = kv.indexOf('=');
          if (eq <= 0) continue;
          String k = kv.substring(0, eq).trim().toLowerCase();
          String v = urlDecode(kv.substring(eq + 1).trim());
          if (k.equals("user-agent")) cur.userAgent = v;
          else if (k.equals("referer") || k.equals("referrer")) cur.referrer = v;
        }
      }
      cur.url = url;
      if (cur.group.isEmpty()) cur.group = cur.attr("group-title");
      if (cur.name.isEmpty()) cur.name = cur.attr("tvg-name");
      if (cur.name.isEmpty()) cur.name = url;
      count++;
      if (!cb.onEntry(cur)) break;
      cur = null;
    }
    return count;
  }

  static void parseExtInf(String s, Entry e) {
    int i = 0;
    int n = s.length();
    // duration
    while (i < n && s.charAt(i) != ' ' && s.charAt(i) != ',' && s.charAt(i) != '\t') i++;
    int nameStart = parseAttributes(s, i, e.attrs);
    if (nameStart >= 0 && nameStart <= n) {
      e.name = s.substring(nameStart).trim();
    }
    e.group = e.attr("group-title");
  }

  /**
   * Parses key="value" pairs starting at {@code i} until a comma outside quotes. Returns the index
   * right after that comma (start of the display name) or -1 when there is no comma.
   */
  static int parseAttributes(String s, int i, Map<String, String> out) {
    int n = s.length();
    while (i < n) {
      char c = s.charAt(i);
      if (c == ',') return i + 1;
      if (c == ' ' || c == '\t') {
        i++;
        continue;
      }
      // read key
      int ks = i;
      while (i < n && s.charAt(i) != '=' && s.charAt(i) != ' ' && s.charAt(i) != ',') i++;
      String key = s.substring(ks, i).trim().toLowerCase();
      if (i < n && s.charAt(i) == '=') {
        i++;
        String val;
        if (i < n && (s.charAt(i) == '"' || s.charAt(i) == '\'')) {
          char q = s.charAt(i);
          int vs = ++i;
          while (i < n && s.charAt(i) != q) i++;
          val = s.substring(vs, Math.min(i, n));
          if (i < n) i++; // closing quote
        } else {
          int vs = i;
          while (i < n && s.charAt(i) != ' ' && s.charAt(i) != ',') i++;
          val = s.substring(vs, i);
        }
        if (!key.isEmpty()) out.put(key, val.trim());
      } else if (i < n && s.charAt(i) == ',') {
        return i + 1;
      }
    }
    return -1;
  }

  static String stripQuotes(String v) {
    v = v.trim();
    if (v.length() >= 2 && (v.charAt(0) == '"' || v.charAt(0) == '\'') && v.charAt(v.length() - 1) == v.charAt(0)) {
      return v.substring(1, v.length() - 1);
    }
    return v;
  }

  static String urlDecode(String v) {
    try {
      return java.net.URLDecoder.decode(v, "UTF-8");
    } catch (Exception e) {
      return v;
    }
  }
}
