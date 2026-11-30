package android.database;

/** Like Android: database errors are unchecked. */
public class SQLException extends RuntimeException {
  public SQLException(String msg) { super(msg); }
  public SQLException(String msg, Throwable cause) { super(msg, cause); }
}
