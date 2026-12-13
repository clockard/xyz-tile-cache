package org.lockard.xyztilecache.elevation;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.lockard.xyztilecache.XyzUtil;
import org.lockard.xyztilecache.model.Layer;

/**
 * Reads heights from one DEM layer at one zoom by position, pulling in neighbour tiles when an
 * interpolation kernel crosses a tile edge (x wraps around the antimeridian, y is clamped). Pixel
 * centres sit at half-pixel offsets, so a point exactly between four centres blends them equally.
 * Keeps the tiles it touched, so it is meant for one request or one mesh.
 */
public final class DemSampler {

  private final DemTileService tiles;
  private final Layer layer;
  private final int z;
  private final Map<Long, Optional<DemGrid>> touched = new HashMap<>();
  private int size = -1;

  public DemSampler(DemTileService tiles, Layer layer, int z) {
    this.tiles = tiles;
    this.layer = layer;
    this.z = z;
  }

  public int zoom() {
    return z;
  }

  /** Tile edge in pixels; known once {@link #covers} has found a tile, else -1. */
  public int tileSize() {
    return size;
  }

  /** Whether the source has the tile holding {@code lat,lng} at this zoom. */
  public boolean covers(double lat, double lng) throws IOException {
    XyzUtil.WorldPixel t = XyzUtil.pixelOf(lat, lng, z, 1);
    return tile(t.tileX(1), t.tileY(1)).isPresent();
  }

  /** Height at {@code lat,lng}; NaN where the source has no data. */
  public double sample(double lat, double lng, Interpolation interpolation) throws IOException {
    XyzUtil.WorldPixel t = XyzUtil.pixelOf(lat, lng, z, 1);
    if (tile(t.tileX(1), t.tileY(1)).isEmpty()) {
      return Double.NaN;
    }
    double fx = t.x() * size - 0.5;
    double fy = t.y() * size - 0.5;
    return switch (interpolation) {
      case NEAREST -> at((long) Math.floor(fx + 0.5), (long) Math.floor(fy + 0.5));
      case BILINEAR -> bilinear(fx, fy);
      case CUBIC -> bicubic(fx, fy);
    };
  }

  private Optional<DemGrid> tile(int tx, int ty) throws IOException {
    long key = ((long) tx << 32) | (ty & 0xffffffffL);
    Optional<DemGrid> grid = touched.get(key);
    if (grid == null) {
      grid = tiles.grid(layer, z, tx, ty);
      if (grid.isPresent() && size < 0) {
        size = grid.get().size();
      } else if (grid.isPresent() && grid.get().size() != size) {
        grid = Optional.empty(); // mixed tile sizes: ignore the odd one out
      }
      touched.put(key, grid);
    }
    return grid;
  }

  private double at(long gx, long gy) throws IOException {
    long world = (long) size << z;
    long x = Math.floorMod(gx, world);
    long y = Math.clamp(gy, 0, world - 1);
    Optional<DemGrid> grid = tile((int) (x / size), (int) (y / size));
    return grid.isEmpty() ? Double.NaN : grid.get().at((int) (x % size), (int) (y % size));
  }

  private double bilinear(double fx, double fy) throws IOException {
    long x0 = (long) Math.floor(fx);
    long y0 = (long) Math.floor(fy);
    double dx = fx - x0;
    double dy = fy - y0;
    double h00 = at(x0, y0);
    double h10 = at(x0 + 1, y0);
    double h01 = at(x0, y0 + 1);
    double h11 = at(x0 + 1, y0 + 1);
    if (Double.isNaN(h00 + h10 + h01 + h11)) {
      // At a NoData edge fall back to the nearest pixel, which may itself be NaN.
      return at((long) Math.floor(fx + 0.5), (long) Math.floor(fy + 0.5));
    }
    double top = h00 + (h10 - h00) * dx;
    double bottom = h01 + (h11 - h01) * dx;
    return top + (bottom - top) * dy;
  }

  private double bicubic(double fx, double fy) throws IOException {
    long x0 = (long) Math.floor(fx);
    long y0 = (long) Math.floor(fy);
    double dx = fx - x0;
    double dy = fy - y0;
    double[] rows = new double[4];
    for (int j = -1; j <= 2; j++) {
      double[] p = new double[4];
      for (int i = -1; i <= 2; i++) {
        p[i + 1] = at(x0 + i, y0 + j);
      }
      rows[j + 1] = catmullRom(p, dx);
    }
    double h = catmullRom(rows, dy);
    return Double.isNaN(h) ? bilinear(fx, fy) : h;
  }

  static double catmullRom(double[] p, double t) {
    double a = -0.5 * p[0] + 1.5 * p[1] - 1.5 * p[2] + 0.5 * p[3];
    double b = p[0] - 2.5 * p[1] + 2 * p[2] - 0.5 * p[3];
    double c = -0.5 * p[0] + 0.5 * p[2];
    double d = p[1];
    return ((a * t + b) * t + c) * t + d;
  }
}
