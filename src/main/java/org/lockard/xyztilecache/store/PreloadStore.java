package org.lockard.xyztilecache.store;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.Preload;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/** Persists the preload list to {@code preloads.json} alongside {@code layers.json}. */
@Component
public class PreloadStore extends JsonFileStore<Preload> {

  private static final String PRELOADS_FILE = "preloads.json";
  private static final String LOCK_FILE = "preloads.lock";

  private final List<Preload> preloads = new ArrayList<>();

  public PreloadStore(XyzConfiguration configuration, ObjectMapper objectMapper) {
    super(configuration, objectMapper);
  }

  // ── Cross-instance sync ───────────────────────────────────────────────────

  @Scheduled(fixedDelayString = "${xyz.layerSyncSeconds:10}000")
  void syncPreloads() {
    syncIfChanged();
  }

  // ── CRUD ──────────────────────────────────────────────────────────────────

  public void addPreload(Preload preload) throws IOException {
    if (preload.getId() == null || preload.getId().isBlank()) {
      throw new IllegalArgumentException("Preload id must not be blank.");
    }
    withLockedReloadAndWrite(
        () -> {
          synchronized (preloads) {
            if (preloads.stream().anyMatch(p -> preload.getId().equals(p.getId()))) {
              throw new IllegalArgumentException(
                  "Preload '" + preload.getId() + "' already exists.");
            }
            preloads.add(preload);
          }
        });
    logger.info("Added preload '{}'.", preload.getId());
  }

  public void update(Preload preload) throws IOException {
    if (preload.getId() == null || preload.getId().isBlank()) {
      throw new IllegalArgumentException("Preload id must not be blank.");
    }
    withLockedReloadAndWrite(
        () -> {
          synchronized (preloads) {
            int idx = -1;
            for (int i = 0; i < preloads.size(); i++) {
              if (preload.getId().equals(preloads.get(i).getId())) {
                idx = i;
                break;
              }
            }
            if (idx < 0) {
              throw new NoSuchElementException("Preload '" + preload.getId() + "' not found.");
            }
            preloads.set(idx, preload);
          }
        });
  }

  /**
   * Applies {@code change} to the stored preload, read under the file lock: a decision made in it
   * is made on what the other instances last wrote, not on this instance's copy.
   *
   * @throws NoSuchElementException if the preload is gone
   */
  public void change(String id, java.util.function.Consumer<Preload> change) throws IOException {
    withLockedReloadAndWrite(
        () -> {
          synchronized (preloads) {
            Preload stored =
                preloads.stream()
                    .filter(p -> id.equals(p.getId()))
                    .findFirst()
                    .orElseThrow(
                        () -> new NoSuchElementException("Preload '" + id + "' not found."));
            change.accept(stored);
          }
        });
  }

  /** Reads {@code preloads.json} again now if another instance changed it. */
  public void refresh() {
    syncIfChanged();
  }

  public void removePreload(String id) throws IOException {
    withLockedReloadAndWrite(
        () -> {
          synchronized (preloads) {
            boolean removed = preloads.removeIf(p -> id.equals(p.getId()));
            if (!removed) {
              throw new NoSuchElementException("Preload '" + id + "' not found.");
            }
          }
        });
    logger.info("Removed preload '{}'.", id);
  }

  public List<Preload> listPreloads() {
    synchronized (preloads) {
      return Collections.unmodifiableList(new ArrayList<>(preloads));
    }
  }

  public Optional<Preload> findById(String id) {
    synchronized (preloads) {
      return preloads.stream().filter(p -> id.equals(p.getId())).findFirst();
    }
  }

  // ── JsonFileStore hooks ───────────────────────────────────────────────────

  @Override
  protected String fileName() {
    return PRELOADS_FILE;
  }

  @Override
  protected String lockFileName() {
    return LOCK_FILE;
  }

  @Override
  protected TypeReference<List<Preload>> listTypeRef() {
    return new TypeReference<>() {};
  }

  @Override
  protected List<Preload> snapshot() {
    synchronized (preloads) {
      return new ArrayList<>(preloads);
    }
  }

  @Override
  protected void applyLoaded(List<Preload> loaded) {
    synchronized (preloads) {
      preloads.clear();
      preloads.addAll(loaded);
    }
  }
}
