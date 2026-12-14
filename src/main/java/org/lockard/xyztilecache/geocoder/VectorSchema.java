package org.lockard.xyztilecache.geocoder;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Turns vector-tile features into OSM-style tags, so {@link OsmTags} classifies them like extract
 * features. Knows the Protomaps basemap schema ({@code places}, {@code pois}, {@code roads}, {@code
 * water}, ...) and OpenMapTiles ({@code place}, {@code poi}, {@code transportation_name}, {@code
 * housenumber}, ...); in other schemas any named feature is kept under its layer's name.
 */
final class VectorSchema {

  private VectorSchema() {}

  /** Layers that hold settlement/region labels (also read at lower zooms). */
  static final Set<String> PLACE_LAYERS = Set.of("places", "place");

  private static final Map<String, String> KEY_FOR_VALUE = new HashMap<>();

  static {
    for (String v :
        List.of(
            "restaurant",
            "cafe",
            "bar",
            "pub",
            "fast_food",
            "biergarten",
            "ice_cream",
            "food_court",
            "school",
            "university",
            "college",
            "kindergarten",
            "library",
            "hospital",
            "clinic",
            "doctors",
            "dentist",
            "pharmacy",
            "bank",
            "atm",
            "post_office",
            "police",
            "fire_station",
            "townhall",
            "courthouse",
            "place_of_worship",
            "theatre",
            "cinema",
            "arts_centre",
            "community_centre",
            "marketplace",
            "fuel",
            "parking",
            "bus_station",
            "ferry_terminal",
            "toilets",
            "drinking_water",
            "shelter",
            "bicycle_rental",
            "car_rental",
            "charging_station",
            "nightclub",
            "casino",
            "veterinary",
            "embassy",
            "prison",
            "recycling",
            "social_facility",
            "post_box")) {
      KEY_FOR_VALUE.put(v, "amenity");
    }
    for (String v :
        List.of(
            "supermarket",
            "convenience",
            "bakery",
            "butcher",
            "clothes",
            "shoes",
            "books",
            "hardware",
            "doityourself",
            "electronics",
            "mobile_phone",
            "florist",
            "gift",
            "jewelry",
            "optician",
            "hairdresser",
            "beauty",
            "department_store",
            "mall",
            "car",
            "bicycle",
            "sports",
            "toys",
            "furniture",
            "garden_centre",
            "alcohol",
            "beverages",
            "greengrocer",
            "kiosk",
            "newsagent",
            "laundry",
            "dry_cleaning",
            "pet",
            "chemist",
            "variety_store",
            "stationery",
            "music",
            "travel_agency",
            "outdoor",
            "shop")) {
      KEY_FOR_VALUE.put(v, "shop");
    }
    for (String v :
        List.of(
            "hotel",
            "motel",
            "hostel",
            "guest_house",
            "camp_site",
            "caravan_site",
            "museum",
            "gallery",
            "attraction",
            "viewpoint",
            "zoo",
            "theme_park",
            "information",
            "artwork",
            "picnic_site",
            "alpine_hut",
            "chalet",
            "aquarium",
            "wilderness_hut")) {
      KEY_FOR_VALUE.put(v, "tourism");
    }
    for (String v :
        List.of(
            "park",
            "playground",
            "sports_centre",
            "stadium",
            "pitch",
            "swimming_pool",
            "golf_course",
            "marina",
            "garden",
            "nature_reserve",
            "dog_park",
            "fitness_centre",
            "water_park",
            "ice_rink",
            "recreation_ground")) {
      KEY_FOR_VALUE.put(v, "leisure");
    }
    for (String v :
        List.of(
            "monument",
            "memorial",
            "castle",
            "ruins",
            "archaeological_site",
            "fort",
            "wayside_cross",
            "battlefield")) {
      KEY_FOR_VALUE.put(v, "historic");
    }
    for (String v :
        List.of(
            "peak",
            "volcano",
            "saddle",
            "spring",
            "cave_entrance",
            "beach",
            "wood",
            "cliff",
            "glacier",
            "bay",
            "strait",
            "cape")) {
      KEY_FOR_VALUE.put(v, "natural");
    }
    for (String v : List.of("station", "halt", "tram_stop", "subway_entrance")) {
      KEY_FOR_VALUE.put(v, "railway");
    }
    for (String v : List.of("aerodrome", "airport", "helipad")) {
      KEY_FOR_VALUE.put(v, "aeroway");
    }
    KEY_FOR_VALUE.put("bus_stop", "highway");
  }

  private static final Set<String> SETTLEMENTS =
      Set.of("city", "town", "village", "hamlet", "isolated_dwelling", "farm", "locality");

