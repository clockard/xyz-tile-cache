package org.lockard.xyztilecache.style;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.LayerChangedEvent;
import org.lockard.xyztilecache.model.TileLayerId;
import org.lockard.xyztilecache.pmtiles.PmtilesTileType;
import org.lockard.xyztilecache.pmtilessource.PmtilesManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The Protomaps basemap "flavors" (light, dark, white, grayscale, black) a PMTILES layer can be
 * rendered in with {@code ?style=<flavor>}. The styles are generated from {@code
 * @protomaps/basemaps} into {@code src/main/resources/protomaps/} (see {@code
 * scripts/protomaps-styles/}); at serve time their source is pointed at the layer's own vector
 * tiles, their glyphs at the layer's cached copies and their sprites at the copies bundled in the
 * jar.
 *
 * <p>Only archives in the Protomaps basemap schema can be drawn by these styles, so a layer offers
 * them when its archive's {@code vector_layers} include the schema's core layers. Once detected,
 * a marker file in the layer's directory keeps the flavors available offline even when no archive
 * can be read.
 */
@Service
public class ProtomapsFlavors {

  private static final Logger LOGGER = LoggerFactory.getLogger(ProtomapsFlavors.class);

  public static final List<String> FLAVORS =
      List.of("light", "dark", "white", "grayscale", "black");
  static final String SOURCE = "protomaps";
  static final Set<String> SCHEMA_LAYERS = Set.of("earth", "water", "roads", "places");
  public static final String MARKER = ".protomaps-basemap";

  private final PmtilesManager pmtilesManager;
  private final XyzConfiguration configuration;
  private final StyleFiles files;
  private final ObjectMapper mapper;
  private final Map<String, ObjectNode> templates = new ConcurrentHashMap<>();
  private final Map<String, Boolean> detected = new ConcurrentHashMap<>();
  private volatile StyleManifest manifest;

  public ProtomapsFlavors(
      PmtilesManager pmtilesManager,
      XyzConfiguration configuration,
      StyleFiles files,
      ObjectMapper mapper) {
    this.configuration = configuration;
    this.pmtilesManager = pmtilesManager;
    this.files = files;
    this.mapper = mapper;
  }

  /** The flavors {@code layer} can be rendered in; empty for anything but a basemap archive. */
  public List<String> flavors(Layer layer) {
    // A STYLE layer's PMTiles source is drawn by that style, never in a flavor.
    if (layer.sourceType() != Layer.SourceType.PMTILES || layer.tileLayerId().isSubSource()) {
      return List.of();
    }
    String id = layer.effectiveId();
    Boolean known = detected.get(id);
    if (known == null) {
      known = detect(id);
      if (known != null) detected.put(id, known);
    }
    return Boolean.TRUE.equals(known) ? FLAVORS : List.of();
  }

  /** True/false once the archive's metadata settled it, null when it could not be read now. */
  private Boolean detect(String layerId) {
    Path marker = files.layerDir(layerId).resolve(MARKER);
    if (pmtilesManager
        .tileType(TileLayerId.of(layerId))
        .filter(t -> t != PmtilesTileType.MVT)
        .isPresent()) {
      return false;
    }
    var metadata = pmtilesManager.metadata(TileLayerId.of(layerId));
    if (metadata.isEmpty()) {
      // Offline or the remote archive is unreachable: trust an earlier detection.
      return Files.exists(marker) ? Boolean.TRUE : null;
    }
    boolean basemap = isBasemapSchema(metadata.get());
    try {
      if (basemap) {
        StyleFiles.write(marker, new byte[0]);
      } else {
        Files.deleteIfExists(marker);
      }
    } catch (IOException e) {
      LOGGER.debug("Could not update {}: {}", marker, e.getMessage());
    }
    return basemap;
  }

  boolean isBasemapSchema(byte[] metadata) {
    try {
      JsonNode root = mapper.readTree(metadata);
      Set<String> ids = new LinkedHashSet<>();
      for (JsonNode l : root.path("vector_layers")) ids.add(l.path("id").asString(""));
      return ids.containsAll(SCHEMA_LAYERS);
    } catch (JacksonException e) {
      return false;
    }
  }

