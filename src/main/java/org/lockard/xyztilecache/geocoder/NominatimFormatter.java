package org.lockard.xyztilecache.geocoder;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Nominatim's response shapes: {@code json}, {@code jsonv2}, {@code geojson}, {@code geocodejson}.
 */
public final class NominatimFormatter {

  private NominatimFormatter() {}

  public enum Format {
    JSON,
    JSONV2,
    GEOJSON,
    GEOCODEJSON;

    /**
     * @throws IllegalArgumentException for {@code xml} and anything unknown
     */
    public static Format parse(String value, Format fallback) {
      if (value == null || value.isBlank()) return fallback;
      return switch (value.trim().toLowerCase(Locale.ROOT)) {
        case "json" -> JSON;
        case "jsonv2" -> JSONV2;
        case "geojson" -> GEOJSON;
        case "geocodejson" -> GEOCODEJSON;
        default ->
            throw new IllegalArgumentException(
                "Parameter 'format': must be one of json, jsonv2, geojson, geocodejson.");
      };
    }

    public String parameter() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /** What to include, and in which language. */
  public record Options(
      Format format,
      boolean addressDetails,
      boolean extraTags,
      boolean nameDetails,
      boolean polygonGeojson,
      List<String> languages,
      String query,
      String licence) {}

  /** A list answer ({@code /search}, {@code /lookup}). */
  public static Object list(List<GeoPlace> places, Options o) {
    return switch (o.format()) {
      case JSON, JSONV2 -> places.stream().map(p -> jsonPlace(p, o)).toList();
      case GEOJSON -> geojson(places, o);
      case GEOCODEJSON -> geocodejson(places, o);
    };
  }

  /** A single answer ({@code /reverse}); Nominatim's error object when nothing was found. */
  public static Object single(Optional<GeoPlace> place, Options o) {
    if (place.isEmpty()) {
      return Map.of("error", "Unable to geocode");
    }
    return switch (o.format()) {
      case JSON, JSONV2 -> jsonPlace(place.get(), o);
      case GEOJSON -> geojson(List.of(place.get()), o);
      case GEOCODEJSON -> geocodejson(List.of(place.get()), o);
    };
  }

  /** Nominatim's error body. */
  public static Map<String, Object> error(int code, String message) {
    Map<String, Object> inner = new LinkedHashMap<>();
    inner.put("code", code);
    inner.put("message", message);
    return Map.of("error", inner);
  }

  static Map<String, Object> jsonPlace(GeoPlace p, Options o) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("place_id", p.placeId());
    m.put("licence", o.licence());
    if (p.osmType() != null) {
      m.put("osm_type", p.osmType());
      m.put("osm_id", p.osmId());
    }
    m.put("lat", coord(p.lat()));
    m.put("lon", coord(p.lon()));
    m.put(o.format() == Format.JSONV2 ? "category" : "class", p.cls());
    m.put("type", p.type());
    m.put("place_rank", p.placeRank());
    m.put("importance", round(p.importance()));
    m.put("addresstype", p.addressType());
    m.put("name", nameOf(p, o));
    m.put("display_name", displayName(p, o));
    if (o.addressDetails()) m.put("address", address(p, o));
    if (o.extraTags()) m.put("extratags", p.extratags());
    if (o.nameDetails()) m.put("namedetails", p.names());
    double[] b = p.bbox();
    m.put("boundingbox", List.of(coord(b[0]), coord(b[1]), coord(b[2]), coord(b[3])));
    if (o.polygonGeojson() && p.geometry() != null) m.put("geojson", p.geometry().toGeoJson());
    return m;
  }

  private static Map<String, Object> geojson(List<GeoPlace> places, Options o) {
    List<Object> features = new ArrayList<>();
    for (GeoPlace p : places) {
      Map<String, Object> props = new LinkedHashMap<>();
      props.put("place_id", p.placeId());
      if (p.osmType() != null) {
        props.put("osm_type", p.osmType());
        props.put("osm_id", p.osmId());
      }
      props.put("place_rank", p.placeRank());
      props.put("category", p.cls());
      props.put("type", p.type());
      props.put("importance", round(p.importance()));
      props.put("addresstype", p.addressType());
      props.put("name", nameOf(p, o));
      props.put("display_name", displayName(p, o));
      if (o.addressDetails()) props.put("address", address(p, o));
      if (o.extraTags()) props.put("extratags", p.extratags());
      if (o.nameDetails()) props.put("namedetails", p.names());
      Map<String, Object> f = new LinkedHashMap<>();
      f.put("type", "Feature");
      f.put("properties", props);
      double[] b = p.bbox();
      f.put("bbox", List.of(b[2], b[0], b[3], b[1]));
      f.put("geometry", geometry(p, o));
      features.add(f);
    }
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("type", "FeatureCollection");
    out.put("licence", o.licence());
    out.put("features", features);
    return out;
  }

