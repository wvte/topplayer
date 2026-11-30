package android.content;

import java.io.File;

/**
 * The little of Android's Context that the TV code uses, for the desktop app: where files and the cache live, and
 * the settings store. The desktop host sets the folders once at start (see Context.init).
 */
public class Context {
  public static final int MODE_PRIVATE = 0;
  public static final String INPUT_METHOD_SERVICE = "input_method";

  private static File dataDir = new File(System.getProperty("user.home"), ".topplayer");
  private static File cacheDir = new File(dataDir, "cache");

  public static void init(File data, File cache) {
    dataDir = data;
    cacheDir = cache;
    dataDir.mkdirs();
    cacheDir.mkdirs();
  }

  public Context getApplicationContext() { return this; }
  public File getFilesDir() { File f = new File(dataDir, "files"); f.mkdirs(); return f; }
  public File getCacheDir() { cacheDir.mkdirs(); return cacheDir; }
  public File getDatabasePath(String name) { return new File(dataDir, name); }
  public String getPackageName() { return "com.topplayer.desktop"; }

  public SharedPreferences getSharedPreferences(String name, int mode) {
    return SharedPreferences.open(new File(dataDir, name + ".json"));
  }

  public Object getSystemService(String name) {
    return new android.view.inputmethod.InputMethodManager();
  }

  public void startActivity(Intent i) {}

  private static File assetsDir = new File(".");
  public static void setAssets(File dir) { assetsDir = dir; }
  public android.content.res.AssetManager getAssets() { return new android.content.res.AssetManager(assetsDir); }
}
