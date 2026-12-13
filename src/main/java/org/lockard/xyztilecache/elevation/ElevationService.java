package org.lockard.xyztilecache.elevation;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.ResolutionRange;
import org.lockard.xyztilecache.model.XyzLayer;
import org.lockard.xyztilecache.service.LayerAccessService;
import org.lockard.xyztilecache.store.LayerStore;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

/**
 * Point and path elevation lookups over DEM layers, with OpenTopoData semantics. Heights are
 * sampled from the layer's tiles at its max zoom (falling back to coarser zooms where the source
 * has no tile), so the answer is as precise as the cached terrain-RGB pyramid.
 */
@Service
public class ElevationService {

  /** Earth radius used for path lengths when spacing {@code samples}. */
  private static final double EARTH_RADIUS_M = 6_371_008.8;

  /** How many zoom levels to climb when a tile is missing at the query zoom. */
  private static final int MAX_ZOOM_FALLBACK = 8;

  private final LayerStore layerStore;
  private final LayerAccessService access;
  private final DemTileService tiles;
  private final XyzConfiguration configuration;

  public ElevationService(
      LayerStore layerStore,
      LayerAccessService access,
      DemTileService tiles,
      XyzConfiguration configuration) {
    this.layerStore = layerStore;
    this.access = access;
    this.tiles = tiles;
    this.configuration = configuration;
  }

  /** One answer: the height (null when no dataset had data) and the dataset that gave it. */
  public record Result(Double elevation, LatLng location, String dataset) {}

  /** Earth's equatorial circumference in metres (WGS84), the width of the Web Mercator world. */
  private static final double EQUATOR_M = 2 * Math.PI * 6_378_137.0;

  /**
   * What {@code /datasets} reports about one DEM layer.
   *
   * @param id the dataset name used in {@code /v1/{id}}
   * @param name the layer's display name
   * @param encoding {@code terrarium} or {@code mapbox}
   * @param maxZoom the zoom elevations are read at
   * @param resolution metres per pixel at {@code maxZoom} on the equator (pixels shrink by
   *     cos(latitude) elsewhere): the resolution of the cached grid, not necessarily of the survey
   *     behind it
   * @param sourceResolution the resolution range of the data behind the tiles, when known
   *     (configured on the layer, or recorded when a DEM was uploaded); null otherwise
   * @param zoom with a location: the zoom that answered there (below {@code maxZoom} where the
   *     source has no finer tile); null without one
   */
  public record DatasetInfo(
      String id,
      String name,
      String encoding,
      int maxZoom,
      double resolution,
      ResolutionRange sourceResolution,
      Integer zoom) {}

  /** The DEM layers {@code auth} may read, with their properties. */
  public List<DatasetInfo> datasetInfo(Authentication auth) {
    return datasets(auth).stream().map(this::info).toList();
  }

  /**
   * As {@link #datasetInfo(Authentication)}, but only the datasets with an elevation at {@code at}
   * (a tile there, and not NoData), each with the resolution at that point: metres per pixel at
   * that latitude for the zoom that answered.
   *
   * @throws IOException when a source is unreachable or serves a broken tile
   */
  public List<DatasetInfo> datasetInfo(Authentication auth, LatLng at) throws IOException {
    List<DatasetInfo> out = new ArrayList<>();
    for (Layer layer : datasets(auth)) {
      Optional<Sampled> s = locate(layer, at);
      if (s.isEmpty() || Double.isNaN(s.get().height())) {
        continue;
      }
      DatasetInfo base = info(layer);
      double metres =
          EQUATOR_M
              * Math.cos(Math.toRadians(at.lat()))
              / ((double) s.get().tileSize() * (1L << s.get().zoom()));
      out.add(
          new DatasetInfo(
              base.id(),
              base.name(),
              base.encoding(),
              base.maxZoom(),
              Math.round(metres * 100.0) / 100.0,
              base.sourceResolution(),
              s.get().zoom()));
    }
    return out;
  }

  /** One {@code lat,lng} point (the {@code /datasets?location=} parameter). */
  public LatLng parseLocation(String location) {
    if (location == null || !location.contains(",")) {
      throw new ElevationRequestException("location must be a single lat,lng.");
    }
    List<LatLng> points = parseLatLngList(location.trim());
    if (points.size() != 1) {
      throw new ElevationRequestException("location must be a single lat,lng.");
    }
    return points.getFirst();
  }

  private DatasetInfo info(Layer layer) {
    String id = layer.effectiveId();
    int maxZoom = Math.clamp(layer.maxZoom(), 0, 24);
    return new DatasetInfo(
        id,
        layer.name() != null && !layer.name().isBlank() ? layer.name() : id,
        layer.demEncoding().map(DemEncoding::id).orElse(null),
        maxZoom,
        Math.round(EQUATOR_M / ((double) tileSize(layer) * (1L << maxZoom)) * 100.0) / 100.0,
        layer.demSourceResolution(),
        null);
  }

