package org.lockard.xyztilecache.geocoder;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.GZIPInputStream;
import org.lockard.xyztilecache.XyzUtil;
import org.lockard.xyztilecache.cache.UpstreamThrottle;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.handler.TileSourceHandler;
import org.lockard.xyztilecache.handler.TileSourceHandlerRegistry;
import org.lockard.xyztilecache.model.BoundingBox;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.TileResult;
import org.lockard.xyztilecache.service.TileJsonService;
import org.lockard.xyztilecache.store.LayerStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Builds a gazetteer from the names in a vector layer's tiles. Tiles come through the layer's
 * normal {@link TileSourceHandler}, so a preloaded area needs no download (and offline, only cached
 * tiles are read). Every layer is read at the harvest zoom; place labels also at coarser zooms,
 * where countries and regions are labelled. Features split across tiles are merged by id, or by
 * name and position when they have none.
 */
@Component
public class VectorTileGazetteerBuilder {

  private static final Logger LOGGER = LoggerFactory.getLogger(VectorTileGazetteerBuilder.class);

  /** Harvest zoom when the area does not set one (and the layer goes that far). */
  static final int DEFAULT_ZOOM = 14;

  /** Place labels are also read every this many zooms below the harvest zoom. */
  private static final int PLACE_ZOOM_STEP = 3;

  /** A region's label point stands for the region within this distance (same country only). */
  private static final double STATE_REACH_M = 400_000;

  private final LayerStore layerStore;
  private final TileSourceHandlerRegistry registry;
  private final TileJsonService tileJson;
  private final XyzConfiguration configuration;
  private final CountryBoundaries countries;

  public VectorTileGazetteerBuilder(
      LayerStore layerStore,
      TileSourceHandlerRegistry registry,
      TileJsonService tileJson,
      XyzConfiguration configuration,
      CountryBoundaries countries) {
    this.countries = countries;
    this.layerStore = layerStore;
    this.registry = registry;
    this.tileJson = tileJson;
    this.configuration = configuration;
  }

  /**
   * Fails unless {@code area} names a vector layer that may be read in bulk, at a zoom it has,
   * within the tile budget.
   */
  public void validate(GeocoderArea area) {
    if (area.vectorLayerId() == null) {
      throw new IllegalArgumentException("vectorLayerId is required for VECTOR_TILES areas.");
    }
    Layer layer = layerStore.getLayers().get(area.vectorLayerId());
    if (layer == null) {
      throw new IllegalArgumentException("vectorLayerId: no layer '" + area.vectorLayerId() + "'.");
    }
    if (!tileJson.isVector(layer)) {
      throw new IllegalArgumentException(
          "Layer '" + area.vectorLayerId() + "' is not a vector layer.");
    }
    if (!configuration.isOffline() && !layer.effectivePolicy().isPreloadAllowed()) {
      throw new IllegalArgumentException(
          "Layer '"
              + area.vectorLayerId()
              + "' may not be read in bulk (policy.preloadAllowed: false).");
    }
    int zoom = harvestZoom(area, layer);
    if (zoom < 0 || zoom > layer.maxZoom()) {
      throw new IllegalArgumentException(
          "vectorMaxZoom must be between 0 and the layer's max zoom (" + layer.maxZoom() + ").");
    }
    long tiles = XyzUtil.calculateTileRange(box(area.bbox()), zoom).count();
    long max = configuration.getGeocoder().getMaxVectorTiles();
    if (tiles > max) {
      throw new IllegalArgumentException(
          "The area covers %d tiles at zoom %d, more than xyz.geocoder.maxVectorTiles (%d): use a smaller bbox or a lower vectorMaxZoom."
              .formatted(tiles, zoom, max));
    }
  }

  /**
   * Whether the area's tiles should come as one PMTiles extract (a preload) rather than tile by
   * tile: the layer is a remote PMTiles archive and the cache is online.
   */
  public boolean downloadsAsExtract(GeocoderArea area) {
    Layer layer =
        area.vectorLayerId() == null ? null : layerStore.getLayers().get(area.vectorLayerId());
    if (layer == null
        || layer.sourceType() != Layer.SourceType.PMTILES
        || configuration.isOffline()) {
      return false;
    }
    String url = layer.urlTemplate();
    return url != null && (url.startsWith("http://") || url.startsWith("https://"));
  }

