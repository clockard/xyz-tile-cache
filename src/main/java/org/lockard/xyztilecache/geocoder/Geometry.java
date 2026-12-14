package org.lockard.xyztilecache.geocoder;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * Lon/lat geometry of a gazetteer feature. Coordinates are {@code [lon, lat]} pairs as in GeoJSON;
 * a polygon is its outer ring followed by its holes, each ring closed (first == last point).
 */
public sealed interface Geometry {

  double EARTH_RADIUS = 6_371_008.8;

  /** {@code [minLon, minLat, maxLon, maxLat]}. */
  double[] bbox();

  /** A point on (or inside) the geometry, {@code [lon, lat]}: where a search result is placed. */
  double[] representativePoint();

  /** Metres from {@code lat,lon} to the geometry; 0 inside a polygon. */
  double distanceMeters(double lat, double lon);

  int pointCount();

  /** Douglas-Peucker simplified copy ({@code tolerance} in degrees). */
  Geometry simplify(double tolerance);

  Map<String, Object> toGeoJson();

  record Point(double lon, double lat) implements Geometry {
    @Override
    public double[] bbox() {
      return new double[] {lon, lat, lon, lat};
    }

    @Override
    public double[] representativePoint() {
      return new double[] {lon, lat};
    }

    @Override
    public double distanceMeters(double qLat, double qLon) {
      return haversine(qLat, qLon, lat, lon);
    }

    @Override
    public int pointCount() {
      return 1;
    }

    @Override
    public Geometry simplify(double tolerance) {
      return this;
    }

    @Override
    public Map<String, Object> toGeoJson() {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("type", "Point");
      m.put("coordinates", coord(new double[] {lon, lat}));
      return m;
    }
  }

  /** One or more line strings. */
  record Lines(List<double[][]> lines) implements Geometry {
    @Override
    public double[] bbox() {
      return bboxOf(lines);
    }

    @Override
    public double[] representativePoint() {
      double[][] longest = lines.getFirst();
      double best = -1;
      for (double[][] line : lines) {
        double len = length(line);
        if (len > best) {
          best = len;
          longest = line;
        }
      }
      return pointAlong(longest, best / 2);
    }

    @Override
    public double distanceMeters(double lat, double lon) {
      Local local = new Local(lat, lon);
      double best = Double.MAX_VALUE;
      for (double[][] line : lines) {
        best = Math.min(best, local.distanceToPath(line));
      }
      return best;
    }

    @Override
    public int pointCount() {
      return lines.stream().mapToInt(l -> l.length).sum();
    }

    @Override
    public Geometry simplify(double tolerance) {
      List<double[][]> out = new ArrayList<>();
      for (double[][] line : lines) {
        out.add(douglasPeucker(line, tolerance, 2));
      }
      return new Lines(out);
    }

    @Override
    public Map<String, Object> toGeoJson() {
      Map<String, Object> m = new LinkedHashMap<>();
      if (lines.size() == 1) {
        m.put("type", "LineString");
        m.put("coordinates", coords(lines.getFirst()));
      } else {
        m.put("type", "MultiLineString");
        m.put("coordinates", lines.stream().map(Geometry::coords).toList());
      }
      return m;
    }
  }

  /** One or more polygons, each a list of rings (outer first). */
  record Polygons(List<List<double[][]>> polygons) implements Geometry {
    @Override
    public double[] bbox() {
      List<double[][]> outers = new ArrayList<>();
      for (List<double[][]> p : polygons) {
        outers.add(p.getFirst());
      }
      return bboxOf(outers);
    }

    public boolean contains(double lat, double lon) {
      for (List<double[][]> polygon : polygons) {
        if (polygonContains(polygon, lon, lat)) {
          return true;
        }
      }
      return false;
    }

