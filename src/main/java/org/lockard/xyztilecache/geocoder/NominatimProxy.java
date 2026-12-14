package org.lockard.xyztilecache.geocoder;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import org.lockard.xyztilecache.cache.UpstreamThrottle;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

/**
 * Fallback to an upstream Nominatim when no local area answers. Follows Nominatim's usage policy:
 * one request at a time at most once per {@code minIntervalMs} for the whole instance, an
 * identifying User-Agent, and every answer cached ({@code _geocoder/.upstream-cache/}). Cached
 * answers are served while fresh, and when offline or upstream is unreachable whatever their age.
 * Only Nominatim's own query parameters are forwarded, so API tokens and other local parameters
 * never leave the instance.
 */
@Component
public class NominatimProxy {

  private static final Logger LOGGER = LoggerFactory.getLogger(NominatimProxy.class);

  static final String CACHE_DIR = ".upstream-cache";

  /** Parameters forwarded upstream; everything else (e.g. {@code key}) stays here. */
  private static final Set<String> FORWARDED =
      Set.of(
          "q",
          "amenity",
          "street",
          "city",
          "county",
          "state",
          "country",
          "postalcode",
          "format",
          "limit",
          "addressdetails",
          "extratags",
          "namedetails",
          "accept-language",
          "countrycodes",
          "layer",
          "featureType",
          "featuretype",
          "exclude_place_ids",
          "viewbox",
          "bounded",
          "polygon_geojson",
          "polygon_threshold",
          "dedupe",
          "lat",
          "lon",
          "zoom",
          "osm_ids");

  private static final Set<String> ENDPOINTS = Set.of("search", "reverse", "lookup");

  /** Where an answer came from. */
  public enum Origin {
    UPSTREAM,
    CACHE
  }

  public record Answer(byte[] body, Origin origin) {}

  private final XyzConfiguration configuration;
  private final XyzConfiguration.GeocoderUpstream settings;
  private final UpstreamThrottle throttle;
  private final GeocoderService geocoder;
  private final HttpClient http;
  private final Clock clock;
  private final Cache<String, Cached> memory = Caffeine.newBuilder().maximumSize(10_000).build();

  private final Object slotLock = new Object();
  private long nextSlotNanos = Long.MIN_VALUE;

  private record Cached(byte[] body, Instant fetchedAt) {}

  @Autowired
  public NominatimProxy(
      XyzConfiguration configuration, UpstreamThrottle throttle, GeocoderService geocoder) {
    this(configuration, throttle, geocoder, Clock.systemUTC());
  }

