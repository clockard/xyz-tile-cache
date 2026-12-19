package org.lockard.xyztilecache.pmtilessource;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.lockard.xyztilecache.cache.TileLayerResolver;
import org.lockard.xyztilecache.cache.TileStorage;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.LayerChangedEvent;
import org.lockard.xyztilecache.model.PmtilesLayer;
import org.lockard.xyztilecache.model.StyleLayer;
import org.lockard.xyztilecache.model.TileLayerId;
import org.lockard.xyztilecache.model.TileResult;
import org.lockard.xyztilecache.pmtiles.PmtilesReader;
import org.lockard.xyztilecache.pmtiles.PmtilesTileType;
import org.lockard.xyztilecache.pmtiles.RemotePmtilesReader;
import org.lockard.xyztilecache.service.HttpFetcher;
import org.lockard.xyztilecache.store.LayerStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

/**
 * The open PMTiles sources, one {@link PmtilesSource} per tile layer: each PMTILES layer, and each
 * {@code pmtiles://} source of a STYLE layer (a {@link TileLayerId} sub-source whose archives and
 * cached tiles live in {@code {layerId}/sources/{dir}/}, as a PMTILES layer's live in its
 * directory).
 */
@Service
public class PmtilesManager {

  private static final Logger LOGGER = LoggerFactory.getLogger(PmtilesManager.class);

  private final LayerStore layerStore;
  private final XyzConfiguration xyzConfig;
  private final ConcurrentHashMap<TileLayerId, PmtilesSource> sources = new ConcurrentHashMap<>();
  private final ExecutorService cacheWriter = Executors.newVirtualThreadPerTaskExecutor();
  private final HttpFetcher http;
  private final PmtilesSourceUrls sourceUrls;
  private final TileStorage storage;
  private final TileLayerResolver resolver;

  public PmtilesManager(
      LayerStore layerStore,
      XyzConfiguration xyzConfig,
      HttpFetcher http,
      PmtilesSourceUrls sourceUrls,
      TileStorage storage,
      TileLayerResolver resolver) {
    this.storage = storage;
    this.resolver = resolver;
    this.http = http;
    this.sourceUrls = sourceUrls;
    this.layerStore = layerStore;
    this.xyzConfig = xyzConfig;
  }

  @PostConstruct
  void init() {
    layerStore.getLayers().values().stream()
        .filter(l -> l.sourceType() == Layer.SourceType.PMTILES)
        .forEach(this::initLayer);
    layerStore.getLayers().values().stream()
        .filter(l -> l instanceof StyleLayer)
        .forEach(l -> openStyleSources((StyleLayer) l));
  }

  /** (Re)opens the PMTiles sources of a STYLE layer from its manifest. */
  private void openStyleSources(StyleLayer layer) {
    closeStyleSources(layer.effectiveId());
    resolver.tileLayers(layer).stream()
        .filter(l -> l.sourceType() == Layer.SourceType.PMTILES)
        .forEach(this::initLayer);
  }

  /** Closes every PMTiles source of a STYLE layer (before its files are replaced or removed). */
  public void closeStyleSources(String layerId) {
    sources.keySet().stream()
        .filter(id -> id.isSubSource() && id.belongsTo(layerId))
        .toList()
        .forEach(this::closeLayer);
  }

  /** Opens what is there now of a PMTiles layer (or STYLE sub-source), replacing what was open. */
  public void initLayer(Layer layer) {
    TileLayerId id = layer.tileLayerId();
    String source = layer.urlTemplate();
    List<Path> archives = new ArrayList<>(findAllPmtiles(storage.layerDir(id)));
    PmtilesSource opened;
    if (source == null || source.isBlank()) {
      LOGGER.warn("PMTiles layer '{}' has no urlTemplate; no reader opened", id);
      opened = openLocal(id, archives, null, null);
    } else if (layer instanceof PmtilesLayer pmtiles && pmtiles.isRemote()) {
      opened = openLocal(id, archives, null, openRemoteReader(id, source));
    } else {
      Path sourcePath = Path.of(source).toAbsolutePath().normalize();
      archives.removeIf(p -> sameFile(p, sourcePath));
      // Kept last so downloaded extracts are consulted before the full archive, but passed as the
      // authoritative path: the layer's declared source decides the layer's tile type.
      archives.add(sourcePath);
      opened = openLocal(id, archives, sourcePath, null);
    }
    PmtilesSource previous = sources.put(id, opened);
    if (previous != null) previous.close();
  }

  public void closeLayer(TileLayerId id) {
    PmtilesSource previous = sources.remove(id);
    if (previous != null) previous.close();
  }

  public Optional<TileResult> getTile(TileLayerId id, int z, int x, int y) throws IOException {
    PmtilesSource source = sources.get(id);
    return source == null
        ? Optional.empty()
        : source.getTile(z, x, y, xyzConfig.isOffline(), cacheWriter);
  }

