package com.topplayer.tv;

/**
 * Remembers which keys were already used, in about 16 bytes per key instead of the whole text.
 * A HashSet of 700k key strings needed 73 MB on a computer (more on Android), which made the garbage collector crawl
 * on a TV box during a big import. Keys are stored as 64 bit hashes; a clash (about 1 in 10^8 for a million keys)
 * only makes a key look used, so it gets a harmless suffix.
 */
final class KeySet {
  private long[] table = new long[1 << 16]; // 0 = empty slot
  private int size;

  /** @return true when the key was new */
  boolean add(String key) {
    long h = hash(key);
    int mask = table.length - 1;
    int i = (int) (h ^ (h >>> 32)) & mask;
    while (table[i] != 0) {
      if (table[i] == h) return false;
      i = (i + 1) & mask;
    }
    table[i] = h;
    if (++size * 2 > table.length) grow();
    return true;
  }

  int size() {
    return size;
  }

  private void grow() {
    long[] old = table;
    table = new long[old.length * 2];
    int mask = table.length - 1;
    for (long h : old) {
      if (h == 0) continue;
      int i = (int) (h ^ (h >>> 32)) & mask;
      while (table[i] != 0) i = (i + 1) & mask;
      table[i] = h;
    }
  }

  static long hash(String s) {
    long h = 0xcbf29ce484222325L; // FNV-1a over the characters, then a final mix
    for (int i = 0; i < s.length(); i++) {
      h ^= s.charAt(i);
      h *= 0x100000001b3L;
    }
    h ^= h >>> 33;
    h *= 0xff51afd7ed558ccdL;
    h ^= h >>> 33;
    return h == 0 ? 1 : h;
  }
}
