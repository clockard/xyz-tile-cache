package org.lockard.xyztilecache.controller;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.lockard.xyztilecache.elevation.ElevationRequestException;
import org.lockard.xyztilecache.elevation.ElevationService;
import org.lockard.xyztilecache.elevation.Interpolation;
import org.lockard.xyztilecache.elevation.LatLng;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * OpenTopoData-compatible elevation API ({@code https://www.opentopodata.org/api/}). Datasets are
 * DEM layers, named by layer id; per-layer ACLs apply, and unknown or private datasets get the same
 * {@code INVALID_REQUEST} answer.
 */
@RestController
@ConditionalOnProperty(
    prefix = "xyz.elevation",
    name = "enabled",
    havingValue = "true",
    matchIfMissing = true)
class ElevationController {

  private static final Logger LOGGER = LoggerFactory.getLogger(ElevationController.class);

  private final ElevationService elevationService;

  ElevationController(ElevationService elevationService) {
    this.elevationService = elevationService;
  }

  /** GET with a query string, or POST with the same fields as form data. */
  @RequestMapping(
      value = "/v1/{datasets}",
      method = {RequestMethod.GET, RequestMethod.POST},
      produces = MediaType.APPLICATION_JSON_VALUE)
  Map<String, Object> elevation(
      @PathVariable("datasets") String datasets,
      @RequestParam(value = "locations", required = false) String locations,
      @RequestParam(value = "samples", required = false) String samples,
      @RequestParam(value = "interpolation", required = false) String interpolation,
      @RequestParam(value = "nodata_value", required = false) String nodataValue,
      @RequestParam(value = "format", required = false) String format)
      throws IOException {
    return answer(datasets, locations, samples, interpolation, nodataValue, format);
  }

  /** POST with a JSON body carrying the query-string fields. */
  @PostMapping(
      value = "/v1/{datasets}",
      consumes = MediaType.APPLICATION_JSON_VALUE,
      produces = MediaType.APPLICATION_JSON_VALUE)
  Map<String, Object> elevationJson(
      @PathVariable("datasets") String datasets, @RequestBody Map<String, Object> body)
      throws IOException {
    return answer(
        datasets,
        locationsOf(body.get("locations")),
        stringOf(body.get("samples")),
        stringOf(body.get("interpolation")),
        stringOf(body.get("nodata_value")),
        stringOf(body.get("format")));
  }

  /**
   * The readable DEM datasets. With {@code location=lat,lng}, only those with an elevation there,
   * and {@code resolution} is the pixel size at that point for the zoom that answered ({@code
   * zoom}).
   */
  @GetMapping(value = "/datasets", produces = MediaType.APPLICATION_JSON_VALUE)
  Map<String, Object> datasets(@RequestParam(value = "location", required = false) String location)
      throws IOException {
    List<ElevationService.DatasetInfo> infos =
        location == null
            ? elevationService.datasetInfo(currentAuth())
            : elevationService.datasetInfo(currentAuth(), elevationService.parseLocation(location));
    List<Map<String, Object>> list = new ArrayList<>();
    // OpenTopoData's fields (name, child_datasets) plus this cache's: display name, encoding, the
    // zoom heights are read at, and the pixel size in metres (at the equator, or at the location).
    for (ElevationService.DatasetInfo info : infos) {
      Map<String, Object> d = new LinkedHashMap<>();
      d.put("name", info.id());
      d.put("child_datasets", List.of());
      d.put("display_name", info.name());
      d.put("encoding", info.encoding());
      d.put("max_zoom", info.maxZoom());
      d.put("resolution", info.resolution());
      if (info.sourceResolution() != null) {
        // The data behind the tiles: min == max for uniform data, a range for mosaics.
        Map<String, Object> range = new LinkedHashMap<>();
        range.put("min", info.sourceResolution().min());
        range.put("max", info.sourceResolution().max());
        d.put("source_resolution", range);
      }
      if (info.zoom() != null) {
        d.put("zoom", info.zoom());
      }
      list.add(d);
    }
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("results", list);
    out.put("status", "OK");
    return out;
  }

  @GetMapping(value = "/health", produces = MediaType.APPLICATION_JSON_VALUE)
  Map<String, Object> health() {
    return Map.of("status", "OK");
  }

  private Map<String, Object> answer(
      String datasets,
      String locations,
      String samples,
      String interpolation,
      String nodataValue,
      String format)
      throws IOException {
    boolean geojson = parseFormat(format);
    Interpolation method = Interpolation.parse(interpolation);
    Double nodata = parseNodata(nodataValue);
    List<LatLng> points = elevationService.parseLocations(locations, samples);
    List<ElevationService.Result> results =
        elevationService.lookup(datasets, points, method, nodata, currentAuth());
    return geojson ? geojson(results) : json(results);
  }

  private static Map<String, Object> json(List<ElevationService.Result> results) {
    List<Map<String, Object>> list = new ArrayList<>(results.size());
    for (ElevationService.Result r : results) {
      Map<String, Object> item = new LinkedHashMap<>();
      item.put("dataset", r.dataset());
      item.put("elevation", r.elevation());
      Map<String, Object> location = new LinkedHashMap<>();
      location.put("lat", r.location().lat());
      location.put("lng", r.location().lng());
      item.put("location", location);
      list.add(item);
    }
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("results", list);
    out.put("status", "OK");
    return out;
  }

  private static Map<String, Object> geojson(List<ElevationService.Result> results) {
    List<Map<String, Object>> features = new ArrayList<>(results.size());
    for (ElevationService.Result r : results) {
      List<Object> coords = new ArrayList<>(3);
      coords.add(r.location().lng());
      coords.add(r.location().lat());
      coords.add(r.elevation());
      Map<String, Object> feature = new LinkedHashMap<>();
      feature.put("type", "Feature");
      feature.put("geometry", Map.of("type", "Point", "coordinates", coords));
      feature.put("properties", Map.of("dataset", r.dataset()));
      features.add(feature);
    }
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("type", "FeatureCollection");
    out.put("features", features);
    return out;
  }

  private static boolean parseFormat(String format) {
    if (format == null || format.isBlank() || format.equalsIgnoreCase("json")) {
      return false;
    }
    if (format.equalsIgnoreCase("geojson")) {
      return true;
    }
    throw new ElevationRequestException("Format must be 'json' or 'geojson'.");
  }

  /** {@code null} (default), {@code nan}, or an integer, as in OpenTopoData. */
  static Double parseNodata(String value) {
    if (value == null || value.isBlank() || value.trim().equalsIgnoreCase("null")) {
      return null;
    }
    String v = value.trim().toLowerCase(Locale.ROOT);
    if (v.equals("nan")) {
      return Double.NaN;
    }
    try {
      return (double) Integer.parseInt(v);
    } catch (NumberFormatException e) {
      throw new ElevationRequestException("nodata_value must be null, nan, or an integer.");
    }
  }

  /** JSON {@code locations}: the query-string form, or an array of pairs / objects / strings. */
  private static String locationsOf(Object value) {
    if (!(value instanceof List<?> list)) {
      return stringOf(value);
    }
    List<String> pairs = new ArrayList<>(list.size());
    for (Object item : list) {
      switch (item) {
        case List<?> pair when pair.size() == 2 -> pairs.add(pair.get(0) + "," + pair.get(1));
        case Map<?, ?> m when m.get("lat") != null && lngOf(m) != null ->
            pairs.add(m.get("lat") + "," + lngOf(m));
        case String s -> pairs.add(s);
        default ->
            throw new ElevationRequestException(
                "Unable to parse location " + item + ". Use [lat, lng] or {lat, lng}.");
      }
    }
    return String.join("|", pairs);
  }

  private static Object lngOf(Map<?, ?> m) {
    return m.get("lng") != null ? m.get("lng") : m.get("lon");
  }

  private static String stringOf(Object value) {
    return value == null ? null : value.toString();
  }

  private static Authentication currentAuth() {
    return SecurityContextHolder.getContext().getAuthentication();
  }

  @ExceptionHandler(ElevationRequestException.class)
  ResponseEntity<Map<String, Object>> invalid(ElevationRequestException e) {
    return ResponseEntity.status(HttpStatus.BAD_REQUEST)
        .contentType(MediaType.APPLICATION_JSON)
        .body(Map.of("status", "INVALID_REQUEST", "error", e.getMessage()));
  }

  @ExceptionHandler(IOException.class)
  ResponseEntity<Map<String, Object>> serverError(IOException e) {
    LOGGER.warn("Elevation lookup failed: {}", e.getMessage());
    return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
        .contentType(MediaType.APPLICATION_JSON)
        .body(Map.of("status", "SERVER_ERROR", "error", "Elevation source unavailable."));
  }
}
