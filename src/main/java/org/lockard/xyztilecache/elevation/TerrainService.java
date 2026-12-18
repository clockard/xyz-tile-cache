package org.lockard.xyztilecache.elevation;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;
import org.lockard.xyztilecache.XyzUtil;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.LayerChangedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

/**
 * Cesium quantized-mesh terrain built on demand from a DEM layer's cached tiles. Terrain tiles use
 * the Web Mercator grid ({@code projection: EPSG:3857} in {@code layer.json}), so terrain tile
 * {@code z/x/y} is meshed from DEM tile {@code z/x/y} and its east/south neighbours. Meshes are
 * derived data: they are kept only in a byte-bounded memory cache, never on disk.
 */
@Service
public class TerrainService {

  /** Height samples per mesh side: 256 cells, the DEM tile's own resolution. */
  static final int GRID_SIZE = 257;

  /** Cesium's level-0 geometric error for a 1x1 tile scheme and its default 65-sample estimate. */
  static final double LEVEL_ZERO_ERROR = QuantizedMeshEncoder.A * 2 * Math.PI * 0.25 / (65.0 * 1);

  /** How many zoom levels to climb when the DEM has no tile at the terrain tile's zoom. */
  private static final int MAX_ZOOM_FALLBACK = 8;

  private static final Martini MARTINI = new Martini(GRID_SIZE);

  private final DemTileService tiles;
  private final Cache<String, byte[]> meshes;

  public TerrainService(DemTileService tiles, XyzConfiguration configuration) {
    this.tiles = tiles;
    this.meshes =
        Caffeine.newBuilder()
            .maximumWeight(Math.max(1, configuration.getElevation().getMeshCacheBytes()))
            .<String, byte[]>weigher((k, v) -> v.length + k.length() * 2)
            .expireAfterWrite(Duration.ofHours(6))
            .build();
  }

  /** Version string of the mesh format, used to bust client caches when it changes. */
  // 1.1.0: curvature subdivision at low zooms; 1.2.0: normals from the height grid (no seams)
  public static final String VERSION = "1.2.0";

  /** Highest terrain zoom a layer offers: its DEM max zoom. */
  public static int maxZoom(Layer layer) {
    return Math.clamp(layer.maxZoom(), 0, 24);
  }

  /**
   * The gzipped quantized-mesh tile for XYZ tile {@code z/x/y} of {@code layer}.
   *
   * @throws IOException when the DEM source is unreachable or serves a broken tile
   */
  public byte[] gzippedTile(Layer layer, int z, int x, int y, boolean normals) throws IOException {
    String key = layer.effectiveId() + "/" + z + "/" + x + "/" + y + (normals ? "/n" : "");
    try {
      return meshes.get(key, k -> build(layer, z, x, y, normals));
    } catch (UncheckedIOException e) {
      throw e.getCause();
    }
  }

