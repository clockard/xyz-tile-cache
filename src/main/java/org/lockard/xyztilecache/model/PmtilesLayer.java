package org.lockard.xyztilecache.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * PMTiles layer: serves MVT or raster tiles from a local or remote {@code .pmtiles} archive. A
 * non-null {@code encoding} ({@code terrarium} or {@code mapbox}) marks a raster archive as
 * elevation data.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record PmtilesLayer(
    @JsonProperty("id") String id,
    @JsonProperty("name") String name,
    @JsonProperty("urlTemplate") String urlTemplate,
    @JsonProperty("attribution") String attribution,
    @JsonProperty("maxZoom") int maxZoom,
    @JsonProperty("initZoom") int initZoom,
    @JsonProperty("tileExpirationMinutes") int tileExpirationMinutes,
    @JsonProperty("allowedUsers") List<String> allowedUsers,
    @JsonProperty("allowedGroups") List<String> allowedGroups,
    @JsonProperty("encoding") String encoding,
    @JsonProperty("sourceResolution") ResolutionRange sourceResolution)
    implements Layer {
  // Every component is annotated explicitly: Jackson 3 links a record component to its
  // @JsonIgnore'd legacy alias getter in Layer (getId() etc.) and would drop it on read.

  public PmtilesLayer {
    // JSON API callers may omit maxZoom (primitive default 0), which would 404 every z>0 tile.
    if (maxZoom <= 0) maxZoom = 15;
    allowedUsers = allowedUsers == null ? List.of() : List.copyOf(allowedUsers);
    allowedGroups = allowedGroups == null ? List.of() : List.copyOf(allowedGroups);
  }

  /** Archive without an elevation encoding. */
  public PmtilesLayer(
      String id,
      String name,
      String urlTemplate,
      String attribution,
      int maxZoom,
      int initZoom,
      int tileExpirationMinutes,
      List<String> allowedUsers,
      List<String> allowedGroups) {
    this(
        id,
        name,
        urlTemplate,
        attribution,
        maxZoom,
        initZoom,
        tileExpirationMinutes,
        allowedUsers,
        allowedGroups,
        null);
  }

  /** Without a recorded source resolution. */
  public PmtilesLayer(
      String id,
      String name,
      String urlTemplate,
      String attribution,
      int maxZoom,
      int initZoom,
      int tileExpirationMinutes,
      List<String> allowedUsers,
      List<String> allowedGroups,
      String encoding) {
    this(
        id,
        name,
        urlTemplate,
        attribution,
        maxZoom,
        initZoom,
        tileExpirationMinutes,
        allowedUsers,
        allowedGroups,
        encoding,
        null);
  }

  @Override
  public String demEncodingName() {
    return encoding;
  }

  @Override
  public ResolutionRange demSourceResolution() {
    return sourceResolution;
  }

  @Override
  public SourceType sourceType() {
    return SourceType.PMTILES;
  }

  @Override
  public String tileFileExtension() {
    return "pbf";
  }

  @Override
  public PmtilesLayer withId(String newId) {
    return new PmtilesLayer(
        newId,
        name,
        urlTemplate,
        attribution,
        maxZoom,
        initZoom,
        tileExpirationMinutes,
        allowedUsers,
        allowedGroups,
        encoding,
        sourceResolution);
  }
}
