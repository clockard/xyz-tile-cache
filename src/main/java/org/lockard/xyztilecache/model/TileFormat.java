package org.lockard.xyztilecache.model;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * The tile formats this cache stores and serves: file extension, content type, and how to tell them
 * from their bytes. The one place these mappings live.
 *
 * <p>MVT keeps the {@code application/x-protobuf} content type this cache has always served for
 * vector tiles; {@link #capabilitiesType()} gives the registered one for capability documents.
 */
public enum TileFormat {
  PNG("png", "image/png"),
  JPEG("jpg", "image/jpeg"),
  WEBP("webp", "image/webp"),
  GIF("gif", "image/gif"),
  AVIF("avif", "image/avif"),
  MVT("pbf", "application/x-protobuf");

  /** Extensions of individually cached tile files on disk ({@code jpeg} from older imports). */
  public static final Set<String> FILE_EXTENSIONS =
      Set.of("png", "jpg", "jpeg", "webp", "gif", "avif", "pbf");

  /** {@link #FILE_EXTENSIONS} as a regex alternation, for path patterns. */
  public static final String FILE_EXTENSION_PATTERN = "png|jpg|jpeg|webp|gif|avif|pbf";

  private final String extension;
  private final String contentType;

  TileFormat(String extension, String contentType) {
    this.extension = extension;
    this.contentType = contentType;
  }

  /** Extension tiles of this format are stored and requested under. */
  public String extension() {
    return extension;
  }

  /** Content type tiles of this format are served with. */
  public String contentType() {
    return contentType;
  }

  /** Content type advertised in WMTS capabilities (the registered vector-tile type for MVT). */
  public String capabilitiesType() {
    return this == MVT ? "application/vnd.mapbox-vector-tile" : contentType;
  }

  /** The format of an extension ({@code jpeg}/{@code jpg}, {@code mvt}/{@code pbf}), if known. */
  public static Optional<TileFormat> fromExtension(String ext) {
    if (ext == null) return Optional.empty();
    return Optional.ofNullable(
        switch (ext.toLowerCase(Locale.ROOT)) {
          case "png" -> PNG;
          case "jpg", "jpeg" -> JPEG;
          case "webp" -> WEBP;
          case "gif" -> GIF;
          case "avif" -> AVIF;
          case "pbf", "mvt" -> MVT;
          default -> null;
        });
  }

  /** The image format a MIME type names (WMS/WMTS {@code format}); PNG when it names none. */
  public static TileFormat fromMimeType(String mimeType) {
    String type = mimeType == null ? "" : mimeType.toLowerCase(Locale.ROOT);
    if (type.contains("jpeg") || type.contains("jpg")) return JPEG;
    if (type.contains("webp")) return WEBP;
    if (type.contains("gif")) return GIF;
    return PNG;
  }

  /** The tile extension a URL template implies: its file extension, else {@code png}. */
  public static String extensionOfUrl(String url) {
    if (url == null) return PNG.extension;
    String s = url.toLowerCase(Locale.ROOT);
    int q = s.indexOf('?');
    if (q >= 0) s = s.substring(0, q);
    int dot = s.lastIndexOf('.');
    if (dot < 0) return PNG.extension;
    return fromExtension(s.substring(dot + 1)).filter(f -> f != AVIF).orElse(PNG).extension;
  }

  /** The image format of {@code data} from its magic bytes; empty for anything else. */
  public static Optional<TileFormat> sniffImage(byte[] data) {
    if (data.length >= 3
        && (data[0] & 0xff) == 0xff
        && (data[1] & 0xff) == 0xd8
        && (data[2] & 0xff) == 0xff) {
      return Optional.of(JPEG);
    }
    if (data.length >= 6
        && data[0] == 'G'
        && data[1] == 'I'
        && data[2] == 'F'
        && data[3] == '8'
        && (data[4] == '7' || data[4] == '9')
        && data[5] == 'a') {
      return Optional.of(GIF);
    }
    if (data.length >= 12
        && data[0] == 'R'
        && data[1] == 'I'
        && data[2] == 'F'
        && data[3] == 'F'
        && data[8] == 'W'
        && data[9] == 'E'
        && data[10] == 'B'
        && data[11] == 'P') {
      return Optional.of(WEBP);
    }
    if (data.length >= 4 && (data[0] & 0xff) == 0x89 && data[1] == 'P' && data[2] == 'N') {
      return Optional.of(PNG);
    }
    return Optional.empty();
  }

  /** Whether {@code data} starts with the gzip magic bytes. */
  public static boolean isGzip(byte[] data) {
    return data.length >= 2 && (data[0] & 0xff) == 0x1f && (data[1] & 0xff) == 0x8b;
  }
}
