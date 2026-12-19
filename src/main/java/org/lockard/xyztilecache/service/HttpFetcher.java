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

/**
 * The one way out to the network: every upstream request (tile sources, PMTiles archives, styles,
 * geocoder sources) goes through {@link #send}, which adds the User-Agent and refuses while the
 * runtime offline flag is set. {@link #get} is a small GET for style documents, TileJSON and style
 * assets.
 */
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

  /** No request was made: offline mode is enabled ({@code /config/offline}). */
  public static class OfflineException extends FetchException {
    public OfflineException(URI uri) {
      super("Offline mode is enabled: no request to " + uri.getHost() + " is made.", -1, null);
    }
  }

  public record Response(int status, byte[] body, String contentType) {
    public boolean ok() {
      return status >= 200 && status < 300;
    }
  }

  private final XyzConfiguration configuration;
  private final HttpClient client;
  private final UpstreamThrottle throttle;

  public HttpFetcher(XyzConfiguration configuration, UpstreamThrottle throttle) {
    this.configuration = configuration;
    this.throttle = throttle;
    this.client =
        HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(Math.max(1, configuration.getTileTimeoutSeconds())))
            .build();
  }

  /**
   * Sends a request: follows redirects, connect timeout {@code xyz.tileTimeoutSeconds}. The request
   * carries the cache's User-Agent unless it sets its own.
   *
   * @throws OfflineException when offline mode is enabled; nothing is sent
   */
  public <T> HttpResponse<T> send(HttpRequest.Builder request, HttpResponse.BodyHandler<T> body)
      throws IOException, InterruptedException {
    HttpRequest built = request.build();
    if (configuration.isOffline()) {
      throw new OfflineException(built.uri());
    }
    if (built.headers().firstValue("User-Agent").isEmpty()) {
      built = request.setHeader("User-Agent", userAgent()).build();
    }
    return client.send(built, body);
  }

  /** The User-Agent upstream requests identify with (see {@link UpstreamThrottle#userAgent()}). */
  public String userAgent() {
    return throttle.userAgent();
  }

  /** A request with {@code userAgent}, or (when that is null or blank) the cache's own. */
  public static HttpRequest.Builder request(URI uri, String userAgent) {
    HttpRequest.Builder builder = HttpRequest.newBuilder(uri);
    return userAgent == null || userAgent.isBlank()
        ? builder
        : builder.header("User-Agent", userAgent);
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
    try {
      HttpResponse<byte[]> response =
          send(
              HttpRequest.newBuilder(uri).GET().timeout(REQUEST_TIMEOUT),
              HttpResponse.BodyHandlers.ofByteArray());
      return new Response(
          response.statusCode(),
          response.body(),
          response.headers().firstValue("Content-Type").orElse(null));
    } catch (OfflineException e) {
      throw e;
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
