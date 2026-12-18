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
import org.lockard.xyztilecache.handler.TileSourceHandler;
import org.lockard.xyztilecache.model.BoundingBox;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.TileFormat;
import org.lockard.xyztilecache.model.TileResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads the named features of a vector layer's tiles. Tiles come through the layer's normal {@link
 * TileSourceHandler}, so a preloaded area needs no download (and offline, only cached tiles are
 * read). Every layer is read at the harvest zoom; place labels also at coarser zooms, where
 * countries and regions are labelled, and also just outside the area (as context for addresses).
 * Features split across tiles are merged by id, or by name and position when they have none. Tiles
 * have no administrative boundaries and no OSM ids.
 */
public final class VectorTileReader implements FeatureReader {

  private static final Logger LOGGER = LoggerFactory.getLogger(VectorTileReader.class);

  /** Harvest zoom when the area does not set one (and the layer goes that far). */
  static final int DEFAULT_ZOOM = 14;

  /** Place labels are also read every this many zooms below the harvest zoom. */
  private static final int PLACE_ZOOM_STEP = 3;

  private final List<SourceFeature> features;

  private VectorTileReader(List<SourceFeature> features) {
    this.features = features;
  }

  @Override
  public Capabilities capabilities() {
    return new Capabilities(false, true);
  }

  @Override
  public void forEach(FeatureConsumer consumer) throws IOException {
    for (SourceFeature f : features) consumer.accept(f);
  }

  /**
   * Reads the tiles of {@code layer} covering {@code bbox} at {@code maxZoom} (place layers also at
   * coarser zooms).
   *
   * @throws IOException if none of the tiles is available
   */
  public static VectorTileReader harvest(
      Layer layer,
      TileSourceHandler handler,
      GeocoderArea.GeoBox area,
      int maxZoom,
      BuildProgress progress)
      throws IOException, InterruptedException {
    BoundingBox bbox = box(area);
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
          harvest(MvtReader.read(data), z, x, y, z == maxZoom, area, found);
        }
      }
    }
    if (missing == done) {
      throw new IOException(
          "No tiles of layer '%s' are available in this area%s; preload it first."
              .formatted(layer.effectiveId(), firstError == null ? "" : " (" + firstError + ")"));
    }
    if (missing > 0) {
      LOGGER.info(
          "Vector harvest of '{}': {} of {} tiles missing.", layer.effectiveId(), missing, done);
    }
    List<SourceFeature> features = new ArrayList<>(found.size());
    for (Map.Entry<String, Harvest> e : found.entrySet()) {
      Harvest h = e.getValue();
      features.add(new SourceFeature("X" + hash(e.getKey()), h.tags, h.geometry(), !h.inside));
    }
    return new VectorTileReader(features);
  }

  private static byte[] fetch(TileSourceHandler handler, Layer layer, int z, int x, int y)
      throws Exception {
    Optional<TileResult> tile = UpstreamThrottle.bulk(() -> handler.getTile(layer, z, x, y));
    if (tile.isEmpty() || tile.get().data() == null || tile.get().data().length == 0) return null;
    byte[] data = tile.get().data();
    if (TileFormat.isGzip(data)) {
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

  static BoundingBox box(GeocoderArea.GeoBox b) {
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
    private static final int MAX_POINTS = GazetteerPipeline.MAX_GEOMETRY_POINTS * 4;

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
