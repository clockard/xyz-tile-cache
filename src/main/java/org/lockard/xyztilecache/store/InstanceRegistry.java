package org.lockard.xyztilecache.store;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Which instances are running on the shared {@code baseTileDirectory}. Background jobs (preloads,
 * exports, geocoder builds) record the {@link #id()} of the instance that runs them; a job is
 * interrupted, and its files are stale, only when that instance is no longer {@link #isAlive
 * alive}.
 *
 * <p>Each instance has a random id for its lifetime and rewrites {@code {base}/.instances/{id}}
 * every {@code xyz.layerSyncSeconds} (the tick), on a thread of its own so that a slow scheduled
 * task cannot make it look dead. A clean shutdown deletes the file. An instance is dead when its
 * file is missing, or was last written more than {@value #DEAD_AFTER_TICKS} ticks before this
 * instance's own file: both times are the file system's, so the clocks of the hosts do not matter.
 */
@Component
public class InstanceRegistry {

  private static final Logger LOGGER = LoggerFactory.getLogger(InstanceRegistry.class);

  static final String DIRECTORY = ".instances";
  static final int DEAD_AFTER_TICKS = 3;

  private final String id = UUID.randomUUID().toString();
  private final Path directory;
  private final Duration tick;
  private ScheduledExecutorService heartbeat;

  public InstanceRegistry(XyzConfiguration configuration) {
    this.directory = Path.of(configuration.getBaseTileDirectory(), DIRECTORY);
    this.tick = Duration.ofSeconds(Math.max(1, configuration.getLayerSyncSeconds()));
  }

  /** This instance's id: new at every start. */
  public String id() {
    return id;
  }

  /**
   * Whether the instance {@code instanceId} is running. A null id (a record written before jobs
   * named their instance) is no running instance.
   */
  public boolean isAlive(String instanceId) {
    if (instanceId == null || instanceId.isBlank()) {
      return false;
    }
    if (id.equals(instanceId)) {
      return true;
    }
    // Ids are file names here; anything else is not an id this class wrote.
    if (!instanceId.matches("[A-Za-z0-9-]{1,64}")) {
      return false;
    }
    Instant theirs = lastWritten(directory.resolve(instanceId));
    if (theirs == null) {
      return false;
    }
    Instant mine = lastWritten(directory.resolve(id));
    Instant now = mine == null ? Instant.now() : mine;
    return !theirs.isBefore(now.minus(tick.multipliedBy(DEAD_AFTER_TICKS)));
  }

  @PostConstruct
  void start() {
    beat();
    heartbeat =
        Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("instance-heartbeat").daemon().factory());
    heartbeat.scheduleWithFixedDelay(
        this::beat, tick.toMillis(), tick.toMillis(), TimeUnit.MILLISECONDS);
    LOGGER.info("Instance {} started on {}.", id, directory.getParent());
  }

  @PreDestroy
  void stop() {
    if (heartbeat != null) {
      heartbeat.shutdownNow();
      try {
        // A beat still running would write the file again after it is deleted.
        heartbeat.awaitTermination(5, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    try {
      Files.deleteIfExists(directory.resolve(id));
    } catch (IOException e) {
      LOGGER.warn("Could not remove the instance file of {}: {}", id, e.getMessage());
    }
  }

  /** Writes this instance's file and removes the files of dead instances. */
  void beat() {
    try {
      Files.createDirectories(directory);
      // Written, not touched: the time is then the file system's, also on a network volume.
      Files.writeString(directory.resolve(id), Instant.now().toString(), StandardCharsets.UTF_8);
      try (Stream<Path> files = Files.list(directory)) {
        for (Path file : files.toList()) {
          if (!isAlive(file.getFileName().toString())) {
            Files.deleteIfExists(file);
          }
        }
      }
    } catch (IOException | RuntimeException e) {
      LOGGER.warn("Instance heartbeat failed: {}", e.toString());
    }
  }

  private static Instant lastWritten(Path file) {
    try {
      return Files.getLastModifiedTime(file).toInstant();
    } catch (NoSuchFileException e) {
      return null;
    } catch (IOException e) {
      LOGGER.debug("Could not read {}: {}", file, e.getMessage());
      return null;
    }
  }
}
