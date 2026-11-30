package android.os;

/** What the app reports about the device: the computer's system and model. */
public final class Build {
  public static final String MANUFACTURER = System.getProperty("os.name", "Desktop");
  public static final String MODEL = System.getProperty("os.version", "") + " " + System.getProperty("os.arch", "");

  public static final class VERSION {
    public static final int SDK_INT = 0;
  }
}
