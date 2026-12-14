package org.lockard.xyztilecache.sync;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.store.JsonFileStore;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/** Persists sync progress to {@code sync-state.json} so pulls resume where they stopped. */
@Component
public class SyncCursorStore extends JsonFileStore<SyncCursor> {

  private final Map<String, SyncCursor> cursors = new ConcurrentHashMap<>();

  public SyncCursorStore(XyzConfiguration configuration, ObjectMapper objectMapper) {
    super(configuration, objectMapper);
  }

  private static String key(String source, String layer) {
    return source + "\u0000" + layer;
  }

  public long since(String source, String layer) {
    SyncCursor c = cursors.get(key(source, layer));
    return c == null ? 0 : c.since();
  }

  public void save(String source, String layer, long since) throws IOException {
    withLockedReloadAndWrite(
        () -> cursors.put(key(source, layer), new SyncCursor(source, layer, since)));
  }

  @Override
  protected String fileName() {
    return "sync-state.json";
  }

  @Override
  protected String lockFileName() {
    return "sync-state.lock";
  }

  @Override
  protected TypeReference<List<SyncCursor>> listTypeRef() {
    return new TypeReference<>() {};
  }

  @Override
  protected List<SyncCursor> snapshot() {
    return new ArrayList<>(cursors.values());
  }

  @Override
  protected void applyLoaded(List<SyncCursor> loaded) {
    cursors.clear();
    loaded.forEach(c -> cursors.put(key(c.source(), c.layer()), c));
  }
}