  /**
   * OSM-style tags for a feature; null when it has nothing to search for.
   *
   * @param layer the vector layer name
   * @param props the feature's properties
   */
  static Map<String, String> tags(String layer, Map<String, Object> props) {
    Map<String, String> tags = new LinkedHashMap<>();
    names(props, tags);
    String kind = str(props, "kind", "pmap:kind");
    String detail = str(props, "kind_detail", "pmap:kind_detail");
    String cls = str(props, "class");
    String subclass = str(props, "subclass");
    switch (layer) {
      // ── Protomaps ──
      case "places" -> {
        if ("country".equals(kind)) tags.put("place", "country");
        else if ("region".equals(kind)) tags.put("place", "state");
        else if ("locality".equals(kind)) {
          tags.put("place", detail != null && SETTLEMENTS.contains(detail) ? detail : "town");
        } else if ("neighbourhood".equals(kind) || "macrohood".equals(kind)) {
          tags.put(
              "place",
              detail != null && Set.of("suburb", "quarter", "neighbourhood").contains(detail)
                  ? detail
                  : "macrohood".equals(kind) ? "suburb" : "neighbourhood");
        } else {
          return null;
        }
        copy(props, tags, "population");
        copy(props, tags, "wikidata");
      }
      case "pois" -> poi(tags, kind != null ? kind : detail);
      case "roads" -> {
        String highway =
            detail != null
                ? detail
                : switch (kind == null ? "" : kind) {
                  case "highway" -> "motorway";
                  case "major_road" -> "primary";
                  case "minor_road" -> "residential";
                  case "path" -> "path";
                  default -> "road";
                };
        tags.put("highway", highway);
      }
      case "water" -> water(tags, kind);
      case "transit" -> tags.put("railway", "station");
      case "landuse", "landcover", "natural" -> {
        String v = kind == null ? "yes" : kind;
        tags.put(KEY_FOR_VALUE.getOrDefault(v, "landuse".equals(layer) ? "landuse" : "natural"), v);
      }
      case "boundaries", "boundary", "earth" -> {
        return null;
      }
      case "buildings" -> {
        String number = str(props, "addr_housenumber", "addr:housenumber");
        if (number != null) tags.put("addr:housenumber", number);
        String street = str(props, "addr_street", "addr:street");
        if (street != null) tags.put("addr:street", street);
        if (number == null) tags.put("building", "yes");
      }
      // ── OpenMapTiles ──
      case "place" -> {
        if (cls == null || "continent".equals(cls)) return null;
        tags.put("place", cls);
        String iso = str(props, "iso_a2");
        if (iso != null && "country".equals(cls)) tags.put("ISO3166-1", iso);
      }
      case "poi" -> poi(tags, subclass != null ? subclass : cls);
      case "transportation_name" -> {
        String c = cls == null ? "road" : cls;
        if (Set.of("rail", "transit").contains(c)) {
          tags.put("railway", subclass != null ? subclass : "rail");
        } else {
          tags.put(
              "highway",
              Set.of("minor", "service").contains(c) && subclass != null
                  ? subclass
                  : "minor".equals(c) ? "residential" : c);
        }
      }
      case "housenumber" -> {
        String number = str(props, "housenumber");
        if (number == null) return null;
        tags.put("addr:housenumber", number);
      }
      case "water_name" -> water(tags, cls);
      case "waterway" -> tags.put("waterway", cls != null ? cls : "river");
      case "mountain_peak" -> {
        tags.put("natural", cls != null ? cls : "peak");
        copy(props, tags, "ele");
      }
      case "aerodrome_label" -> tags.put("aeroway", "aerodrome");
      case "park" ->
          tags.put("leisure", cls != null && cls.contains("nature") ? "nature_reserve" : "park");
      default -> {
        // Unknown schema: keep named features under the layer's name.
        String value = kind != null ? kind : cls != null ? cls : "yes";
        tags.put(layer, value);
      }
    }
    if (!tags.containsKey("name") && !tags.containsKey("addr:housenumber")) return null;
    return tags;
  }

  private static void poi(Map<String, String> tags, String value) {
    String v = value == null ? "yes" : value;
    tags.put(KEY_FOR_VALUE.getOrDefault(v, "amenity"), v);
  }

  private static void water(Map<String, String> tags, String kind) {
    String k = kind == null ? "water" : kind;
    switch (k) {
      case "river", "stream", "canal", "drain", "ditch" -> tags.put("waterway", k);
      case "bay", "strait" -> tags.put("natural", k);
      default -> tags.put("natural", "water");
    }
  }

  /** {@code name}, {@code name:xx} and OpenMapTiles' {@code name_xx} as OSM name tags. */
  private static void names(Map<String, Object> props, Map<String, String> tags) {
    for (Map.Entry<String, Object> e : props.entrySet()) {
      if (!(e.getValue() instanceof String v) || v.isBlank()) continue;
      String k = e.getKey();
      if (k.equals("name") || k.startsWith("name:")) {
        tags.put(k, v);
      } else if (k.equals("name_int")) {
        tags.put("int_name", v);
      } else if (k.matches("name_[a-z]{2}")) {
        tags.putIfAbsent("name:" + k.substring(5), v);
      }
    }
    tags.remove("name:latin");
    tags.remove("name:nonlatin");
  }

  private static void copy(Map<String, Object> props, Map<String, String> tags, String key) {
    Object v = props.get(key);
    if (v != null) tags.put(key, String.valueOf(v));
  }

  private static String str(Map<String, Object> props, String... keys) {
    for (String k : keys) {
      Object v = props.get(k);
      if (v != null && !String.valueOf(v).isBlank()) return String.valueOf(v);
    }
    return null;
  }
}
