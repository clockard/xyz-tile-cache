package org.lockard.xyztilecache.geocoder;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Maps OSM tags to what Nominatim reports for a place: class/type, address rank, importance,
 * Nominatim layer and the address key the place fills. A rough, table-driven version of Nominatim's
 * import rules; good enough to rank and describe results of a local extract.
 */
public final class OsmTags {

  private OsmTags() {}

  /** What a set of tags is, for the gazetteer. */
  public record Kind(
      String cls, String type, int rank, double importance, String layer, String addressType) {}

  /** Tags that make up a feature's names (and its {@code namedetails}). */
  static boolean isNameTag(String key) {
    // name, name:de, alt_name, alt_name:de, ...
    return key.equals("name") || key.startsWith("name:") || NAME_KEYS.contains(baseKey(key));
  }

  private static String baseKey(String key) {
    int colon = key.indexOf(':');
    return colon < 0 ? key : key.substring(0, colon);
  }

  private static final Set<String> NAME_KEYS =
      Set.of(
          "alt_name",
          "old_name",
          "short_name",
          "official_name",
          "loc_name",
          "int_name",
          "nat_name",
          "reg_name",
          "brand");

  /** Place types: address rank, base importance, nearest-place search radius (m). */
  record PlaceType(int rank, double importance, double radius, String addressKey) {}

  static final Map<String, PlaceType> PLACES = new LinkedHashMap<>();

  static {
    PLACES.put("continent", new PlaceType(2, 0.95, 0, "continent"));
    PLACES.put("country", new PlaceType(4, 0.9, 0, "country"));
    PLACES.put("state", new PlaceType(8, 0.7, 0, "state"));
    PLACES.put("province", new PlaceType(8, 0.7, 0, "state"));
    PLACES.put("region", new PlaceType(8, 0.65, 0, "region"));
    PLACES.put("county", new PlaceType(12, 0.5, 0, "county"));
    PLACES.put("district", new PlaceType(12, 0.45, 0, "county"));
    PLACES.put("municipality", new PlaceType(14, 0.45, 0, "municipality"));
    PLACES.put("city", new PlaceType(16, 0.6, 15_000, "city"));
    PLACES.put("borough", new PlaceType(18, 0.4, 4_000, "borough"));
    PLACES.put("town", new PlaceType(18, 0.45, 7_000, "town"));
    PLACES.put("village", new PlaceType(19, 0.35, 3_000, "village"));
    PLACES.put("hamlet", new PlaceType(20, 0.25, 1_500, "hamlet"));
    PLACES.put("suburb", new PlaceType(20, 0.3, 2_500, "suburb"));
    PLACES.put("island", new PlaceType(17, 0.35, 0, "island"));
    PLACES.put("islet", new PlaceType(20, 0.2, 0, "islet"));
    PLACES.put("quarter", new PlaceType(22, 0.25, 1_500, "quarter"));
    PLACES.put("neighbourhood", new PlaceType(22, 0.2, 1_000, "neighbourhood"));
    PLACES.put("isolated_dwelling", new PlaceType(22, 0.15, 500, "hamlet"));
    PLACES.put("farm", new PlaceType(22, 0.15, 500, "hamlet"));
    PLACES.put("locality", new PlaceType(25, 0.15, 0, "locality"));
    PLACES.put("city_block", new PlaceType(25, 0.1, 0, "city_block"));
    PLACES.put("square", new PlaceType(25, 0.15, 0, "square"));
    PLACES.put("plot", new PlaceType(25, 0.05, 0, "plot"));
  }

  /** Settlement address keys: an address names at most one of these. */
  static final List<String> SETTLEMENT_KEYS =
      List.of("city", "town", "village", "hamlet", "municipality");

  /** Sub-settlement address keys. */
  static final List<String> DISTRICT_KEYS =
      List.of("borough", "suburb", "quarter", "neighbourhood", "city_district");

  /**
   * Nominatim address keys, finest first: the order of {@code address} and {@code display_name}.
   */
  static final List<String> ADDRESS_ORDER =
      List.of(
          "house_number",
          "road",
          "square",
          "city_block",
          "neighbourhood",
          "quarter",
          "suburb",
          "borough",
          "city_district",
          "hamlet",
          "village",
          "town",
          "city",
          "municipality",
          "county",
          "state_district",
          "state",
          "region",
          "postcode",
          "country",
          "country_code");

