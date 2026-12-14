package org.lockard.xyztilecache.geocoder;

/**
 * What a gazetteer build indexed.
 *
 * @param count places indexed
 * @param extent {@code [minLon, minLat, maxLon, maxLat]} of their positions; null if none
 */
public record BuildResult(long count, double[] extent) {

  /** Accumulates the count and extent while places are indexed. */
  static final class Tally {
    private long count;
    private double minLon = Double.MAX_VALUE;
    private double minLat = Double.MAX_VALUE;
    private double maxLon = -Double.MAX_VALUE;
    private double maxLat = -Double.MAX_VALUE;

    void add(GeoPlace p) {
      count++;
      minLon = Math.min(minLon, p.lon());
      maxLon = Math.max(maxLon, p.lon());
      minLat = Math.min(minLat, p.lat());
      maxLat = Math.max(maxLat, p.lat());
    }

    long count() {
      return count;
    }

    BuildResult result() {
      return new BuildResult(
          count, count == 0 ? null : new double[] {minLon, minLat, maxLon, maxLat});
    }
  }
}