  /**
   * Tile edge in pixels: as decoded so far, else the TileJSON metadata of an XYZ layer, else the
   * usual 256.
   */
  private int tileSize(Layer layer) {
    return tiles
        .knownTileSize(layer.effectiveId())
        .orElseGet(
            () ->
                layer instanceof XyzLayer xyz
                        && xyz.sourceInfo() != null
                        && xyz.sourceInfo().tileSize() != null
                    ? xyz.sourceInfo().tileSize()
                    : 256);
  }

  /** The DEM layers {@code auth} may read, in layer-store order. */
  public List<Layer> datasets(Authentication auth) {
    return layerStore.getLayers().values().stream()
        .filter(l -> l.demEncoding().isPresent())
        .filter(l -> access.canRead(l, auth))
        .toList();
  }

  /**
   * Parses OpenTopoData {@code locations} (a {@code lat,lng|lat,lng} list or a Google polyline) and
   * expands {@code samples} along the path.
   */
  public List<LatLng> parseLocations(String locations, String samples) {
    if (locations == null || locations.isBlank()) {
      throw new ElevationRequestException(
          "No locations provided. Add locations in a query string.");
    }
    String trimmed = locations.trim();
    // Commas never occur in an encoded polyline (its alphabet is chars 63..126).
    List<LatLng> points = trimmed.contains(",") ? parseLatLngList(trimmed) : decode(trimmed);
    if (points.isEmpty()) {
      throw new ElevationRequestException("No locations provided.");
    }
    if (samples != null && !samples.isBlank()) {
      points = samplePath(points, parseSamples(samples));
    }
    int max = configuration.getElevation().getMaxLocations();
    if (points.size() > max) {
      throw new ElevationRequestException(
          "Too many locations provided (" + points.size() + "), the limit is " + max + ".");
    }
    return points;
  }

  /**
   * Looks up each point in the comma-separated {@code datasetNames}, falling back to the next
   * dataset where one has no data. Points no dataset covers get {@code nodataValue}.
   *
   * @throws ElevationRequestException for an unknown, unreadable or non-DEM dataset
   * @throws IOException when a source is unreachable or serves a broken tile
   */
  public List<Result> lookup(
      String datasetNames,
      List<LatLng> points,
      Interpolation interpolation,
      Double nodataValue,
      Authentication auth)
      throws IOException {
    List<Layer> layers = resolveDatasets(datasetNames, auth);
    List<Result> results = new ArrayList<>(points.size());
    for (LatLng p : points) {
      Double found = null;
      String dataset = layers.getLast().effectiveId();
      for (Layer layer : layers) {
        double h = sample(layer, p, interpolation);
        if (!Double.isNaN(h)) {
          found = round(h);
          dataset = layer.effectiveId();
          break;
        }
      }
      results.add(new Result(found != null ? found : nodataValue, p, dataset));
    }
    return results;
  }

  private List<Layer> resolveDatasets(String datasetNames, Authentication auth) {
    if (datasetNames == null || datasetNames.isBlank()) {
      throw new ElevationRequestException("No dataset name provided.");
    }
    LinkedHashSet<String> names = new LinkedHashSet<>();
    for (String n : datasetNames.split(",")) {
      if (!n.isBlank()) names.add(n.trim());
    }
    List<Layer> layers = new ArrayList<>();
    for (String name : names) {
      Optional<Layer> layer =
          layerStore
              .getLayer(name)
              .filter(l -> l.demEncoding().isPresent())
              .filter(l -> access.canRead(l, auth));
      // Unknown, private and non-DEM layers get the same answer, so ids of private layers
      // cannot be probed.
      layers.add(
          layer.orElseThrow(
              () -> new ElevationRequestException("Dataset '" + name + "' not in config.")));
    }
    if (layers.isEmpty()) {
      throw new ElevationRequestException("No dataset name provided.");
    }
    return layers;
  }

  /** Height at {@code p} from one layer; NaN when it has no data there. */
  double sample(Layer layer, LatLng p, Interpolation interpolation) throws IOException {
    DemSampler sampler = samplerAt(layer, p);
    return sampler == null ? Double.NaN : sampler.sample(p.lat(), p.lng(), interpolation);
  }

  /** A height read at {@code p}, with the zoom and tile size it came from. */
  record Sampled(double height, int zoom, int tileSize) {}

