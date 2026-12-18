package org.lockard.xyztilecache.geocoder;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.List;

/**
 * A region that answers {@code /nominatim/*} queries from a local gazetteer, persisted in {@code
 * geocoder-areas.json}. Its index lives in {@code {baseTileDir}/_geocoder/{id}/}.
 *
 * @param source where the gazetteer comes from
 * @param pbfUrl {@code PBF_URL}: the OSM extract to download (e.g. a Geofabrik file)
 * @param vectorLayerId {@code VECTOR_TILES}: the vector layer whose cached tiles are read
 * @param vectorMaxZoom {@code VECTOR_TILES}: the zoom read for all layers (default: the layer's max
 *     zoom, at most 14)
 * @param preloadId set while the area waits for the preload that fills its tiles
 * @param instanceId the instance that runs the area's build or the preload it waits for ({@code
 *     InstanceRegistry.id()}), set while it is queued, waiting or building; a build whose instance
 *     is gone was interrupted
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record GeocoderArea(
    @JsonProperty("id") String id,
    @JsonProperty("name") String name,
    @JsonProperty("bbox") GeoBox bbox,
    @JsonProperty("source") Source source,
    @JsonProperty("pbfUrl") String pbfUrl,
    @JsonProperty("vectorLayerId") String vectorLayerId,
    @JsonProperty("vectorMaxZoom") Integer vectorMaxZoom,
    @JsonProperty("allowedUsers") List<String> allowedUsers,
    @JsonProperty("allowedGroups") List<String> allowedGroups,
    @JsonProperty("status") Status status,
    @JsonProperty("error") String error,
    @JsonProperty("featureCount") long featureCount,
    @JsonProperty("builtAt") Instant builtAt,
    @JsonProperty("preloadId") String preloadId,
    @JsonProperty("instanceId") String instanceId) {

  /** Area ids are path segments: the layer-id charset. */
  public static final java.util.regex.Pattern SAFE_ID =
      org.lockard.xyztilecache.store.LayerStore.SAFE_LAYER_ID;

  public enum Source {
    PBF_URL,
    PBF_UPLOAD,
    VECTOR_TILES,
    OVERPASS
  }

  public enum Status {
    PENDING,
    BUILDING,
    READY,
    FAILED
  }

  public GeocoderArea {
    allowedUsers = allowedUsers == null ? List.of() : List.copyOf(allowedUsers);
    allowedGroups = allowedGroups == null ? List.of() : List.copyOf(allowedGroups);
    status = status == null ? Status.PENDING : status;
  }

  /** A new area as configured, not built yet. */
  public static GeocoderArea pending(
      String id,
      String name,
      GeoBox bbox,
      Source source,
      String pbfUrl,
      String vectorLayerId,
      Integer vectorMaxZoom,
      List<String> allowedUsers,
      List<String> allowedGroups) {
    return new GeocoderArea(
        id,
        name,
        bbox,
        source,
        pbfUrl,
        vectorLayerId,
        vectorMaxZoom,
        allowedUsers,
        allowedGroups,
        Status.PENDING,
        null,
        0,
        null,
        null,
        null);
  }

  /** This area's build state with {@code other}'s settings (name, bbox, source, ACL). */
  public GeocoderArea withSettingsOf(GeocoderArea other) {
    return other.withState(status, error, featureCount, builtAt, preloadId, instanceId);
  }

  /** A finished state (READY, FAILED) has no instance working on it any more. */
  public GeocoderArea withStatus(Status newStatus, String newError) {
    boolean finished = newStatus == Status.READY || newStatus == Status.FAILED;
    return withState(
        newStatus, newError, featureCount, builtAt, preloadId, finished ? null : instanceId);
  }

  public GeocoderArea built(long count, Instant at) {
    return withState(Status.READY, null, count, at, null, null);
  }

  public GeocoderArea withPreload(String newPreloadId) {
    return withState(status, error, featureCount, builtAt, newPreloadId, instanceId);
  }

  /** The area as worked on by the instance {@code newInstanceId}. */
  public GeocoderArea withInstance(String newInstanceId) {
    return withState(status, error, featureCount, builtAt, preloadId, newInstanceId);
  }

  /** Whether an instance is recorded as queuing, awaiting a preload for, or building the area. */
  public boolean inProgress() {
    return status == Status.BUILDING
        || (status == Status.PENDING && (preloadId != null || instanceId != null));
  }

  public GeocoderArea withBbox(GeoBox newBbox) {
    return withSettingsOf(
        pending(
            id,
            name,
            newBbox,
            source,
            pbfUrl,
            vectorLayerId,
            vectorMaxZoom,
            allowedUsers,
            allowedGroups));
  }

  /** The area as an upload area: its extract is the uploaded file, not a URL or a layer. */
  public GeocoderArea asUpload() {
    return withSettingsOf(
        pending(id, name, bbox, Source.PBF_UPLOAD, null, null, null, allowedUsers, allowedGroups));
  }

  public GeocoderArea withVectorMaxZoom(Integer zoom) {
    return withSettingsOf(
        pending(id, name, bbox, source, pbfUrl, vectorLayerId, zoom, allowedUsers, allowedGroups));
  }

  private GeocoderArea withState(
      Status newStatus,
      String newError,
      long count,
      Instant at,
      String newPreloadId,
      String newInstanceId) {
    return new GeocoderArea(
        id,
        name,
        bbox,
        source,
        pbfUrl,
        vectorLayerId,
        vectorMaxZoom,
        allowedUsers,
        allowedGroups,
        newStatus,
        newError,
        count,
        at,
        newPreloadId,
        newInstanceId);
  }

  /** Lon/lat bounding box. */
  public record GeoBox(
      @JsonProperty("west") double west,
      @JsonProperty("south") double south,
      @JsonProperty("east") double east,
      @JsonProperty("north") double north) {

    public boolean contains(double lat, double lon) {
      return lat >= south && lat <= north && lon >= west && lon <= east;
    }

    /** Whether {@code other} lies entirely inside this box. */
    public boolean covers(GeoBox other) {
      return other.west >= west
          && other.east <= east
          && other.south >= south
          && other.north <= north;
    }

    public boolean intersects(double[] lonLatBox) {
      return lonLatBox[0] <= east
          && lonLatBox[2] >= west
          && lonLatBox[1] <= north
          && lonLatBox[3] >= south;
    }

    /** Fails unless the box is a non-empty lon/lat range. */
    public GeoBox validated() {
      if (!(west >= -180
          && east <= 180
          && south >= -90
          && north <= 90
          && west < east
          && south < north)) {
        throw new IllegalArgumentException(
            "bbox must have -180 <= west < east <= 180 and -90 <= south < north <= 90.");
      }
      return this;
    }
  }
}
