package org.lockard.xyztilecache.elevation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class MartiniTest {

  @Test
  void flatGridIsTwoTriangles() {
    Martini m = new Martini(257);
    Martini.Mesh mesh = m.mesh(new float[257 * 257], 0.1);
    assertThat(mesh.vertexCount()).isEqualTo(4);
    assertThat(mesh.triangleCount()).isEqualTo(2);
    assertCounterClockwiseNorthUp(mesh, 256);
    assertFirstUseOrder(mesh);
  }

  @Test
  void spikeIsKeptWithinError() {
    int size = 17;
    float[] t = new float[size * size];
    t[5 * size + 9] = 100;
    Martini.Mesh coarse = new Martini(size).mesh(t, 200);
    Martini.Mesh fine = new Martini(size).mesh(t, 1);
    assertThat(coarse.vertexCount()).isEqualTo(4);
    assertThat(fine.vertexCount()).isGreaterThan(4);
    boolean hasSpike = false;
    for (int i = 0; i < fine.vertexCount(); i++) {
      if (fine.vertices()[2 * i] == 9 && fine.vertices()[2 * i + 1] == 5) hasSpike = true;
    }
    assertThat(hasSpike).isTrue();
    assertCounterClockwiseNorthUp(fine, size - 1);
    assertFirstUseOrder(fine);
  }

  @Test
  void zeroErrorKeepsEveryNonFlatSample() {
    int size = 5;
    float[] t = new float[size * size];
    for (int i = 0; i < t.length; i++) t[i] = (i * 37) % 11;
    Martini.Mesh mesh = new Martini(size).mesh(t, -1);
    assertThat(mesh.vertexCount()).isEqualTo(size * size);
    assertThat(mesh.triangleCount()).isEqualTo(2 * (size - 1) * (size - 1));
  }

  @Test
  void rejectsBadSizes() {
    assertThatThrownBy(() -> new Martini(256)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new Martini(5).mesh(new float[3], 0))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(new Martini(5).gridSize()).isEqualTo(5);
  }

  static void assertCounterClockwiseNorthUp(Martini.Mesh mesh, int max) {
    int[] v = mesh.vertices();
    int[] t = mesh.triangles();
    for (int i = 0; i < t.length; i += 3) {
      double ax = v[2 * t[i]], ay = max - v[2 * t[i] + 1];
      double bx = v[2 * t[i + 1]], by = max - v[2 * t[i + 1] + 1];
      double cx = v[2 * t[i + 2]], cy = max - v[2 * t[i + 2] + 1];
      double cross = (bx - ax) * (cy - ay) - (by - ay) * (cx - ax);
      assertThat(cross).as("triangle %d winding", i / 3).isPositive();
    }
  }

  static void assertFirstUseOrder(Martini.Mesh mesh) {
    int highest = 0;
    for (int index : mesh.triangles()) {
      assertThat(index).isLessThanOrEqualTo(highest);
      if (index == highest) highest++;
    }
    assertThat(highest).isEqualTo(mesh.vertexCount());
  }

  @Test
  void maxSpanSubdividesFlatGround() {
    int size = 17;
    Martini.Mesh mesh = new Martini(size).mesh(new float[size * size], 1, 4);
    // Every hypotenuse at most 4 cells: a regular 4-cell lattice, 5 x 5 vertices.
    assertThat(mesh.vertexCount()).isEqualTo(25);
    assertThat(mesh.triangleCount()).isEqualTo(32);
    assertCounterClockwiseNorthUp(mesh, size - 1);
    assertFirstUseOrder(mesh);
    assertThat(new Martini(size).mesh(new float[size * size], 1, 100).vertexCount()).isEqualTo(4);
  }
}