  private static final Set<String> MAJOR_ROADS =
      Set.of(
          "motorway",
          "trunk",
          "primary",
          "secondary",
          "tertiary",
          "motorway_link",
          "trunk_link",
          "primary_link",
          "secondary_link",
          "tertiary_link");

  private static final Set<String> STREETS =
      Set.of(
          "residential",
          "unclassified",
          "living_street",
          "road",
          "pedestrian",
          "service",
          "track",
          "footway",
          "path",
          "cycleway",
          "bridleway",
          "steps",
          "busway");

  /** Keys whose features are points of interest, in the order a feature is classified. */
  private static final List<String> POI_KEYS =
      List.of(
          "amenity",
          "shop",
          "tourism",
          "leisure",
          "historic",
          "office",
          "craft",
          "healthcare",
          "emergency",
          "club",
          "aeroway",
          "public_transport",
          "military",
          "sport");

  private static final List<String> NATURAL_KEYS =
      List.of("natural", "waterway", "water", "mountain_pass", "geological");

  private static final List<String> MANMADE_KEYS =
      List.of("man_made", "bridge", "tunnel", "power", "building", "landuse", "barrier");

  /**
   * Classifies a feature; null when it has nothing searchable (no name and no house number, or no
   * recognized key).
   *
   * @param area whether the geometry is a polygon (named landuse only counts as an area)
   */
  public static Kind classify(Map<String, String> tags, boolean area) {
    boolean named = tags.containsKey("name");
    String boundary = tags.get("boundary");
    String place = tags.get("place");
    if (named && "administrative".equals(boundary) && area) {
      int level = parseInt(tags.get("admin_level"), 0);
      if (level >= 2 && level <= 12) {
        String key =
            place != null && PLACES.containsKey(place)
                ? PLACES.get(place).addressKey()
                : adminKey(level);
        double importance = Math.max(0.1, 0.95 - level * 0.07);
        return new Kind(
            "boundary",
            "administrative",
            Math.clamp(level * 2L, 4, 25),
            withPopularity(importance, tags),
            "address",
            key);
      }
    }
    if (named && place != null && PLACES.containsKey(place)) {
      PlaceType p = PLACES.get(place);
      return new Kind(
          "place",
          place,
          p.rank(),
          withPopularity(p.importance(), tags),
          "address",
          p.addressKey());
    }
    String highway = tags.get("highway");
    if (highway != null && named) {
      if (MAJOR_ROADS.contains(highway)) {
        return new Kind("highway", highway, 26, withPopularity(0.2, tags), "address", "road");
      }
      if (STREETS.contains(highway)) {
        return new Kind("highway", highway, 27, withPopularity(0.1, tags), "address", "road");
      }
      return new Kind("highway", highway, 30, withPopularity(0.12, tags), "poi", "highway");
    }
    String railway = tags.get("railway");
    if (railway != null && named) {
      boolean station = Set.of("station", "halt", "tram_stop", "subway_entrance").contains(railway);
      return new Kind(
          "railway",
          railway,
          station ? 30 : 26,
          withPopularity(station ? 0.2 : 0.1, tags),
          "railway",
          "railway");
    }
    if (named) {
      for (String key : POI_KEYS) {
        String value = tags.get(key);
        if (value != null && !"no".equals(value)) {
          double base = "tourism".equals(key) || "aeroway".equals(key) ? 0.2 : 0.15;
          return new Kind(key, value, 30, withPopularity(base, tags), "poi", key);
        }
      }
      for (String key : NATURAL_KEYS) {
        String value = tags.get(key);
        if (value != null) {
          int rank = area ? 22 : ("waterway".equals(key) ? 22 : 30);
          return new Kind(
              key,
              value,
              rank,
              withPopularity(waterImportance(key, value, area), tags),
              "natural",
              key);
        }
      }
      for (String key : MANMADE_KEYS) {
        String value = tags.get(key);
        if (value != null && !"no".equals(value)) {
          int rank = "landuse".equals(key) ? 22 : 30;
          return new Kind(key, value, rank, withPopularity(0.1, tags), "manmade", key);
        }
      }
    }
    if (tags.containsKey("addr:housenumber")) {
      return new Kind("place", "house", 30, 0.05, "address", "place");
    }
    return null;
  }

