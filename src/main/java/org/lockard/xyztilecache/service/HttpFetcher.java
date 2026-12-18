package org.lockard.xyztilecache.service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.lockard.xyztilecache.cache.UpstreamThrottle;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.springframework.stereotype.Component;

/** Small GET client for style documents, TileJSON and style assets. */
@Component
public class HttpFetcher {

  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

  /** A failed upstream request (bad status, network error or bad URL). */
  public static class FetchException extends IOException {
    private final int status;

    public FetchException(String message, int status, Throwable cause) {
      super(message, cause);
      this.status = status;
    }

    /** Upstream HTTP status, or -1 when no response was received. */
    public int status() {
      return status;
    }
  }

  public record Response(int status, byte[] body, String contentType) {
    public boolean ok() {
      return status >= 200 && status < 300;
    }
  }

  private final HttpClient client;
  private final UpstreamThrottle throttle;

  public HttpFetcher(XyzConfiguration configuration, UpstreamThrottle throttle) {
    this.throttle = throttle;
    this.client =
        HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(Math.max(1, configuration.getTileTimeoutSeconds())))
            .build();
  }

  /**
   * The one HTTP client for upstream requests (tile sources, PMTiles archives, styles, geocoder
   * sources): follows redirects, connect timeout {@code xyz.tileTimeoutSeconds}.
   */
  public HttpClient client() {
    return client;
  }

  /** The User-Agent upstream requests identify with (see {@link UpstreamThrottle#userAgent()}). */
  public String userAgent() {
    return throttle.userAgent();
  }

  /** A request to {@code uri} with the cache's User-Agent. */
  public HttpRequest.Builder request(URI uri) {
    return request(uri, null);
  }

  /** A request with {@code userAgent}, or the cache's own when that is null or blank. */
  public HttpRequest.Builder request(URI uri, String userAgent) {
    return HttpRequest.newBuilder(uri)
        .header("User-Agent", userAgent == null || userAgent.isBlank() ? userAgent() : userAgent);
  }

  /** GETs {@code url}; any HTTP status is returned, only transport failures throw. */
  public Response get(String url) throws FetchException {
    URI uri;
    try {
      uri = URI.create(url);
    } catch (IllegalArgumentException e) {
      throw new FetchException("Invalid URL: " + url, -1, e);
    }
    if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())) {
      throw new FetchException("Only http(s) URLs can be fetched: " + url, -1, null);
    }
    HttpRequest request = request(uri).GET().timeout(REQUEST_TIMEOUT).build();
    try {
      HttpResponse<byte[]> response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
      return new Response(
          response.statusCode(),
          response.body(),
          response.headers().firstValue("Content-Type").orElse(null));
    } catch (IOException e) {
      throw new FetchException("Request to " + url + " failed: " + e.getMessage(), -1, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new FetchException("Interrupted fetching " + url, -1, e);
    }
  }

  /** GETs {@code url} and fails unless the response is 2xx. */
  public byte[] getOk(String url) throws FetchException {
    Response r = get(url);
    if (!r.ok()) {
      throw new FetchException(
          "Upstream returned HTTP " + r.status() + " for " + url, r.status(), null);
    }
    return r.body();
  }
}
