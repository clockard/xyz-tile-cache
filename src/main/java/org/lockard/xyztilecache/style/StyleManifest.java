package org.lockard.xyztilecache.style;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Map;

/**
 * What a STYLE layer's import found, stored as {@code {layerId}/style-manifest.json} next to the
 * style document and its assets.
 *
 * @param sources style source name → the cached sub-source it became
 * @param sourceData style source name → file under {@code data/} (GeoJSON or image sources)
 * @param glyphsUrl absolute upstream glyph template, or null when the style has no glyphs
 * @param fontstacks font stacks the style's symbol layers use
 * @param sprites sprite id → absolute upstream sprite base URL ({@code default} for a plain string)
 * @param spriteArray true when the upstream {@code sprite} was the array (multi-sprite) form
 * @param warnings what the import dropped or could not fetch
 * @param importedAt ISO-8601 instant of the import
 * @param variants the layer's named styles ({@code StyleLayer.styles}), each described like the
 *     default one (no warnings or import time of their own). Their documents are stored under
 *     {@code styles/{name}/}; their tile sources share {@code sources/} with the default style.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record StyleManifest(
    @JsonProperty("sources") Map<String, StyleSource> sources,
    @JsonProperty("sourceData") Map<String, String> sourceData,
    @JsonProperty("glyphsUrl") String glyphsUrl,
    @JsonProperty("fontstacks") List<String> fontstacks,
    @JsonProperty("sprites") Map<String, String> sprites,
    @JsonProperty("spriteArray") boolean spriteArray,
    @JsonProperty("warnings") List<String> warnings,
    @JsonProperty("importedAt") String importedAt,
    @JsonProperty("variants") @JsonInclude(JsonInclude.Include.NON_EMPTY)
        Map<String, StyleManifest> variants) {

  /** Name of a layer's own (unnamed) style in {@code ?style=} and {@code /layers/{id}/styles}. */
  public static final String DEFAULT_STYLE = "default";

  public StyleManifest {
    sources = sources == null ? Map.of() : Map.copyOf(sources);
    sourceData = sourceData == null ? Map.of() : Map.copyOf(sourceData);
    fontstacks = fontstacks == null ? List.of() : List.copyOf(fontstacks);
    sprites = sprites == null ? Map.of() : Map.copyOf(sprites);
    warnings = warnings == null ? List.of() : List.copyOf(warnings);
    variants = variants == null ? Map.of() : Map.copyOf(variants);
  }

  /** A manifest without variants. */
  public StyleManifest(
      Map<String, StyleSource> sources,
      Map<String, String> sourceData,
      String glyphsUrl,
      List<String> fontstacks,
      Map<String, String> sprites,
      boolean spriteArray,
      List<String> warnings,
      String importedAt) {
    this(
        sources,
        sourceData,
        glyphsUrl,
        fontstacks,
        sprites,
        spriteArray,
        warnings,
        importedAt,
        null);
  }

  /** The default style ({@code null} or {@code "default"}) or a named variant. */
  public java.util.Optional<StyleManifest> variant(String name) {
    if (name == null || name.equals(DEFAULT_STYLE)) return java.util.Optional.of(this);
    return java.util.Optional.ofNullable(variants.get(name));
  }

  /** Every cached tile source of the default style and its variants, once per directory. */
  public java.util.Collection<StyleSource> allSources() {
    Map<String, StyleSource> byDir = new java.util.LinkedHashMap<>();
    sources.values().forEach(s -> byDir.putIfAbsent(s.dir(), s));
    variants
        .values()
        .forEach(v -> v.sources().values().forEach(s -> byDir.putIfAbsent(s.dir(), s)));
    return java.util.List.copyOf(byDir.values());
  }

  /** The source whose tiles are cached under {@code sources/{dir}}, if any. */
  public java.util.Optional<StyleSource> sourceByDir(String dir) {
    return allSources().stream().filter(s -> s.dir().equals(dir)).findFirst();
  }

  /**
   * The sub-sources of {@code parent} (whose manifest this is) as tile layers of their own: PMTiles
   * archives or, with {@code pmtiles} false, cached XYZ sources.
   */
  public java.util.List<org.lockard.xyztilecache.model.Layer> tileLayers(
      org.lockard.xyztilecache.model.StyleLayer parent, boolean pmtiles) {
    return allSources().stream()
        .filter(s -> s.isPmtiles() == pmtiles)
        .map(s -> s.toTileLayer(parent))
        .toList();
  }

  /** Whether this variant uses {@code base}'s glyphs (and so is served its copies). */
  public boolean sharesGlyphsWith(StyleManifest base) {
    return java.util.Objects.equals(glyphsUrl, base.glyphsUrl());
  }

  /** Whether this variant uses {@code base}'s sprites. */
  public boolean sharesSpritesWith(StyleManifest base) {
    return sprites.equals(base.sprites()) && spriteArray == base.spriteArray();
  }
}
