package org.lockard.xyztilecache;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Writes minimal uncompressed PMTiles v3 archives: one tile at 0/0/0 plus JSON metadata. */
final class TestPmtiles {

  /** Metadata of an archive in the Protomaps basemap schema. */
  static final String BASEMAP_METADATA =
      "{\"name\":\"Protomaps Basemap\",\"vector_layers\":[{\"id\":\"earth\"},{\"id\":\"water\"},"
          + "{\"id\":\"landuse\"},{\"id\":\"roads\"},{\"id\":\"places\"},{\"id\":\"pois\"}]}";

  private TestPmtiles() {}

  static Path write(Path file, String metadataJson, byte[] tile, int maxZoom) throws IOException {
    return write(file, metadataJson, tile, maxZoom, 1);
  }

  /** As above with an explicit PMTiles tile-type byte (1 MVT, 2 PNG, 3 JPEG, 4 WebP). */
  static Path write(Path file, String metadataJson, byte[] tile, int maxZoom, int tileType)
      throws IOException {
    byte[] metadata = metadataJson.getBytes(StandardCharsets.UTF_8);
    ByteArrayOutputStream dir = new ByteArrayOutputStream();
    // One entry: tile id 0, run length 1, length, offset + 1.
    for (long v : new long[] {1, 0, 1, tile.length, 1}) writeVarint(dir, v);
    byte[] root = dir.toByteArray();

    long rootOffset = 127;
    long metadataOffset = rootOffset + root.length;
    long tileOffset = metadataOffset + metadata.length;
    ByteBuffer h = ByteBuffer.allocate(127).order(ByteOrder.LITTLE_ENDIAN);
    h.put("PMTiles".getBytes(StandardCharsets.US_ASCII)).put((byte) 3);
    h.putLong(rootOffset).putLong(root.length);
    h.putLong(metadataOffset).putLong(metadata.length);
    h.putLong(tileOffset).putLong(0); // leaf directories (none)
    h.putLong(tileOffset).putLong(tile.length);
    h.putLong(1).putLong(1).putLong(1); // addressed tiles, entries, contents
    h.put((byte) 1); // clustered
    h.put((byte) 1); // internal compression: none
    h.put((byte) 1); // tile compression: none
    h.put((byte) tileType); // tile type
    h.put((byte) 0).put((byte) maxZoom);
    h.putInt(-1_800_000_000).putInt(-850_000_000).putInt(1_800_000_000).putInt(850_000_000);
    h.put((byte) 0).putInt(0).putInt(0); // center

    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(h.array());
    out.write(root);
    out.write(metadata);
    out.write(tile);
    Files.createDirectories(file.getParent());
    Files.write(file, out.toByteArray());
    return file;
  }

  private static void writeVarint(ByteArrayOutputStream out, long v) {
    while ((v & ~0x7FL) != 0) {
      out.write((int) ((v & 0x7F) | 0x80));
      v >>>= 7;
    }
    out.write((int) v);
  }
}
