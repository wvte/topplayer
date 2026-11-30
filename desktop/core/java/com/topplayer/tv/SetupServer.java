package com.topplayer.tv;

import android.content.Context;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Tiny LAN web server so a phone can send a playlist link, upload an .m3u file or make a backup.
 * Only runs while the "add via phone" or backup screen is open.
 *
 * Every request needs the secret token that is shown in the QR code / address (query "t" or header "X-Token"), and the
 * Host header has to be a plain IPv4 address (blocks DNS rebinding from web pages). The token changes on every start,
 * the server stops after {@link #IDLE_STOP_MS} without requests and handles at most {@link #WORKERS} connections at once.
 */
public final class SetupServer {
  public interface Handler {
    JSONObject handle(String path, String body, Map<String, String> headers) throws Exception;
  }

  static final long IDLE_STOP_MS = 30 * 60 * 1000;
  static final int WORKERS = 4;
  static final int MAX_JSON_BODY = 20 * 1024 * 1024;
  private static final Pattern IPV4_HOST = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}(:\\d{1,5})?$");

  private final Context ctx;
  private final Handler handler;
  private ServerSocket server;
  private Thread thread;
  private ExecutorService workers;
  private int port;
  private volatile String token = "";
  private volatile long lastRequest;

  public SetupServer(Context ctx, Handler handler) {
    this.ctx = ctx;
    this.handler = handler;
  }

  public synchronized int start() {
    if (server != null) return port;
    for (int p = 8686; p < 8700; p++) {
      try {
        server = new ServerSocket(p);
        port = p;
        break;
      } catch (IOException ignored) {
      }
    }
    if (server == null) return -1;
    final ServerSocket s = server;
    token = newToken();
    lastRequest = System.currentTimeMillis();
    workers = Executors.newFixedThreadPool(WORKERS);
    final ExecutorService pool = workers;
    thread = new Thread(() -> {
      while (!s.isClosed()) {
        try {
          final Socket c = s.accept();
          try {
            pool.execute(() -> serve(c));
          } catch (RuntimeException rejected) {
            c.close();
          }
        } catch (IOException e) {
          break;
        }
      }
    }, "setup-server");
    thread.setDaemon(true);
    thread.start();
    Thread watchdog = new Thread(() -> {
      while (!s.isClosed()) {
        try {
          Thread.sleep(30000);
        } catch (InterruptedException e) {
          return;
        }
        if (System.currentTimeMillis() - lastRequest > IDLE_STOP_MS) {
          stop();
          return;
        }
      }
    }, "setup-server-idle");
    watchdog.setDaemon(true);
    watchdog.start();
    return port;
  }

  /** Secret that every request has to carry. Empty while the server is not running. */
  public String token() {
    return token;
  }

  static String newToken() {
    byte[] b = new byte[16];
    new SecureRandom().nextBytes(b);
    StringBuilder sb = new StringBuilder();
    for (byte x : b) sb.append(String.format(Locale.ROOT, "%02x", x & 0xff));
    return sb.toString();
  }

  /** Host header must be an IPv4 address (with optional port): a web page on another origin cannot get that. */
  static boolean hostAllowed(String host) {
    return host != null && IPV4_HOST.matcher(host.trim()).matches();
  }

  static String queryParam(String query, String name) {
    for (String kv : query.split("&")) {
      int i = kv.indexOf('=');
      if (i > 0 && kv.substring(0, i).equals(name)) return kv.substring(i + 1);
    }
    return "";
  }

  static boolean tokenOk(String expected, String header, String query) {
    if (expected == null || expected.isEmpty()) return false;
    String given = header != null && !header.isEmpty() ? header.trim() : queryParam(query, "t");
    return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), given.getBytes(StandardCharsets.UTF_8));
  }

  public synchronized void stop() {
    if (server != null) {
      try {
        server.close();
      } catch (IOException ignored) {
      }
      server = null;
    }
    token = "";
    if (workers != null) {
      workers.shutdownNow();
      workers = null;
    }
  }

  public int port() {
    return server == null ? -1 : port;
  }

  public static String ip() {
    try {
      // prefer wifi and ethernet over virtual interfaces (VPN, docker, p2p)
      String best = null;
      int bestScore = -1;
      for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
        if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
        String n = ni.getName() == null ? "" : ni.getName().toLowerCase(Locale.ROOT);
        int score = n.startsWith("wlan") ? 3 : n.startsWith("eth") ? 2 : n.startsWith("p2p") || n.startsWith("tun") || n.startsWith("rmnet") ? 0 : 1;
        for (InetAddress a : Collections.list(ni.getInetAddresses())) {
          if (a instanceof Inet4Address && a.isSiteLocalAddress() && score > bestScore) {
            best = a.getHostAddress();
            bestScore = score;
          }
        }
      }
      if (best != null) return best;
      for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
        if (!ni.isUp() || ni.isLoopback()) continue;
        for (InetAddress a : Collections.list(ni.getInetAddresses())) {
          if (a instanceof Inet4Address) return a.getHostAddress();
        }
      }
    } catch (Exception ignored) {
    }
    return "";
  }

  private void serve(Socket c) {
    try (Socket sock = c) {
      sock.setSoTimeout(30000);
      InputStream in = new BufferedInputStream(sock.getInputStream());
      String request = readLine(in);
      if (request == null) return;
      String[] parts = request.split(" ");
      if (parts.length < 2) return;
      String method = parts[0];
      String path = parts[1];
      String query = "";
      int qm = path.indexOf('?');
      if (qm >= 0) {
        query = path.substring(qm + 1);
        path = path.substring(0, qm);
      }
      Map<String, String> headers = new HashMap<>();
      String line;
      while ((line = readLine(in)) != null && !line.isEmpty()) {
        int i = line.indexOf(':');
        if (i > 0) headers.put(line.substring(0, i).trim().toLowerCase(Locale.ROOT), line.substring(i + 1).trim());
      }
      int len = 0;
      try {
        len = Integer.parseInt(headers.containsKey("content-length") ? headers.get("content-length") : "0");
      } catch (NumberFormatException ignored) {
      }
      OutputStream out = sock.getOutputStream();
      if (!hostAllowed(headers.get("host")) || !tokenOk(token, headers.get("x-token"), query)) {
        respond(out, 403, "text/plain", "Forbidden".getBytes(StandardCharsets.UTF_8));
        return;
      }
      lastRequest = System.currentTimeMillis();
      boolean fileUpload = path.equals("/api/playlist-file") && method.equals("POST");
      if (len > (fileUpload ? 80 * 1024 * 1024 : MAX_JSON_BODY)) {
        respond(out, 413, "text/plain", "Too large".getBytes(StandardCharsets.UTF_8));
        return;
      }
      if (method.equals("GET") && path.equals("/")) {
        respond(out, 200, "text/html; charset=utf-8", readAsset("ui/phone.html"));
        return;
      }
      if (path.equals("/api/playlist-file") && method.equals("POST")) {
        // stream the upload to a temp file without loading it as a String
        File tmp = File.createTempFile("upload", ".m3u", ctx.getCacheDir());
        try (FileOutputStream fo = new FileOutputStream(tmp)) {
          byte[] buf = new byte[65536];
          int left = len;
          while (left > 0) {
            int n = in.read(buf, 0, Math.min(buf.length, left));
            if (n < 0) break;
            fo.write(buf, 0, n);
            left -= n;
          }
        }
        headers.put("x-file", tmp.getAbsolutePath());
        JSONObject res = handler.handle(path, "", headers);
        respond(out, 200, "application/json", res.toString().getBytes(StandardCharsets.UTF_8));
        return;
      }
      byte[] body = new byte[len];
      int off = 0;
      while (off < len) {
        int n = in.read(body, off, len - off);
        if (n < 0) break;
        off += n;
      }
      if (path.startsWith("/api/")) {
        JSONObject res;
        try {
          res = handler.handle(path, new String(body, 0, off, StandardCharsets.UTF_8), headers);
        } catch (Exception e) {
          res = new JSONObject();
          res.put("ok", false);
          res.put("error", String.valueOf(e.getMessage()));
        }
        byte[] bytes = res.toString().getBytes(StandardCharsets.UTF_8);
        if (path.startsWith("/api/backup")) {
          respondDownload(out, bytes, "topplayer-backup.json");
        } else {
          respond(out, 200, "application/json", bytes);
        }
        return;
      }
      respond(out, 404, "text/plain", "Not found".getBytes(StandardCharsets.UTF_8));
    } catch (Exception ignored) {
    }
  }

  private byte[] readAsset(String name) throws IOException {
    try (InputStream is = ctx.getAssets().open(name)) {
      ByteArrayOutputStream bo = new ByteArrayOutputStream();
      byte[] b = new byte[16384];
      int n;
      while ((n = is.read(b)) > 0) bo.write(b, 0, n);
      return bo.toByteArray();
    }
  }

  private static String readLine(InputStream in) throws IOException {
    StringBuilder sb = new StringBuilder();
    int ch;
    while ((ch = in.read()) >= 0) {
      if (ch == '\n') break;
      if (ch != '\r') sb.append((char) ch);
      if (sb.length() > 16384) break;
    }
    if (ch < 0 && sb.length() == 0) return null;
    return sb.toString();
  }

  private static void respond(OutputStream out, int code, String type, byte[] body) throws IOException {
    String status = code == 200 ? "OK" : code == 403 ? "Forbidden" : code == 404 ? "Not Found" : code == 413 ? "Payload Too Large" : "Error";
    String head = "HTTP/1.1 " + code + " " + status + "\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length
        + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n";
    out.write(head.getBytes(StandardCharsets.UTF_8));
    out.write(body);
    out.flush();
  }

  private static void respondDownload(OutputStream out, byte[] body, String name) throws IOException {
    String head = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Disposition: attachment; filename=\"" + name
        + "\"\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
    out.write(head.getBytes(StandardCharsets.UTF_8));
    out.write(body);
    out.flush();
  }
}