    @Override
    public double[] representativePoint() {
      List<double[][]> largest = polygons.getFirst();
      double best = -1;
      for (List<double[][]> p : polygons) {
        double a = Math.abs(signedArea(p.getFirst()));
        if (a > best) {
          best = a;
          largest = p;
        }
      }
      double[] c = centroid(largest.getFirst());
      if (polygonContains(largest, c[0], c[1])) {
        return c;
      }
      // Concave shape: take the middle of the widest inside stretch along the centroid's latitude.
      List<Double> xs = new ArrayList<>();
      for (double[][] ring : largest) {
        for (int i = 0; i + 1 < ring.length; i++) {
          double[] a = ring[i];
          double[] b = ring[i + 1];
          if ((a[1] > c[1]) != (b[1] > c[1])) {
            xs.add(a[0] + (c[1] - a[1]) / (b[1] - a[1]) * (b[0] - a[0]));
          }
        }
      }
      xs.sort(Double::compare);
      double bestWidth = -1;
      double[] out = largest.getFirst()[0];
      for (int i = 0; i + 1 < xs.size(); i += 2) {
        double w = xs.get(i + 1) - xs.get(i);
        if (w > bestWidth) {
          bestWidth = w;
          out = new double[] {(xs.get(i) + xs.get(i + 1)) / 2, c[1]};
        }
      }
      return out;
    }

    @Override
    public double distanceMeters(double lat, double lon) {
      if (contains(lat, lon)) {
        return 0;
      }
      Local local = new Local(lat, lon);
      double best = Double.MAX_VALUE;
      for (List<double[][]> polygon : polygons) {
        for (double[][] ring : polygon) {
          best = Math.min(best, local.distanceToPath(ring));
        }
      }
      return best;
    }

    @Override
    public int pointCount() {
      return polygons.stream().flatMap(List::stream).mapToInt(r -> r.length).sum();
    }

    @Override
    public Geometry simplify(double tolerance) {
      List<List<double[][]>> out = new ArrayList<>();
      for (List<double[][]> polygon : polygons) {
        List<double[][]> rings = new ArrayList<>();
        for (int i = 0; i < polygon.size(); i++) {
          double[][] ring = douglasPeucker(polygon.get(i), tolerance, 4);
          if (i == 0 || ring.length >= 4) {
            rings.add(ring);
          }
        }
        out.add(rings);
      }
      return new Polygons(out);
    }

    @Override
    public Map<String, Object> toGeoJson() {
      Map<String, Object> m = new LinkedHashMap<>();
      if (polygons.size() == 1) {
        m.put("type", "Polygon");
        m.put("coordinates", polygons.getFirst().stream().map(Geometry::coords).toList());
      } else {
        m.put("type", "MultiPolygon");
        m.put(
            "coordinates",
            polygons.stream().map(p -> p.stream().map(Geometry::coords).toList()).toList());
      }
      return m;
    }
  }

  // ── GeoJSON in ──────────────────────────────────────────────────────────

  /** Parses a GeoJSON geometry; null for an empty or unsupported one. */
  static Geometry fromGeoJson(JsonNode node) {
    if (node == null || node.isNull() || !node.has("type")) {
      return null;
    }
    JsonNode c = node.get("coordinates");
    switch (node.get("type").asString()) {
      case "Point" -> {
        return c != null && c.size() >= 2
            ? new Point(c.get(0).asDouble(), c.get(1).asDouble())
            : null;
      }
      case "MultiPoint" -> {
        return c != null && !c.isEmpty()
            ? new Point(c.get(0).get(0).asDouble(), c.get(0).get(1).asDouble())
            : null;
      }
      case "LineString" -> {
        double[][] line = path(c);
        return line.length >= 2 ? new Lines(List.<double[][]>of(line)) : null;
      }
      case "MultiLineString" -> {
        List<double[][]> lines = new ArrayList<>();
        for (JsonNode l : c) {
          double[][] line = path(l);
          if (line.length >= 2) lines.add(line);
        }
        return lines.isEmpty() ? null : new Lines(lines);
      }
      case "Polygon" -> {
        List<double[][]> rings = rings(c);
        return rings.isEmpty() ? null : new Polygons(List.of(rings));
      }
      case "MultiPolygon" -> {
        List<List<double[][]>> polygons = new ArrayList<>();
        for (JsonNode p : c) {
          List<double[][]> rings = rings(p);
          if (!rings.isEmpty()) polygons.add(rings);
        }
        return polygons.isEmpty() ? null : new Polygons(polygons);
      }
      case "GeometryCollection" -> {
        JsonNode geoms = node.get("geometries");
        if (geoms != null) {
          for (JsonNode g : geoms) {
            Geometry parsed = fromGeoJson(g);
            if (parsed != null) return parsed;
          }
        }
        return null;
      }
      default -> {
        return null;
      }
    }
  }

