package org.lockard.xyztilecache.geocoder;

/**
 * What a gazetteer build indexed.
 *
 * @param count places indexed
 * @param extent {@code [minLon, minLat, maxLon, maxLat]} of their geometries (positions when a
 *     place has no bbox); null if none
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
      include(p.lon(), p.lat());
      // A street or area reaches beyond its representative point; reverse geocoding only asks
      // areas whose bbox contains the point, so the extent must cover the whole geometry.
      double[] b = p.bbox(); // Nominatim order: minLat, maxLat, minLon, maxLon
      if (b != null && b.length == 4) {
        include(b[2], b[0]);
        include(b[3], b[1]);
      }
    }

    private void include(double lon, double lat) {
      minLon = Math.min(minLon, lon);
      maxLon = Math.max(maxLon, lon);
      minLat = Math.min(minLat, lat);
      maxLat = Math.max(maxLat, lat);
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
