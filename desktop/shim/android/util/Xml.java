package android.util;

import org.xmlpull.v1.XmlPullParser;

/** Android's own XML pull parser is kXML; the desktop app ships the same one. */
public final class Xml {
  public static XmlPullParser newPullParser() { return new org.kxml2.io.KXmlParser(); }
}