  private static double[][] path(JsonNode c) {
    if (c == null) return new double[0][];
    double[][] out = new double[c.size()][];
    for (int i = 0; i < c.size(); i++) {
      out[i] = new double[] {c.get(i).get(0).asDouble(), c.get(i).get(1).asDouble()};
    }
    return out;
  }

  private static List<double[][]> rings(JsonNode c) {
    List<double[][]> rings = new ArrayList<>();
    if (c == null) return rings;
    for (int i = 0; i < c.size(); i++) {
      double[][] ring = closed(path(c.get(i)));
      if (ring.length >= 4) {
        rings.add(ring);
      } else if (i == 0) {
        return List.of(); // no usable outer ring
      }
    }
    return rings;
  }

  /** {@code ring} with its first point repeated at the end if it is not already. */
  static double[][] closed(double[][] ring) {
    if (ring.length == 0) return ring;
    double[] first = ring[0];
    double[] last = ring[ring.length - 1];
    if (first[0] == last[0] && first[1] == last[1]) return ring;
    double[][] out = java.util.Arrays.copyOf(ring, ring.length + 1);
    out[ring.length] = first.clone();
    return out;
  }

  // ── Helpers ─────────────────────────────────────────────────────────────

  private static List<Double> coord(double[] p) {
    return List.of(round7(p[0]), round7(p[1]));
  }

  private static List<List<Double>> coords(double[][] path) {
    List<List<Double>> out = new ArrayList<>(path.length);
    for (double[] p : path) out.add(coord(p));
    return out;
  }

  static double round7(double v) {
    return Math.round(v * 1e7) / 1e7;
  }

  private static double[] bboxOf(List<double[][]> paths) {
    double minLon = Double.MAX_VALUE, minLat = Double.MAX_VALUE;
    double maxLon = -Double.MAX_VALUE, maxLat = -Double.MAX_VALUE;
    for (double[][] path : paths) {
      for (double[] p : path) {
        minLon = Math.min(minLon, p[0]);
        maxLon = Math.max(maxLon, p[0]);
        minLat = Math.min(minLat, p[1]);
        maxLat = Math.max(maxLat, p[1]);
      }
    }
    return new double[] {minLon, minLat, maxLon, maxLat};
  }

