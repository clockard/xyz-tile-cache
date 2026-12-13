package org.lockard.xyztilecache.elevation;

/**
 * Decoded heights of one square DEM tile, row-major from the north-west corner. {@link Float#NaN}
 * marks NoData.
 *
 * @param size edge length in pixels
 * @param heights {@code size * size} heights in metres
 */
public record DemGrid(int size, float[] heights) {

  public DemGrid {
    if (size <= 0 || heights.length != size * size) {
      throw new IllegalArgumentException("Grid of size " + size + " needs size*size heights.");
    }
  }

  /** Height at pixel {@code (col, row)}; coordinates are clamped to the grid. */
  public float at(int col, int row) {
    int c = Math.clamp(col, 0, size - 1);
    int r = Math.clamp(row, 0, size - 1);
    return heights[r * size + c];
  }

  /** Approximate heap footprint, for cache weighing. */
  public int bytes() {
    return heights.length * Float.BYTES + 32;
  }
}