  /** The zoom the area's tiles are read at. */
  public int harvestZoom(GeocoderArea area) {
    Layer layer = layerStore.getLayers().get(area.vectorLayerId());
    return layer == null ? DEFAULT_ZOOM : harvestZoom(area, layer);
  }

  /** Whether {@code layer} holds vector tiles to harvest. */
  public boolean isVector(Layer layer) {
    return tileJson.isVector(layer);
  }

  static int harvestZoom(GeocoderArea area, Layer layer) {
    return area.vectorMaxZoom() != null
        ? area.vectorMaxZoom()
        : Math.min(DEFAULT_ZOOM, layer.maxZoom());
  }

  public BuildResult build(GeocoderArea area, GeocoderIndex.Writer writer, BuildProgress progress)
      throws IOException, InterruptedException {
    validate(area);
    Layer layer = layerStore.getLayers().get(area.vectorLayerId());
    TileSourceHandler handler =
        registry
            .getHandler(layer.sourceType())
            .orElseThrow(() -> new IOException("No tile handler for " + layer.sourceType() + "."));
    int maxZoom = harvestZoom(area, layer);
    BoundingBox bbox = box(area.bbox());
    List<Integer> zooms = new ArrayList<>();
    for (int z = maxZoom; z >= Math.max(0, layer.effectiveMinZoom()); z -= PLACE_ZOOM_STEP) {
      zooms.add(z);
    }
    long total = 0;
    for (int z : zooms) total += XyzUtil.calculateTileRange(bbox, z).count();

    Map<String, Harvest> found = new LinkedHashMap<>();
    long done = 0;
    long missing = 0;
    String firstError = null;
    for (int z : zooms) {
      XyzUtil.TileRange range = XyzUtil.calculateTileRange(bbox, z);
      for (int x = range.xMin(); x <= range.xMax(); x++) {
        for (int y = range.yMin(); y <= range.yMax(); y++) {
          if (progress.cancelled()) throw new InterruptedException("Build cancelled.");
          progress.update("reading tiles (zoom " + z + ")", ++done, total);
          byte[] data;
          try {
            data = fetch(handler, layer, z, x, y);
          } catch (Exception e) {
            if (e instanceof InterruptedException) throw (InterruptedException) e;
            if (firstError == null) firstError = e.getMessage();
            data = null;
          }
          if (data == null) {
            missing++;
            continue;
          }
          harvest(MvtReader.read(data), z, x, y, z == maxZoom, area.bbox(), found);
        }
      }
    }
    if (missing == done) {
      throw new IOException(
          "No tiles of layer '%s' are available in this area%s; preload it first."
              .formatted(layer.effectiveId(), firstError == null ? "" : " (" + firstError + ")"));
    }
    if (missing > 0) {
      LOGGER.info("Vector harvest of '{}': {} of {} tiles missing.", area.id(), missing, done);
    }

    progress.update("indexing", 0, found.size());
    AddressResolver resolver = new AddressResolver();
    addCountries(found.values(), resolver);
    for (Harvest h : found.values()) addToResolver(h, resolver);
    BuildResult.Tally tally = new BuildResult.Tally();
    long indexed = 0;
    for (Map.Entry<String, Harvest> e : found.entrySet()) {
      Harvest h = e.getValue();
      if (!h.inside) continue;
      PbfGazetteerBuilder.Feature f =
          new PbfGazetteerBuilder.Feature("X" + hash(e.getKey()), h.tags, h.geometry());
      GeoPlace place = PbfGazetteerBuilder.toPlace(f, resolver, null);
      if (place != null) {
        writer.add(place);
        tally.add(place);
      }
      if (++indexed % 1000 == 0) progress.update("indexing", indexed, found.size());
    }
    return tally.result();
  }

