package org.lockard.xyztilecache.style;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.StyleLayer;
import org.lockard.xyztilecache.service.HttpFetcher;
import org.lockard.xyztilecache.tools.FileOps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * A style's glyphs and sprites: served from the layer's directory, fetched from upstream (online)
 * and stored on first use, or all fetched ahead of time for offline use.
 */
@Component
public class StyleAssets {

  private static final Logger LOGGER = LoggerFactory.getLogger(StyleAssets.class);
  private static final int GLYPH_FETCH_CONCURRENCY = 8;

  private final XyzConfiguration configuration;
  private final HttpFetcher http;
  private final StyleFiles files;
  private final ObjectMapper mapper;

  public StyleAssets(
      XyzConfiguration configuration, HttpFetcher http, StyleFiles files, ObjectMapper mapper) {
    this.configuration = configuration;
    this.http = http;
    this.files = files;
    this.mapper = mapper;
  }

  /**
   * The stored style ({@code style} null) or variant of {@code layer}, rewritten so every URL in it
   * points at this cache ({@link StyleRewriter}). A variant that shares the default style's glyphs
   * or sprites is pointed at the default's copies.
   *
   * @param root the directory the style is stored in
   */
  public ObjectNode servedStyle(
      StyleLayer layer,
      String style,
      StyleManifest manifest,
      Path root,
      StyleRewriter.Target target)
      throws IOException {
    String id = layer.effectiveId();
    ObjectNode stored;
    try {
      JsonNode node = mapper.readTree(root.resolve(StyleFiles.STYLE_JSON).toFile());
      if (!(node instanceof ObjectNode obj)) throw new IOException("style.json is not an object");
      stored = obj;
    } catch (JacksonException e) {
      throw new IOException("Stored style '" + style + "' of layer '" + id + "' is unreadable", e);
    }
    StyleManifest base = files.manifest(id).orElse(manifest);
    String own = style == null ? "" : "/" + StyleFiles.STYLES + "/" + style;
    return StyleRewriter.rewrite(
        stored,
        id,
        manifest,
        target,
        new HashSet<>(layer.excludedLayers()),
        manifest.sharesGlyphsWith(base) ? "" : own,
        manifest.sharesSpritesWith(base) ? "" : own);
  }

  /**
   * Glyph PBF for a style layer, from disk or (online) fetched and stored on first use. A range the
   * upstream does not have is stored and served as an empty PBF, which renderers treat as "no
   * glyphs in this range" instead of failing the whole render.
   *
   * <p>Only font stacks the style's manifest lists are stored, and only while free disk space is
   * above {@code xyz.minFreeDiskBytes}: any reader can name a stack, and storing every one asked
   * for would let them fill the disk. Other stacks are passed through from upstream unstored.
   */
  public byte[] glyphs(Path root, StyleManifest manifest, String fontstack, String range)
      throws IOException {
    Path file = StyleFiles.fontIn(root, fontstack, range);
    if (Files.exists(file)) {
      return Files.readAllBytes(file);
    }
    if (configuration.isOffline() || manifest.glyphsUrl() == null) {
      return new byte[0];
    }
    HttpFetcher.Response r = http.get(glyphUrl(manifest.glyphsUrl(), fontstack, range));
    if (r.ok() || r.status() == 404) {
      byte[] body = r.ok() ? r.body() : new byte[0];
      if (manifest.fontstacks().contains(fontstack) && hasFreeDiskSpace()) {
        StyleFiles.write(file, body);
      }
      return body;
    }
    throw new HttpFetcher.FetchException(
        "Upstream returned HTTP " + r.status() + " for glyphs " + fontstack + " " + range,
        r.status(),
        null);
  }

  /**
   * A sprite file under {@code root}, or (online) fetched from the manifest's sprite URL and stored
   * on first use. Empty when the manifest has no such sprite or upstream does not have the file.
   *
   * @param ratio {@code ""} or {@code "@2x"}
   * @param ext {@code json} or {@code png}
   */
  public Optional<byte[]> sprite(
      Path root, StyleManifest manifest, String spriteId, String ratio, String ext)
      throws IOException {
    Path file = StyleFiles.spriteIn(root, spriteId, ratio, ext);
    if (Files.isRegularFile(file)) {
      return Optional.of(Files.readAllBytes(file));
    }
    String base = manifest.sprites().get(spriteId);
    if (base == null || configuration.isOffline()) {
      return Optional.empty();
    }
    HttpFetcher.Response r = http.get(spriteUrl(base, ratio + "." + ext));
    if (r.status() == 404) return Optional.empty();
    if (!r.ok()) {
      throw new HttpFetcher.FetchException(
          "Upstream returned HTTP " + r.status() + " for sprite " + spriteId + ratio,
          r.status(),
          null);
    }
    if (hasFreeDiskSpace()) StyleFiles.write(file, r.body());
    return Optional.of(r.body());
  }

