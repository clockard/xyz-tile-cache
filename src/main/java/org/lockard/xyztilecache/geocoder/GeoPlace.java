package org.lockard.xyztilecache.geocoder;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;

/**
 * One searchable gazetteer entry, as indexed and as answered.
 *
 * @param key stable identity: {@code N123}/{@code W45}/{@code R6} for OSM objects, {@code X<hex>}
 *     for features harvested from vector tiles (which carry no reliable OSM id)
 * @param cls Nominatim {@code class} (the OSM key, e.g. {@code amenity})
 * @param type Nominatim {@code type} (the OSM value, e.g. {@code cafe})
 * @param name default name; null for a bare address (house number only)
 * @param names every name tag ({@code name}, {@code name:xx}, {@code alt_name}, ...)
 * @param address Nominatim address parts, finest first; the first entry is the place itself (keyed
 *     by {@link #addressType}) unless it has no name
 * @param addressType the address key the place itself fills ({@code road}, {@code city}, ...)
 * @param bbox {@code [minLat, maxLat, minLon, maxLon]}, Nominatim's order
 * @param layer Nominatim layer: {@code address}, {@code poi}, {@code railway}, {@code natural} or
 *     {@code manmade}
 * @param geometry simplified geometry, null when only the point is known
 */
public record GeoPlace(
    String key,
    String cls,
    String type,
    String name,
    Map<String, String> names,
    Map<String, String> address,
    String addressType,
    Map<String, String> extratags,
    double lat,
    double lon,
    double[] bbox,
    int placeRank,
    double importance,
    String countryCode,
    String layer,
    Geometry geometry) {

  /** {@code node}/{@code way}/{@code relation}, or null for a harvested feature. */
  public String osmType() {
    return switch (key.charAt(0)) {
      case 'N' -> "node";
      case 'W' -> "way";
      case 'R' -> "relation";
      default -> null;
    };
  }

  /** The OSM id, or null for a harvested feature. */
  public Long osmId() {
    return osmType() == null ? null : Long.parseLong(key.substring(1));
  }

  /** Nominatim-style integer id: a hash of {@link #key}, stable across rebuilds and areas. */
  public long placeId() {
    return placeId(key);
  }

  public static long placeId(String key) {
    try {
      byte[] d = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
      long v = 0;
      for (int i = 0; i < 7; i++) {
        v = (v << 8) | (d[i] & 0xff);
      }
      // 53 bits: a safe integer in JavaScript clients.
      return (v & ((1L << 53) - 1)) | 1L;
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The name in {@code languages} order ({@code name:xx}), else the default name. */
  public String localName(java.util.List<String> languages) {
    if (names != null) {
      for (String lang : languages) {
        String n = names.get("name:" + lang);
        if (n != null) return n;
      }
    }
    return name;
  }

  public GeoPlace withAddress(Map<String, String> newAddress) {
    return new GeoPlace(
        key,
        cls,
        type,
        name,
        names,
        newAddress,
        addressType,
        extratags,
        lat,
        lon,
        bbox,
        placeRank,
        importance,
        countryCode,
        layer,
        geometry);
  }
}