  NominatimProxy(
      XyzConfiguration configuration,
      UpstreamThrottle throttle,
      GeocoderService geocoder,
      Clock clock) {
    this.configuration = configuration;
    this.settings = configuration.getGeocoder().getUpstream();
    this.throttle = throttle;
    this.geocoder = geocoder;
    this.clock = clock;
    this.http =
        HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(Math.max(1, settings.getTimeoutSeconds())))
            .build();
  }

  public boolean enabled() {
    return settings.getUrl() != null && !settings.getUrl().isBlank();
  }

  /** Whether {@code auth} may use the fallback: signed in, or anonymous use allowed. */
  public boolean allowedFor(Authentication auth) {
    if (!enabled()) return false;
    if (settings.isAnonymous()) return true;
    return auth != null
        && auth.isAuthenticated()
        && !"anonymousUser".equals(String.valueOf(auth.getPrincipal()));
  }

  /**
   * Upstream's answer to {@code endpoint} ({@code search}, {@code reverse}, {@code lookup}) with
   * the Nominatim parameters of {@code params}; empty if there is none to give (offline and not
   * cached, rate limit wait too long, upstream failing).
   *
   * @param format the response format the caller gets (forwarded explicitly)
   */
  public Optional<Answer> answer(
      String endpoint, Map<String, List<String>> params, String format, String acceptLanguage) {
    if (!enabled() || !ENDPOINTS.contains(endpoint)) return Optional.empty();
    String query = query(params, format, acceptLanguage);
    String key = hash(endpoint + "?" + query);
    Optional<Cached> cached = cached(key);
    Instant now = clock.instant();
    if (cached.isPresent() && cached.get().fetchedAt().plus(settings.getCacheTtl()).isAfter(now)) {
      return Optional.of(new Answer(cached.get().body(), Origin.CACHE));
    }
    if (configuration.isOffline() || !awaitSlot()) {
      return cached.map(c -> new Answer(c.body(), Origin.CACHE));
    }
    String url = settings.getUrl().replaceAll("/+$", "") + "/" + endpoint + "?" + query;
    try {
      HttpRequest request =
          HttpRequest.newBuilder(URI.create(url))
              .GET()
              .timeout(Duration.ofSeconds(Math.max(1, settings.getTimeoutSeconds())))
              .header("User-Agent", userAgent())
              .header("Accept", "application/json")
              .build();
      HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
      if (response.statusCode() != 200) {
        LOGGER.warn(
            "Upstream Nominatim answered HTTP {} for /{}.", response.statusCode(), endpoint);
        return cached.map(c -> new Answer(c.body(), Origin.CACHE));
      }
      store(key, new Cached(response.body(), now));
      return Optional.of(new Answer(response.body(), Origin.UPSTREAM));
    } catch (IOException | IllegalArgumentException e) {
      LOGGER.warn("Upstream Nominatim unreachable: {}", e.getMessage());
      return cached.map(c -> new Answer(c.body(), Origin.CACHE));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return cached.map(c -> new Answer(c.body(), Origin.CACHE));
    }
  }

  private String userAgent() {
    String configured = settings.getUserAgent();
    return configured == null || configured.isBlank() ? throttle.userAgent() : configured;
  }

  /** The forwarded parameters, sorted (so equal queries share a cache entry), URL-encoded. */
  static String query(Map<String, List<String>> params, String format, String acceptLanguage) {
    TreeMap<String, String> kept = new TreeMap<>();
    params.forEach(
        (k, values) -> {
          if (FORWARDED.contains(k) && values != null && !values.isEmpty()) {
            String v = values.getFirst();
            if (v != null && !v.isBlank()) kept.put(k, v.trim());
          }
        });
    kept.put("format", format);
    if (!kept.containsKey("accept-language")
        && acceptLanguage != null
        && !acceptLanguage.isBlank()) {
      kept.put("accept-language", acceptLanguage);
    }
    StringBuilder sb = new StringBuilder();
    kept.forEach(
        (k, v) -> {
          if (!sb.isEmpty()) sb.append('&');
          sb.append(URLEncoder.encode(k, StandardCharsets.UTF_8))
              .append('=')
              .append(URLEncoder.encode(v, StandardCharsets.UTF_8));
        });
    return sb.toString();
  }

  /**
   * Waits for this instance's next upstream slot. False (without waiting) if it is further away
   * than {@code maxWaitMs}.
   */
  boolean awaitSlot() {
    long interval = Duration.ofMillis(Math.max(0, settings.getMinIntervalMs())).toNanos();
    long maxWait = Duration.ofMillis(Math.max(0, settings.getMaxWaitMs())).toNanos();
    long now = System.nanoTime();
    long slot;
    synchronized (slotLock) {
      slot = nextSlotNanos == Long.MIN_VALUE ? now : Math.max(now, nextSlotNanos);
      if (slot - now > maxWait) return false;
      nextSlotNanos = slot + interval;
    }
    long wait = slot - now;
    if (wait > 0) {
      try {
        Thread.sleep(Duration.ofNanos(wait));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
    }
    return true;
  }

  // ── Disk cache ──────────────────────────────────────────────────────────

  private Path cacheDir() {
    return geocoder.root().resolve(CACHE_DIR);
  }

  private Optional<Cached> cached(String key) {
    Cached hit = memory.getIfPresent(key);
    if (hit != null) return Optional.of(hit);
    Path file = cacheDir().resolve(key + ".json");
    try {
      if (!Files.isRegularFile(file)) return Optional.empty();
      Cached loaded =
          new Cached(Files.readAllBytes(file), Files.getLastModifiedTime(file).toInstant());
      memory.put(key, loaded);
      return Optional.of(loaded);
    } catch (IOException e) {
      return Optional.empty();
    }
  }

  private void store(String key, Cached value) {
    memory.put(key, value);
    try {
      Files.createDirectories(cacheDir());
      Path tmp = cacheDir().resolve(key + ".tmp");
      Files.write(tmp, value.body());
      Files.setLastModifiedTime(tmp, java.nio.file.attribute.FileTime.from(value.fetchedAt()));
      Files.move(
          tmp,
          cacheDir().resolve(key + ".json"),
          StandardCopyOption.REPLACE_EXISTING,
          StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException e) {
      LOGGER.warn("Could not cache upstream Nominatim answer: {}", e.getMessage());
    }
  }

  private static String hash(String s) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
