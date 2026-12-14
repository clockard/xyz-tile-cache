package org.lockard.xyztilecache.pmtiles;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

/**
 * Writes a PMTiles v3 archive. Tiles may be added in any order; identical tiles (ocean, empty land)
 * are stored once. The result is clustered: tile data in tile-id order, directories gzipped, leaf
 * directories added when the root would pass 16 KiB.
 *
 * <p>Tile bytes go to a temporary file as they arrive, so memory holds only the directory (about 40
 * bytes per tile), not the tiles.
 */
public final class PmtilesWriter implements Closeable {

  static final int HEADER_LENGTH = 127;
  private static final int MAX_ROOT_BYTES = 16_384 - HEADER_LENGTH;

  private final Path output;
  private final PmtilesTileType tileType;
  private final int tileCompression;
  private final Path arrivals;
  private final FileChannel arrivalChannel;
  private final Map<ContentKey, long[]> contents = new HashMap<>();
  private final List<Pending> pending = new ArrayList<>();
  private final MessageDigest digest;
  private long arrivalBytes;
  private int minZoom = Integer.MAX_VALUE;
  private int maxZoom = Integer.MIN_VALUE;

  /**
   * @param tileCompression {@code 1} none, {@code 2} gzip: how the bytes passed to {@link #addTile}
   *     are compressed (MVT is conventionally gzip; images none)
   */
  public PmtilesWriter(Path output, PmtilesTileType tileType, int tileCompression)
      throws IOException {
    this.output = output;
    this.tileType = tileType;
    this.tileCompression = tileCompression;
    this.arrivals = Files.createTempFile(output.toAbsolutePath().getParent(), ".pmtiles-", ".tmp");
    this.arrivalChannel =
        FileChannel.open(arrivals, StandardOpenOption.READ, StandardOpenOption.WRITE);
    try {
      this.digest = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Number of tiles added so far (duplicates of one position counted once at the end). */
  public int tileCount() {
    return pending.size();
  }

  /** Adds one tile. A second tile for the same position is ignored at {@link #finish}. */
  public void addTile(int z, int x, int y, byte[] data) throws IOException {
    long id = PmtilesReader.tileId(z, x, y);
    ContentKey key = ContentKey.of(digest, data);
    long[] where = contents.get(key);
    if (where == null) {
      where = new long[] {arrivalBytes, data.length};
      ByteBuffer buf = ByteBuffer.wrap(data);
      while (buf.hasRemaining()) {
        arrivalBytes += arrivalChannel.write(buf, arrivalBytes);
      }
      contents.put(key, where);
    }
    pending.add(new Pending(id, where[0], (int) where[1]));
    minZoom = Math.min(minZoom, z);
    maxZoom = Math.max(maxZoom, z);
  }

  /**
   * Writes the archive.
   *
   * @param metadataJson the archive's JSON metadata (name, attribution, vector_layers, ...)
   * @param bounds {@code west, south, east, north} in degrees
   */
  public void finish(byte[] metadataJson, double[] bounds) throws IOException {
    pending.sort(Comparator.comparingLong(Pending::tileId));

    // Tile data in tile-id order (clustered); a tile seen before keeps its first offset.
    Path data = Files.createTempFile(output.toAbsolutePath().getParent(), ".pmtiles-", ".data");
    List<Entry> entries = new ArrayList<>();
    long addressed = 0;
    try {
      Map<Long, Long> placed = new HashMap<>();
      long dataLength = 0;
      try (FileChannel out = FileChannel.open(data, StandardOpenOption.WRITE)) {
        long lastId = -1;
        for (Pending p : pending) {
          if (p.tileId == lastId) continue; // same position added twice: first wins
          lastId = p.tileId;
          Long offset = placed.get(p.arrivalOffset);
          if (offset == null) {
            offset = dataLength;
            arrivalChannel.transferTo(p.arrivalOffset, p.length, out);
            dataLength += p.length;
            placed.put(p.arrivalOffset, offset);
          }
          Entry previous = entries.isEmpty() ? null : entries.getLast();
          if (previous != null
              && previous.offset == offset
              && previous.length == p.length
              && previous.tileId + previous.runLength == p.tileId) {
            previous.runLength++;
          } else {
            entries.add(new Entry(p.tileId, 1, p.length, offset));
          }
          addressed++;
        }
      }
      long tileContents = placed.size();

      Directories dirs = buildDirectories(entries);
      byte[] metadata = gzip(metadataJson);
      long rootOffset = HEADER_LENGTH;
      long metadataOffset = rootOffset + dirs.root.length;
      long leafOffset = metadataOffset + metadata.length;
      long dataOffset = leafOffset + dirs.leaves.length;

      ByteBuffer h = ByteBuffer.allocate(HEADER_LENGTH).order(ByteOrder.LITTLE_ENDIAN);
      h.put("PMTiles".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
      h.put((byte) 3);
      h.putLong(rootOffset).putLong(dirs.root.length);
      h.putLong(metadataOffset).putLong(metadata.length);
      h.putLong(leafOffset).putLong(dirs.leaves.length);
      h.putLong(dataOffset).putLong(dataLength);
      h.putLong(addressed).putLong(entries.size()).putLong(tileContents);
      h.put((byte) 1); // clustered
      h.put((byte) PmtilesHeader.COMPRESSION_GZIP); // internal compression
      h.put((byte) tileCompression);
      h.put((byte) tileType.headerValue());
      int minZ = entries.isEmpty() ? 0 : minZoom;
      int maxZ = entries.isEmpty() ? 0 : maxZoom;
      h.put((byte) minZ).put((byte) maxZ);
      h.putInt(e7(bounds[0])).putInt(e7(bounds[1])).putInt(e7(bounds[2])).putInt(e7(bounds[3]));
      h.put((byte) minZ);
      h.putInt(e7((bounds[0] + bounds[2]) / 2)).putInt(e7((bounds[1] + bounds[3]) / 2));

      try (OutputStream out = Files.newOutputStream(output)) {
        out.write(h.array());
        out.write(dirs.root);
        out.write(metadata);
        out.write(dirs.leaves);
        Files.copy(data, out);
      }
    } finally {
      Files.deleteIfExists(data);
    }
  }

  @Override
  public void close() throws IOException {
    arrivalChannel.close();
    Files.deleteIfExists(arrivals);
  }

  private static int e7(double degrees) {
    return (int) Math.round(degrees * 10_000_000);
  }

  private record Directories(byte[] root, byte[] leaves) {}

  /** A root directory alone when it fits in 16 KiB, else a root pointing at leaf directories. */
  static Directories buildDirectories(List<Entry> entries) throws IOException {
    byte[] root = gzip(serialize(entries));
    if (root.length <= MAX_ROOT_BYTES) {
      return new Directories(root, new byte[0]);
    }
    for (int leafSize = 4096; ; leafSize *= 2) {
      ByteArrayOutputStream leaves = new ByteArrayOutputStream();
      List<Entry> rootEntries = new ArrayList<>();
      for (int i = 0; i < entries.size(); i += leafSize) {
        List<Entry> chunk = entries.subList(i, Math.min(entries.size(), i + leafSize));
        byte[] leaf = gzip(serialize(chunk));
        rootEntries.add(new Entry(chunk.getFirst().tileId, 0, leaf.length, leaves.size()));
        leaves.write(leaf);
      }
      root = gzip(serialize(rootEntries));
      if (root.length <= MAX_ROOT_BYTES) {
        return new Directories(root, leaves.toByteArray());
      }
    }
  }

  /** The v3 directory encoding: counts, then delta ids, run lengths, lengths and offsets. */
  static byte[] serialize(List<Entry> entries) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    writeVarint(out, entries.size());
    long lastId = 0;
    for (Entry e : entries) {
      writeVarint(out, e.tileId - lastId);
      lastId = e.tileId;
    }
    for (Entry e : entries) writeVarint(out, e.runLength);
    for (Entry e : entries) writeVarint(out, e.length);
    for (int i = 0; i < entries.size(); i++) {
      Entry e = entries.get(i);
      Entry prev = i > 0 ? entries.get(i - 1) : null;
      if (prev != null && e.offset == prev.offset + prev.length) {
        writeVarint(out, 0);
      } else {
        writeVarint(out, e.offset + 1);
      }
    }
    return out.toByteArray();
  }

  private static void writeVarint(ByteArrayOutputStream out, long value) {
    long v = value;
    while ((v & ~0x7FL) != 0) {
      out.write((int) ((v & 0x7F) | 0x80));
      v >>>= 7;
    }
    out.write((int) v);
  }

  static byte[] gzip(byte[] raw) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (GZIPOutputStream gz = new GZIPOutputStream(bytes)) {
      gz.write(raw);
    }
    return bytes.toByteArray();
  }

  private record Pending(long tileId, long arrivalOffset, int length) {}

  static final class Entry {
    final long tileId;
    int runLength;
    final int length;
    final long offset;

    Entry(long tileId, int runLength, int length, long offset) {
      this.tileId = tileId;
      this.runLength = runLength;
      this.length = length;
      this.offset = offset;
    }
  }

  /** A tile's content identity: length plus 128 bits of its SHA-256. */
  private record ContentKey(int length, long high, long low) {
    static ContentKey of(MessageDigest digest, byte[] data) {
      byte[] hash = digest.digest(data);
      ByteBuffer b = ByteBuffer.wrap(hash);
      return new ContentKey(data.length, b.getLong(), b.getLong());
    }
  }
}
