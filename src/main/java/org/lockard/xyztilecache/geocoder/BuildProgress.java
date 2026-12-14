package org.lockard.xyztilecache.geocoder;

/** Progress reporting and cancellation for a gazetteer build. */
public interface BuildProgress {

  /** {@code phase} reached {@code done} of {@code total} steps (total 0 = unknown). */
  void update(String phase, long done, long total);

  /** Whether the build should stop (area deleted, or shutting down). */
  boolean cancelled();

  /** A child process the build waits on; killed if the build is cancelled. */
  default void attach(Process process) {}

  BuildProgress NONE =
      new BuildProgress() {
        @Override
        public void update(String phase, long done, long total) {}

        @Override
        public boolean cancelled() {
          return false;
        }
      };
}
