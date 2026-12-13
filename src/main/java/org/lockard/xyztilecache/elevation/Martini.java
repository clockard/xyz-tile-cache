package org.lockard.xyztilecache.elevation;

/**
 * Right-triangulated irregular network (RTIN) mesher for a square height grid of {@code 2^k + 1}
 * samples, a port of mapbox/martini (ISC licence, Vladimir Agafonkin). Triangles are refined only
 * where the surface departs from them by more than a given error, so flat ground needs few vertices
 * and rough ground many.
 *
 * <p>Grid coordinates have x to the right and y downward (row 0 is north). Instances hold only the
 * triangle hierarchy for one grid size, so one may be shared across threads.
 */
public final class Martini {

  private final int gridSize;
  private final int numTriangles;
  private final int numParentTriangles;
  private final short[] coords;

  public Martini(int gridSize) {
    int tileSize = gridSize - 1;
    if (tileSize < 1 || (tileSize & (tileSize - 1)) != 0) {
      throw new IllegalArgumentException("Grid size must be 2^k+1, got " + gridSize);
    }
    this.gridSize = gridSize;
    this.numTriangles = tileSize * tileSize * 2 - 2;
    this.numParentTriangles = numTriangles - tileSize * tileSize;
    this.coords = new short[numTriangles * 4];
    for (int i = 0; i < numTriangles; i++) {
      int id = i + 2;
      int ax = 0;
      int ay = 0;
      int bx = 0;
      int by = 0;
      int cx = 0;
      int cy = 0;
      if ((id & 1) != 0) {
        bx = by = cx = tileSize; // bottom-left triangle
      } else {
        ax = ay = cy = tileSize; // top-right triangle
      }
      while ((id >>= 1) > 1) {
        int mx = (ax + bx) >> 1;
        int my = (ay + by) >> 1;
        if ((id & 1) != 0) { // left half
          bx = ax;
          by = ay;
          ax = cx;
          ay = cy;
        } else { // right half
          ax = bx;
          ay = by;
          bx = cx;
          by = cy;
        }
        cx = mx;
        cy = my;
      }
      int k = i * 4;
      coords[k] = (short) ax;
      coords[k + 1] = (short) ay;
      coords[k + 2] = (short) bx;
      coords[k + 3] = (short) by;
    }
  }

  public int gridSize() {
    return gridSize;
  }

  /**
   * A mesh: {@code vertices} holds x,y grid coordinates per vertex; {@code triangles} holds three
   * vertex indices per triangle, counter-clockwise once y is flipped to point north. Vertices are
   * numbered in order of first use by the triangle list, as high-water-mark index encoding needs.
   */
  public record Mesh(int[] vertices, int[] triangles) {
    public int vertexCount() {
      return vertices.length / 2;
    }

    public int triangleCount() {
      return triangles.length / 3;
    }
  }

  /** Builds the mesh of {@code terrain} (row-major, {@code gridSize^2}) within {@code maxError}. */
  public Mesh mesh(float[] terrain, double maxError) {
    return mesh(terrain, maxError, Integer.MAX_VALUE);
  }

  /**
   * As {@link #mesh(float[], double)}, but also splits any triangle whose hypotenuse spans more
   * than {@code maxSpan} grid cells, whatever the terrain does. Callers use it to keep triangles
   * small enough that the curved surface they stand for does not show as flat facets.
   */
  public Mesh mesh(float[] terrain, double maxError, int maxSpan) {
    if (terrain.length != gridSize * gridSize) {
      throw new IllegalArgumentException("Terrain must have gridSize^2 samples.");
    }
    float[] errors = errors(terrain);
    Builder b = new Builder(errors, maxError, Math.max(1, maxSpan));
    int max = gridSize - 1;
    b.count(0, 0, max, max, max, 0);
    b.count(max, max, 0, 0, 0, max);
    b.vertices = new int[b.numVertices * 2];
    b.triangles = new int[b.numTriangles * 3];
    b.emit(0, 0, max, max, max, 0);
    b.emit(max, max, 0, 0, 0, max);
    return new Mesh(b.vertices, b.triangles);
  }

  private float[] errors(float[] terrain) {
    int size = gridSize;
    float[] errors = new float[terrain.length];
    for (int i = numTriangles - 1; i >= 0; i--) {
      int k = i * 4;
      int ax = coords[k];
      int ay = coords[k + 1];
      int bx = coords[k + 2];
      int by = coords[k + 3];
      int mx = (ax + bx) >> 1;
      int my = (ay + by) >> 1;
      int cx = mx + my - ay;
      int cy = my + ax - mx;
      float interpolated = (terrain[ay * size + ax] + terrain[by * size + bx]) / 2;
      int middle = my * size + mx;
      float middleError = Math.abs(interpolated - terrain[middle]);
      errors[middle] = Math.max(errors[middle], middleError);
      if (i < numParentTriangles) {
        int left = ((ay + cy) >> 1) * size + ((ax + cx) >> 1);
        int right = ((by + cy) >> 1) * size + ((bx + cx) >> 1);
        errors[middle] = Math.max(errors[middle], Math.max(errors[left], errors[right]));
      }
    }
    return errors;
  }

  private final class Builder {
    final float[] errors;
    final double maxError;
    final int[] indices = new int[gridSize * gridSize];
    int numVertices;
    int numTriangles;
    int[] vertices;
    int[] triangles;
    int triIndex;

    final int maxSpan;

    Builder(float[] errors, double maxError, int maxSpan) {
      this.errors = errors;
      this.maxError = maxError;
      this.maxSpan = maxSpan;
    }

    private boolean split(int ax, int ay, int bx, int by, int cx, int cy) {
      int mx = (ax + bx) >> 1;
      int my = (ay + by) >> 1;
      if (Math.abs(ax - cx) + Math.abs(ay - cy) <= 1) {
        return false; // smallest triangle: nothing left to split
      }
      int span = Math.max(Math.abs(ax - bx), Math.abs(ay - by));
      return span > maxSpan || errors[my * gridSize + mx] > maxError;
    }

    void count(int ax, int ay, int bx, int by, int cx, int cy) {
      if (split(ax, ay, bx, by, cx, cy)) {
        int mx = (ax + bx) >> 1;
        int my = (ay + by) >> 1;
        count(cx, cy, ax, ay, mx, my);
        count(bx, by, cx, cy, mx, my);
      } else {
        visit(ay * gridSize + ax);
        visit(by * gridSize + bx);
        visit(cy * gridSize + cx);
        numTriangles++;
      }
    }

    private void visit(int cell) {
      if (indices[cell] == 0) {
        indices[cell] = ++numVertices;
      }
    }

    void emit(int ax, int ay, int bx, int by, int cx, int cy) {
      if (split(ax, ay, bx, by, cx, cy)) {
        int mx = (ax + bx) >> 1;
        int my = (ay + by) >> 1;
        emit(cx, cy, ax, ay, mx, my);
        emit(bx, by, cx, cy, mx, my);
      } else {
        int a = indices[ay * gridSize + ax] - 1;
        int b = indices[by * gridSize + bx] - 1;
        int c = indices[cy * gridSize + cx] - 1;
        vertices[2 * a] = ax;
        vertices[2 * a + 1] = ay;
        vertices[2 * b] = bx;
        vertices[2 * b + 1] = by;
        vertices[2 * c] = cx;
        vertices[2 * c + 1] = cy;
        triangles[triIndex++] = a;
        triangles[triIndex++] = b;
        triangles[triIndex++] = c;
      }
    }
  }
}
