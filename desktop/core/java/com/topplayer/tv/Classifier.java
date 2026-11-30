package com.topplayer.tv;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Decides whether a playlist entry is a live channel, a film or a series episode. Pure Java. */
public final class Classifier {
  public static final int LIVE = 0, MOVIE = 1, EPISODE = 2;

  public static final class Result {
    public int kind;
    public String seriesName;
    public int season;
    public int episode;
    public String episodeTitle;
    public int year;
    public String title; // cleaned title (movies)
  }

  private Classifier() {}

  private static final Pattern EP_SXE =
      Pattern.compile("^(.*?)[\\s._\\-:|]*\\b[Ss](?:eason|eizoen)?\\s*\\.?(\\d{1,3})[\\s._\\-]*[Ee](?:p(?:isode)?)?\\s*\\.?(\\d{1,4})(?!\\d)(.*)$");
  private static final Pattern EP_X =
      Pattern.compile("^(.*?)[\\s._\\-:|]+(\\d{1,2})x(\\d{1,3})(?!\\d)(.*)$");
  private static final Pattern EP_WORDS =
      Pattern.compile("^(.*?)[\\s._\\-:|]*(?:Season|Seizoen|Staffel|Saison)\\s*(\\d{1,3})[\\s._\\-,]*(?:Episode|Aflevering|Afl\\.?|Folge|Ep\\.?)\\s*(\\d{1,4})(?!\\d)(.*)$",
          Pattern.CASE_INSENSITIVE);
  private static final Pattern YEAR = Pattern.compile("[\\(\\[]((?:19|20)\\d{2})[\\)\\]]|\\s-\\s((?:19|20)\\d{2})\\s*$|\\s((?:19|20)\\d{2})\\s*$");

