package com.topplayer.tv;

import java.io.Closeable;
import java.io.IOException;
import java.io.Reader;

/**
 * Reads JSON piece by piece, so a 100 MB list of films never has to fit in memory (org.json builds the whole tree).
 * Only what the Xtream lists need: arrays, objects, scalar values (read as text) and skipping what we do not want.
 * Pure Java.
 */
final class JsonStream implements Closeable {
  private final Reader in;
  private final char[] buf = new char[1 << 16];
  private int pos;
  private int lim;
  private boolean eof;

  JsonStream(Reader in) {
    this.in = in;
  }

  private int read() throws IOException {
    if (pos >= lim) {
      if (eof) return -1;
      lim = in.read(buf, 0, buf.length);
      pos = 0;
      if (lim <= 0) {
        eof = true;
        lim = 0;
        return -1;
      }
    }
    return buf[pos++];
  }

  private int peekRaw() throws IOException {
    int c = read();
    if (c >= 0) pos--;
    return c;
  }

  private int peekNonWs() throws IOException {
    while (true) {
      int c = peekRaw();
      if (c == ' ' || c == '\n' || c == '\r' || c == '\t' || c == 0xFEFF) {
        pos++;
        continue;
      }
      return c;
    }
  }

  private void expect(char want) throws IOException {
    int c = peekNonWs();
    if (c != want) throw new IOException("JSON: expected '" + want + "' but found " + (c < 0 ? "end of data" : "'" + (char) c + "'"));
    pos++;
  }

  void beginArray() throws IOException {
    expect('[');
  }

  void endArray() throws IOException {
    expect(']');
  }

  void beginObject() throws IOException {
    expect('{');
  }

  void endObject() throws IOException {
    expect('}');
  }

  /** Is there another element or member before the closing bracket? Takes care of the commas. */
  boolean hasNext() throws IOException {
    int c = peekNonWs();
    if (c == ',') {
      pos++;
      c = peekNonWs();
    }
    return c != -1 && c != ']' && c != '}';
  }

  String nextName() throws IOException {
    expect('"');
    String name = readStringBody();
    expect(':');
    return name;
  }

  /**
   * The next value as text: strings as they are, numbers and booleans as written, null as null.
   * Objects and arrays are skipped and give null.
   */
  String nextScalar() throws IOException {
    int c = peekNonWs();
    if (c == '"') {
      pos++;
      return readStringBody();
    }
    if (c == '{' || c == '[') {
      skipValue();
      return null;
    }
    if (c < 0) throw new IOException("JSON: unexpected end of data");
    String lit = readLiteral();
    return lit.equals("null") ? null : lit;
  }

  void skipValue() throws IOException {
    int c = peekNonWs();
    if (c == '"') {
      pos++;
      readStringBody();
    } else if (c == '{' || c == '[') {
      int depth = 0;
      while (true) {
        int d = read();
        if (d < 0) throw new IOException("JSON: unexpected end of data");
        if (d == '"') {
          readStringBody();
        } else if (d == '{' || d == '[') {
          depth++;
        } else if (d == '}' || d == ']') {
          if (--depth == 0) return;
        }
      }
    } else {
      if (c < 0) throw new IOException("JSON: unexpected end of data");
      readLiteral();
    }
  }

  /** Reads up to the closing quote (the opening quote is already consumed). */
  private String readStringBody() throws IOException {
    StringBuilder sb = null;
    // fast path: no escapes inside the current buffer
    int start = pos;
    while (pos < lim) {
      char ch = buf[pos];
      if (ch == '"') {
        String s = new String(buf, start, pos - start);
        pos++;
        return sb == null ? s : sb.append(s).toString();
      }
      if (ch == '\\') break;
      pos++;
    }
    if (sb == null) sb = new StringBuilder();
    sb.append(buf, start, pos - start);
    while (true) {
      int c = read();
      if (c < 0) throw new IOException("JSON: unterminated string");
      if (c == '"') return sb.toString();
      if (c != '\\') {
        sb.append((char) c);
        continue;
      }
      int e = read();
      switch (e) {
        case '"': sb.append('"'); break;
        case '\\': sb.append('\\'); break;
        case '/': sb.append('/'); break;
        case 'b': sb.append('\b'); break;
        case 'f': sb.append('\f'); break;
        case 'n': sb.append('\n'); break;
        case 'r': sb.append('\r'); break;
        case 't': sb.append('\t'); break;
        case 'u': {
          int v = 0;
          for (int i = 0; i < 4; i++) {
            int h = read();
            int d = h >= '0' && h <= '9' ? h - '0' : h >= 'a' && h <= 'f' ? h - 'a' + 10 : h >= 'A' && h <= 'F' ? h - 'A' + 10 : -1;
            if (d < 0) throw new IOException("JSON: bad unicode escape");
            v = v * 16 + d;
          }
          sb.append((char) v);
          break;
        }
        default:
          if (e < 0) throw new IOException("JSON: unterminated string");
          sb.append((char) e); // be forgiving
      }
    }
  }

  private String readLiteral() throws IOException {
    StringBuilder sb = new StringBuilder();
    while (true) {
      int c = peekRaw();
      if (c < 0 || c == ',' || c == ']' || c == '}' || c == ' ' || c == '\n' || c == '\r' || c == '\t') break;
      sb.append((char) c);
      pos++;
    }
    if (sb.length() == 0) throw new IOException("JSON: unexpected character");
    return sb.toString();
  }

  @Override
  public void close() throws IOException {
    in.close();
  }
}
