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
import java.util.Set;
import org.lockard.xyztilecache.cache.UpstreamUnavailableException;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.LayerRuntimeState;
import org.lockard.xyztilecache.model.StyleLayer;
import org.lockard.xyztilecache.model.TileResult;
import org.lockard.xyztilecache.security.RenderTokenAuthFilter;
import org.lockard.xyztilecache.service.StyleFiles;
import org.lockard.xyztilecache.service.StyleRewriter;
import org.lockard.xyztilecache.store.LayerStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

/**
 * Serves STYLE layers by asking the renderer sidecar (chiitiler) to draw the tile from the layer's
 * style. The sidecar loads the internal copy of the style from this cache ({@code
 * /layers/{id}/style.json?internal=true}), so all source tiles and assets it needs come from (and
 * are cached by) this cache. Rendered bytes are not written to disk; an optional in-memory cache
 * ({@code xyz.render.memoryCacheBytes}) absorbs repeated requests while panning.
 */
@Component
public class StyleTileHandler implements TileSourceHandler {

  private static final Logger LOGGER = LoggerFactory.getLogger(StyleTileHandler.class);

  private final XyzConfiguration configuration;
  private final LayerStore layerStore;
  private final StyleFiles styleFiles;
  private final HttpClient client;
  private final Cache<String, TileResult> memoryCache;

  public StyleTileHandler(
      XyzConfiguration configuration, LayerStore layerStore, StyleFiles styleFiles) {
    this.configuration = configuration;
    this.layerStore = layerStore;
    this.styleFiles = styleFiles;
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

  @Override
  public Set<Layer.SourceType> sourceTypes() {
    return Set.of(Layer.SourceType.STYLE);
  }

  @Override
  public Optional<TileResult> getTile(Layer layer, int z, int x, int y) throws IOException {
    if (!(layer instanceof StyleLayer rendered)) {
      throw new IllegalArgumentException("Not a style layer: " + layer.effectiveId());
    }
    if (styleFiles.manifest(layer.effectiveId()).isEmpty()) {
      // Created from config and not imported yet (or the import failed): nothing to render from.
      throw new UpstreamUnavailableException(
          "Style for layer " + layer.effectiveId() + " has not been imported yet.");
    }
    String rendererUrl = configuration.getRender().getUrl();
    if (rendererUrl == null || rendererUrl.isBlank()) {
      throw new UpstreamUnavailableException(
          "No renderer configured (xyz.render.url) for layer " + layer.effectiveId());
    }
    String key = layer.effectiveId() + "/" + z + "/" + x + "/" + y;
    if (memoryCache != null) {
      TileResult hit = memoryCache.getIfPresent(key);
      if (hit != null) return Optional.of(hit);
    }

    LayerRuntimeState state = layerStore.getRuntimeState(layer.effectiveId());
    if (state.requestStrategy() == Layer.RequestStrategy.BLOCK) {
      throw new UpstreamUnavailableException(
          "Renderer for layer " + layer.effectiveId() + " is temporarily blocked.");
    }
    String url = renderUrl(rendererUrl, rendered, styleUrl(rendered), z, x, y);
    HttpResponse<byte[]> response;
    try {
      HttpRequest request =
          HttpRequest.newBuilder(URI.create(url))
              .GET()
              .timeout(
                  Duration.ofSeconds(Math.max(1, configuration.getRender().getTimeoutSeconds())))
              .build();
      response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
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
      LOGGER.warn(
          "Renderer returned HTTP {} for layer {} tile {}.", status, layer.effectiveId(), key);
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
        response.headers().firstValue("Content-Type").orElse(contentTypeFor(rendered.format()));
    TileResult result = new TileResult(response.body(), 0, contentType);
    if (memoryCache != null) memoryCache.put(key, result);
    return Optional.of(result);
  }

  /** URL of the internal style the renderer loads, with the service token when one is set. */
  String styleUrl(StyleLayer layer) {
    String base = configuration.getRender().getInternalBaseUrl();
    if (base == null || base.isBlank()) {
      // Same host the client used; works when renderer and cache share a network namespace.
      base = ServletUriComponentsBuilder.fromCurrentContextPath().build().toUriString();
    }
    if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
    Map<String, String> query = new LinkedHashMap<>();
    query.put("internal", "true");
    // The renderer caches the styles it fetches: a version that changes with the layer's settings
    // and its imported style makes it load the new one instead of drawing a stale copy.
    query.put("v", styleVersion(layer));
    String token = configuration.getRender().getServiceToken();
    if (token != null && !token.isBlank()) {
      query.put(RenderTokenAuthFilter.PARAM, token);
    }
    return StyleRewriter.withQuery(base + "/layers/" + layer.effectiveId() + "/style.json", query);
  }

  private String styleVersion(StyleLayer layer) {
    String imported = styleFiles.manifest(layer.effectiveId()).map(m -> m.importedAt()).orElse("");
    return Integer.toHexString(
        java.util.Objects.hash(
            layer.urlTemplate(), layer.excludedSources(), layer.excludedLayers(), imported));
  }

  /** Rendered tiles of a changed layer must not come from the memory cache. */
  @org.springframework.context.event.EventListener
  void onLayerChanged(org.lockard.xyztilecache.model.LayerChangedEvent event) {
    evict(event.layerName());
  }

  /** Nor those of a layer whose style was re-imported. */
  @org.springframework.context.event.EventListener
  void onStyleRefreshed(org.lockard.xyztilecache.model.StyleRefreshedEvent event) {
    evict(event.layerId());
  }

  private void evict(String layerId) {
    if (memoryCache == null) return;
    String prefix = layerId + "/";
    memoryCache.asMap().keySet().removeIf(k -> k.startsWith(prefix));
  }

  /** chiitiler: {@code /tiles/{z}/{x}/{y}[@{n}x].{ext}?url=&tileSize=&margin=}. */
  String renderUrl(String rendererUrl, StyleLayer layer, String styleUrl, int z, int x, int y) {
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
        + (layer.scale() > 1 ? "@" + layer.scale() + "x" : "")
        + "."
        + layer.format()
        + "?url="
        + URLEncoder.encode(styleUrl, StandardCharsets.UTF_8)
        + "&tileSize="
        + layer.tileSize()
        + (margin > 0 ? "&margin=" + margin : "");
  }

  private static String contentTypeFor(String format) {
    return switch (format) {
      case "webp" -> "image/webp";
      case "jpg" -> "image/jpeg";
      default -> "image/png";
    };
  }
}
