package org.lockard.xyztilecache.elevation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.data.Offset.offset;

import org.junit.jupiter.api.Test;

class QuantizedMeshEncoderTest {

  private static final QuantizedMeshEncoder.Rect RECT =
      new QuantizedMeshEncoder.Rect(10, 45, 10.5, 45.5);

  private static float[] ramp(int size) {
    float[] t = new float[size * size];
    for (int r = 0; r < size; r++) {
      for (int c = 0; c < size; c++) {
        t[r * size + c] = 100 + 3 * c + 7 * r + ((r * 31 + c * 17) % 5);
      }
    }
    return t;
  }

  @Test
  void roundTripsThroughTheCesiumLayout() {
    int size = 17;
    float[] t = ramp(size);
    Martini.Mesh mesh = new Martini(size).mesh(t, 0.5);
    byte[] bytes = QuantizedMeshEncoder.encode(mesh, t, size, RECT, false);
    QuantizedMeshDecoder.Decoded d = QuantizedMeshDecoder.decode(bytes);

    assertThat(d.u()).hasSize(mesh.vertexCount());
    assertThat(d.triangles()).containsExactly(mesh.triangles());
    assertThat(d.normals()).isNull();
    assertThat(d.minHeight()).isLessThanOrEqualTo(100f);
    assertThat(d.maxHeight()).isGreaterThan(200f);
    for (int i = 0; i < mesh.vertexCount(); i++) {
      int gx = mesh.vertices()[2 * i];
      int gy = mesh.vertices()[2 * i + 1];
      assertThat(d.u()[i]).isEqualTo(Math.round(gx / 16.0 * 32767));
      assertThat(d.v()[i]).isEqualTo(Math.round((16 - gy) / 16.0 * 32767));
      double h = d.minHeight() + (d.maxHeight() - d.minHeight()) * d.h()[i] / 32767.0;
      assertThat(h).isCloseTo(t[gy * size + gx], offset(0.01));
    }
    // Every corner is on two edges; edges are sorted along their side.
    assertThat(d.west()).isNotEmpty();
    for (int i : d.west()) assertThat(d.u()[i]).isZero();
    for (int i : d.east()) assertThat(d.u()[i]).isEqualTo(32767);
    for (int i : d.south()) assertThat(d.v()[i]).isZero();
    for (int i : d.north()) assertThat(d.v()[i]).isEqualTo(32767);
    for (int k = 1; k < d.west().length; k++) {
      assertThat(d.v()[d.west()[k]]).isGreaterThan(d.v()[d.west()[k - 1]]);
    }

    // Header: centre and sphere near the tile on the ellipsoid; horizon point outside it.
    double[] expectedCenter =
        QuantizedMeshEncoder.toEcef(45.25, 10.25, (d.minHeight() + d.maxHeight()) / 2.0);
    assertThat(d.center()[0]).isCloseTo(expectedCenter[0], offset(1e-6));
    assertThat(d.sphere()[3]).isBetween(20_000.0, 60_000.0);
    double hx = d.horizon()[0], hy = d.horizon()[1], hz = d.horizon()[2];
    assertThat(Math.sqrt(hx * hx + hy * hy + hz * hz)).isGreaterThan(1.0);
  }

  @Test
  void normalsExtensionHasTwoBytesPerVertexPointingUp() {
    int size = 9;
    float[] flat = new float[size * size];
    Martini.Mesh mesh = new Martini(size).mesh(flat, 1);
    QuantizedMeshDecoder.Decoded d =
        QuantizedMeshDecoder.decode(QuantizedMeshEncoder.encode(mesh, flat, size, RECT, true));
    assertThat(d.normals()).hasSize(2 * mesh.vertexCount());
    // Flat ground: every normal is the ellipsoid's up direction at about 45N 10E.
    double[] up = QuantizedMeshEncoder.toEcef(45.25, 10.25, 1);
    double[] base = QuantizedMeshEncoder.toEcef(45.25, 10.25, 0);
    double[] dir = {up[0] - base[0], up[1] - base[1], up[2] - base[2]};
    int ex = QuantizedMeshEncoder.octComponent(dir, 0);
    int ey = QuantizedMeshEncoder.octComponent(dir, 1);
    assertThat(d.normals()[0] & 0xff).isCloseTo(ex, org.assertj.core.data.Offset.offset(2));
    assertThat(d.normals()[1] & 0xff).isCloseTo(ey, org.assertj.core.data.Offset.offset(2));
  }