  // Compiled once. String.replaceAll() compiles its pattern on every call, which cost seconds on a 500k item list.
  private static final Pattern LEAD_SEP = Pattern.compile("^[\\s\\-:|.]+");
  private static final Pattern TRAIL_SEP = Pattern.compile("[\\s._\\-:|]+$");
  private static final Pattern MULTI_SPACE = Pattern.compile("\\s{2,}");
  private static final Pattern EPG_PREFIX = Pattern.compile("^\\s*[\\[(]?[A-Za-z]{2,3}[\\])]?\\s*[:|\\-]+\\s*");
  private static final Pattern EPG_QUALITY = Pattern.compile("\\b(?:uhd|fhd|hd|sd|hevc|h265|4k|8k|50fps|60fps|backup|raw|vip|plus\\+)\\b");
  private static final Pattern WHITESPACE = Pattern.compile("\\s+");
  private static final String[] SEASON_WORDS = {"eason", "eizoen", "taffel", "aison"};
  /** Newest release year we accept (this year plus one). */
  private static final int LATEST_YEAR = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR) + 1;

  private static final String[] VOD_EXT = {
    "mp4", "mkv", "avi", "mov", "m4v", "wmv", "flv", "webm", "mpg", "mpeg", "divx", "ogv", "3gp", "vob", "xvid"
  };

  public static Result classify(M3uParser.Entry e) {
    Result r = new Result();
    String url = e.url;
    String lowerUrl = url.toLowerCase(Locale.ROOT);
    String type = e.attr("tvg-type").toLowerCase(Locale.ROOT);
    if (type.isEmpty()) type = e.attr("type").toLowerCase(Locale.ROOT);
    String group = e.group == null ? "" : e.group.toLowerCase(Locale.ROOT);

    int kind;
    if (type.equals("live") || type.equals("stream")) kind = LIVE;
    else if (type.equals("movie") || type.equals("movies") || type.equals("vod")) kind = MOVIE;
    else if (type.equals("series") || type.equals("serie") || type.equals("tvshow")) kind = EPISODE;
    else if (lowerUrl.contains("/movie/")) kind = MOVIE;
    else if (lowerUrl.contains("/series/")) kind = EPISODE;
    else if (lowerUrl.contains("/live/")) kind = LIVE;
    else if (isVodExtension(lowerUrl)) kind = MOVIE;
    else kind = LIVE;

    if (kind != LIVE) {
      boolean parsed = parseEpisode(e.name, r);
      if (kind == EPISODE && !parsed) {
        // Series URL but no SxxEyy in the name: treat the whole name as the show, single episode.
        r.seriesName = cleanSeriesName(e.name);
        r.season = 1;
        r.episode = 0;
        r.episodeTitle = "";
      } else if (kind == MOVIE && parsed && looksLikeSeriesGroup(group, true)) {
        kind = EPISODE;
      } else if (kind == MOVIE && parsed && !looksLikeMovieGroup(group)) {
        kind = EPISODE;
      } else if (kind == EPISODE && parsed) {
        // ok
      }
      if (kind == MOVIE) {
        r.title = e.name;
        r.year = extractYear(e.name);
      }
    }
    r.kind = kind;
    return r;
  }

  static boolean looksLikeSeriesGroup(String g, boolean dummy) {
    return g.contains("serie") || g.contains("series") || g.contains("show") || g.contains("tv-") || g.contains("netflix")
        || g.contains("seizoen") || g.contains("season");
  }

  static boolean looksLikeMovieGroup(String g) {
    return g.contains("movie") || g.contains("film") || g.contains("cinema") || g.contains("vod") && !g.contains("serie");
  }

  static boolean isVodExtension(String lowerUrl) {
    int q = lowerUrl.indexOf('?');
    String path = q >= 0 ? lowerUrl.substring(0, q) : lowerUrl;
    int dot = path.lastIndexOf('.');
    int slash = path.lastIndexOf('/');
    if (dot < 0 || dot < slash) return false;
    String ext = path.substring(dot + 1);
    for (String v : VOD_EXT) if (v.equals(ext)) return true;
    return false;
  }

  /**
   * Cheap scan that is true for every name the three episode patterns can match (it may also be true for names they
   * reject). Almost all films fail it, so they skip the expensive regexes: that was 2 of the 4.5 seconds of CPU time
   * for a 500k item list.
   */
  static boolean mayBeEpisode(String n) {
    int len = n.length();
    for (int i = 0; i < len; i++) {
      char c = n.charAt(i);
      if (c == 's' || c == 'S') {
        int j = i + 1;
        for (String w : SEASON_WORDS) {
          if (n.regionMatches(true, j, w, 0, w.length())) {
            j += w.length();
            break;
          }
        }
        while (j < len && Character.isWhitespace(n.charAt(j))) j++;
        if (j < len && n.charAt(j) == '.') j++;
        if (j < len && n.charAt(j) >= '0' && n.charAt(j) <= '9') return true;
      } else if (c == 'x' && i > 0 && i + 1 < len) {
        char a = n.charAt(i - 1), b = n.charAt(i + 1);
        if (a >= '0' && a <= '9' && b >= '0' && b <= '9') return true;
      }
    }
    return false;
  }

  static boolean parseEpisode(String name, Result r) {
    if (!mayBeEpisode(name)) return false;
    Matcher m = EP_SXE.matcher(name);
    if (!m.matches()) m = EP_WORDS.matcher(name);
    if (!m.matches()) m = EP_X.matcher(name);
    if (!m.matches()) return false;
    String show = cleanSeriesName(m.group(1));
    if (show.isEmpty()) return false;
    try {
      r.season = Integer.parseInt(m.group(2));
      r.episode = Integer.parseInt(m.group(3));
    } catch (NumberFormatException ex) {
      return false;
    }
    r.seriesName = show;
    String rest = m.group(4) == null ? "" : m.group(4).trim();
    rest = LEAD_SEP.matcher(rest).replaceFirst("").trim();
    if (rest.indexOf(' ') < 0) rest = rest.replace('.', ' ').replace('_', ' ').trim();
    r.episodeTitle = rest;
    return true;
  }

  static String cleanSeriesName(String s) {
    String t = s.trim();
    t = TRAIL_SEP.matcher(t).replaceFirst("");
    t = MULTI_SPACE.matcher(t.replace('.', ' ').replace('_', ' ')).replaceAll(" ").trim();
    return t;
  }

  /** Release year from a title, or 0. Years in the far future (like "Blade Runner 2049") are not release years. */
  static int extractYear(String name) {
    int latest = LATEST_YEAR;
    Matcher m = YEAR.matcher(name);
    int y = 0;
    while (m.find()) {
      for (int g = 1; g <= 3; g++) {
        if (m.group(g) == null) continue;
        int found = Integer.parseInt(m.group(g));
        if (found <= latest) y = found;
      }
    }
    return y;
  }

  /**
   * Keys identify a channel or film for favourites, history and "now playing". Two entries with the same name used to
   * share one key, so favourites opened the wrong one. The first keeps the plain key (existing favourites stay valid),
   * later duplicates get the group and, if needed, a counter.
   */
  static String uniqueKey(KeySet used, String base, String group) {
    String key = base;
    if (used.add(key)) return key;
    key = base + "|" + group.toLowerCase();
    int n = 2;
    while (!used.add(key)) key = base + "|" + group.toLowerCase() + "|" + n++;
    return key;
  }

  /** Lowercase, accent free, alphanumeric search key. */
  private static boolean isAscii(String s) {
    for (int i = 0; i < s.length(); i++) if (s.charAt(i) > 127) return false;
    return true;
  }

  public static String normalize(String s) {
    if (s == null) return "";
    String n = isAscii(s) ? s : Normalizer.normalize(s, Normalizer.Form.NFD);
    StringBuilder b = new StringBuilder(n.length());
    boolean space = false;
    for (int i = 0; i < n.length(); i++) {
      char c = n.charAt(i);
      if (Character.getType(c) == Character.NON_SPACING_MARK) continue;
      if (Character.isLetterOrDigit(c)) {
        b.append(Character.toLowerCase(c));
        space = false;
      } else if (!space && b.length() > 0) {
        b.append(' ');
        space = true;
      }
    }
    int len = b.length();
    if (len > 0 && b.charAt(len - 1) == ' ') b.setLength(len - 1);
    return b.toString();
  }

  /** Key used to match EPG channels by name. Drops quality tags like HD/FHD/4K and country prefixes. */
  public static String epgNameKey(String s) {
    String raw = s == null ? "" : EPG_PREFIX.matcher(s).replaceFirst("");
    String n = normalize(raw); // country prefix "NL: NPO 1" -> "npo 1"
    n = EPG_QUALITY.matcher(n).replaceAll(" ");
    return WHITESPACE.matcher(n).replaceAll("");
  }
}
