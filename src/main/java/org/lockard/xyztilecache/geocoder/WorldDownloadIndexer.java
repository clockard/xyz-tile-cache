package org.lockard.xyztilecache.geocoder;

import java.io.IOException;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.InitDownloadFinishedEvent;
import org.lockard.xyztilecache.model.Layer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Makes a vector layer's world-wide startup download ({@code initZoom}) searchable: area {@code
 * {layer}-world}, harvested at the download's zoom with the layer's ACL, created or rebuilt when
 * the download is newer than its index. Off with {@code xyz.geocoder.indexInitDownloads=false}.
 */
@Component
public class WorldDownloadIndexer {

  private static final Logger LOGGER = LoggerFactory.getLogger(WorldDownloadIndexer.class);

  /** The whole Web Mercator world. */
  static final GeocoderArea.GeoBox WORLD = new GeocoderArea.GeoBox(-180, -85.0511, 180, 85.0511);

  private final XyzConfiguration configuration;
  private final GeocoderAreaStore store;
  private final GeocoderBuildService builds;
  private final VectorTilesConnector vector;

  public WorldDownloadIndexer(
      XyzConfiguration configuration,
      GeocoderAreaStore store,
      GeocoderBuildService builds,
      VectorTilesConnector vector) {
    this.configuration = configuration;
    this.store = store;
    this.builds = builds;
    this.vector = vector;
  }

  /** The area made from {@code layerId}'s world-wide startup download. */
  static String worldAreaId(String layerId) {
    String id = layerId.length() > 58 ? layerId.substring(0, 58) : layerId;
    return id + "-world";
  }

  @EventListener
  public void onInitDownload(InitDownloadFinishedEvent event) {
    XyzConfiguration.Geocoder settings = configuration.getGeocoder();
    if (!settings.isEnabled() || !settings.isIndexInitDownloads()) return;
    Layer layer = event.layer();
    if (!vector.isVector(layer)) return;
    String id = worldAreaId(layer.effectiveId());
    try {
      GeocoderArea existing = store.find(id).orElse(null);
      if (existing != null) {
        boolean current =
            existing.builtAt() != null
                && !existing.builtAt().isBefore(event.dataTime())
                && Integer.valueOf(event.zoom()).equals(existing.vectorMaxZoom());
        if (current || builds.isBuilding(id)) return;
        store.update(
            id,
            a ->
                new GeocoderArea(
                    a.id(),
                    a.name(),
                    a.bbox(),
                    a.source(),
                    a.pbfUrl(),
                    a.vectorLayerId(),
                    event.zoom(),
                    a.allowedUsers(),
                    a.allowedGroups(),
                    a.status(),
                    a.error(),
                    a.featureCount(),
                    a.builtAt(),
                    a.preloadId()));
        LOGGER.info("Rebuilding geocoder area '{}' from the newer world download.", id);
      } else {
        String name = (layer.name() == null ? layer.effectiveId() : layer.name()) + " (world)";
        store.add(
            builds.validate(
                new GeocoderArea(
                    id,
                    name,
                    WORLD,
                    GeocoderArea.Source.VECTOR_TILES,
                    null,
                    layer.effectiveId(),
                    event.zoom(),
                    layer.allowedUsers(),
                    layer.allowedGroups(),
                    GeocoderArea.Status.PENDING,
                    null,
                    0,
                    null,
                    null)));
        LOGGER.info(
            "Indexing the world download of '{}' as geocoder area '{}'.", layer.effectiveId(), id);
      }
      builds.build(id);
    } catch (IOException | RuntimeException e) {
      LOGGER.warn(
          "Could not index the world download of '{}': {}", layer.effectiveId(), e.getMessage());
    }
  }
}
