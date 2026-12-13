package org.lockard.xyztilecache.elevation;

/** A malformed or disallowed elevation request; answered 400 {@code INVALID_REQUEST}. */
public class ElevationRequestException extends RuntimeException {
  public ElevationRequestException(String message) {
    super(message);
  }
}