  private static Map<String, Object> geocodejson(List<GeoPlace> places, Options o) {
    List<Object> features = new ArrayList<>();
    for (GeoPlace p : places) {
      Map<String, Object> g = new LinkedHashMap<>();
      g.put("place_id", p.placeId());
      if (p.osmType() != null) {
        g.put("osm_type", p.osmType().substring(0, 1).toUpperCase(Locale.ROOT));
        g.put("osm_id", p.osmId());
      }
      g.put("osm_key", p.cls());
      g.put("osm_value", p.type());
      g.put("type", geocodeType(p));
      g.put("label", displayName(p, o));
      String name = nameOf(p, o);
      if (name != null && !name.isEmpty()) g.put("name", name);
      Map<String, String> a = p.address();
      putIf(g, "housenumber", a.get("house_number"));
      putIf(g, "street", a.get("road"));
      putIf(g, "locality", first(a, "neighbourhood", "quarter", "hamlet"));
      putIf(g, "district", first(a, "suburb", "borough", "city_district"));
      putIf(g, "postcode", a.get("postcode"));
      putIf(g, "city", first(a, "city", "town", "village", "municipality"));
      putIf(g, "county", a.get("county"));
      putIf(g, "state", a.get("state"));
      putIf(g, "country", a.get("country"));
      putIf(g, "country_code", a.get("country_code"));
      if (o.extraTags()) g.put("extra", p.extratags());
      Map<String, Object> f = new LinkedHashMap<>();
      f.put("type", "Feature");
      f.put("properties", Map.of("geocoding", g));
      f.put("geometry", geometry(p, o));
      features.add(f);
    }
    Map<String, Object> geocoding = new LinkedHashMap<>();
    geocoding.put("version", "0.1.0");
    geocoding.put("attribution", o.licence());
    geocoding.put("licence", "ODbL");
    if (o.query() != null) geocoding.put("query", o.query());
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("type", "FeatureCollection");
    out.put("geocoding", geocoding);
    out.put("features", features);
    return out;
  }

  private static String geocodeType(GeoPlace p) {
    int r = p.placeRank();
    if (r <= 4) return "country";
    if (r <= 9) return "state";
    if (r <= 12) return "county";
    if (r <= 16) return "city";
    if (r <= 21) return "district";
    if (r <= 25) return "locality";
    if (r <= 27) return "street";
    return "house";
  }

  private static Map<String, Object> geometry(GeoPlace p, Options o) {
    if (o.polygonGeojson() && p.geometry() != null) return p.geometry().toGeoJson();
    return new Geometry.Point(p.lon(), p.lat()).toGeoJson();
  }

  /** The place's own name in the requested language; "" for a bare address, as Nominatim. */
  static String nameOf(GeoPlace p, Options o) {
    String n = p.localName(o.languages());
    return n == null ? "" : n;
  }

  /** Address parts with the place's own entry localized. */
  private static Map<String, String> address(GeoPlace p, Options o) {
    Map<String, String> out = new LinkedHashMap<>(p.address());
    String local = p.localName(o.languages());
    if (local != null && p.addressType() != null && out.containsKey(p.addressType())) {
      out.put(p.addressType(), local);
    }
    return out;
  }

  /** The address values finest first, without repeats or the country code. */
  static String displayName(GeoPlace p, Options o) {
    List<String> parts = new ArrayList<>();
    String local = p.localName(o.languages());
    if (local != null) parts.add(local);
    for (Map.Entry<String, String> e : p.address().entrySet()) {
      if ("country_code".equals(e.getKey())) continue;
      if (e.getKey().equals(p.addressType()) && e.getValue().equals(p.name())) continue;
      if (!parts.isEmpty() && parts.getLast().equals(e.getValue())) continue;
      parts.add(e.getValue());
    }
    return String.join(", ", parts);
  }

  private static String first(Map<String, String> a, String... keys) {
    for (String k : keys) {
      if (a.get(k) != null) return a.get(k);
    }
    return null;
  }

  private static void putIf(Map<String, Object> m, String k, String v) {
    if (v != null) m.put(k, v);
  }

  private static String coord(double v) {
    return String.format(Locale.ROOT, "%.7f", v);
  }

  private static double round(double v) {
    return Math.round(v * 1e8) / 1e8;
  }
}
