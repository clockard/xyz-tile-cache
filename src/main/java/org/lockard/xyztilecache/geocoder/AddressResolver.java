package org.lockard.xyztilecache.geocoder;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds Nominatim address hierarchies at index time: from the feature's own {@code addr:*} tags,
 * then the administrative and place polygons containing it, then the nearest place nodes (a village
 * drawn as a point), and for houses and POIs without {@code addr:street} the nearest named street.
 */
public final class AddressResolver {

  /** How far a house or POI may be from the street that gives it a {@code road}. */
  static final double STREET_RADIUS_M = 60;

  /** How far outside a country outline a place may be and still get that country. */
  static final double COAST_TOLERANCE_M = 25_000;

  /** An administrative or place area. */
  public record Area(
      String name, String key, int rank, Geometry.Polygons geometry, String countryCode) {}

  /** A place node: a settlement or district drawn as a point. */
  public record PlacePoint(
      String name,
      String key,
      int rank,
      double lat,
      double lon,
      double radius,
      String countryCode) {
    public PlacePoint(String name, String key, int rank, double lat, double lon, double radius) {
      this(name, key, rank, lat, lon, radius, null);
    }
  }

  /** A named street. */
  public record Street(String name, Geometry geometry) {}

  private final GridIndex<Area> areas = new GridIndex<>(0.05);
  private final GridIndex<PlacePoint> places = new GridIndex<>(0.05);
  private final GridIndex<Street> streets = new GridIndex<>(0.005);
  private int areaCount;

  /** Country names by ISO code, from the country areas added. */
  private final Map<String, String> countryNames = new HashMap<>();

  public void addArea(Area area) {
    if ("country".equals(area.key()) && area.countryCode() != null) {
      countryNames.putIfAbsent(area.countryCode(), area.name());
    }
    areas.add(area.geometry().bbox(), area);
    areaCount++;
  }

  public void addPlace(PlacePoint place) {
    if (place.radius() <= 0) return;
    double r = degrees(place.radius(), place.lat());
    places.add(
        new double[] {place.lon() - r, place.lat() - r, place.lon() + r, place.lat() + r}, place);
  }

  public void addStreet(Street street) {
    streets.add(street.geometry().bbox(), street);
  }

  /** ISO code of the country area containing the point, or null. */
  public String countryAt(double lat, double lon) {
    for (Area a : areas.query(lon, lat)) {
      if ("country".equals(a.key()) && a.countryCode() != null && a.geometry().contains(lat, lon)) {
        return a.countryCode();
      }
    }
    return null;
  }

  public int areaCount() {
    return areaCount;
  }