  private byte[] build(Layer layer, int z, int x, int y, boolean normals) {
    try {
      float[] heights = heightGrid(layer, z, x, y);
      double maxError = geometricError(z);
      Martini.Mesh mesh = MARTINI.mesh(heights, maxError, maxCurvatureSpan(z));
      QuantizedMeshEncoder.Rect rect =
          new QuantizedMeshEncoder.Rect(
              XyzUtil.tile2lon(x, z),
              XyzUtil.tile2lat(y + 1, z),
              XyzUtil.tile2lon(x + 1, z),
              XyzUtil.tile2lat(y, z));
      return gzip(QuantizedMeshEncoder.encode(mesh, heights, GRID_SIZE, rect, normals));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Cesium's allowed geometric error for a tile at zoom {@code z}, in metres. */
  static double geometricError(int z) {
    return LEVEL_ZERO_ERROR / (1L << z);
  }

  /**
   * Longest triangle side, in grid cells, that keeps the Earth's curvature within the zoom's error.
   * A straight edge spanning angle θ sags about R·θ²/8 below the sphere, so it must span at most θ
   * = sqrt(8·error/R). Without this a flat or gently varying low-zoom tile is two triangles and the
   * zoomed-out globe looks like a polyhedron. Large values (no limit) from about zoom 11 on.
   */
  static int maxCurvatureSpan(int z) {
    double maxAngle = Math.sqrt(8 * geometricError(z) / QuantizedMeshEncoder.A);
    // A tile spans 2π/2^z of longitude (latitude spans no more), over GRID_SIZE - 1 cells.
    double cellAngle = 2 * Math.PI / ((GRID_SIZE - 1) * Math.pow(2, z));
    return (int) Math.max(1, Math.min(Integer.MAX_VALUE, Math.floor(maxAngle / cellAngle)));
  }

  /**
   * Heights on a {@link #GRID_SIZE}-square grid spaced evenly in longitude and latitude across the
   * tile (as Cesium places quantized-mesh vertices), row 0 at the north edge. Sampled bilinearly
   * from the finest DEM zoom that has the tile; NoData becomes 0 m.
   */
  float[] heightGrid(Layer layer, int z, int x, int y) throws IOException {
    double west = XyzUtil.tile2lon(x, z);
    double east = XyzUtil.tile2lon(x + 1, z);
    double north = XyzUtil.tile2lat(y, z);
    double south = XyzUtil.tile2lat(y + 1, z);
    DemSampler sampler = samplerFor(layer, z, (north + south) / 2, (west + east) / 2);
    float[] heights = new float[GRID_SIZE * GRID_SIZE];
    if (sampler == null) {
      return heights;
    }
    int cells = GRID_SIZE - 1;
    for (int j = 0; j < GRID_SIZE; j++) {
      double lat = north + (south - north) * j / cells;
      for (int i = 0; i < GRID_SIZE; i++) {
        // Keep the east edge inside the world (lng 180 would wrap to the west edge).
        double lng = Math.min(west + (east - west) * i / cells, Math.nextDown(180.0));
        double h = sampler.sample(lat, lng, Interpolation.BILINEAR);
        heights[j * GRID_SIZE + i] = Double.isNaN(h) ? 0f : (float) h;
      }
    }
    return heights;
  }

  private DemSampler samplerFor(Layer layer, int z, double lat, double lng) throws IOException {
    int top = Math.min(z, maxZoom(layer));
    int bottom = Math.max(layer.effectiveMinZoom(), top - MAX_ZOOM_FALLBACK);
    for (int dz = top; dz >= bottom; dz--) {
      DemSampler sampler = new DemSampler(tiles, layer, dz);
      if (sampler.covers(lat, lng)) {
        return sampler;
      }
    }
    return null;
  }

  private static byte[] gzip(byte[] data) throws IOException {
    ByteArrayOutputStream bos = new ByteArrayOutputStream(data.length / 2 + 64);
    try (GZIPOutputStream gz = new GZIPOutputStream(bos)) {
      gz.write(data);
    }
    return bos.toByteArray();
  }

  /** Drops a layer's meshes when its source or contents change. */
  @EventListener
  public void onLayerChanged(LayerChangedEvent event) {
    if (event.kind() == LayerChangedEvent.Kind.UPDATED_METADATA) {
      return;
    }
    String prefix = event.layerName() + "/";
    meshes.asMap().keySet().removeIf(k -> k.startsWith(prefix));
  }

  /**
   * Cesium's {@code layer.json} for a DEM layer: TMS, EPSG:3857, the full pyramid to its max zoom.
   */
  public Map<String, Object> layerJson(Layer layer) {
    int maxZoom = maxZoom(layer);
    List<List<Map<String, Integer>>> available = new ArrayList<>();
    for (int z = 0; z <= maxZoom; z++) {
      int last = (1 << z) - 1;
      available.add(List.of(Map.of("startX", 0, "startY", 0, "endX", last, "endY", last)));
    }
    Map<String, Object> doc = new LinkedHashMap<>();
    doc.put("tilejson", "2.1.0");
    doc.put("name", layer.name() != null ? layer.name() : layer.effectiveId());
    if (layer.attribution() != null && !layer.attribution().isBlank()) {
      doc.put("attribution", layer.attribution());
    }
    doc.put("version", VERSION);
    doc.put("format", "quantized-mesh-1.0");
    doc.put("scheme", "tms");
    doc.put("projection", "EPSG:3857");
    doc.put("tiles", List.of("{z}/{x}/{y}.terrain?v={version}"));
    doc.put("minzoom", 0);
    doc.put("maxzoom", maxZoom);
    doc.put("bounds", List.of(-180.0, -XyzUtil.MAX_MERCATOR_LAT, 180.0, XyzUtil.MAX_MERCATOR_LAT));
    doc.put("extensions", List.of("octvertexnormals"));
    doc.put("available", available);
    return doc;
  }
}
