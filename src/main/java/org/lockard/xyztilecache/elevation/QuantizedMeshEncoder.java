package org.lockard.xyztilecache.elevation;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Writes Cesium quantized-mesh-1.0 terrain tiles (https://github.com/CesiumGS/quantized-mesh):
 * header, zig-zag delta encoded u/v/height, high water mark encoded triangle indices, edge vertex
 * lists and optionally the oct-encoded vertex normals extension. All values are little-endian.
 *
 * <p>Cesium places vertex {@code (u, v)} at {@code lerp(west, east, u)}, {@code lerp(south, north,
 * v)} of the tile's rectangle, linearly in longitude and latitude, whatever its tiling scheme; the
 * height grid handed in must be sampled the same way.
 */
public final class QuantizedMeshEncoder {

  /** WGS84 semi-axes, as Cesium's default ellipsoid. */
  static final double A = 6378137.0;

  static final double B = 6356752.3142451793;
  private static final double E2 = 1 - (B * B) / (A * A);
  private static final int MAX_SHORT = 32767;
  private static final byte EXTENSION_OCT_NORMALS = 1;

  private QuantizedMeshEncoder() {}

  /** Tile rectangle in degrees. */
  public record Rect(double west, double south, double east, double north) {}

  /**
   * Encodes a Martini mesh over a square height grid.
   *
   * @param mesh triangles over grid coordinates (x east, y south, row 0 north)
   * @param heights the grid, row-major, {@code gridSize^2} metres; no NaN
   * @param gridSize samples per side
   * @param rect the tile's extent; grid row 0 is its north edge, column 0 its west edge
   * @param normals whether to append the {@code octvertexnormals} extension
   */
  public static byte[] encode(
      Martini.Mesh mesh, float[] heights, int gridSize, Rect rect, boolean normals) {
    int n = mesh.vertexCount();
    int max = gridSize - 1;
    int[] vs = mesh.vertices();

    float minH = Float.POSITIVE_INFINITY;
    float maxH = Float.NEGATIVE_INFINITY;
    for (int i = 0; i < n; i++) {
      float h = heights[vs[2 * i + 1] * gridSize + vs[2 * i]];
      minH = Math.min(minH, h);
      maxH = Math.max(maxH, h);
    }
    double range = maxH - minH;

    int[] u = new int[n];
    int[] v = new int[n];
    int[] hq = new int[n];
    double[][] ecef = new double[n][];
    for (int i = 0; i < n; i++) {
      int gx = vs[2 * i];
      int gy = vs[2 * i + 1];
      u[i] = (int) Math.round((double) gx / max * MAX_SHORT);
      v[i] = (int) Math.round((double) (max - gy) / max * MAX_SHORT);
      float h = heights[gy * gridSize + gx];
      hq[i] = range > 0 ? (int) Math.round((h - minH) / range * MAX_SHORT) : 0;
      double lon = rect.west() + (rect.east() - rect.west()) * u[i] / MAX_SHORT;
      double lat = rect.south() + (rect.north() - rect.south()) * v[i] / MAX_SHORT;
      double hh = minH + range * hq[i] / MAX_SHORT;
      ecef[i] = toEcef(lat, lon, hh);
    }

    double[] center =
        toEcef(
            (rect.south() + rect.north()) / 2,
            (rect.west() + rect.east()) / 2,
            (minH + maxH) / 2.0);
    double[] sphere = boundingSphere(ecef);
    double[] horizon = horizonOcclusionPoint(sphere, ecef);

    boolean wide = n > 64 * 1024;
    int indexBytes = wide ? 4 : 2;
    int[] tris = mesh.triangles();

    int west = 0;
    int south = 0;
    int east = 0;
    int north = 0;
    for (int i = 0; i < n; i++) {
      if (vs[2 * i] == 0) west++;
      if (vs[2 * i] == max) east++;
      if (vs[2 * i + 1] == 0) north++;
      if (vs[2 * i + 1] == max) south++;
    }

    int headerAndVertices = 88 + 4 + n * 6;
    int padding = (indexBytes - headerAndVertices % indexBytes) % indexBytes;
    int size =
        headerAndVertices
            + padding
            + 4
            + tris.length * indexBytes
            + 16
            + (west + south + east + north) * indexBytes
            + (normals ? 1 + 4 + 2 * n : 0);
    ByteBuffer out = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);

    // Header.
    out.putDouble(center[0]).putDouble(center[1]).putDouble(center[2]);
    out.putFloat(minH).putFloat(maxH);
    out.putDouble(sphere[0]).putDouble(sphere[1]).putDouble(sphere[2]).putDouble(sphere[3]);
    out.putDouble(horizon[0]).putDouble(horizon[1]).putDouble(horizon[2]);

    // Vertex data.
    out.putInt(n);
    putZigZagDeltas(out, u);
    putZigZagDeltas(out, v);
    putZigZagDeltas(out, hq);
    for (int i = 0; i < padding; i++) out.put((byte) 0);

    // Triangle indices, high water mark encoded.
    out.putInt(tris.length / 3);
    int highest = 0;
    for (int index : tris) {
      int code = highest - index;
      putIndex(out, code, wide);
      if (code == 0) highest++;
    }

    // Edge vertices: west (south to north), south (west to east), east, north.
    putEdge(out, vs, n, wide, west, i -> vs[2 * i] == 0, i -> v[i]);
    putEdge(out, vs, n, wide, south, i -> vs[2 * i + 1] == max, i -> u[i]);
    putEdge(out, vs, n, wide, east, i -> vs[2 * i] == max, i -> v[i]);
    putEdge(out, vs, n, wide, north, i -> vs[2 * i + 1] == 0, i -> u[i]);

    if (normals) {
      out.put(EXTENSION_OCT_NORMALS).putInt(2 * n);
      for (double[] nrm : gridNormals(vs, n, heights, gridSize, rect)) {
        out.put((byte) octComponent(nrm, 0)).put((byte) octComponent(nrm, 1));
      }
    }
    return out.array();
  }

  private static void putZigZagDeltas(ByteBuffer out, int[] values) {
    int prev = 0;
    for (int value : values) {
      int delta = value - prev;
      out.putShort((short) ((delta << 1) ^ (delta >> 31)));
      prev = value;
    }
  }

  private static void putIndex(ByteBuffer out, int index, boolean wide) {
    if (wide) {
      out.putInt(index);
    } else {
      out.putShort((short) index);
    }
  }

  private static void putEdge(
      ByteBuffer out,
      int[] vs,
      int n,
      boolean wide,
      int count,
      java.util.function.IntPredicate onEdge,
      java.util.function.IntUnaryOperator order) {
    out.putInt(count);
    java.util.stream.IntStream.range(0, n)
        .filter(onEdge)
        .boxed()
        .sorted(java.util.Comparator.comparingInt(order::applyAsInt))
        .forEach(i -> putIndex(out, i, wide));
  }

  /** WGS84 geodetic (degrees, metres) to Earth-centred, Earth-fixed metres. */
  static double[] toEcef(double latDeg, double lonDeg, double h) {
    double lat = Math.toRadians(latDeg);
    double lon = Math.toRadians(lonDeg);
    double sinLat = Math.sin(lat);
    double cosLat = Math.cos(lat);
    double nr = A / Math.sqrt(1 - E2 * sinLat * sinLat);
    return new double[] {
      (nr + h) * cosLat * Math.cos(lon),
      (nr + h) * cosLat * Math.sin(lon),
      (nr * (1 - E2) + h) * sinLat
    };
  }

  /** Centre of the points' bounding box and the farthest point's distance from it. */
  static double[] boundingSphere(double[][] pts) {
    double[] lo = {Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE};
    double[] hi = {-Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE};
    for (double[] p : pts) {
      for (int k = 0; k < 3; k++) {
        lo[k] = Math.min(lo[k], p[k]);
        hi[k] = Math.max(hi[k], p[k]);
      }
    }
    double cx = (lo[0] + hi[0]) / 2;
    double cy = (lo[1] + hi[1]) / 2;
    double cz = (lo[2] + hi[2]) / 2;
    double r = 0;
    for (double[] p : pts) {
      r = Math.max(r, Math.sqrt(sq(p[0] - cx) + sq(p[1] - cy) + sq(p[2] - cz)));
    }
    return new double[] {cx, cy, cz, r};
  }

  /**
   * Cesium's {@code EllipsoidalOccluder.computeHorizonCullingPointFromVertices}: a point in
   * ellipsoid-scaled space, along the direction of the bounding sphere centre, that is below the
   * horizon only when every vertex is. Falls back to a far point (never culled) for tiles too big
   * for one, such as zoom 0.
   */
  static double[] horizonOcclusionPoint(double[] sphere, double[][] pts) {
    double[] dir = normalize(scaled(sphere[0], sphere[1], sphere[2]));
    double magnitude = 0;
    for (double[] p : pts) {
      double[] s = scaled(p[0], p[1], p[2]);
      double magSq = dot(s, s);
      double mag = Math.sqrt(magSq);
      double[] d = {s[0] / mag, s[1] / mag, s[2] / mag};
      magSq = Math.max(1.0, magSq);
      mag = Math.max(1.0, mag);
      double cosAlpha = dot(d, dir);
      double[] c = cross(d, dir);
      double sinAlpha = Math.sqrt(dot(c, c));
      double cosBeta = 1.0 / mag;
      double sinBeta = Math.sqrt(magSq - 1.0) * cosBeta;
      double m = 1.0 / (cosAlpha * cosBeta - sinAlpha * sinBeta);
      if (!(m > 0) || Double.isInfinite(m)) {
        magnitude = Double.NaN;
        break;
      }
      magnitude = Math.max(magnitude, m);
    }
    if (Double.isNaN(magnitude) || magnitude <= 0) {
      magnitude = 1e3;
    }
    return new double[] {dir[0] * magnitude, dir[1] * magnitude, dir[2] * magnitude};
  }

  /**
   * Per-vertex normals from the height grid rather than the mesh: the ellipsoid's up direction at
   * the vertex, tilted by the terrain slope measured across neighbouring grid samples. Normals from
   * the mesh's own faces would follow its coarse triangles (at low zoom a triangle spans tens of
   * degrees), so neighbouring tiles would disagree at their shared edge and the lighting would show
   * seams. Edge samples use one-sided differences.
   */
  static double[][] gridNormals(int[] vs, int n, float[] heights, int gridSize, Rect rect) {
    int max = gridSize - 1;
    double dLon = Math.toRadians(rect.east() - rect.west()) / max;
    double dLat = Math.toRadians(rect.north() - rect.south()) / max;
    double[][] out = new double[n][];
    for (int i = 0; i < n; i++) {
      int gx = vs[2 * i];
      int gy = vs[2 * i + 1];
      double lon = Math.toRadians(rect.west()) + gx * dLon;
      double lat = Math.toRadians(rect.north()) - gy * dLat; // row 0 is the north edge
      int x0 = Math.max(0, gx - 1);
      int x1 = Math.min(max, gx + 1);
      int y0 = Math.max(0, gy - 1);
      int y1 = Math.min(max, gy + 1);
      // Metres per grid cell eastward and northward at this latitude.
      double eastSpan = A * Math.max(1e-6, Math.cos(lat)) * dLon * (x1 - x0);
      double northSpan = A * dLat * (y1 - y0);
      double dhdE = (heights[gy * gridSize + x1] - heights[gy * gridSize + x0]) / eastSpan;
      // y grows southward, so north slope is h(y0) - h(y1).
      double dhdN = (heights[y0 * gridSize + gx] - heights[y1 * gridSize + gx]) / northSpan;
      double sinLat = Math.sin(lat);
      double cosLat = Math.cos(lat);
      double sinLon = Math.sin(lon);
      double cosLon = Math.cos(lon);
      double[] east = {-sinLon, cosLon, 0};
      double[] north = {-sinLat * cosLon, -sinLat * sinLon, cosLat};
      double[] up = {cosLat * cosLon, cosLat * sinLon, sinLat};
      double[] nrm = new double[3];
      for (int k = 0; k < 3; k++) {
        nrm[k] = up[k] - dhdE * east[k] - dhdN * north[k];
      }
      out[i] = normalize(nrm);
    }
    return out;
  }

  /** One byte of Cesium's {@code octEncodeInRange(normal, 255)}. */
  static int octComponent(double[] nrm, int component) {
    double l1 = Math.abs(nrm[0]) + Math.abs(nrm[1]) + Math.abs(nrm[2]);
    double x = nrm[0] / l1;
    double y = nrm[1] / l1;
    if (nrm[2] < 0) {
      double ox = (1 - Math.abs(y)) * signNotZero(x);
      double oy = (1 - Math.abs(x)) * signNotZero(y);
      x = ox;
      y = oy;
    }
    double value = component == 0 ? x : y;
    return (int) Math.round((Math.clamp(value, -1.0, 1.0) * 0.5 + 0.5) * 255);
  }

  private static double signNotZero(double v) {
    return v < 0 ? -1 : 1;
  }

  private static double[] scaled(double x, double y, double z) {
    return new double[] {x / A, y / A, z / B};
  }

  private static double[] normalize(double[] v) {
    double len = Math.sqrt(dot(v, v));
    return new double[] {v[0] / len, v[1] / len, v[2] / len};
  }

  private static double dot(double[] a, double[] b) {
    return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
  }

  private static double[] cross(double[] a, double[] b) {
    return new double[] {
      a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]
    };
  }

  private static double sq(double v) {
    return v * v;
  }
}
