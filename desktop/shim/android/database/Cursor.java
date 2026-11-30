package android.database;

import java.io.Closeable;

/** A finished query result: rows held in memory, read with a moving position, like Android's cursor. */
public interface Cursor extends Closeable {
  int FIELD_TYPE_NULL = 0;
  int FIELD_TYPE_INTEGER = 1;
  int FIELD_TYPE_FLOAT = 2;
  int FIELD_TYPE_STRING = 3;
  int FIELD_TYPE_BLOB = 4;

  int getCount();
  int getPosition();
  boolean moveToFirst();
  boolean moveToNext();
  boolean moveToPosition(int p);
  boolean isAfterLast();
  int getColumnCount();
  String getColumnName(int i);
  String[] getColumnNames();
  int getColumnIndex(String name);
  int getColumnIndexOrThrow(String name);
  int getType(int i);
  boolean isNull(int i);
  String getString(int i);
  long getLong(int i);
  int getInt(int i);
  double getDouble(int i);
  float getFloat(int i);
  byte[] getBlob(int i);
  @Override void close();
}
