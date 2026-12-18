package org.lockard.xyztilecache.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.lockard.xyztilecache.elevation.DemEncoding;

/**
 * Polymorphic layer model. Each source type is a concrete record with only the fields it actually
 * uses. Wire format (JSON / layers.json) stays flat: the {@code sourceType} property discriminates
 * which record to deserialize into.
 */
@JsonTypeInfo(
    use = JsonTypeInfo.Id.NAME,
    include = JsonTypeInfo.As.EXISTING_PROPERTY,
    property = "sourceType",
    visible = true,
    defaultImpl = XyzLayer.class)
@JsonSubTypes({
  @JsonSubTypes.Type(value = XyzLayer.class, name = "XYZ"),
  @JsonSubTypes.Type(value = WmtsRestLayer.class, name = "WMTS_REST"),
  @JsonSubTypes.Type(value = WmtsKvpLayer.class, name = "WMTS_KVP"),
  @JsonSubTypes.Type(value = WmsLayer.class, name = "WMS"),
  @JsonSubTypes.Type(value = LocalLayer.class, name = "LOCAL"),
  @JsonSubTypes.Type(value = StyleLayer.class, name = "STYLE"),
  // Two names for one type: PMTILES is what this writes, VECTOR_PMTILES is what layers.json files
  // and configs written before raster archives were supported still say.
  @JsonSubTypes.Type(
      value = PmtilesLayer.class,
      names = {"PMTILES", "VECTOR_PMTILES"}),
})
public sealed interface Layer permits FetchedLayer, LocalLayer, PmtilesLayer, StyleLayer {

  enum SourceType {
    XYZ,
    WMTS_REST,
    WMTS_KVP,
    WMS,
    LOCAL,
    /** A PMTiles archive, holding vector or raster tiles as its header declares. */
    PMTILES,
    /** A MapLibre style: assets and tile sources cached, drawn on demand by the renderer. */
    STYLE
  }

  enum RequestStrategy {
    PROCEED,
    RETRY,
    BLOCK
  }

  // ── Common fields (all records expose these) ────────────────────────────────

  String id();

  String name();

  String attribution();

  int maxZoom();

  int initZoom();

  int tileExpirationMinutes();

  List<String> allowedUsers();

  List<String> allowedGroups();

  @JsonProperty("urlTemplate")
  String urlTemplate();

  @JsonProperty("sourceType")
  SourceType sourceType();

  /**
   * Upstream and disk policy (rate limits, preloads, cache quota); null when the layer has none.
   * Only layers that fetch tiles (XYZ, WMTS, WMS, STYLE) carry one. Prefer {@link
   * #effectivePolicy()}.
   */
  default LayerPolicy policy() {
    return null;
  }

  /** {@link #policy()}, or {@link LayerPolicy#DEFAULT} when the layer has none. */
  @JsonIgnore
  default LayerPolicy effectivePolicy() {
    return LayerPolicy.orDefault(policy());
  }

  /** Returns a copy of this layer with the given id. Used when a path id overrides a body id. */
  Layer withId(String newId);

  // ── Derived / per-type behavior ─────────────────────────────────────────────

  /** File-system extension (without dot) for tiles stored under this layer's directory. */
  @JsonIgnore
  String tileFileExtension();

  /** Lowest zoom this layer serves; requests below it return 404 without touching the source. */
  @JsonIgnore
  default int effectiveMinZoom() {
    return 0;
  }

  /**
   * True when this layer's cached tiles are raw vector tiles (MVT) rather than images. PMTiles
   * layers answer from their archive header instead (see {@code PmtilesManager}).
   */
  @JsonIgnore
  default boolean isVectorTiles() {
    return false;
  }

  /**
   * Raw elevation encoding name ({@code terrarium} / {@code mapbox}) as configured, or null when
   * the layer is not a DEM. Prefer {@link #demEncoding()}.
   */
  @JsonIgnore
  default String demEncodingName() {
    return null;
  }

  /**
   * For an elevation layer, the resolution range of the data behind its tiles (configured, or
   * recorded at upload); null when unknown.
   */
  @JsonIgnore
  default ResolutionRange demSourceResolution() {
    return null;
  }

  /** The elevation encoding of this layer's tiles; empty when it is not a DEM layer. */
  @JsonIgnore
  default Optional<DemEncoding> demEncoding() {
    return DemEncoding.parse(demEncodingName());
  }

  /**
   * Everything that changes the upstream request: the layer's type, its URL and every other setting
   * the request for a tile is built from (an XYZ layer's {@code scheme} and {@code format}, a WMS
   * layer's layers, styles, format, version, ...). When it changes, the layer's data came from
   * another request and is removed ({@code UPDATED_SOURCE}); any other edit (name, ACL, policy,
   * zoom range, expiry, ...) is {@code UPDATED_METADATA} and keeps it.
   *
   * <p>Two settings that reach the request are left out on purpose. The time settings ({@code
   * timeFormat}, {@code wmsTime}, {@code wmtsTime}) only say how "now" is sent: such tiles change
   * with time whatever the spelling, and {@code tileExpirationMinutes} is what renews them. {@code
   * headers} carry credentials: replacing a key must not empty the cache.
   *
   * <p>{@code LayerSourceKeyTest} lists every field of the fetched layer types on one side or the
   * other; a new field must be added there.
   */
  @JsonIgnore
  default List<Object> sourceKey() {
    return java.util.Arrays.asList(sourceType(), urlTemplate());
  }

  /**
   * TileJSON metadata about the source (tile size, bounds, vector layers, ...); null when the layer
   * has none. Only XYZ layers carry it.
   */
  default TileSourceInfo sourceInfo() {
    return null;
  }

  /**
   * True when the layer's tiles are its data rather than a cache of a source: uploaded tiles
   * (LOCAL) and PMTiles archives. Such tiles need no source URL, are never evicted, and are served
   * as immutable.
   */
  @JsonIgnore
  default boolean storesOwnTiles() {
    return false;
  }

  /** Falls back to {@link #name()} when id is blank, matching legacy YAML configs. */
  @JsonIgnore
  default String effectiveId() {
    return (id() != null && !id().isBlank()) ? id() : name();
  }

  @JsonIgnore
  default boolean isPublic() {
    return allowedUsers().isEmpty() && allowedGroups().isEmpty();
  }

  /** True if the source URL needs a time substitution at request time. */
  @JsonIgnore
  default boolean doesUrlHaveTime() {
    return urlTemplate() != null && urlTemplate().contains("{time}");
  }

  /** Optional HTTP headers to attach to upstream requests. Empty for layers that don't fetch. */
  default Map<String, String> headers() {
    return Map.of();
  }

  /** Format string for the {@code {time}} substitution. */
  default String timeFormat() {
    return "yyyy-MM-dd'T'HH:mm:ss'Z'";
  }
}
