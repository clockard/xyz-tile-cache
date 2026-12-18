package org.lockard.xyztilecache.handler;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.lockard.xyztilecache.cache.UpstreamUnavailableException;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.LayerChangedEvent;
import org.lockard.xyztilecache.model.LayerRuntimeState;
import org.lockard.xyztilecache.model.StyleManifest;
import org.lockard.xyztilecache.model.StyleRefreshedEvent;
import org.lockard.xyztilecache.model.TileFormat;
import org.lockard.xyztilecache.model.TileResult;
import org.lockard.xyztilecache.security.RenderTokenAuthFilter;
import org.lockard.xyztilecache.service.StyleRewriter;
import org.lockard.xyztilecache.store.LayerStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

/**
 * Asks the renderer (chiitiler) to draw one tile from a style this cache serves at {@code
 * /layers/{id}/style.json}. Used for STYLE layers and for the predefined styles of PMTiles layers.
 * The renderer loads the style, and every tile, glyph and sprite it references, from this cache.
 * Rendered bytes are never written to disk; an optional in-memory cache ({@code
 * xyz.render.memoryCacheBytes}) absorbs repeated requests while panning.
 *
 * <p>Renderer failures feed a circuit breaker: a STYLE layer's own one, and for other layers a
 * separate one, so a renderer outage never blocks the layer's raw tiles.
 */
@Component
public class TileRenderer {

  private static final Logger LOGGER = LoggerFactory.getLogger(TileRenderer.class);

  /** What to draw: the style ({@code null} = the layer's default) and the image settings. */
  public record Request(String style, String format, int tileSize, int scale, String version) {}

  private final XyzConfiguration configuration;
  private final LayerStore layerStore;
  private final HttpClient client;
  private final Cache<String, TileResult> memoryCache;
  private final Map<String, LayerRuntimeState> renderStates = new ConcurrentHashMap<>();