  /**
   * Closes what is open of a layer whose content changed and opens what is there now: the archives
   * in a PMTiles layer's directory, the PMTiles sources in a STYLE layer's manifest.
   */
  @EventListener
  void onLayerChanged(LayerChangedEvent event) {
    if (!event.contentChanged()) {
      return;
    }
    closeLayer(TileLayerId.of(event.layerId()));
    closeStyleSources(event.layerId());
    if (event.after() instanceof StyleLayer style) {
      openStyleSources(style);
    } else if (event.after() != null && event.after().sourceType() == Layer.SourceType.PMTILES) {
      initLayer(event.after());
    }
  }

  @PreDestroy
  void destroy() {
    cacheWriter.shutdown();
    try {
      if (!cacheWriter.awaitTermination(5, TimeUnit.SECONDS)) {
        cacheWriter.shutdownNow();
      }
    } catch (InterruptedException e) {
      cacheWriter.shutdownNow();
      Thread.currentThread().interrupt();
    }
    sources.values().forEach(PmtilesSource::close);
    sources.clear();
  }

  /**
   * Opens every readable archive, settles the layer's tile type, and drops the ones that disagree:
   * archives that disagree are refused rather than mixed in — put a raster archive in its own
   * layer.
   *
   * <p>{@code authoritative} is the layer's configured source archive when it is a local file. Its
   * type wins, so a stray archive left in the layer directory cannot redefine what the layer
   * serves. Without one — a remote-backed layer, or a layer with no source — the first archive
   * opened settles it.
   */
  private PmtilesSource openLocal(
      TileLayerId id, List<Path> paths, Path authoritative, RemotePmtilesReader remote) {
    List<PmtilesReader> opened = new ArrayList<>();
    for (Path path : paths) {
      try {
        opened.add(new PmtilesReader(path));
      } catch (IOException | IllegalArgumentException e) {
        LOGGER.warn("Could not open PMTiles for layer '{}' at {}: {}", id, path, e.getMessage());
      }
    }
    if (opened.isEmpty()) {
      return new PmtilesSource(id, List.of(), remote, null, storage);
    }

    PmtilesTileType layerType = settleTileType(opened, authoritative);

    List<PmtilesReader> kept = new ArrayList<>();
    for (PmtilesReader reader : opened) {
      if (reader.tileType() == layerType) {
        kept.add(reader);
        LOGGER.info(
            "Opened local PMTiles reader for layer '{}' ({} tiles): {}",
            id,
            reader.tileType(),
            reader.getLocalFile());
      } else {
        LOGGER.error(
            "Refusing PMTiles archive {} for layer '{}': it holds {} tiles but the layer serves"
                + " {}. A layer carries one tile type; give this archive its own layer.",
            reader.getLocalFile(),
            id,
            reader.tileType(),
            layerType);
        PmtilesSource.closeQuietly(reader);
      }
    }
    return new PmtilesSource(id, kept, remote, layerType, storage);
  }

  /**
   * The type the layer will serve: the configured source's if it opened, else the first archive's.
   */
  private static PmtilesTileType settleTileType(List<PmtilesReader> opened, Path authoritative) {
    return opened.stream()
        .filter(r -> authoritative != null && sameFile(r.getLocalFile(), authoritative))
        .findFirst()
        .orElse(opened.get(0))
        .tileType();
  }

  private static boolean sameFile(Path a, Path b) {
    return a.toAbsolutePath().normalize().equals(b.toAbsolutePath().normalize());
  }

  /**
   * The tile type this layer serves, if known. Local archives settle it when they open; a remote
   * archive only once its header has been fetched. Empty means nothing has reported yet, and
   * callers should fall back rather than guess.
   */
  public Optional<PmtilesTileType> tileType(TileLayerId id) {
    PmtilesSource source = sources.get(id);
    return source == null ? Optional.empty() : source.tileType();
  }

  /**
   * The JSON metadata of {@code id}'s archive: from a local archive when there is one, otherwise
   * (online) from the remote archive. Empty when none can be read.
   */
  public Optional<byte[]> metadata(TileLayerId id) {
    PmtilesSource source = sources.get(id);
    return source == null ? Optional.empty() : source.metadata(xyzConfig.isOffline());
  }

  /** Extension for individually cached tiles of {@code id}, defaulting to vector. */
  public String cachedTileExtension(TileLayerId id) {
    return tileType(id).orElse(PmtilesTileType.MVT).extension();
  }

  private RemotePmtilesReader openRemoteReader(TileLayerId id, String sourceUrl) {
    // Resolved lazily: a {date} template is probed for the newest published build on first use,
    // not at startup.
    RemotePmtilesReader reader =
        new RemotePmtilesReader(
            () -> sourceUrls.resolve(sourceUrl),
            request -> http.send(request, HttpResponse.BodyHandlers.ofByteArray()),
            xyzConfig.getTileTimeoutSeconds());
    LOGGER.info("Opened remote PMTiles reader for layer '{}': {}", id, sourceUrl);
    return reader;
  }

  private static List<Path> findAllPmtiles(Path dir) {
    if (!Files.isDirectory(dir)) return List.of();
    try (Stream<Path> files = Files.list(dir)) {
      return files.filter(p -> p.toString().endsWith(".pmtiles")).collect(Collectors.toList());
    } catch (IOException e) {
      return List.of();
    }
  }
}
