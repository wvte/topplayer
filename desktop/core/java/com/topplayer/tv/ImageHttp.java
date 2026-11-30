package com.topplayer.tv;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** Downloads one image (follows redirects, short timeouts, size limit). Pure Java. */
final class ImageHttp implements ImageStore.Source {
  static final int MAX_BYTES = 12 * 1024 * 1024;

  @Override
  public ImageStore.Fetched fetch(String url, String userAgent) throws IOException {
    for (int hop = 0; hop < 5; hop++) {
      HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
      try {
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(8000);
        c.setReadTimeout(15000);
        c.setRequestProperty("User-Agent", userAgent);
        c.setRequestProperty("Accept", "image/*,*/*;q=0.5");
        int code = c.getResponseCode();
        if (code >= 300 && code < 400) {
          String loc = c.getHeaderField("Location");
          if (loc == null) throw new IOException("redirect without location");
          url = new URL(new URL(url), loc).toString();
          continue;
        }
        if (code != 200) throw new IOException("HTTP " + code);
        int len = c.getContentLength();
        if (len > MAX_BYTES) throw new IOException("too large");
        try (InputStream in = c.getInputStream()) {
          ByteArrayOutputStream out = new ByteArrayOutputStream(len > 0 ? len : 32768);
          byte[] buf = new byte[16384];
          int n;
          long total = 0;
          while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > MAX_BYTES) throw new IOException("too large");
            out.write(buf, 0, n);
          }
          return new ImageStore.Fetched(out.toByteArray(), c.getContentType());
        }
      } finally {
        c.disconnect();
      }
    }
    throw new IOException("too many redirects");
  }
}
