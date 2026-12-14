package org.lockard.xyztilecache.geocoder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Decodes Mapbox Vector Tiles (spec 2.1). MVT is plain protobuf wire format, read here by hand so
 * the geocoder needs no protobuf dependency. Geometry stays in tile coordinates ({@code 0..extent},
 * y down).
 */
public final class MvtReader {

  private MvtReader() {}

  public static final int POINT = 1;
  public static final int LINESTRING = 2;
  public static final int POLYGON = 3;

  public record Layer(String name, int extent, List<Feature> features) {}

  /**
   * @param id the feature id, 0 when absent
   * @param type {@link #POINT}, {@link #LINESTRING} or {@link #POLYGON} (0 = unknown)
   * @param parts points (one point each), lines, or rings (closed); rings in their tile winding
   */
  public record Feature(long id, int type, Map<String, Object> tags, List<int[][]> parts) {}

  public static List<Layer> read(byte[] tile) throws IOException {
    Pbf pbf = new Pbf(tile, 0, tile.length);
    List<Layer> layers = new ArrayList<>();
    while (pbf.hasMore()) {
      int key = pbf.varint32();
      if (key >>> 3 == 3 && (key & 7) == 2) {
        layers.add(layer(pbf.message()));
      } else {
        pbf.skip(key);
      }
    }
    return layers;
  }

  private static Layer layer(Pbf pbf) throws IOException {
    String name = "";
    int extent = 4096;
    List<Pbf> featureMessages = new ArrayList<>();
    List<String> keys = new ArrayList<>();
    List<Object> values = new ArrayList<>();
    while (pbf.hasMore()) {
      int key = pbf.varint32();
      switch (key >>> 3) {
        case 1 -> name = pbf.string();
        case 2 -> featureMessages.add(pbf.message());
        case 3 -> keys.add(pbf.string());
        case 4 -> values.add(value(pbf.message()));
        case 5 -> extent = pbf.varint32();
        default -> pbf.skip(key);
      }
    }
    List<Feature> features = new ArrayList<>(featureMessages.size());
    for (Pbf f : featureMessages) {
      features.add(feature(f, keys, values));
    }
    return new Layer(name, extent <= 0 ? 4096 : extent, features);
  }

  private static Object value(Pbf pbf) throws IOException {
    Object v = null;
    while (pbf.hasMore()) {
      int key = pbf.varint32();
      switch (key >>> 3) {
        case 1 -> v = pbf.string();
        case 2 -> v = Float.intBitsToFloat(pbf.fixed32());
        case 3 -> v = Double.longBitsToDouble(pbf.fixed64());
        case 4 -> v = pbf.varint64();
        case 5 -> v = pbf.varint64();
        case 6 -> {
          long z = pbf.varint64();
          v = (z >>> 1) ^ -(z & 1);
        }
        case 7 -> v = pbf.varint64() != 0;
        default -> pbf.skip(key);
      }
    }
    return v;
  }

  private static Feature feature(Pbf pbf, List<String> keys, List<Object> values)
      throws IOException {
    long id = 0;
    int type = 0;
    int[] tags = new int[0];
    int[] geometry = new int[0];
    while (pbf.hasMore()) {
      int key = pbf.varint32();
      switch (key >>> 3) {
        case 1 -> id = pbf.varint64();
        // Repeated fields: packed or not, and possibly split over several occurrences.
        case 2 -> tags = concat(tags, pbf.packedVarints(key));
        case 3 -> type = pbf.varint32();
        case 4 -> geometry = concat(geometry, pbf.packedVarints(key));
        default -> pbf.skip(key);
      }
    }
    Map<String, Object> props = new LinkedHashMap<>();
    for (int i = 0; i + 1 < tags.length; i += 2) {
      if (tags[i] < keys.size() && tags[i + 1] < values.size()) {
        Object v = values.get(tags[i + 1]);
        if (v != null) props.put(keys.get(tags[i]), v);
      }
    }
    return new Feature(id, type, props, geometry(geometry, type));
  }

  private static int[] concat(int[] a, int[] b) {
    if (a.length == 0) return b;
    int[] out = java.util.Arrays.copyOf(a, a.length + b.length);
    System.arraycopy(b, 0, out, a.length, b.length);
    return out;
  }

