package org.lockard.xyztilecache.elevation;

import java.io.IOException;

/** Builds synthetic terrain-RGB tiles for tests. */
public final class DemTestTiles {
  private DemTestTiles() {}

  /** Functional height field over pixel column/row. */
  @FunctionalInterface
  public interface HeightFn {
    double at(int col, int row);
  }

  public static byte[] png(int size, DemEncoding encoding, HeightFn fn) throws IOException {
    float[] h = new float[size * size];
    for (int r = 0; r < size; r++) {
      for (int c = 0; c < size; c++) {
        h[r * size + c] = (float) fn.at(c, r);
      }
    }
    return DemTileDecoder.encodePng(new DemGrid(size, h), encoding);
  }

  public static byte[] flat(int size, DemEncoding encoding, double height) throws IOException {
    return png(size, encoding, (c, r) -> height);
  }
}
