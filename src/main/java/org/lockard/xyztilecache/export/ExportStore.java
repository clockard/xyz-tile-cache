package org.lockard.xyztilecache.export;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.function.Predicate;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.ExportJob;
import org.lockard.xyztilecache.store.JsonFileStore;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * The export jobs of every instance on the shared directory, in {@code exports.json}. Reads check
 * the file first, so a status asked of one instance is what the instance running the job last
 * wrote, without waiting for a sync tick.
 */
@Component
public class ExportStore extends JsonFileStore<ExportJob> {

  private final Map<String, ExportJob> jobs = new LinkedHashMap<>();

  public ExportStore(XyzConfiguration configuration, ObjectMapper objectMapper) {
    super(configuration, objectMapper);
  }

  public List<ExportJob> list() {
    syncIfChanged();
    synchronized (jobs) {
      return List.copyOf(jobs.values());
    }
  }

  public Optional<ExportJob> find(String id) {
    syncIfChanged();
    synchronized (jobs) {
      return Optional.ofNullable(jobs.get(id));
    }
  }

  public void add(ExportJob job) throws IOException {
    withLockedReloadAndWrite(
        () -> {
          synchronized (jobs) {
            jobs.put(job.getId(), job);
          }
        });
  }

  /**
   * Writes the job's current state.
   *
   * @throws NoSuchElementException if the job is gone (downloaded, expired, or its instance was
   *     taken for dead)
   */
  public void update(ExportJob job) throws IOException {
    withLockedReloadAndWrite(
        () -> {
          synchronized (jobs) {
            if (!jobs.containsKey(job.getId())) {
              throw new NoSuchElementException("Export '" + job.getId() + "' not found.");
            }
            jobs.put(job.getId(), job);
          }
        });
  }

  /** Removes the jobs {@code gone} accepts, decided on what is stored now; returns them. */
  public List<ExportJob> removeIf(Predicate<ExportJob> gone) throws IOException {
    List<ExportJob> removed = new ArrayList<>();
    withLockedReloadAndWrite(
        () -> {
          synchronized (jobs) {
            jobs.values()
                .removeIf(
                    job -> {
                      boolean remove = gone.test(job);
                      if (remove) removed.add(job);
                      return remove;
                    });
          }
        });
    return removed;
  }

  @Override
  protected String fileName() {
    return "exports.json";
  }

  @Override
  protected String lockFileName() {
    return "exports.lock";
  }

  @Override
  protected TypeReference<List<ExportJob>> listTypeRef() {
    return new TypeReference<>() {};
  }

  @Override
  protected List<ExportJob> snapshot() {
    synchronized (jobs) {
      return new ArrayList<>(jobs.values());
    }
  }

  @Override
  protected void applyLoaded(List<ExportJob> loaded) {
    synchronized (jobs) {
      jobs.clear();
      for (ExportJob job : loaded) {
        if (job != null && job.getId() != null) jobs.put(job.getId(), job);
      }
    }
  }
}