  /**
   * The address of a place at {@code lat,lon}, finest first. {@code own} are its {@code addr:*}
   * parts; containing areas only add coarser levels than {@code rank}.
   */
  public Map<String, String> resolve(
      double lat,
      double lon,
      int rank,
      String selfKey,
      String selfName,
      Map<String, String> own,
      Geometry selfGeometry) {
    Map<String, String> parts = new HashMap<>(own);
    String countryCode = own.get("country_code");

    // Containing areas, finest first so a nested district wins over its city for the same key.
    List<Area> containing = new ArrayList<>();
    for (Area a : areas.query(lon, lat)) {
      if (a.rank() < rank && a.geometry().contains(lat, lon)) containing.add(a);
    }
    containing.sort((a, b) -> Integer.compare(b.rank(), a.rank()));
    List<Area> countries = new ArrayList<>();
    for (Area a : containing) {
      if ("country".equals(a.key())) {
        countries.add(a);
        continue;
      }
      if (OsmTags.SETTLEMENT_KEYS.contains(a.key()) && hasAny(parts, OsmTags.SETTLEMENT_KEYS)) {
        continue;
      }
      parts.putIfAbsent(a.key(), a.name());
      if (countryCode == null && a.countryCode() != null) countryCode = a.countryCode();
    }
    // The country: the finest area that knows its country (a state's "CH-SG") decides, since a
    // country outline may be coarser than the border; else the country area around the place.
    if (!parts.containsKey("country")) {
      String code = countryCode;
      Area country =
          countries.stream()
              .filter(a -> code == null || code.equals(a.countryCode()))
              .findFirst()
              .orElse(null);
      if (country != null) {
        parts.put("country", country.name());
        if (countryCode == null) countryCode = country.countryCode();
      } else if (countryCode != null && countryNames.containsKey(countryCode)) {
        parts.put("country", countryNames.get(countryCode));
      } else if (countryCode == null && !countries.isEmpty()) {
        parts.put("country", countries.getFirst().name());
      }
    }
    // A coastal place just outside a simplified country outline: the nearest country close by.
    if (!parts.containsKey("country") && rank > 4) {
      double r = degrees(COAST_TOLERANCE_M, lat);
      Area nearest = null;
      double best = COAST_TOLERANCE_M;
      for (Area a : areas.query(lon - r, lat - r, lon + r, lat + r)) {
        if (!"country".equals(a.key())) continue;
        double d = a.geometry().distanceMeters(lat, lon);
        if (d <= best) {
          best = d;
          nearest = a;
        }
      }
      if (nearest != null) {
        parts.put("country", nearest.name());
        if (countryCode == null) countryCode = nearest.countryCode();
      }
    }

    // Place nodes for the settlement and district levels the polygons did not give.
    boolean selfSettlement = OsmTags.SETTLEMENT_KEYS.contains(selfKey);
    boolean selfDistrict = OsmTags.DISTRICT_KEYS.contains(selfKey);
    if (!selfSettlement && !hasAny(parts, OsmTags.SETTLEMENT_KEYS)) {
      nearestPlace(lat, lon, rank, OsmTags.SETTLEMENT_KEYS)
          .ifPresent(p -> parts.put(p.key(), p.name()));
    }
    if (!selfSettlement && !selfDistrict && !hasAny(parts, OsmTags.DISTRICT_KEYS) && rank > 20) {
      nearestPlace(lat, lon, rank, OsmTags.DISTRICT_KEYS)
          .ifPresent(p -> parts.put(p.key(), p.name()));
    }

    // Region label points (vector-tile harvests have no region polygons), only from the same
    // country: the nearest label across a border would name the wrong region.
    if (!parts.containsKey("state") && !"state".equals(selfKey)) {
      String country = countryCode;
      nearestPlace(
              lat,
              lon,
              rank,
              List.of("state"),
              p -> country != null && country.equals(p.countryCode()))
          .ifPresent(p -> parts.put(p.key(), p.name()));
    }

    if (rank >= 30 && !parts.containsKey("road")) {
      nearestStreet(lat, lon, selfGeometry).ifPresent(s -> parts.put("road", s));
    }
    if (countryCode != null) parts.put("country_code", countryCode);
    return ordered(parts, selfKey, selfName);
  }

  /** {@code parts} in Nominatim's order, the place itself first (when it is named). */
  static Map<String, String> ordered(Map<String, String> parts, String selfKey, String selfName) {
    Map<String, String> out = new LinkedHashMap<>();
    if (selfName != null && selfKey != null) out.put(selfKey, selfName);
    for (String key : OsmTags.ADDRESS_ORDER) {
      String v = parts.get(key);
      if (v != null && !out.containsKey(key)) out.put(key, v);
    }
    for (Map.Entry<String, String> e : parts.entrySet()) {
      out.putIfAbsent(e.getKey(), e.getValue());
    }
    return out;
  }

  private java.util.Optional<PlacePoint> nearestPlace(
      double lat, double lon, int rank, List<String> keys) {
    return nearestPlace(lat, lon, rank, keys, p -> true);
  }