  /**
   * Rivers and lakes are landmarks: a river outranks a hamlet of the same name, a lake a park;
   * streams, canals and drains less so.
   */
  static double waterImportance(String key, String value, boolean area) {
    if ("waterway".equals(key)) {
      return "river".equals(value) ? 0.35 : 0.12;
    }
    if ("natural".equals(key) && "water".equals(value) && area) {
      return 0.3;
    }
    return 0.15;
  }

  /** Address key for an administrative boundary level. */
  static String adminKey(int level) {
    return switch (level) {
      case 2 -> "country";
      case 3 -> "region";
      case 4 -> "state";
      case 5 -> "state_district";
      case 6 -> "county";
      case 7 -> "municipality";
      case 8 -> "city";
      case 9 -> "city_district";
      case 10 -> "suburb";
      default -> "neighbourhood";
    };
  }

  /** Raises importance for large populations and for Wikidata/Wikipedia presence. */
  static double withPopularity(double base, Map<String, String> tags) {
    double v = base;
    long population = parseLong(tags.get("population"));
    if (population > 0) {
      v += Math.min(0.2, Math.log10(population) / 35);
    }
    if (tags.containsKey("wikidata")) v += 0.08;
    if (tags.containsKey("wikipedia")) v += 0.04;
    return Math.clamp(v, 0.00001, 1.0);
  }

  /** {@code addr:*} tags as Nominatim address parts. */
  static Map<String, String> addressTags(Map<String, String> tags) {
    Map<String, String> out = new LinkedHashMap<>();
    put(out, "house_number", tags.get("addr:housenumber"));
    put(out, "road", tags.get("addr:street"));
    if (!out.containsKey("road")) put(out, "road", tags.get("addr:place"));
    put(out, "suburb", tags.get("addr:suburb"));
    put(out, "city", tags.get("addr:city"));
    put(out, "postcode", tags.get("addr:postcode"));
    put(out, "state", tags.get("addr:state"));
    String country = tags.get("addr:country");
    if (country != null && country.length() == 2) {
      out.put("country_code", country.toLowerCase(Locale.ROOT));
    }
    return out;
  }

  /**
   * The tags a result reports as {@code extratags}: everything but names, addresses and its class.
   */
  static Map<String, String> extratags(Map<String, String> tags, String cls) {
    Map<String, String> out = new LinkedHashMap<>();
    for (Map.Entry<String, String> e : tags.entrySet()) {
      String k = e.getKey();
      if (isNameTag(k) || k.startsWith("addr:") || k.equals(cls) || out.size() >= 40) continue;
      out.put(k, e.getValue());
    }
    return out;
  }

  /** Name tags only. */
  static Map<String, String> names(Map<String, String> tags) {
    Map<String, String> out = new LinkedHashMap<>();
    for (Map.Entry<String, String> e : tags.entrySet()) {
      if (isNameTag(e.getKey()) && !e.getValue().isBlank()) out.put(e.getKey(), e.getValue());
    }
    return out;
  }

  /** ISO 3166-1 alpha-2 of a country boundary or place, lowercase; null if not tagged. */
  static String countryCode(Map<String, String> tags) {
    for (String k : List.of("ISO3166-1:alpha2", "ISO3166-1", "country_code")) {
      String v = tags.get(k);
      if (v != null && v.length() == 2) return v.toLowerCase(Locale.ROOT);
    }
    // A state or province names its country in its subdivision code ("CH-SG", "US-AZ").
    String sub = tags.get("ISO3166-2");
    if (sub != null && sub.length() > 3 && sub.charAt(2) == '-') {
      return sub.substring(0, 2).toLowerCase(Locale.ROOT);
    }
    return null;
  }

  private static void put(Map<String, String> m, String k, String v) {
    if (v != null && !v.isBlank()) m.put(k, v.trim());
  }

  static int parseInt(String s, int fallback) {
    if (s == null) return fallback;
    try {
      return Integer.parseInt(s.trim());
    } catch (NumberFormatException e) {
      return fallback;
    }
  }

  private static long parseLong(String s) {
    if (s == null) return 0;
    try {
      return Long.parseLong(s.trim().replace(",", "").replace(" ", ""));
    } catch (NumberFormatException e) {
      return 0;
    }
  }
}