  /**
   * Fetches (online) every glyph range of the manifest's font stacks that is not stored under
   * {@code root} yet, so the style's labels draw without network access, e.g. before an export for
   * an offline instance. Ranges upstream does not have are stored empty. A no-op offline or for a
   * style without glyphs.
   *
   * @return how many font stacks had ranges that could not be fetched (retried on first use)
   */
  public int completeGlyphs(Path root, StyleManifest manifest) throws IOException {
    if (configuration.isOffline() || manifest.glyphsUrl() == null) return 0;
    List<String> warnings = new ArrayList<>();
    for (String stack : manifest.fontstacks()) {
      if (StyleFiles.isSafeFontstack(stack) && hasFreeDiskSpace()) {
        downloadGlyphs(root, manifest.glyphsUrl(), stack, warnings);
      }
    }
    warnings.forEach(w -> LOGGER.warn("Glyphs under {}: {}", root, w));
    return warnings.size();
  }

  void downloadSprite(Path root, String spriteId, String baseUrl, List<String> warnings)
      throws IOException {
    for (String ratio : List.of("", "@2x")) {
      for (String ext : List.of("json", "png")) {
        HttpFetcher.Response r = http.get(spriteUrl(baseUrl, ratio + "." + ext));
        if (r.ok()) {
          StyleFiles.write(StyleFiles.spriteIn(root, spriteId, ratio, ext), r.body());
        } else if (ratio.isEmpty()) {
          warnings.add(
              "Sprite '" + spriteId + "' " + ext + " unavailable (HTTP " + r.status() + ").");
        }
      }
    }
  }

  void downloadGlyphs(Path root, String glyphsUrl, String stack, List<String> warnings)
      throws IOException {
    Semaphore permits = new Semaphore(GLYPH_FETCH_CONCURRENCY);
    AtomicInteger failures = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>();
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      for (int start = 0; start < 65536; start += 256) {
        String range = start + "-" + (start + 255);
        futures.add(
            executor.submit(
                () -> {
                  permits.acquire();
                  try {
                    Path file = StyleFiles.fontIn(root, stack, range);
                    if (Files.exists(file)) return null; // already stored (completeGlyphs)
                    HttpFetcher.Response r = http.get(glyphUrl(glyphsUrl, stack, range));
                    if (r.ok()) {
                      StyleFiles.write(file, r.body());
                    } else if (r.status() == 404) {
                      StyleFiles.write(file, new byte[0]);
                    } else {
                      failures.incrementAndGet();
                    }
                  } catch (HttpFetcher.FetchException e) {
                    failures.incrementAndGet();
                  } finally {
                    permits.release();
                  }
                  return null;
                }));
      }
      for (Future<?> f : futures) {
        f.get();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted downloading glyphs for " + stack, e);
    } catch (ExecutionException e) {
      throw new IOException("Failed to store glyphs for " + stack, e.getCause());
    }
    if (failures.get() > 0) {
      warnings.add(
          failures.get()
              + " glyph range(s) of '"
              + stack
              + "' could not be fetched; they are retried on first use.");
    }
  }

  /** MapLibre's substitution: the stack is URL-encoded as one path segment. */
  static String glyphUrl(String template, String fontstack, String range) {
    String encoded = URLEncoder.encode(fontstack, StandardCharsets.UTF_8).replace("+", "%20");
    return template.replace("{fontstack}", encoded).replace("{range}", range);
  }

  /** Inserts {@code suffix} (e.g. {@code @2x.png}) before any query string. */
  static String spriteUrl(String base, String suffix) {
    int q = base.indexOf('?');
    return q < 0 ? base + suffix : base.substring(0, q) + suffix + base.substring(q);
  }

  boolean hasFreeDiskSpace() {
    try {
      long free = FileOps.usableSpace(Paths.get(configuration.getBaseTileDirectory()));
      if (free < configuration.getMinFreeDiskBytes()) {
        LOGGER.warn(
            "Free disk space ({} MB) is below minimum ({} MB). Glyphs will not be stored.",
            free / (1024 * 1024),
            configuration.getMinFreeDiskBytes() / (1024 * 1024));
        return false;
      }
    } catch (IOException e) {
      LOGGER.warn("Could not check disk free space — proceeding with glyph write.", e);
    }
    return true;
  }
}