  /**
   * The flavor's style with its tiles, glyphs and sprite served by this cache.
   *
   * @param baseUrl the cache's base URL, without a trailing slash
   * @param query parameters appended to every URL (the renderer's token); may be empty
   */
  public ObjectNode style(Layer layer, String flavor, String baseUrl, Map<String, String> query)
      throws IOException {
    ObjectNode style = template(flavor).deepCopy();
    String layerBase = baseUrl + "/layers/" + layer.effectiveId();
    ObjectNode source = (ObjectNode) style.path("sources").path(SOURCE);
    source
        .putArray("tiles")
        .add(
            StyleRewriter.withQuery(
                baseUrl + "/tilesZYX/" + layer.effectiveId() + "/{z}/{y}/{x}.mvt", query));
    source.put("minzoom", Math.max(0, layer.effectiveMinZoom()));
    source.put("maxzoom", layer.maxZoom());
    if (layer.attribution() != null && !layer.attribution().isBlank()) {
      source.put("attribution", layer.attribution());
    }
    style.put(
        "glyphs", StyleRewriter.withQuery(layerBase + "/fonts/{fontstack}/{range}.pbf", query));
    style.put("sprite", StyleRewriter.withQuery(layerBase + "/sprite/" + flavor, query));
    return style;
  }

  /**
   * What the cache's font endpoint needs for a flavored layer: the upstream glyph URL and the font
   * stacks worth storing. Sprites need nothing: they are bundled.
   */
  public StyleManifest manifest() throws IOException {
    StyleManifest known = manifest;
    if (known != null) return known;
    Set<String> stacks = new LinkedHashSet<>();
    String assets = configuration.getRender().getProtomapsAssetsUrl().replaceAll("/+$", "");
    for (String flavor : FLAVORS) {
      stacks.addAll(StyleRewriter.fontstacks(template(flavor)));
    }
    known =
        new StyleManifest(
            Map.of(),
            Map.of(),
            assets + "/fonts/{fontstack}/{range}.pbf",
            new ArrayList<>(stacks),
            Map.of(), // sprites are bundled: see bundledSprite
            false,
            List.of(),
            null);
    manifest = known;
    return known;
  }

  private ObjectNode template(String flavor) throws IOException {
    if (!FLAVORS.contains(flavor)) {
      throw new IllegalArgumentException("Unknown flavor: " + flavor);
    }
    ObjectNode cached = templates.get(flavor);
    if (cached != null) return cached;
    try (InputStream in = getClass().getResourceAsStream("/protomaps/" + flavor + ".json")) {
      if (in == null) throw new IOException("Missing bundled style protomaps/" + flavor + ".json");
      JsonNode node = mapper.readTree(in);
      if (!(node instanceof ObjectNode obj)) throw new IOException("Bad bundled style " + flavor);
      templates.put(flavor, obj);
      return obj;
    } catch (JacksonException e) {
      throw new IOException(e.getMessage(), e);
    }
  }

  /**
   * A flavor's sprite, bundled in the jar ({@code src/main/resources/protomaps/sprites/}).
   *
   * @param ratio {@code ""} or {@code "@2x"}
   * @param ext {@code json} or {@code png}
   */
  public Optional<byte[]> bundledSprite(String flavor, String ratio, String ext)
      throws IOException {
    if (!FLAVORS.contains(flavor)
        || !(ratio.isEmpty() || ratio.equals("@2x"))
        || !(ext.equals("json") || ext.equals("png"))) {
      return Optional.empty();
    }
    try (InputStream in =
        getClass().getResourceAsStream("/protomaps/sprites/" + flavor + ratio + "." + ext)) {
      return in == null ? Optional.empty() : Optional.of(in.readAllBytes());
    }
  }

  /** Detect again on next use (e.g. after an import brought an archive or the marker). */
  public void forget(String layerId) {
    detected.remove(layerId);
  }

  /** A changed layer may point at another archive: detect again. */
  @EventListener
  void onLayerChanged(LayerChangedEvent event) {
    detected.remove(event.layerId());
  }
}
