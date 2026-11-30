package android.content;

import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;

/** Android's small key-value settings store, kept as one JSON file (written safely: new file, then swapped in). */
public final class SharedPreferences {
  private static final Map<String, SharedPreferences> open = new HashMap<>();
  private final File file;
  private final JSONObject data;

  private SharedPreferences(File file) {
    this.file = file;
    JSONObject d = new JSONObject();
    try {
      if (file.exists()) d = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
    } catch (Exception ignored) {
      // a damaged file starts empty
    }
    data = d;
  }

  static synchronized SharedPreferences open(File f) {
    return open.computeIfAbsent(f.getAbsolutePath(), k -> new SharedPreferences(f));
  }

  public synchronized String getString(String k, String def) { return data.has(k) ? data.optString(k, def) : def; }
  public synchronized long getLong(String k, long def) { return data.optLong(k, def); }
  public synchronized int getInt(String k, int def) { return data.optInt(k, def); }
  public synchronized boolean getBoolean(String k, boolean def) { return data.optBoolean(k, def); }
  public synchronized boolean contains(String k) { return data.has(k); }

  public Editor edit() { return new Editor(); }

  private synchronized void save() {
    try {
      file.getParentFile().mkdirs();
      File tmp = new File(file.getPath() + ".tmp");
      Files.write(tmp.toPath(), data.toString().getBytes(StandardCharsets.UTF_8));
      Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (Exception e) {
      try {
        Files.write(file.toPath(), data.toString().getBytes(StandardCharsets.UTF_8));
      } catch (Exception ignored) {
      }
    }
  }

  public final class Editor {
    private final Map<String, Object> changes = new HashMap<>();
    private boolean clear;

    public Editor putString(String k, String v) { changes.put(k, v); return this; }
    public Editor putLong(String k, long v) { changes.put(k, v); return this; }
    public Editor putInt(String k, int v) { changes.put(k, v); return this; }
    public Editor putBoolean(String k, boolean v) { changes.put(k, v); return this; }
    public Editor remove(String k) { changes.put(k, null); return this; }
    public Editor clear() { clear = true; return this; }

    public boolean commit() {
      synchronized (SharedPreferences.this) {
        if (clear) for (String k : JSONObject.getNames(data) == null ? new String[0] : JSONObject.getNames(data)) data.remove(k);
        for (Map.Entry<String, Object> e : changes.entrySet()) {
          if (e.getValue() == null) data.remove(e.getKey());
          else data.put(e.getKey(), e.getValue());
        }
        save();
      }
      return true;
    }

    public void apply() { commit(); }
  }
}
