package org.lockard.xyztilecache.model;

/** Where a background job (preload, export, cache purge) stands. */
public enum JobStatus {
  PENDING,
  RUNNING,
  DONE,
  FAILED
}
