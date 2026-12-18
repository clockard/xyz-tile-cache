package org.lockard.xyztilecache.model;

/**
 * A tile ready to serve.
 *
 * @param gzipped the bytes are gzip-compressed (served with {@code Content-Encoding: gzip})
 */
public record TileResult(byte[] data, boolean gzipped, String contentType) {}
