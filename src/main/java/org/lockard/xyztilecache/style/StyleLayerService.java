package org.lockard.xyztilecache.style;

import com.github.benmanes.caffeine.cache.LoadingCache;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.StyleLayer;
import org.lockard.xyztilecache.model.Tile;
import org.lockard.xyztilecache.pmtilessource.PmtilesManager;
import org.lockard.xyztilecache.store.LayerAlreadyExistsException;
import org.lockard.xyztilecache.store.LayerStore;
import org.lockard.xyztilecache.tools.FileOps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Creates, updates and refreshes STYLE layers. Each import ({@link StyleImporter}) goes into a
 * staging directory, which then replaces the files in the layer's own directory; one lock per layer
 * keeps those replacements from interleaving.
 */
@Service
public class StyleLayerService {

  private static final Logger LOGGER = LoggerFactory.getLogger(StyleLayerService.class);

  private final XyzConfiguration configuration;
  private final LayerStore layerStore;
  private final StyleFiles files;
  private final StyleImporter importer;
  private final ObjectMapper mapper;
  private final LoadingCache<Tile, byte[]> tileCache;
  private final PmtilesManager pmtilesManager;
  private final ApplicationEventPublisher events;

  /**
   * One lock per layer id: create, update, refresh and the startup import all delete and move files
   * in the layer's directory, and two of them interleaving would leave it half replaced.
   */
  private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();

  public StyleLayerService(
      XyzConfiguration configuration,
      LayerStore layerStore,
      StyleFiles files,
      StyleImporter importer,
      ObjectMapper mapper,
      LoadingCache<Tile, byte[]> tileCache,
      PmtilesManager pmtilesManager,
      ApplicationEventPublisher events) {
    this.events = events;
    this.tileCache = tileCache;
    this.pmtilesManager = pmtilesManager;
    this.configuration = configuration;
    this.layerStore = layerStore;
    this.files = files;
    this.importer = importer;
    this.mapper = mapper;
  }

  // ── Layer lifecycle ───────────────────────────────────────────────────────

  /**
   * Imports the style, then registers the layer. Nothing is registered or left on disk when the
   * import fails.
   */
  public StyleLayer create(StyleLayer layer) throws IOException {
    String id = layer.effectiveId();
    ReentrantLock lock = lockFor(id);
    lock.lock();
    try {
      if (layerStore.getLayer(id).isPresent()) {
        throw new LayerAlreadyExistsException("Layer '" + id + "' already exists.");
      }
      Path staging = stage(layer);
      try {
        layerStore.addLayer(layer);
        try {
          install(id, staging);
        } catch (IOException | RuntimeException e) {
          // Unregister again; removing the layer also deletes whatever install left behind.
          try {
            layerStore.removeLayer(id);
          } catch (IOException | RuntimeException suppressed) {
            e.addSuppressed(suppressed);
          }
          throw e;
        }
      } finally {
        FileOps.deleteTree(staging);
      }
      return layer;
    } finally {
      lock.unlock();
    }
  }

  /**
   * Updates a STYLE layer. A changed style URL re-imports the style and discards everything cached
   * for the old one; other changes (name, format, ACL, ...) keep all files.
   */
  public StyleLayer update(String id, StyleLayer layer) throws IOException {
    ReentrantLock lock = lockFor(id);
    lock.lock();
    try {
      return updateLocked(id, layer);
    } finally {
      lock.unlock();
    }
  }

  private StyleLayer updateLocked(String id, StyleLayer layer) throws IOException {
    Layer existing =
        layerStore
            .getLayer(id)
            .orElseThrow(() -> new NoSuchElementException("Layer '" + id + "' not found."));
    StyleLayer updated = layer.withId(id);
    if (existing instanceof StyleLayer old
        && existing.urlTemplate() != null
        && existing.urlTemplate().equals(updated.urlTemplate())) {
      layerStore.updateLayer(id, updated);
      if (!old.sameStyleAs(updated)) {
        // Same style, different sources: re-import, keeping the tiles of sources still included.
        refresh(id);
      }
      return updated;
    }
    Path staging = stage(updated);
    try {
      // A changed source wipes the layer's directory (TileWriter), then the new style moves in.
      layerStore.updateLayer(id, updated);
      install(id, staging);
    } finally {
      FileOps.deleteTree(staging);
    }
    return updated;
  }

  /**
   * Re-imports a STYLE layer's style from its URL. Cached tiles of sources whose URL did not change
   * are kept; the rest of the style's files are replaced.
   */
  public StyleManifest refresh(String id) throws IOException {
    ReentrantLock lock = lockFor(id);
    lock.lock();
    try {
      return refreshLocked(id);
    } finally {
      lock.unlock();
    }
  }

