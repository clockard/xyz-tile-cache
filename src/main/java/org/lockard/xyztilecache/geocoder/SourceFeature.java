package org.lockard.xyztilecache.geocoder;

import java.util.Map;

/**
 * One named feature from any source, in the geocoder's single data model: OSM-style tags and a
 * lon/lat geometry. Every reader produces these; {@link GazetteerPipeline} does the rest.
 *
 * @param key stable identity: {@code N123}/{@code W45}/{@code R6} for OSM objects, {@code X<hex>}
 *     for features without OSM ids
 * @param contextOnly gives addresses their context (a city or country label just outside the area)
 *     but is not itself indexed
 */
public record SourceFeature(
    String key, Map<String, String> tags, Geometry geometry, boolean contextOnly) {

  public SourceFeature(String key, Map<String, String> tags, Geometry geometry) {
    this(key, tags, geometry, false);
  }
}
