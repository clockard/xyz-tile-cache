package org.lockard.xyztilecache.pmtilessource;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import org.lockard.xyztilecache.service.HttpFetcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Resolves PMTiles source URLs with a {@code {date}} (YYYYMMDD) placeholder to the newest build
 * that is actually published. Builds such as {@code https://build.protomaps.com/{date}.pmtiles} are
 * not produced every day, so blindly taking yesterday's date can point at a missing file. Today
 * (UTC) and up to {@link #DATE_LOOKBACK_DAYS} days before are probed with HEAD requests; a hit is
 * remembered for an hour. When nothing answers (offline, upstream down) yesterday's date is used.
 */
@Component
public class PmtilesSourceUrls {

  private static final Logger LOGGER = LoggerFactory.getLogger(PmtilesSourceUrls.class);

  /** How many days back (from today, UTC) to look for a published dated build. */
  static final int DATE_LOOKBACK_DAYS = 7;

  private static final Duration RESOLVED_TTL = Duration.ofHours(1);
  private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(10);

  private record Resolved(String url, Instant expires) {}

  private final HttpFetcher http;
  private final Map<String, Resolved> resolved = new ConcurrentHashMap<>();

  public PmtilesSourceUrls(HttpFetcher http) {
    this.http = http;
  }

  /** {@code sourceUrl} with its {@code {date}} resolved; unchanged when it has none. */
  public String resolve(String sourceUrl) {
    if (sourceUrl == null || !sourceUrl.contains("{date}")) {
      return sourceUrl;
    }
    Resolved cached = resolved.get(sourceUrl);
    if (cached != null && Instant.now().isBefore(cached.expires())) {
      return cached.url();
    }
    String url = resolve(sourceUrl, LocalDate.now(ZoneOffset.UTC), this::isPublished);
    if (url != null) {
      resolved.put(sourceUrl, new Resolved(url, Instant.now().plus(RESOLVED_TTL)));
      return url;
    }
    return withDate(sourceUrl, LocalDate.now(ZoneOffset.UTC).minusDays(1));
  }

  /** The newest dated URL {@code published} accepts, or null when none of them does. */
  static String resolve(String template, LocalDate today, Predicate<String> published) {
    for (int daysBack = 0; daysBack <= DATE_LOOKBACK_DAYS; daysBack++) {
      String candidate = withDate(template, today.minusDays(daysBack));
      if (published.test(candidate)) {
        return candidate;
      }
    }
    LOGGER.warn(
        "No published build found for {} in the last {} days.", template, DATE_LOOKBACK_DAYS);
    return null;
  }

  private static String withDate(String template, LocalDate date) {
    return template.replace("{date}", date.format(DateTimeFormatter.BASIC_ISO_DATE));
  }

  private boolean isPublished(String url) {
    try {
      HttpRequest request =
          http.request(URI.create(url))
              .method("HEAD", HttpRequest.BodyPublishers.noBody())
              .timeout(PROBE_TIMEOUT)
              .build();
      int status = http.client().send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
      return status >= 200 && status < 300;
    } catch (IOException | IllegalArgumentException e) {
      return false;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }
}