  /** Decodes MoveTo/LineTo/ClosePath commands into parts. */
  static List<int[][]> geometry(int[] cmds, int type) {
    List<int[][]> parts = new ArrayList<>();
    List<int[]> current = null;
    int x = 0;
    int y = 0;
    int i = 0;
    while (i < cmds.length) {
      int command = cmds[i] & 0x7;
      int count = cmds[i] >>> 3;
      i++;
      if (command == 1 || command == 2) {
        for (int n = 0; n < count && i + 1 < cmds.length; n++) {
          x += zigzag(cmds[i++]);
          y += zigzag(cmds[i++]);
          if (command == 1) {
            if (current != null && !current.isEmpty()) parts.add(current.toArray(new int[0][]));
            current = new ArrayList<>();
          }
          if (current == null) current = new ArrayList<>();
          current.add(new int[] {x, y});
          if (type == POINT) {
            parts.add(current.toArray(new int[0][]));
            current = null;
          }
        }
      } else if (command == 7) {
        if (current != null && !current.isEmpty()) {
          current.add(current.getFirst().clone());
          parts.add(current.toArray(new int[0][]));
          current = null;
        }
      } else {
        break; // corrupt geometry
      }
    }
    if (current != null && !current.isEmpty()) parts.add(current.toArray(new int[0][]));
    return parts;
  }

  private static int zigzag(int n) {
    return (n >>> 1) ^ -(n & 1);
  }

  /** Signed shoelace area in tile coordinates: positive for an exterior ring (spec 4.3.4.4). */
  static long ringArea(int[][] ring) {
    long a = 0;
    for (int i = 0; i + 1 < ring.length; i++) {
      a += (long) ring[i][0] * ring[i + 1][1] - (long) ring[i + 1][0] * ring[i][1];
    }
    return a;
  }

  /** A protobuf reader over a byte range. */
  private static final class Pbf {
    private final byte[] buf;
    private int pos;
    private final int end;

    Pbf(byte[] buf, int pos, int end) {
      this.buf = buf;
      this.pos = pos;
      this.end = end;
    }

    boolean hasMore() {
      return pos < end;
    }

    long varint64() throws IOException {
      long result = 0;
      for (int shift = 0; shift < 64; shift += 7) {
        if (pos >= end) throw new IOException("Truncated varint in vector tile.");
        byte b = buf[pos++];
        result |= (long) (b & 0x7f) << shift;
        if ((b & 0x80) == 0) return result;
      }
      throw new IOException("Malformed varint in vector tile.");
    }

    int varint32() throws IOException {
      return (int) varint64();
    }

    int fixed32() throws IOException {
      need(4);
      int v =
          (buf[pos] & 0xff)
              | (buf[pos + 1] & 0xff) << 8
              | (buf[pos + 2] & 0xff) << 16
              | (buf[pos + 3] & 0xff) << 24;
      pos += 4;
      return v;
    }

    long fixed64() throws IOException {
      long lo = fixed32() & 0xffffffffL;
      long hi = fixed32() & 0xffffffffL;
      return lo | hi << 32;
    }

    private int length() throws IOException {
      long len = varint64();
      if (len < 0 || len > end - pos) throw new IOException("Truncated field in vector tile.");
      return (int) len;
    }

    private void need(int n) throws IOException {
      if (end - pos < n) throw new IOException("Truncated field in vector tile.");
    }

    Pbf message() throws IOException {
      int len = length();
      Pbf sub = new Pbf(buf, pos, pos + len);
      pos += len;
      return sub;
    }

    String string() throws IOException {
      int len = length();
      String s = new String(buf, pos, len, StandardCharsets.UTF_8);
      pos += len;
      return s;
    }

    /** A packed repeated uint32 field (or a single unpacked value). */
    int[] packedVarints(int key) throws IOException {
      if ((key & 7) != 2) return new int[] {varint32()};
      Pbf sub = message();
      int[] out = new int[16];
      int n = 0;
      while (sub.hasMore()) {
        if (n == out.length) out = java.util.Arrays.copyOf(out, n * 2);
        out[n++] = sub.varint32();
      }
      return java.util.Arrays.copyOf(out, n);
    }

    void skip(int key) throws IOException {
      switch (key & 7) {
        case 0 -> varint64();
        case 1 -> {
          need(8);
          pos += 8;
        }
        case 2 -> pos += length();
        case 5 -> {
          need(4);
          pos += 4;
        }
        default -> throw new IOException("Unsupported protobuf wire type " + (key & 7) + ".");
      }
    }
  }
}
