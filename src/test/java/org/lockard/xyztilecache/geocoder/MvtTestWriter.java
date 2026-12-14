package org.lockard.xyztilecache.geocoder;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Encodes small Mapbox Vector Tiles for tests (the inverse of {@link MvtReader}). */
final class MvtTestWriter {

  static final int EXTENT = 4096;

  /** A feature; {@code parts} are point lists in tile coordinates (rings without closing point). */
  record Feature(long id, int type, Map<String, Object> props, List<int[][]> parts) {}

  private final Map<String, List<Feature>> layers = new LinkedHashMap<>();

  MvtTestWriter add(String layer, Feature f) {
    layers.computeIfAbsent(layer, k -> new ArrayList<>()).add(f);
    return this;
  }

  byte[] bytes() {
    ByteArrayOutputStream tile = new ByteArrayOutputStream();
    layers.forEach((name, features) -> field(tile, 3, layer(name, features)));
    return tile.toByteArray();
  }

  private static byte[] layer(String name, List<Feature> features) {
    List<String> keys = new ArrayList<>();
    List<Object> values = new ArrayList<>();
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    varintField(out, 15, 2);
    field(out, 1, name.getBytes(StandardCharsets.UTF_8));
    for (Feature f : features) {
      ByteArrayOutputStream fb = new ByteArrayOutputStream();
      if (f.id() != 0) varintField(fb, 1, f.id());
      List<Integer> tags = new ArrayList<>();
      f.props()
          .forEach(
              (k, v) -> {
                if (!keys.contains(k)) keys.add(k);
                if (!values.contains(v)) values.add(v);
                tags.add(keys.indexOf(k));
                tags.add(values.indexOf(v));
              });
      field(fb, 2, packed(tags));
      varintField(fb, 3, f.type());
      field(fb, 4, packed(geometry(f)));
      field(out, 2, fb.toByteArray());
    }
    for (String k : keys) field(out, 3, k.getBytes(StandardCharsets.UTF_8));
    for (Object v : values) {
      ByteArrayOutputStream vb = new ByteArrayOutputStream();
      if (v instanceof String s) {
        field(vb, 1, s.getBytes(StandardCharsets.UTF_8));
      } else if (v instanceof Number n) {
        varintField(vb, 4, n.longValue());
      } else if (v instanceof Boolean b) {
        varintField(vb, 7, b ? 1 : 0);
      }
      field(out, 4, vb.toByteArray());
    }
    varintField(out, 5, EXTENT);
    return out.toByteArray();
  }

  private static List<Integer> geometry(Feature f) {
    List<Integer> cmds = new ArrayList<>();
    int cx = 0;
    int cy = 0;
    if (f.type() == MvtReader.POINT) {
      cmds.add(command(1, f.parts().size()));
      for (int[][] part : f.parts()) {
        cmds.add(zigzag(part[0][0] - cx));
        cmds.add(zigzag(part[0][1] - cy));
        cx = part[0][0];
        cy = part[0][1];
      }
      return cmds;
    }
    for (int[][] part : f.parts()) {
      cmds.add(command(1, 1));
      cmds.add(zigzag(part[0][0] - cx));
      cmds.add(zigzag(part[0][1] - cy));
      cx = part[0][0];
      cy = part[0][1];
      cmds.add(command(2, part.length - 1));
      for (int i = 1; i < part.length; i++) {
        cmds.add(zigzag(part[i][0] - cx));
        cmds.add(zigzag(part[i][1] - cy));
        cx = part[i][0];
        cy = part[i][1];
      }
      if (f.type() == MvtReader.POLYGON) cmds.add(command(7, 1));
    }
    return cmds;
  }

  private static int command(int id, int count) {
    return (id & 7) | (count << 3);
  }

  private static int zigzag(int n) {
    return (n << 1) ^ (n >> 31);
  }

  private static byte[] packed(List<Integer> values) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (int v : values) varint(out, v & 0xffffffffL);
    return out.toByteArray();
  }

  private static void field(ByteArrayOutputStream out, int number, byte[] bytes) {
    varint(out, (long) number << 3 | 2);
    varint(out, bytes.length);
    out.writeBytes(bytes);
  }

  private static void varintField(ByteArrayOutputStream out, int number, long value) {
    varint(out, (long) number << 3);
    varint(out, value);
  }

  private static void varint(ByteArrayOutputStream out, long v) {
    while ((v & ~0x7fL) != 0) {
      out.write((int) ((v & 0x7f) | 0x80));
      v >>>= 7;
    }
    out.write((int) v);
  }

  /** Tile pixel of {@code lon,lat} in tile {@code z/x/y}. */
  static int[] pixel(double lon, double lat, int z, int x, int y) {
    double n = 1 << z;
    double wx = (lon + 180) / 360 * n;
    double latRad = Math.toRadians(lat);
    double wy = (1 - Math.log(Math.tan(latRad) + 1 / Math.cos(latRad)) / Math.PI) / 2 * n;
    return new int[] {(int) Math.round((wx - x) * EXTENT), (int) Math.round((wy - y) * EXTENT)};
  }
}
