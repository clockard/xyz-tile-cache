package org.lockard.xyztilecache.geocoder;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.function.UnaryOperator;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.store.JsonFileStore;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/** Persists geocoder areas to {@code geocoder-areas.json} beside {@code layers.json}. */
@Component
public class GeocoderAreaStore extends JsonFileStore<GeocoderArea> {

  private final Map<String, GeocoderArea> areas = new LinkedHashMap<>();

  public GeocoderAreaStore(XyzConfiguration configuration, ObjectMapper objectMapper) {
    super(configuration, objectMapper);
  }

  @Scheduled(fixedDelayString = "${xyz.layerSyncSeconds:10}000")
  void sync() {
    syncIfChanged();
  }

  /** Reads {@code geocoder-areas.json} again now if another instance changed it. */
  public void refresh() {
    syncIfChanged();
  }

  public List<GeocoderArea> list() {
    synchronized (areas) {
      return List.copyOf(areas.values());
    }
  }

  public Optional<GeocoderArea> find(String id) {
    synchronized (areas) {
      return Optional.ofNullable(areas.get(id));
    }
  }

  public void add(GeocoderArea area) throws IOException {
    withLockedReloadAndWrite(
        () -> {
          synchronized (areas) {
            if (areas.containsKey(area.id())) {
              throw new IllegalArgumentException(
                  "Geocoder area '" + area.id() + "' already exists.");
            }
            areas.put(area.id(), area);
          }
        });
  }

  /** Inserts or replaces. */
  public void put(GeocoderArea area) throws IOException {
    withLockedReloadAndWrite(
        () -> {
          synchronized (areas) {
            areas.put(area.id(), area);
          }
        });
  }

  /**
   * Applies {@code change} to the stored area (read under the file lock, so concurrent writers do
   * not lose each other's fields).
   *
   * @return the updated area
   * @throws NoSuchElementException if the area is gone
   */
  public GeocoderArea update(String id, UnaryOperator<GeocoderArea> change) throws IOException {
    GeocoderArea[] out = new GeocoderArea[1];
    withLockedReloadAndWrite(
        () -> {
          synchronized (areas) {
            GeocoderArea current = areas.get(id);
            if (current == null) {
              throw new NoSuchElementException("Geocoder area '" + id + "' not found.");
            }
            out[0] = change.apply(current);
            areas.put(id, out[0]);
          }
        });
    return out[0];
  }

  public void remove(String id) throws IOException {
    withLockedReloadAndWrite(
        () -> {
          synchronized (areas) {
            if (areas.remove(id) == null) {
              throw new NoSuchElementException("Geocoder area '" + id + "' not found.");
            }
          }
        });
  }

  @Override
  protected String fileName() {
    return "geocoder-areas.json";
  }

  @Override
  protected String lockFileName() {
    return "geocoder-areas.lock";
  }

  @Override
  protected TypeReference<List<GeocoderArea>> listTypeRef() {
    return new TypeReference<>() {};
  }

  @Override
  protected List<GeocoderArea> snapshot() {
    synchronized (areas) {
      return new ArrayList<>(areas.values());
    }
  }

  @Override
  protected void applyLoaded(List<GeocoderArea> loaded) {
    synchronized (areas) {
      areas.clear();
      for (GeocoderArea a : loaded) {
        if (a != null && a.id() != null) areas.put(a.id(), a);
      }
    }
  }
}