  public TileRenderer(XyzConfiguration configuration, LayerStore layerStore) {
    this.configuration = configuration;
    this.layerStore = layerStore;
    this.client =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(Math.max(1, configuration.getTileTimeoutSeconds())))
            .build();
    XyzConfiguration.Render render = configuration.getRender();
    this.memoryCache =
        render.getMemoryCacheBytes() > 0
            ? Caffeine.newBuilder()
                .maximumWeight(render.getMemoryCacheBytes())
                .weigher((String k, TileResult v) -> v.data().length + k.length())
                .expireAfterWrite(Duration.ofSeconds(Math.max(1, render.getMaxAgeSeconds())))
                .build()
            : null;
  }

  public Optional<TileResult> render(Layer layer, Request request, int z, int x, int y)
      throws IOException {
    String layerId = layer.effectiveId();
    String rendererUrl = configuration.getRender().getUrl();
    if (rendererUrl == null || rendererUrl.isBlank()) {
      throw new UpstreamUnavailableException(
          "No renderer configured (xyz.render.url) for layer " + layerId);
    }
    String key =
        layerId
            + "/"
            + (request.style() == null ? StyleManifest.DEFAULT_STYLE : request.style())
            + "/"
            + request.format()
            + "/"
            + request.tileSize()
            + "@"
            + request.scale()
            + "/"
            + z
            + "/"
            + x
            + "/"
            + y;
    if (memoryCache != null) {
      TileResult hit = memoryCache.getIfPresent(key);
      if (hit != null) return Optional.of(hit);
    }

    LayerRuntimeState state = stateFor(layer);
    if (state.requestStrategy() == Layer.RequestStrategy.BLOCK) {
      throw new UpstreamUnavailableException(
          "Renderer for layer " + layerId + " is temporarily blocked.");
    }
    String url = renderUrl(rendererUrl, request, styleUrl(layerId, request), z, x, y);
    HttpResponse<byte[]> response;
    try {
      HttpRequest httpRequest =
          HttpRequest.newBuilder(URI.create(url))
              .GET()
              .timeout(
                  Duration.ofSeconds(Math.max(1, configuration.getRender().getTimeoutSeconds())))
              .build();
      response = client.send(httpRequest, HttpResponse.BodyHandlers.ofByteArray());
    } catch (IOException e) {
      state.sourceFailed();
      LOGGER.debug("Renderer request failed for {}: {}", key, e.getMessage());
      throw new UpstreamUnavailableException("Renderer unreachable: " + e.getMessage());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted waiting for renderer", e);
    }
    int status = response.statusCode();
    if (status >= 500) {
      state.sourceFailed();
      LOGGER.warn("Renderer returned HTTP {} for layer {} tile {}.", status, layerId, key);
      throw new UpstreamUnavailableException("Renderer returned HTTP " + status);
    }
    state.sourceSucceeded();
    if (status == 404) {
      throw new TileNotFoundException();
    }
    if (status < 200 || status >= 300) {
      throw new IOException("Renderer returned HTTP " + status + " for " + key);
    }
    String contentType =
        response.headers().firstValue("Content-Type").orElse(contentTypeFor(request.format()));
    TileResult result = new TileResult(response.body(), false, contentType);
    if (memoryCache != null) memoryCache.put(key, result);
    return Optional.of(result);
  }

  private LayerRuntimeState stateFor(Layer layer) {
    if (layer.sourceType() == Layer.SourceType.STYLE) {
      return layerStore.getRuntimeState(layer.effectiveId());
    }
    return renderStates.computeIfAbsent(layer.effectiveId(), k -> new LayerRuntimeState());
  }

  /** URL of the internal style the renderer loads, with the service token when one is set. */
  String styleUrl(String layerId, Request request) {
    String base = configuration.getRender().getInternalBaseUrl();
    if (base == null || base.isBlank()) {
      // Same host the client used; works when renderer and cache share a network namespace.
      base = ServletUriComponentsBuilder.fromCurrentContextPath().build().toUriString();
    }
    if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
    Map<String, String> query = new LinkedHashMap<>();
    query.put("internal", "true");
    if (request.style() != null && !request.style().equals(StyleManifest.DEFAULT_STYLE)) {
      query.put("style", request.style());
    }
    // The renderer caches the styles it fetches: a version that changes with the layer's settings
    // and its imported style makes it load the new one instead of drawing a stale copy.
    query.put("v", request.version());
    String token = configuration.getRender().getServiceToken();
    if (token != null && !token.isBlank()) {
      query.put(RenderTokenAuthFilter.PARAM, token);
    }
    return StyleRewriter.withQuery(base + "/layers/" + layerId + "/style.json", query);
  }

  /** chiitiler: {@code /tiles/{z}/{x}/{y}[@{n}x].{ext}?url=&tileSize=&margin=}. */
  String renderUrl(String rendererUrl, Request request, String styleUrl, int z, int x, int y) {
    int margin = Math.max(0, configuration.getRender().getMargin());
    String base =
        rendererUrl.endsWith("/")
            ? rendererUrl.substring(0, rendererUrl.length() - 1)
            : rendererUrl;
    return base
        + "/tiles/"
        + z
        + "/"
        + x
        + "/"
        + y
        + (request.scale() > 1 ? "@" + request.scale() + "x" : "")
        + "."
        + request.format()
        + "?url="
        + URLEncoder.encode(styleUrl, StandardCharsets.UTF_8)
        + "&tileSize="
        + request.tileSize()
        + (margin > 0 ? "&margin=" + margin : "");
  }

  /** Rendered tiles of a changed layer must not come from the memory cache. */
  @EventListener
  void onLayerChanged(LayerChangedEvent event) {
    evict(event.layerName());
  }

  /** Nor those of a layer whose style was re-imported. */
  @EventListener
  void onStyleRefreshed(StyleRefreshedEvent event) {
    evict(event.layerId());
  }

  private void evict(String layerId) {
    renderStates.remove(layerId);
    if (memoryCache == null) return;
    String prefix = layerId + "/";
    memoryCache.asMap().keySet().removeIf(k -> k.startsWith(prefix));
  }

  /** The image format for a request extension, or {@code null} when it is not a rendered one. */
  public static String formatOf(String ext) {
    return TileFormat.fromExtension(ext)
        .filter(RENDERED_FORMATS::contains)
        .map(TileFormat::extension)
        .orElse(null);
  }

  private static final java.util.Set<TileFormat> RENDERED_FORMATS =
      java.util.EnumSet.of(TileFormat.PNG, TileFormat.WEBP, TileFormat.JPEG);

  private static String contentTypeFor(String format) {
    return TileFormat.fromExtension(format).orElse(TileFormat.PNG).contentType();
  }
}