  private byte[] fetch(TileSourceHandler handler, Layer layer, int z, int x, int y)
      throws Exception {
    Optional<TileResult> tile = UpstreamThrottle.bulk(() -> handler.getTile(layer, z, x, y));
    if (tile.isEmpty() || tile.get().data() == null || tile.get().data().length == 0) return null;
    byte[] data = tile.get().data();
    if (data.length >= 2 && (data[0] & 0xff) == 0x1f && (data[1] & 0xff) == 0x8b) {
      try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(data))) {
        data = in.readAllBytes();
      }
    }
    return data;
  }

  /** Collects the named features of one tile. */
  static void harvest(
      List<MvtReader.Layer> layers,
      int z,
      int x,
      int y,
      boolean allLayers,
      GeocoderArea.GeoBox bbox,
      Map<String, Harvest> found) {
    for (MvtReader.Layer layer : layers) {
      if (!allLayers && !VectorSchema.PLACE_LAYERS.contains(layer.name())) continue;
      for (MvtReader.Feature feature : layer.features()) {
        Map<String, String> tags = VectorSchema.tags(layer.name(), feature.tags());
        if (tags == null) continue;
        Geometry g = toLonLat(feature, z, x, y, layer.extent());
        if (g == null) continue;
        double[] p = g.representativePoint();
        boolean inside = bbox.contains(p[1], p[0]);
        // Place labels outside the area still name the city or country around it.
        if (!inside && !VectorSchema.PLACE_LAYERS.contains(layer.name())) continue;
        String label = tags.getOrDefault("name", tags.get("addr:housenumber"));
        String where =
            feature.id() != 0
                ? "id" + feature.id()
                : Math.round(p[0] / 0.005) + "," + Math.round(p[1] / 0.005);
        String key = layer.name() + "|" + label + "|" + where;
        Harvest h = found.get(key);
        if (h == null) {
          h = new Harvest(tags, g);
          found.put(key, h);
        } else {
          h.merge(g);
        }
        h.inside |= inside;
      }
    }
  }

  /**
   * Country polygons for addresses: the tiles' country labels have no extent, and the nearest label
   * is often across a border. A country is named as its label in the tiles when one matches by
   * Wikidata id (so names follow the tiles' language), else by Natural Earth's English name; a
   * matching label also gets the country's ISO code.
   */
  private void addCountries(java.util.Collection<Harvest> harvests, AddressResolver resolver) {
    Map<String, Harvest> labels = new java.util.HashMap<>();
    for (Harvest h : harvests) {
      String wikidata = h.tags.get("wikidata");
      if ("country".equals(h.tags.get("place")) && wikidata != null && h.tags.get("name") != null) {
        labels.putIfAbsent(wikidata, h);
      }
    }
    for (CountryBoundaries.Country c : countries.countries()) {
      Harvest label = c.wikidata() == null ? null : labels.get(c.wikidata());
      if (label != null && c.iso() != null) {
        label.tags.put("ISO3166-1", c.iso().toUpperCase(java.util.Locale.ROOT));
      }
      String name = label != null ? label.tags.get("name") : c.name();
      if (name != null) {
        resolver.addArea(new AddressResolver.Area(name, "country", 4, c.geometry(), c.iso()));
      }
    }
  }

  private static void addToResolver(Harvest h, AddressResolver resolver) {
    String name = h.tags.get("name");
    if (name == null) return;
    String place = h.tags.get("place");
    if (place != null && OsmTags.PLACES.containsKey(place)) {
      OsmTags.PlaceType type = OsmTags.PLACES.get(place);
      double reach = "state".equals(type.addressKey()) ? STATE_REACH_M : type.radius();
      Geometry g = h.geometry();
      if ("country".equals(type.addressKey())) {
        return; // countries come from their polygons (addCountries)
      }
      if (g instanceof Geometry.Polygons polys) {
        resolver.addArea(
            new AddressResolver.Area(
                name, type.addressKey(), type.rank(), polys, OsmTags.countryCode(h.tags)));
      } else {
        double[] p = g.representativePoint();
        resolver.addPlace(
            new AddressResolver.PlacePoint(
                name,
                type.addressKey(),
                type.rank(),
                p[1],
                p[0],
                reach,
                resolver.countryAt(p[1], p[0])));
      }
    } else if (h.tags.containsKey("highway") && h.geometry() instanceof Geometry.Lines lines) {
      resolver.addStreet(new AddressResolver.Street(name, lines));
    }
  }

  /** Tile coordinates to lon/lat. */
  static Geometry toLonLat(MvtReader.Feature f, int z, int x, int y, int extent) {
    if (f.parts().isEmpty()) return null;
    double n = 1 << z;
    switch (f.type()) {
      case MvtReader.POINT -> {
        int[] p = f.parts().getFirst()[0];
        double[] ll = lonLat(p, n, x, y, extent);
        return new Geometry.Point(ll[0], ll[1]);
      }
      case MvtReader.LINESTRING -> {
        List<double[][]> lines = new ArrayList<>();
        for (int[][] part : f.parts()) {
          if (part.length >= 2) lines.add(path(part, n, x, y, extent));
        }
        return lines.isEmpty() ? null : new Geometry.Lines(lines);
      }
      case MvtReader.POLYGON -> {
        List<List<double[][]>> polygons = new ArrayList<>();
        for (int[][] ring : f.parts()) {
          if (ring.length < 4) continue;
          double[][] coords = Geometry.closed(path(ring, n, x, y, extent));
          if (MvtReader.ringArea(ring) > 0 || polygons.isEmpty()) {
            List<double[][]> polygon = new ArrayList<>();
            polygon.add(coords);
            polygons.add(polygon);
          } else {
            polygons.getLast().add(coords);
          }
        }
        return polygons.isEmpty() ? null : new Geometry.Polygons(polygons);
      }
      default -> {
        return null;
      }
    }
  }

  private static double[][] path(int[][] part, double n, int x, int y, int extent) {
    double[][] out = new double[part.length][];
    for (int i = 0; i < part.length; i++) out[i] = lonLat(part[i], n, x, y, extent);
    return out;
  }

  private static double[] lonLat(int[] p, double n, int x, int y, int extent) {
    double wx = (x + (double) p[0] / extent) / n;
    double wy = (y + (double) p[1] / extent) / n;
    // Tile buffers reach past the antimeridian and the poles: keep coordinates on the globe.
    double lon = Math.clamp(wx * 360 - 180, -180.0, 180.0);
    double lat =
        Math.clamp(
            Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - 2 * wy)))),
            -XyzUtil.MAX_MERCATOR_LAT,
            XyzUtil.MAX_MERCATOR_LAT);
    return new double[] {lon, lat};
  }

  private static BoundingBox box(GeocoderArea.GeoBox b) {
    BoundingBox box = new BoundingBox();
    box.setWest(b.west());
    box.setSouth(b.south());
    box.setEast(b.east());
    box.setNorth(b.north());
    return box;
  }

  private static String hash(String key) {
    try {
      byte[] d = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(d, 0, 8);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** One feature gathered from one or more tiles. */
  static final class Harvest {
    private static final int MAX_POINTS = PbfGazetteerBuilder.MAX_GEOMETRY_POINTS * 4;

    final Map<String, String> tags;
    boolean inside;
    private Geometry.Point point;
    private final List<double[][]> lines = new ArrayList<>();
    private final List<List<double[][]>> polygons = new ArrayList<>();
    private int points;

    Harvest(Map<String, String> tags, Geometry g) {
      this.tags = tags;
      merge(g);
    }

    void merge(Geometry g) {
      if (points > MAX_POINTS) return;
      points += g.pointCount();
      switch (g) {
        case Geometry.Point p -> {
          if (point == null) point = p;
        }
        case Geometry.Lines l -> lines.addAll(l.lines());
        case Geometry.Polygons p -> polygons.addAll(p.polygons());
      }
    }

    Geometry geometry() {
      if (!polygons.isEmpty()) return new Geometry.Polygons(polygons);
      if (!lines.isEmpty()) return new Geometry.Lines(lines);
      return point;
    }
  }
}
