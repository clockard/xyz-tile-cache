package org.lockard.xyztilecache.model;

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
    @JsonProperty("importedAt") String importedAt) {

  public StyleManifest {
    sources = sources == null ? Map.of() : Map.copyOf(sources);
    sourceData = sourceData == null ? Map.of() : Map.copyOf(sourceData);
    fontstacks = fontstacks == null ? List.of() : List.copyOf(fontstacks);
    sprites = sprites == null ? Map.of() : Map.copyOf(sprites);
    warnings = warnings == null ? List.of() : List.copyOf(warnings);
  }

  /** The source whose tiles are cached under {@code sources/{dir}}, if any. */
  public java.util.Optional<StyleSource> sourceByDir(String dir) {
    return sources.values().stream().filter(s -> s.dir().equals(dir)).findFirst();
  }
}
