package org.lockard.xyztilecache.store;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.lockard.xyztilecache.config.LayerConfig;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.elevation.DemEncoding;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.LayerChangedEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/** Persists the layer list to {@code layers.json} alongside the tile cache. */
@Component
public class LayerStore extends JsonFileStore<Layer> {

  private static final String LAYERS_FILE = "layers.json";
  private static final String LOCK_FILE = "layers.lock";

  /**
   * Allowed layer-id charset. Constrained so an id is always a safe single path segment — it is
   * used directly as the on-disk subdirectory under {@code baseTileDirectory}, so anything
   * containing {@code /}, {@code \}, or {@code ..} could traverse outside the cache root.
   */
  public static final java.util.regex.Pattern SAFE_LAYER_ID =
      java.util.regex.Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");

  private final XyzConfiguration configuration;
  private final ApplicationEventPublisher eventPublisher;

  private final Map<String, Layer> layers = new ConcurrentHashMap<>();

  public LayerStore(
      XyzConfiguration configuration,
      ObjectMapper objectMapper,
      ApplicationEventPublisher eventPublisher) {
    super(configuration, objectMapper);
    this.configuration = configuration;
    this.eventPublisher = eventPublisher;
  }

  // ── Cross-instance sync ───────────────────────────────────────────────────

  @Scheduled(fixedDelayString = "${xyz.layerSyncSeconds:10}000")
  public void syncLayers() {
    syncIfChanged();
  }

  // ── CRUD ──────────────────────────────────────────────────────────────────

  /** The layers by id; a read-only view (change them with add/update/removeLayer). */
  public Map<String, Layer> getLayers() {
    return Collections.unmodifiableMap(layers);
  }

  public Optional<Layer> getLayer(String id) {
    if (id == null) return Optional.empty();
    return Optional.ofNullable(this.layers.get(id));
  }

  public void addLayer(Layer layer) throws IOException {
    validateLayer(layer);
    String id = layer.effectiveId();
    withLockedReloadAndWrite(
        () -> {
          if (this.layers.containsKey(id)) {
            throw new LayerAlreadyExistsException("Layer '" + id + "' already exists.");
          }
          this.layers.put(id, layer);
        });
    logger.info("Added layer '{}'.", id);
    eventPublisher.publishEvent(LayerChangedEvent.added(layer));
  }

  public void updateLayer(String id, Layer layer) throws IOException {
    Layer reidentified = layer.withId(id);
    validateLayer(reidentified);
    Layer[] before = new Layer[1];
    withLockedReloadAndWrite(
        () -> {
          Layer existing = this.layers.get(id);
          if (existing == null) {
            throw new NoSuchElementException("Layer '" + id + "' not found.");
          }
          this.layers.put(id, reidentified);
          before[0] = existing;
        });
    logger.info("Updated layer '{}'.", id);
    eventPublisher.publishEvent(LayerChangedEvent.updated(before[0], reidentified));
  }

  public void removeLayer(String id) throws IOException {
    Layer[] removed = new Layer[1];
    withLockedReloadAndWrite(
        () -> {
          removed[0] = this.layers.remove(id);
          if (removed[0] == null) {
            throw new NoSuchElementException("Layer '" + id + "' not found.");
          }
        });
    logger.info("Removed layer '{}'.", id);
    eventPublisher.publishEvent(LayerChangedEvent.removed(removed[0]));
  }

  /**
   * Announces that the layer's files changed while its definition did not (tiles purged or
   * imported, a style re-imported, an archive added), so that everything held in memory of them is
   * dropped and read again. Does nothing for an unknown layer.
   */
  public void contentChanged(String id) {
    getLayer(id)
        .ifPresent(layer -> eventPublisher.publishEvent(LayerChangedEvent.contentChanged(layer)));
  }

  // ── JsonFileStore hooks ───────────────────────────────────────────────────

  @Override
  protected String fileName() {
    return LAYERS_FILE;
  }

  @Override
  protected String lockFileName() {
    return LOCK_FILE;
  }

  @Override
  protected TypeReference<List<Layer>> listTypeRef() {
    return new TypeReference<>() {};
  }

  @Override
  protected List<Layer> snapshot() {
    return new ArrayList<>(this.layers.values());
  }

  @Override
  protected void applyLoaded(List<Layer> loaded) {
    this.layers.clear();
    loaded.forEach(l -> this.layers.put(l.effectiveId(), l));
  }

  @Override
  protected void seed() {
    LayerConfig.parse(configuration.getLayers(), objectMapper)
        .forEach(l -> this.layers.put(l.effectiveId(), l));
  }

  /**
   * Another instance changed {@code layers.json}: tells this one everything that differs, as remote
   * events, so that what it holds in memory follows (the files are the other instance's work).
   */
  @Override
  protected void onReloaded(List<Layer> previousSnapshot) {
    Map<String, Layer> before = new HashMap<>();
    previousSnapshot.forEach(l -> before.put(l.effectiveId(), l));
    before.forEach(
        (id, old) -> {
          Layer updated = this.layers.get(id);
          if (updated == null) {
            publishRemote(LayerChangedEvent.removed(old));
          } else if (!updated.equals(old)) {
            publishRemote(LayerChangedEvent.updated(old, updated));
          }
        });
    this.layers.forEach(
        (id, layer) -> {
          if (!before.containsKey(id)) {
            publishRemote(LayerChangedEvent.added(layer));
          }
        });
  }

  private void publishRemote(LayerChangedEvent event) {
    logger.info("Layer '{}' changed on another instance ({}).", event.layerId(), event.kind());
    eventPublisher.publishEvent(event.remotely());
  }

  // ── Helpers ───────────────────────────────────────────────────────────────

  private static void validateLayer(Layer layer) {
    if (layer.effectiveId() == null || layer.effectiveId().isBlank()) {
      throw new IllegalArgumentException("Layer id must not be blank.");
    }
    if (!SAFE_LAYER_ID.matcher(layer.effectiveId()).matches()) {
      throw new IllegalArgumentException(
          "Layer id must be 1-64 chars of letters, digits, '.', '-' or '_' "
              + "(starting with a letter or digit).");
    }
    if (!layer.storesOwnTiles() && (layer.urlTemplate() == null || layer.urlTemplate().isBlank())) {
      throw new IllegalArgumentException("Layer urlTemplate must not be blank.");
    }
    if (!DemEncoding.isValid(layer.demEncodingName())) {
      throw new IllegalArgumentException(
          "Layer encoding must be 'terrarium' or 'mapbox' (or omitted).");
    }
    if (layer.demSourceResolution() != null) {
      layer.demSourceResolution().validate();
    }
  }
}
