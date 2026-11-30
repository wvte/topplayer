package android.database.sqlite;

import android.database.Cursor;

import java.nio.charset.StandardCharsets;
import java.util.List;

/** Cursor over rows copied out of a JDBC result. Values keep SQLite's own types (Long, Double, String, byte[]). */
final class RowCursor implements Cursor {
  private final String[] cols;
  private final List<Object[]> rows;
  private int pos = -1;

  RowCursor(String[] cols, List<Object[]> rows) {
    this.cols = cols;
    this.rows = rows;
  }

  private Object v(int i) {
    if (pos < 0 || pos >= rows.size()) throw new IllegalStateException("Cursor is not on a row");
    return rows.get(pos)[i];
  }

  @Override public int getCount() { return rows.size(); }
  @Override public int getPosition() { return pos; }
  @Override public boolean moveToFirst() { pos = 0; return !rows.isEmpty(); }
  @Override public boolean moveToNext() { if (pos < rows.size()) pos++; return pos < rows.size(); }
  @Override public boolean moveToPosition(int p) { pos = Math.max(-1, Math.min(p, rows.size())); return pos >= 0 && pos < rows.size(); }
  @Override public boolean isAfterLast() { return pos >= rows.size(); }
  @Override public int getColumnCount() { return cols.length; }
  @Override public String getColumnName(int i) { return cols[i]; }
  @Override public String[] getColumnNames() { return cols.clone(); }

  @Override public int getColumnIndex(String name) {
    for (int i = 0; i < cols.length; i++) if (cols[i].equalsIgnoreCase(name)) return i;
    return -1;
  }

  @Override public int getColumnIndexOrThrow(String name) {
    int i = getColumnIndex(name);
    if (i < 0) throw new IllegalArgumentException("column '" + name + "' does not exist");
    return i;
  }

  @Override public int getType(int i) {
    Object o = v(i);
    if (o == null) return FIELD_TYPE_NULL;
    if (o instanceof Long || o instanceof Integer || o instanceof Short || o instanceof Byte || o instanceof Boolean) return FIELD_TYPE_INTEGER;
    if (o instanceof Double || o instanceof Float) return FIELD_TYPE_FLOAT;
    if (o instanceof byte[]) return FIELD_TYPE_BLOB;
    return FIELD_TYPE_STRING;
  }

  @Override public boolean isNull(int i) { return v(i) == null; }

  @Override public String getString(int i) {
    Object o = v(i);
    if (o == null) return null;
    if (o instanceof byte[]) return new String((byte[]) o, StandardCharsets.UTF_8);
    if (o instanceof Double) {
      double d = (Double) o;
      // SQLite prints a whole REAL as "3.0"
      return String.valueOf(d);
    }
    return o.toString();
  }

  @Override public long getLong(int i) {
    Object o = v(i);
    if (o == null) return 0;
    if (o instanceof Number) return ((Number) o).longValue();
    if (o instanceof Boolean) return (Boolean) o ? 1 : 0;
    try {
      String s = o.toString().trim();
      // like SQLite: the leading number of a text, else 0
      int end = 0;
      while (end < s.length() && (Character.isDigit(s.charAt(end)) || (end == 0 && (s.charAt(end) == '-' || s.charAt(end) == '+')))) end++;
      return end == 0 ? 0 : Long.parseLong(s.substring(0, end));
    } catch (Exception e) {
      return 0;
    }
  }

  @Override public int getInt(int i) { return (int) getLong(i); }

  @Override public double getDouble(int i) {
    Object o = v(i);
    if (o == null) return 0;
    if (o instanceof Number) return ((Number) o).doubleValue();
    try { return Double.parseDouble(o.toString().trim()); } catch (Exception e) { return 0; }
  }

  @Override public float getFloat(int i) { return (float) getDouble(i); }

  @Override public byte[] getBlob(int i) {
    Object o = v(i);
    if (o == null) return null;
    if (o instanceof byte[]) return (byte[]) o;
    return o.toString().getBytes(StandardCharsets.UTF_8);
  }

  @Override public void close() {}
}
