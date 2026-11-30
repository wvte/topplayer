package com.topplayer.tv;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Everything the importer decides about playlist entries, without database or Android code (so it can be tested).
 *
 * Two halves that can run on different threads:
 * {@link #build} (reads and classifies one entry, only touches its own state) and
 * {@link #consume} (bookkeeping for series and groups, hands rows to a {@link Store}, needs the order of the rows).
 */
final class ImportCore {
  /** A series that comes from the Xtream API: just the series, its episodes are fetched when it is opened. */
  static final int SERIES_XT = 3;

  /** One playlist entry, ready to store. */
  static final class Row {
    int kind; // Classifier.LIVE / MOVIE / EPISODE / SERIES_XT
    int ord;
    String grp = "";
    String logo = "";
    String name = "";
    String url = "";
    String ua; // null when the playlist does not set one
    String ref;
    // live and movie
    String key;
    String sname;
    int num; // live channel number
    String epgKey;
    int year; // movie
    // episode
    String seriesKey;
    String seriesName;
    String seriesLower;
    String seriesNorm; // only set on the first row of a series
    int season;
    int episode;
    String episodeTitle;
    long xtId; // series_id at the Xtream panel (SERIES_XT)
  }

  /** Where rows end up. The importer implements this with SQLite statements. */
  interface Store {
    void insertLive(Row r);

    void insertMovie(Row r);

    /** @return id of the new series */
    long insertSeries(Row r);

    void insertEpisode(Row r, long seriesId, String key, int episode, String title);
  }

  // ---- build side
  private int ord;
  private int liveNum;
  private final KeySet usedKeys = new KeySet();
  private final Set<String> seenSeries = new HashSet<>();

  Row build(M3uParser.Entry e) {
    Classifier.Result c = Classifier.classify(e);
    Row r = new Row();
    r.kind = c.kind;
    r.ord = ord++;
    r.grp = e.group == null || e.group.trim().isEmpty() ? "" : e.group.trim();
    String logo = e.attr("tvg-logo");
    if (logo.isEmpty()) logo = e.attr("logo");
    r.logo = logo;
    r.name = e.name.trim();
    r.url = e.url;
    r.ua = e.userAgent;
    r.ref = e.referrer;
    if (c.kind == Classifier.LIVE) {
      liveNum++;
      int num = 0;
      try {
        String ch = e.attr("tvg-chno");
        if (ch.isEmpty()) ch = e.attr("channel-number");
        if (!ch.isEmpty()) num = Integer.parseInt(ch.trim());
      } catch (NumberFormatException ignored) {
      }
      r.num = num <= 0 ? liveNum : num;
      String tvgId = e.attr("tvg-id").trim().toLowerCase();
      r.epgKey = !tvgId.isEmpty() ? tvgId
          : "n:" + Classifier.epgNameKey(e.attr("tvg-name").isEmpty() ? r.name : e.attr("tvg-name"));
      r.key = Classifier.uniqueKey(usedKeys, "L|" + r.name.toLowerCase(), r.grp);
      r.sname = Classifier.normalize(r.name);
    } else if (c.kind == Classifier.MOVIE) {
      r.key = Classifier.uniqueKey(usedKeys, "M|" + r.name.toLowerCase(), r.grp);
      r.sname = Classifier.normalize(r.name);
      r.year = c.year;
    } else {
      r.seriesName = c.seriesName;
      r.seriesLower = c.seriesName.toLowerCase();
      r.seriesKey = "S|" + r.seriesLower;
      r.season = c.season;
      r.episode = c.episode;
      r.episodeTitle = c.episodeTitle;
      if (seenSeries.add(r.seriesKey)) r.seriesNorm = Classifier.normalize(c.seriesName);
    }
    return r;
  }

  // ---- build side for the Xtream API (names, icons, categories and addresses come ready made)

  Row buildLive(String name, String logo, String grp, String url, String epgId) {
    Row r = new Row();
    r.kind = Classifier.LIVE;
    r.ord = ord++;
    r.grp = grp == null ? "" : grp;
    r.logo = logo == null ? "" : logo;
    r.name = name;
    r.url = url;
    liveNum++;
    r.num = liveNum;
    String id = epgId == null ? "" : epgId.trim().toLowerCase();
    r.epgKey = !id.isEmpty() ? id : "n:" + Classifier.epgNameKey(name);
    r.key = Classifier.uniqueKey(usedKeys, "L|" + name.toLowerCase(), r.grp);
    r.sname = Classifier.normalize(name);
    return r;
  }

  Row buildMovie(String name, String logo, String grp, String url, int year) {
    Row r = new Row();
    r.kind = Classifier.MOVIE;
    r.ord = ord++;
    r.grp = grp == null ? "" : grp;
    r.logo = logo == null ? "" : logo;
    r.name = name;
    r.url = url;
    r.key = Classifier.uniqueKey(usedKeys, "M|" + name.toLowerCase(), r.grp);
    r.sname = Classifier.normalize(name);
    r.year = year;
    return r;
  }

  Row buildSeriesXt(String name, String logo, String grp, long xtId) {
    Row r = new Row();
    r.kind = SERIES_XT;
    r.ord = ord++;
    r.grp = grp == null ? "" : grp;
    r.logo = logo == null ? "" : logo;
    r.name = name;
    r.url = "";
    r.seriesName = name;
    r.seriesLower = name.toLowerCase();
    r.seriesKey = Classifier.uniqueKey(usedKeys, "S|" + r.seriesLower, r.grp);
    r.seriesNorm = Classifier.normalize(name);
    r.xtId = xtId;
    return r;
  }

  // ---- consume side
  final int[] counts = new int[4]; // live, movies, series, episodes
  private final Map<String, Long> seriesIds = new HashMap<>();
  final Map<Long, int[]> seriesStats = new HashMap<>(); // series id -> {episodes}
  final Map<Long, Set<Integer>> seriesSeasons = new HashMap<>();
  final Map<Long, String> seriesLogo = new HashMap<>();
  final LinkedHashMap<String, int[]> groups = new LinkedHashMap<>(); // kind|name -> {first ord, count}

  void consume(Row r, Store store) {
    String grp = r.grp;
    String kindName;
    if (r.kind == Classifier.LIVE) {
      kindName = "live";
      store.insertLive(r);
      counts[0]++;
    } else if (r.kind == Classifier.MOVIE) {
      kindName = "movie";
      store.insertMovie(r);
      counts[1]++;
    } else if (r.kind == SERIES_XT) {
      kindName = "series";
      store.insertSeries(r);
      counts[2]++;
    } else {
      kindName = "series";
      Long sid = seriesIds.get(r.seriesKey);
      if (sid == null) {
        if (r.seriesNorm == null) r.seriesNorm = Classifier.normalize(r.seriesName);
        sid = store.insertSeries(r);
        seriesIds.put(r.seriesKey, sid);
        seriesStats.put(sid, new int[1]);
        seriesSeasons.put(sid, new HashSet<Integer>());
        counts[2]++;
        if (!r.logo.isEmpty()) seriesLogo.put(sid, r.logo);
      } else {
        // a series only counts towards the group of its first episode
        grp = null;
        if (!seriesLogo.containsKey(sid) && !r.logo.isEmpty()) seriesLogo.put(sid, r.logo);
      }
      int season = r.season;
      int ep = r.episode;
      if (ep == 0) ep = seriesStats.get(sid)[0] + 1;
      String key = "E|" + r.seriesLower + "|" + season + "|" + ep;
      String title = r.episodeTitle == null || r.episodeTitle.isEmpty() ? r.name : r.episodeTitle;
      store.insertEpisode(r, sid, key, ep, title);
      seriesStats.get(sid)[0]++;
      seriesSeasons.get(sid).add(season);
      counts[3]++;
    }
    if (grp != null) {
      String gk = kindName + "|" + grp;
      int[] g = groups.get(gk);
      if (g == null) groups.put(gk, new int[] {r.ord, 1});
      else g[1]++;
    }
  }
}
