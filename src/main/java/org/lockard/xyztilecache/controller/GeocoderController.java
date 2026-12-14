package org.lockard.xyztilecache.controller;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.geocoder.GeoPlace;
import org.lockard.xyztilecache.geocoder.GeocoderService;
import org.lockard.xyztilecache.geocoder.NominatimFormatter;
import org.lockard.xyztilecache.geocoder.NominatimFormatter.Format;
import org.lockard.xyztilecache.geocoder.NominatimProxy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Nominatim-compatible geocoding ({@code https://nominatim.org/release-docs/latest/api/}) over the
 * local gazetteers: {@code /nominatim/search}, {@code /reverse}, {@code /lookup}, {@code /status}.
 * Clients only need their base URL changed. Areas the caller may not read are invisible.
 */
@RestController
@RequestMapping("/nominatim")
@ConditionalOnProperty(
    prefix = "xyz.geocoder",
    name = "enabled",
    havingValue = "true",
    matchIfMissing = true)
class GeocoderController {

  private static final Logger LOGGER = LoggerFactory.getLogger(GeocoderController.class);
  private static final Pattern OSM_ID = Pattern.compile("[NWR]\\d{1,19}");
  private static final Set<String> LAYERS =
      Set.of("address", "poi", "railway", "natural", "manmade");
  private static final List<String> STRUCTURED =
      List.of("amenity", "street", "city", "county", "state", "country", "postalcode");
  private static final int MAX_LOOKUP_IDS = 50;

  private final GeocoderService geocoder;
  private final NominatimProxy upstream;
  private final XyzConfiguration.Geocoder settings;

  GeocoderController(
      GeocoderService geocoder, NominatimProxy upstream, XyzConfiguration configuration) {
    this.geocoder = geocoder;
    this.upstream = upstream;
    this.settings = configuration.getGeocoder();
  }

  /** Thrown for a malformed request; answered with Nominatim's 400 error body. */
  static final class BadRequest extends RuntimeException {
    BadRequest(String message) {
      super(message);
    }
  }

  @GetMapping(
      value = {"/search", "/search.php"},
      produces = MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> search(
      @RequestParam MultiValueMap<String, String> params, HttpServletRequest request)
      throws IOException {
    Format format = format(params, Format.JSONV2);
    String q = param(params, "q");
    String structured = structuredQuery(params);
    if (q != null && structured != null) {
      throw new BadRequest("Structured query parameters cannot be used together with 'q'.");
    }
    String query = q != null ? q : structured;
    if (query == null || query.isBlank()) {
      throw new BadRequest("Nothing to search for.");
    }
    int limit =
        Math.clamp(
            intParam(params, "limit", settings.getDefaultLimit()), 1, settings.getMaxResults());
    double[] viewbox = viewbox(param(params, "viewbox"));
    GeocoderService.SearchParams search =
        new GeocoderService.SearchParams(
            query,
            limit,
            viewbox,
            viewbox != null && bool(params, "bounded", false),
            countryCodes(param(params, "countrycodes")),
            layers(param(params, "layer")),
            featureType(param(params, "featureType", "featuretype")),
            placeIds(param(params, "exclude_place_ids")),
            bool(params, "dedupe", true));
    List<GeoPlace> places;
    try {
      places = geocoder.search(search, auth());
    } catch (IllegalArgumentException e) {
      throw new BadRequest(e.getMessage());
    }
    if (places.isEmpty()) {
      Optional<ResponseEntity<?>> fallback = upstream("search", params, request, format);
      if (fallback.isPresent()) return fallback.get();
    }
    return ok(NominatimFormatter.list(places, options(params, request, format, false, query)));
  }

  @GetMapping(
      value = {"/reverse", "/reverse.php"},
      produces = MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> reverse(
      @RequestParam MultiValueMap<String, String> params, HttpServletRequest request)
      throws IOException {
    Format format = format(params, Format.JSONV2);
    Double lat = doubleParam(params, "lat");
    Double lon = doubleParam(params, "lon");
    if (lat == null || lon == null) {
      throw new BadRequest("Need coordinates or OSM object to lookup.");
    }
    if (lat < -90 || lat > 90 || lon < -180 || lon > 180) {
      throw new BadRequest("Invalid coordinates.");
    }
    int zoom = intParam(params, "zoom", 18);
    Optional<GeoPlace> place =
        geocoder.reverse(lat, lon, zoom, layers(param(params, "layer")), auth());
    if (place.isEmpty()) {
      Optional<ResponseEntity<?>> fallback = upstream("reverse", params, request, format);
      if (fallback.isPresent()) return fallback.get();
    }
    return ok(NominatimFormatter.single(place, options(params, request, format, true, null)));
  }

  @GetMapping(
      value = {"/lookup", "/lookup.php"},
      produces = MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> lookup(
      @RequestParam MultiValueMap<String, String> params, HttpServletRequest request)
      throws IOException {
    Format format = format(params, Format.JSONV2);
    String ids = param(params, "osm_ids");
    if (ids == null || ids.isBlank()) {
      throw new BadRequest("Parameter 'osm_ids' is required.");
    }
    List<String> keys = new ArrayList<>();
    for (String id : ids.split(",")) {
      String key = id.trim().toUpperCase(Locale.ROOT);
      if (key.isEmpty()) continue;
      if (!OSM_ID.matcher(key).matches()) {
        throw new BadRequest("Parameter 'osm_ids': invalid OSM id '" + id.trim() + "'.");
      }
      if (!keys.contains(key)) keys.add(key);
    }
    if (keys.size() > MAX_LOOKUP_IDS) {
      throw new BadRequest("Parameter 'osm_ids': at most " + MAX_LOOKUP_IDS + " ids.");
    }
    List<GeoPlace> places = geocoder.lookup(keys, auth());
    if (places.isEmpty()) {
      Optional<ResponseEntity<?>> fallback = upstream("lookup", params, request, format);
      if (fallback.isPresent()) return fallback.get();
    }
    return ok(NominatimFormatter.list(places, options(params, request, format, false, null)));
  }

  @GetMapping(value = {"/status", "/status.php"})
  ResponseEntity<?> status(@RequestParam(value = "format", required = false) String format) {
    Authentication auth = auth();
    boolean hasData = !geocoder.readableAreas(auth).isEmpty() || upstream.allowedFor(auth);
    if ("json".equalsIgnoreCase(format)) {
      Map<String, Object> out = new LinkedHashMap<>();
      out.put("status", hasData ? 0 : 700);
      out.put("message", hasData ? "OK" : "No database");
      geocoder.dataUpdated(auth).ifPresent(t -> out.put("data_updated", t.toString()));
      out.put("software_version", "xyz-tile-cache");
      return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(out);
    }
    return ResponseEntity.status(hasData ? HttpStatus.OK : HttpStatus.INTERNAL_SERVER_ERROR)
        .contentType(MediaType.TEXT_PLAIN)
        .body(hasData ? "OK" : "ERROR: No database");
  }

  /**
   * Upstream Nominatim's answer when no local area has one (and the caller may use the fallback),
   * passed through as is. {@code X-Geocoder-Source} says whether it came from upstream or its
   * cache.
   */
  private Optional<ResponseEntity<?>> upstream(
      String endpoint,
      MultiValueMap<String, String> params,
      HttpServletRequest request,
      Format format) {
    if (!upstream.allowedFor(auth())) return Optional.empty();
    return upstream
        .answer(endpoint, params, format.parameter(), request.getHeader("Accept-Language"))
        .map(
            a ->
                ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .header(
                        "X-Geocoder-Source",
                        a.origin() == NominatimProxy.Origin.CACHE ? "upstream-cache" : "upstream")
                    .body(a.body()));
  }

  // ── Parameters ──────────────────────────────────────────────────────────

  private NominatimFormatter.Options options(
      MultiValueMap<String, String> params,
      HttpServletRequest request,
      Format format,
      boolean addressDefault,
      String query) {
    boolean addressDetails =
        bool(params, "addressdetails", addressDefault || format == Format.GEOCODEJSON);
    return new NominatimFormatter.Options(
        format,
        addressDetails,
        bool(params, "extratags", false),
        bool(params, "namedetails", false),
        bool(params, "polygon_geojson", false),
        languages(
            Optional.ofNullable(param(params, "accept-language"))
                .orElse(request.getHeader("Accept-Language"))),
        query,
        settings.getLicence());
  }

  static Format format(MultiValueMap<String, String> params, Format fallback) {
    try {
      return Format.parse(param(params, "format"), fallback);
    } catch (IllegalArgumentException e) {
      throw new BadRequest(e.getMessage());
    }
  }

  static String param(MultiValueMap<String, String> params, String... names) {
    for (String name : names) {
      String v = params.getFirst(name);
      if (v != null && !v.isBlank()) return v.trim();
    }
    return null;
  }

  private static boolean bool(MultiValueMap<String, String> params, String name, boolean fallback) {
    String v = param(params, name);
    if (v == null) return fallback;
    return switch (v.toLowerCase(Locale.ROOT)) {
      case "1", "true", "yes", "on" -> true;
      case "0", "false", "no", "off" -> false;
      default -> throw new BadRequest("Parameter '" + name + "' must be 0 or 1.");
    };
  }

  private static int intParam(MultiValueMap<String, String> params, String name, int fallback) {
    String v = param(params, name);
    if (v == null) return fallback;
    try {
      return Integer.parseInt(v);
    } catch (NumberFormatException e) {
      throw new BadRequest("Parameter '" + name + "' must be a number.");
    }
  }

  private static Double doubleParam(MultiValueMap<String, String> params, String name) {
    String v = param(params, name);
    if (v == null) return null;
    try {
      double d = Double.parseDouble(v);
      if (!Double.isFinite(d)) throw new NumberFormatException();
      return d;
    } catch (NumberFormatException e) {
      throw new BadRequest("Parameter '" + name + "' must be a number.");
    }
  }

  private static String structuredQuery(MultiValueMap<String, String> params) {
    List<String> parts = new ArrayList<>();
    for (String key : STRUCTURED) {
      String v = param(params, key);
      if (v != null) parts.add(v);
    }
    return parts.isEmpty() ? null : String.join(", ", parts);
  }

  /** {@code x1,y1,x2,y2} in any corner order → {@code [minLon, minLat, maxLon, maxLat]}. */
  static double[] viewbox(String v) {
    if (v == null) return null;
    String[] p = v.split(",");
    if (p.length != 4) throw new BadRequest("Parameter 'viewbox' must be x1,y1,x2,y2.");
    double[] d = new double[4];
    try {
      for (int i = 0; i < 4; i++) d[i] = Double.parseDouble(p[i].trim());
    } catch (NumberFormatException e) {
      throw new BadRequest("Parameter 'viewbox' must be x1,y1,x2,y2.");
    }
    double minLon = Math.min(d[0], d[2]), maxLon = Math.max(d[0], d[2]);
    double minLat = Math.min(d[1], d[3]), maxLat = Math.max(d[1], d[3]);
    if (minLon == maxLon || minLat == maxLat) {
      throw new BadRequest("Parameter 'viewbox' must be a box, not a line or point.");
    }
    return new double[] {
      Math.max(-180, minLon), Math.max(-90, minLat), Math.min(180, maxLon), Math.min(90, maxLat)
    };
  }

  private static Set<String> countryCodes(String v) {
    if (v == null) return null;
    Set<String> out = new LinkedHashSet<>();
    for (String c : v.split(",")) {
      String code = c.trim().toLowerCase(Locale.ROOT);
      if (code.isEmpty()) continue;
      if (!code.matches("[a-z]{2}")) {
        throw new BadRequest("Parameter 'countrycodes': '" + c.trim() + "' is not a country code.");
      }
      out.add(code);
    }
    return out;
  }

  private static Set<String> layers(String v) {
    if (v == null) return null;
    Set<String> out = new LinkedHashSet<>();
    for (String l : v.split(",")) {
      String layer = l.trim().toLowerCase(Locale.ROOT);
      if (layer.isEmpty()) continue;
      if (!LAYERS.contains(layer)) {
        throw new BadRequest(
            "Parameter 'layer' must be one of address, poi, railway, natural, manmade.");
      }
      out.add(layer);
    }
    return out;
  }

  private static String featureType(String v) {
    if (v == null) return null;
    String t = v.toLowerCase(Locale.ROOT);
    if (!Set.of("country", "state", "city", "settlement").contains(t)) {
      throw new BadRequest(
          "Parameter 'featureType' must be one of country, state, city, settlement.");
    }
    return t;
  }

  private static Set<Long> placeIds(String v) {
    if (v == null) return null;
    Set<Long> out = new LinkedHashSet<>();
    for (String id : v.split(",")) {
      if (id.isBlank()) continue;
      try {
        out.add(Long.parseLong(id.trim()));
      } catch (NumberFormatException e) {
        throw new BadRequest("Parameter 'exclude_place_ids' must be a list of place ids.");
      }
    }
    return out;
  }

  /** {@code de,en-GB;q=0.8} → {@code [de, en-GB, en]}: the {@code name:xx} keys to try. */
  static List<String> languages(String header) {
    List<String> out = new ArrayList<>();
    if (header == null) return out;
    for (String part : header.split(",")) {
      String tag = part.split(";")[0].trim();
      if (tag.isEmpty() || "*".equals(tag)) continue;
      if (!out.contains(tag)) out.add(tag);
      int dash = tag.indexOf('-');
      if (dash > 0 && !out.contains(tag.substring(0, dash))) out.add(tag.substring(0, dash));
    }
    return out;
  }

  private static Authentication auth() {
    return SecurityContextHolder.getContext().getAuthentication();
  }

  private static ResponseEntity<Object> ok(Object body) {
    return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body);
  }

  @ExceptionHandler(BadRequest.class)
  ResponseEntity<Map<String, Object>> badRequest(BadRequest e) {
    return ResponseEntity.status(HttpStatus.BAD_REQUEST)
        .contentType(MediaType.APPLICATION_JSON)
        .body(NominatimFormatter.error(400, e.getMessage()));
  }

  @ExceptionHandler(IOException.class)
  ResponseEntity<Map<String, Object>> serverError(IOException e) {
    LOGGER.warn("Geocoder query failed: {}", e.getMessage());
    return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
        .contentType(MediaType.APPLICATION_JSON)
        .body(NominatimFormatter.error(500, "Geocoder unavailable."));
  }
}
