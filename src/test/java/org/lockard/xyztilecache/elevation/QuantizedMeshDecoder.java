package org.lockard.xyztilecache.elevation;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.zip.GZIPInputStream;

/** Test-side reader for quantized-mesh-1.0, mirroring Cesium's CesiumTerrainProvider parser. */
final class QuantizedMeshDecoder {

  record Decoded(
      double[] center,
      float minHeight,
      float maxHeight,
      double[] sphere,
      double[] horizon,
      int[] u,
      int[] v,
      int[] h,
      int[] triangles,
      int[] west,
      int[] south,
      int[] east,
      int[] north,
      byte[] normals) {}

  static byte[] gunzip(byte[] gz) throws IOException {
    try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(gz))) {
      return in.readAllBytes();
    }
  }

  static Decoded decode(byte[] data) {
    ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
    double[] center = {b.getDouble(), b.getDouble(), b.getDouble()};
    float min = b.getFloat();
    float max = b.getFloat();
    double[] sphere = {b.getDouble(), b.getDouble(), b.getDouble(), b.getDouble()};
    double[] horizon = {b.getDouble(), b.getDouble(), b.getDouble()};
    int n = b.getInt();
    int[] u = zigZag(b, n);
    int[] v = zigZag(b, n);
    int[] h = zigZag(b, n);
    boolean wide = n > 64 * 1024;
    int bytes = wide ? 4 : 2;
    if (b.position() % bytes != 0) b.position(b.position() + bytes - b.position() % bytes);
    int triCount = b.getInt();
    int[] tris = new int[triCount * 3];
    int highest = 0;
    for (int i = 0; i < tris.length; i++) {
      int code = wide ? b.getInt() : Short.toUnsignedInt(b.getShort());
      tris[i] = highest - code;
      if (code == 0) highest++;
    }
    int[] west = edge(b, wide);
    int[] south = edge(b, wide);
    int[] east = edge(b, wide);
    int[] north = edge(b, wide);
    byte[] normals = null;
    while (b.remaining() > 0) {
      int id = b.get();
      int len = b.getInt();
      byte[] ext = new byte[len];
      b.get(ext);
      if (id == 1) normals = ext;
    }
    return new Decoded(
        center, min, max, sphere, horizon, u, v, h, tris, west, south, east, north, normals);
  }

  private static int[] zigZag(ByteBuffer b, int n) {
    int[] out = new int[n];
    int value = 0;
    for (int i = 0; i < n; i++) {
      int zz = Short.toUnsignedInt(b.getShort());
      value += (zz >> 1) ^ -(zz & 1);
      out[i] = value;
    }
    return out;
  }

  private static int[] edge(ByteBuffer b, boolean wide) {
    int count = b.getInt();
    int[] out = new int[count];
    for (int i = 0; i < count; i++) out[i] = wide ? b.getInt() : Short.toUnsignedInt(b.getShort());
    return out;
  }
}