  /** The bilinear height at {@code p} and where it came from; empty where there is no tile. */
  Optional<Sampled> locate(Layer layer, LatLng p) throws IOException {
    DemSampler sampler = samplerAt(layer, p);
    if (sampler == null) {
      return Optional.empty();
    }
    double h = sampler.sample(p.lat(), p.lng(), Interpolation.BILINEAR);
    return Optional.of(new Sampled(h, sampler.zoom(), sampler.tileSize()));
  }

  /** The finest zoom (from the layer's max, up to MAX_ZOOM_FALLBACK coarser) with a tile at p. */
  private DemSampler samplerAt(Layer layer, LatLng p) throws IOException {
    int maxZoom = Math.clamp(layer.maxZoom(), 0, 24);
    int minZoom = Math.max(layer.effectiveMinZoom(), maxZoom - MAX_ZOOM_FALLBACK);
    for (int z = maxZoom; z >= minZoom; z--) {
      DemSampler sampler = new DemSampler(tiles, layer, z);
      if (sampler.covers(p.lat(), p.lng())) {
        return sampler;
      }
    }
    return null;
  }

  private static double round(double h) {
    return Math.round(h * 100.0) / 100.0;
  }

  // ── Location parsing ──────────────────────────────────────────────────────

  private static List<LatLng> parseLatLngList(String s) {
    List<LatLng> points = new ArrayList<>();
    for (String pair : s.split("\\|")) {
      String[] parts = pair.split(",");
      if (parts.length != 2) {
        throw new ElevationRequestException(
            "Unable to parse location '" + pair + "'. Use lat,lng|lat,lng or a polyline.");
      }
      double lat;
      double lng;
      try {
        lat = Double.parseDouble(parts[0].trim());
        lng = Double.parseDouble(parts[1].trim());
      } catch (NumberFormatException e) {
        throw new ElevationRequestException("Unable to parse location '" + pair + "'.");
      }
      if (!(lat >= -90 && lat <= 90) || !(lng >= -180 && lng <= 180)) {
        throw new ElevationRequestException(
            "Location '" + pair + "' out of range: lat must be -90..90 and lng -180..180.");
      }
      points.add(new LatLng(lat, lng));
    }
    return points;
  }

  private static List<LatLng> decode(String polyline) {
    List<LatLng> points = Polyline.decode(polyline);
    for (LatLng p : points) {
      if (Math.abs(p.lat()) > 90 || Math.abs(p.lng()) > 180) {
        throw new ElevationRequestException("Polyline decodes to an out-of-range location.");
      }
    }
    return points;
  }

  private int parseSamples(String samples) {
    int n;
    try {
      n = Integer.parseInt(samples.trim());
    } catch (NumberFormatException e) {
      throw new ElevationRequestException("samples must be an integer.");
    }
    int max = configuration.getElevation().getMaxLocations();
    if (n < 2) {
      throw new ElevationRequestException("samples must be at least 2.");
    }
    if (n > max) {
      throw new ElevationRequestException(
          "Too many samples requested (" + n + "), the limit is " + max + ".");
    }
    return n;
  }

  /** {@code n} points evenly spaced by great-circle distance along the path through {@code pts}. */
  static List<LatLng> samplePath(List<LatLng> pts, int n) {
    if (pts.size() == 1) {
      return Collections.nCopies(n, pts.getFirst());
    }
    double[] cumulative = new double[pts.size()];
    for (int i = 1; i < pts.size(); i++) {
      cumulative[i] = cumulative[i - 1] + haversine(pts.get(i - 1), pts.get(i));
    }
    double total = cumulative[pts.size() - 1];
    List<LatLng> out = new ArrayList<>(n);
    int seg = 1;
    for (int k = 0; k < n; k++) {
      double target = total * k / (n - 1);
      while (seg < pts.size() - 1 && cumulative[seg] < target) {
        seg++;
      }
      LatLng a = pts.get(seg - 1);
      LatLng b = pts.get(seg);
      double len = cumulative[seg] - cumulative[seg - 1];
      double f = len == 0 ? 0 : Math.clamp((target - cumulative[seg - 1]) / len, 0.0, 1.0);
      out.add(new LatLng(a.lat() + (b.lat() - a.lat()) * f, a.lng() + (b.lng() - a.lng()) * f));
    }
    return out;
  }

  static double haversine(LatLng a, LatLng b) {
    double dLat = Math.toRadians(b.lat() - a.lat());
    double dLng = Math.toRadians(b.lng() - a.lng());
    double h =
        Math.sin(dLat / 2) * Math.sin(dLat / 2)
            + Math.cos(Math.toRadians(a.lat()))
                * Math.cos(Math.toRadians(b.lat()))
                * Math.sin(dLng / 2)
                * Math.sin(dLng / 2);
    return 2 * EARTH_RADIUS_M * Math.asin(Math.min(1, Math.sqrt(h)));
  }
}