  private java.util.Optional<PlacePoint> nearestPlace(
      double lat,
      double lon,
      int rank,
      List<String> keys,
      java.util.function.Predicate<PlacePoint> accept) {
    PlacePoint best = null;
    double bestScore = Double.MAX_VALUE;
    for (PlacePoint p : places.query(lon, lat)) {
      if (p.rank() >= rank || !keys.contains(p.key()) || !accept.test(p)) continue;
      double d = Geometry.haversine(lat, lon, p.lat(), p.lon());
      if (d > p.radius()) continue;
      // Relative distance, so a city 5 km away beats a hamlet 1.4 km away at its edge.
      double score = d / p.radius();
      if (score < bestScore) {
        bestScore = score;
        best = p;
      }
    }
    return java.util.Optional.ofNullable(best);
  }

  private java.util.Optional<String> nearestStreet(double lat, double lon, Geometry self) {
    double r = degrees(STREET_RADIUS_M, lat);
    String best = null;
    double bestDistance = STREET_RADIUS_M;
    for (Street s : streets.query(lon - r, lat - r, lon + r, lat + r)) {
      if (s.geometry() == self) continue;
      double d = s.geometry().distanceMeters(lat, lon);
      if (d <= bestDistance) {
        bestDistance = d;
        best = s.name();
      }
    }
    return java.util.Optional.ofNullable(best);
  }

  private static boolean hasAny(Map<String, String> parts, List<String> keys) {
    for (String k : keys) {
      if (parts.containsKey(k)) return true;
    }
    return false;
  }

  /** Metres as degrees of longitude at {@code lat} (the larger of the two, so a safe bound). */
  static double degrees(double metres, double lat) {
    double perDegree = Math.toRadians(1) * Geometry.EARTH_RADIUS;
    return metres / (perDegree * Math.max(0.05, Math.cos(Math.toRadians(lat))));
  }

  /**
   * Uniform grid of bounding boxes. Items spanning many cells go on a list that every query scans,
   * so a country polygon costs one entry rather than thousands.
   */
  static final class GridIndex<T> {
    private static final int MAX_CELLS = 64;
    private final double cell;
    private final Map<Long, List<T>> cells = new HashMap<>();
    private final List<T> large = new ArrayList<>();
    private final List<double[]> largeBoxes = new ArrayList<>();

    GridIndex(double cell) {
      this.cell = cell;
    }

    void add(double[] bbox, T item) {
      long x0 = cellOf(bbox[0]), y0 = cellOf(bbox[1]), x1 = cellOf(bbox[2]), y1 = cellOf(bbox[3]);
      if ((x1 - x0 + 1) * (y1 - y0 + 1) > MAX_CELLS) {
        large.add(item);
        largeBoxes.add(bbox);
        return;
      }
      for (long x = x0; x <= x1; x++) {
        for (long y = y0; y <= y1; y++) {
          cells.computeIfAbsent(key(x, y), k -> new ArrayList<>(2)).add(item);
        }
      }
    }

    List<T> query(double lon, double lat) {
      return query(lon, lat, lon, lat);
    }

    List<T> query(double minLon, double minLat, double maxLon, double maxLat) {
      List<T> out = new ArrayList<>();
      java.util.Set<T> seen =
          java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
      for (long x = cellOf(minLon); x <= cellOf(maxLon); x++) {
        for (long y = cellOf(minLat); y <= cellOf(maxLat); y++) {
          List<T> items = cells.get(key(x, y));
          if (items == null) continue;
          for (T item : items) {
            if (seen.add(item)) out.add(item);
          }
        }
      }
      for (int i = 0; i < large.size(); i++) {
        double[] b = largeBoxes.get(i);
        if (b[0] <= maxLon && b[2] >= minLon && b[1] <= maxLat && b[3] >= minLat) {
          out.add(large.get(i));
        }
      }
      return out;
    }

    private long cellOf(double v) {
      return (long) Math.floor(v / cell);
    }

    private static long key(long x, long y) {
      return (x << 32) ^ (y & 0xffffffffL);
    }
  }
}