  static double haversine(double lat1, double lon1, double lat2, double lon2) {
    double dLat = Math.toRadians(lat2 - lat1);
    double dLon = Math.toRadians(lon2 - lon1);
    double a =
        Math.sin(dLat / 2) * Math.sin(dLat / 2)
            + Math.cos(Math.toRadians(lat1))
                * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2)
                * Math.sin(dLon / 2);
    return 2 * EARTH_RADIUS * Math.asin(Math.min(1, Math.sqrt(a)));
  }

  private static double length(double[][] line) {
    double len = 0;
    for (int i = 0; i + 1 < line.length; i++) {
      len += haversine(line[i][1], line[i][0], line[i + 1][1], line[i + 1][0]);
    }
    return len;
  }

  private static double[] pointAlong(double[][] line, double target) {
    double walked = 0;
    for (int i = 0; i + 1 < line.length; i++) {
      double seg = haversine(line[i][1], line[i][0], line[i + 1][1], line[i + 1][0]);
      if (walked + seg >= target && seg > 0) {
        double t = (target - walked) / seg;
        return new double[] {
          line[i][0] + t * (line[i + 1][0] - line[i][0]),
          line[i][1] + t * (line[i + 1][1] - line[i][1])
        };
      }
      walked += seg;
    }
    return line[line.length / 2].clone();
  }

  private static double signedArea(double[][] ring) {
    double a = 0;
    for (int i = 0; i + 1 < ring.length; i++) {
      a += ring[i][0] * ring[i + 1][1] - ring[i + 1][0] * ring[i][1];
    }
    return a / 2;
  }

  private static double[] centroid(double[][] ring) {
    double a = signedArea(ring);
    if (Math.abs(a) < 1e-15) {
      double[] b = bboxOf(List.<double[][]>of(ring));
      return new double[] {(b[0] + b[2]) / 2, (b[1] + b[3]) / 2};
    }
    double cx = 0, cy = 0;
    for (int i = 0; i + 1 < ring.length; i++) {
      double f = ring[i][0] * ring[i + 1][1] - ring[i + 1][0] * ring[i][1];
      cx += (ring[i][0] + ring[i + 1][0]) * f;
      cy += (ring[i][1] + ring[i + 1][1]) * f;
    }
    return new double[] {cx / (6 * a), cy / (6 * a)};
  }

  /** Even-odd test over all rings of one polygon (outer + holes). */
  static boolean polygonContains(List<double[][]> polygon, double x, double y) {
    boolean inside = false;
    for (double[][] ring : polygon) {
      for (int i = 0, j = ring.length - 1; i < ring.length; j = i++) {
        double xi = ring[i][0], yi = ring[i][1], xj = ring[j][0], yj = ring[j][1];
        if ((yi > y) != (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi) {
          inside = !inside;
        }
      }
    }
    return inside;
  }

  private static double[][] douglasPeucker(double[][] path, double tolerance, int minPoints) {
    if (path.length <= minPoints || tolerance <= 0) return path;
    boolean[] keep = new boolean[path.length];
    keep[0] = keep[path.length - 1] = true;
    java.util.ArrayDeque<int[]> stack = new java.util.ArrayDeque<>();
    stack.push(new int[] {0, path.length - 1});
    while (!stack.isEmpty()) {
      int[] range = stack.pop();
      double max = -1;
      int index = -1;
      for (int i = range[0] + 1; i < range[1]; i++) {
        double d = segmentDistance(path[i], path[range[0]], path[range[1]]);
        if (d > max) {
          max = d;
          index = i;
        }
      }
      if (index > 0 && max > tolerance) {
        keep[index] = true;
        stack.push(new int[] {range[0], index});
        stack.push(new int[] {index, range[1]});
      }
    }
    List<double[]> out = new ArrayList<>();
    for (int i = 0; i < path.length; i++) {
      if (keep[i]) out.add(path[i]);
    }
    if (out.size() < minPoints) return path;
    return out.toArray(new double[0][]);
  }

  private static double segmentDistance(double[] p, double[] a, double[] b) {
    double dx = b[0] - a[0], dy = b[1] - a[1];
    double len2 = dx * dx + dy * dy;
    double t = len2 == 0 ? 0 : Math.clamp(((p[0] - a[0]) * dx + (p[1] - a[1]) * dy) / len2, 0, 1);
    double ex = a[0] + t * dx - p[0], ey = a[1] + t * dy - p[1];
    return Math.sqrt(ex * ex + ey * ey);
  }

  /** Equirectangular projection around a query point, in metres: exact enough for local search. */
  final class Local {
    private final double lat0;
    private final double lon0;
    private final double kx;
    private final double ky;

    Local(double lat0, double lon0) {
      this.lat0 = lat0;
      this.lon0 = lon0;
      this.ky = Math.toRadians(1) * EARTH_RADIUS;
      this.kx = ky * Math.cos(Math.toRadians(lat0));
    }

    double distanceToPath(double[][] path) {
      double best = Double.MAX_VALUE;
      for (int i = 0; i + 1 < path.length; i++) {
        double ax = (path[i][0] - lon0) * kx, ay = (path[i][1] - lat0) * ky;
        double bx = (path[i + 1][0] - lon0) * kx, by = (path[i + 1][1] - lat0) * ky;
        double dx = bx - ax, dy = by - ay;
        double len2 = dx * dx + dy * dy;
        double t = len2 == 0 ? 0 : Math.clamp(-(ax * dx + ay * dy) / len2, 0, 1);
        double ex = ax + t * dx, ey = ay + t * dy;
        best = Math.min(best, Math.sqrt(ex * ex + ey * ey));
      }
      if (path.length == 1) {
        double ax = (path[0][0] - lon0) * kx, ay = (path[0][1] - lat0) * ky;
        best = Math.sqrt(ax * ax + ay * ay);
      }
      return best;
    }
  }
}