  private StyleManifest refreshLocked(String id) throws IOException {
    if (!(layerStore.getLayer(id).orElse(null) instanceof StyleLayer layer)) {
      throw new NoSuchElementException("Style layer '" + id + "' not found.");
    }
    Path staging = stage(layer);
    try {
      Path layerDir = files.layerDir(id);
      Optional<StyleManifest> old = files.manifest(id);
      StyleManifest fresh = readStagedManifest(staging);
      Map<String, String> oldTemplates = new HashMap<>();
      old.ifPresent(m -> m.allSources().forEach(s -> oldTemplates.put(s.dir(), s.urlTemplate())));
      Set<String> keep = new HashSet<>();
      for (StyleSource s : fresh.allSources()) {
        if (s.urlTemplate().equals(oldTemplates.get(s.dir()))) keep.add(s.dir());
      }
      // Replace everything except the kept sources' tiles (and archives).
      pmtilesManager.closeStyleSources(id);
      for (String name :
          List.of(
              StyleFiles.STYLE_JSON,
              StyleFiles.MANIFEST_JSON,
              StyleFiles.FONTS,
              StyleFiles.SPRITE,
              StyleFiles.DATA,
              StyleFiles.STYLES)) {
        FileOps.deleteTree(layerDir.resolve(name));
      }
      Path sourcesDir = layerDir.resolve(StyleFiles.SOURCES);
      if (Files.isDirectory(sourcesDir)) {
        try (var dirs = Files.list(sourcesDir)) {
          for (Path d : dirs.toList()) {
            if (!keep.contains(d.getFileName().toString())) FileOps.deleteTree(d);
          }
        }
      }
      StyleFiles.moveContents(staging, layerDir);
      files.invalidate(id);
      pmtilesManager.openStyleSources(layer);
      // Tiles of re-imported (changed or removed) sources must not be served from memory either.
      String prefix = id + StyleSource.SEPARATOR;
      tileCache
          .asMap()
          .keySet()
          .removeIf(
              t ->
                  t.layerId().startsWith(prefix)
                      && !keep.contains(t.layerId().substring(prefix.length())));
      // Nor tiles rendered from the old style.
      events.publishEvent(new StyleRefreshedEvent(id));
      return fresh;
    } finally {
      FileOps.deleteTree(staging);
    }
  }

  /** Imports every STYLE layer without a stored style (e.g. new YAML layers) after startup. */
  @EventListener(ApplicationReadyEvent.class)
  void importMissingOnStartup() {
    if (!configuration.getStyles().isImportOnStartup() || configuration.isOffline()) return;
    List<StyleLayer> missing =
        layerStore.getLayers().values().stream()
            .filter(l -> l instanceof StyleLayer)
            .map(l -> (StyleLayer) l)
            .filter(l -> files.manifest(l.effectiveId()).isEmpty())
            .toList();
    if (missing.isEmpty()) return;
    Thread.ofVirtual()
        .name("style-startup-import")
        .start(() -> missing.forEach(this::importExisting));
  }

  private void importExisting(StyleLayer layer) {
    String id = layer.effectiveId();
    ReentrantLock lock = lockFor(id);
    lock.lock();
    try {
      // Re-checked under the lock: the layer may have been removed, changed or imported meanwhile.
      if (!(layerStore.getLayers().get(id) instanceof StyleLayer current)
          || files.manifest(id).isPresent()) {
        return;
      }
      Path staging = stage(current);
      try {
        install(id, staging);
      } finally {
        FileOps.deleteTree(staging);
      }
    } catch (Exception e) {
      LOGGER.error("Failed to import style for layer '{}': {}", id, e.getMessage());
    } finally {
      lock.unlock();
    }
  }

  private ReentrantLock lockFor(String id) {
    return locks.computeIfAbsent(id, k -> new ReentrantLock());
  }

  /**
   * Moves a staged import into the layer's directory, replacing same-named entries, and opens the
   * style's PMTiles sources.
   */
  private void install(String id, Path staging) throws IOException {
    StyleFiles.moveContents(staging, files.layerDir(id));
    files.invalidate(id);
    if (layerStore.getLayers().get(id) instanceof StyleLayer layer) {
      pmtilesManager.openStyleSources(layer);
    }
  }

  private StyleManifest readStagedManifest(Path staging) throws IOException {
    try {
      return mapper.readValue(
          staging.resolve(StyleFiles.MANIFEST_JSON).toFile(), StyleManifest.class);
    } catch (JacksonException e) {
      throw new IOException(e.getMessage(), e);
    }
  }

  /** Imports into a new staging directory under the base tile directory and returns it. */
  private Path stage(StyleLayer layer) throws IOException {
    Path base = Paths.get(configuration.getBaseTileDirectory());
    Files.createDirectories(base);
    Path staging = Files.createTempDirectory(base, ".style-import-");
    try {
      importer.importInto(layer, staging);
      return staging;
    } catch (IOException | RuntimeException e) {
      FileOps.deleteTree(staging);
      throw e;
    }
  }
}
