package android.content.res;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

/** Files that ship with the app (the TV serves its phone pages from here; the desktop app has none of those). */
public final class AssetManager {
  private final File root;
  public AssetManager(File root) { this.root = root; }
  public InputStream open(String name) throws IOException {
    File f = new File(root, name);
    if (!f.getCanonicalPath().startsWith(root.getCanonicalPath())) throw new IOException("outside assets");
    return new FileInputStream(f);
  }
}
