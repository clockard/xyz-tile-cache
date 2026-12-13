package org.lockard.xyztilecache.elevation;

import java.util.ArrayList;
import java.util.List;

/** Google encoded polyline algorithm (precision 5), as accepted by OpenTopoData. */
public final class Polyline {

  private Polyline() {}

  public static List<LatLng> decode(String encoded) {
    List<LatLng> points = new ArrayList<>();
    int index = 0;
    int lat = 0;
    int lng = 0;
    int len = encoded.length();
    while (index < len) {
      int[] next = {index};
      lat += decodeValue(encoded, next);
      lng += decodeValue(encoded, next);
      index = next[0];
      points.add(new LatLng(lat / 1e5, lng / 1e5));
    }
    return points;
  }

  private static int decodeValue(String s, int[] pos) {
    int result = 0;
    int shift = 0;
    int b;
    do {
      if (pos[0] >= s.length()) {
        throw new ElevationRequestException("Invalid polyline: truncated.");
      }
      b = s.charAt(pos[0]++) - 63;
      if (b < 0 || b > 63) {
        throw new ElevationRequestException("Invalid polyline character.");
      }
      if (shift > 30) {
        throw new ElevationRequestException("Invalid polyline: value too long.");
      }
      result |= (b & 0x1f) << shift;
      shift += 5;
    } while (b >= 0x20);
    return (result & 1) != 0 ? ~(result >> 1) : (result >> 1);
  }

  public static String encode(List<LatLng> points) {
    StringBuilder sb = new StringBuilder();
    long prevLat = 0;
    long prevLng = 0;
    for (LatLng p : points) {
      long lat = Math.round(p.lat() * 1e5);
      long lng = Math.round(p.lng() * 1e5);
      encodeValue(lat - prevLat, sb);
      encodeValue(lng - prevLng, sb);
      prevLat = lat;
      prevLng = lng;
    }
    return sb.toString();
  }

  private static void encodeValue(long v, StringBuilder sb) {
    long value = v < 0 ? ~(v << 1) : (v << 1);
    while (value >= 0x20) {
      sb.append((char) ((0x20 | (value & 0x1f)) + 63));
      value >>= 5;
    }
    sb.append((char) (value + 63));
  }
}