  @Test
  void largeMeshesUse32BitIndices() {
    int size = 513;
    float[] t = ramp(size);
    Martini.Mesh mesh = new Martini(size).mesh(t, -1);
    assertThat(mesh.vertexCount()).isGreaterThan(64 * 1024);
    QuantizedMeshDecoder.Decoded d =
        QuantizedMeshDecoder.decode(QuantizedMeshEncoder.encode(mesh, t, size, RECT, false));
    assertThat(java.util.Arrays.equals(d.triangles(), mesh.triangles())).isTrue();
    assertThat(d.west()).hasSize(size);
  }

  @Test
  void flatTileHasZeroHeightRange() {
    int size = 5;
    float[] t = new float[size * size];
    java.util.Arrays.fill(t, 42f);
    QuantizedMeshDecoder.Decoded d =
        QuantizedMeshDecoder.decode(
            QuantizedMeshEncoder.encode(new Martini(size).mesh(t, 1), t, size, RECT, false));
    assertThat(d.minHeight()).isEqualTo(42f);
    assertThat(d.maxHeight()).isEqualTo(42f);
    assertThat(d.h()).containsOnly(0);
  }

  @Test
  void octEncodingOfAxes() {
    assertThat(QuantizedMeshEncoder.octComponent(new double[] {0, 0, 1}, 0)).isEqualTo(128);
    assertThat(QuantizedMeshEncoder.octComponent(new double[] {1, 0, 0}, 0)).isEqualTo(255);
    assertThat(QuantizedMeshEncoder.octComponent(new double[] {0, 0, -1}, 0)).isEqualTo(255);
  }

  @Test
  void horizonPointFallsBackForWholeWorldTiles() {
    double[][] pts = {
      QuantizedMeshEncoder.toEcef(0, 0, 0),
      QuantizedMeshEncoder.toEcef(0, 179, 0),
      QuantizedMeshEncoder.toEcef(80, -90, 0)
    };
    double[] sphere = QuantizedMeshEncoder.boundingSphere(pts);
    double[] p = QuantizedMeshEncoder.horizonOcclusionPoint(sphere, pts);
    assertThat(Math.sqrt(p[0] * p[0] + p[1] * p[1] + p[2] * p[2])).isGreaterThan(1.0);
  }

  @Test
  void flatWorldTileNormalsFollowTheEllipsoid() {
    // Whole-world tile, flat: every normal must be the ellipsoid's up at that vertex, not the
    // tilted normal of the coarse face it sits on (which made seams between tiles).
    int size = 17;
    float[] flat = new float[size * size];
    QuantizedMeshEncoder.Rect world = new QuantizedMeshEncoder.Rect(-180, -85, 180, 85);
    Martini.Mesh mesh = new Martini(size).mesh(flat, 1, 4);
    double[][] normals =
        QuantizedMeshEncoder.gridNormals(mesh.vertices(), mesh.vertexCount(), flat, size, world);
    for (int i = 0; i < mesh.vertexCount(); i++) {
      double lon = -180 + 360.0 * mesh.vertices()[2 * i] / (size - 1);
      double lat = 85 - 170.0 * mesh.vertices()[2 * i + 1] / (size - 1);
      double[] up = {
        Math.cos(Math.toRadians(lat)) * Math.cos(Math.toRadians(lon)),
        Math.cos(Math.toRadians(lat)) * Math.sin(Math.toRadians(lon)),
        Math.sin(Math.toRadians(lat))
      };
      for (int k = 0; k < 3; k++) {
        assertThat(normals[i][k]).isCloseTo(up[k], offset(1e-9));
      }
    }
  }

  @Test
  void slopeTiltsTheNormalDownhill() {
    // At 0N 0E east is +y and up is +x in ECEF. Terrain rising eastward: normal leans west (-y).
    int size = 5;
    float[] ramp = new float[size * size];
    for (int r = 0; r < size; r++) for (int c = 0; c < size; c++) ramp[r * size + c] = c * 100f;
    QuantizedMeshEncoder.Rect rect = new QuantizedMeshEncoder.Rect(-0.01, -0.01, 0.01, 0.01);
    double[][] n = QuantizedMeshEncoder.gridNormals(new int[] {2, 2}, 1, ramp, size, rect);
    assertThat(n[0][0]).isPositive();
    assertThat(n[0][1]).isNegative();
    assertThat(Math.abs(n[0][2])).isLessThan(1e-9);
  }
}
