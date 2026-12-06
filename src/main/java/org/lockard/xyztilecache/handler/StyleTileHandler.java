package org.lockard.xyztilecache.handler;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.lockard.xyztilecache.cache.UpstreamUnavailableException;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.StyleLayer;
import org.lockard.xyztilecache.model.StyleManifest;
import org.lockard.xyztilecache.model.TileResult;
import org.lockard.xyztilecache.service.StyleFiles;
import org.springframework.stereotype.Component;

/**
 * Serves STYLE layers: the renderer (chiitiler, see {@link TileRenderer}) draws each tile from the
 * layer's style, or from one of its named variants ({@code ?style=}), as this cache serves it at
 * {@code /layers/{id}/style.json}. So all source tiles and assets it needs come from (and are
 * cached by) this cache. Rendered bytes are not written to disk.
 */
@Component
public class StyleTileHandler implements TileSourceHandler {

  private final StyleFiles styleFiles;
  private final TileRenderer renderer;

  public StyleTileHandler(StyleFiles styleFiles, TileRenderer renderer) {
    this.styleFiles = styleFiles;
    this.renderer = renderer;
  }

  @Override
  public Set<Layer.SourceType> sourceTypes() {
    return Set.of(Layer.SourceType.STYLE);
  }

  @Override
  public Optional<TileResult> getTile(Layer layer, int z, int x, int y) throws IOException {
    return getTile(layer, null, null, z, x, y);
  }

  /**
   * @param style variant name, or {@code null}/{@code "default"} for the layer's own style
   * @param format {@code png}, {@code webp} or {@code jpg}; {@code null} = the layer's format
   */
  public Optional<TileResult> getTile(Layer layer, String style, String format, int z, int x, int y)
      throws IOException {
    if (!(layer instanceof StyleLayer rendered)) {
      throw new IllegalArgumentException("Not a style layer: " + layer.effectiveId());
    }
    if (style != null
        && !style.equals(StyleManifest.DEFAULT_STYLE)
        && !rendered.styles().containsKey(style)) {
      throw new UnknownStyleException(layer.effectiveId(), style, styleNames(rendered));
    }
    Optional<StyleManifest> manifest = styleFiles.manifest(layer.effectiveId());
    if (manifest.isEmpty()) {
      // Created from config and not imported yet (or the import failed): nothing to render from.
      throw new UpstreamUnavailableException(
          "Style for layer " + layer.effectiveId() + " has not been imported yet.");
    }
    if (manifest.get().variant(style).isEmpty()) {
      // Added to the layer but not imported yet (refresh pending or failed).
      throw new UpstreamUnavailableException(
          "Style '" + style + "' of layer " + layer.effectiveId() + " has not been imported yet.");
    }
    TileRenderer.Request request =
        new TileRenderer.Request(
            style,
            format == null ? rendered.format() : format,
            rendered.tileSize(),
            rendered.scale(),
            styleVersion(rendered, manifest.get()));
    return renderer.render(layer, request, z, x, y);
  }

  /** {@code default} followed by the layer's variant names. */
  public static List<String> styleNames(StyleLayer layer) {
    List<String> names = new ArrayList<>();
    names.add(StyleManifest.DEFAULT_STYLE);
    names.addAll(layer.styles().keySet());
    return names;
  }

  private static String styleVersion(StyleLayer layer, StyleManifest manifest) {
    return Integer.toHexString(
        Objects.hash(
            layer.urlTemplate(),
            layer.excludedSources(),
            layer.excludedLayers(),
            layer.styles(),
            manifest.importedAt()));
  }
}
