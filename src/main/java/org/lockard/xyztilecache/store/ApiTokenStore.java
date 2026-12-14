package org.lockard.xyztilecache.store;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.ApiToken;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/** Persists personal API tokens to {@code api-tokens.json} alongside {@code layers.json}. */
@Component
public class ApiTokenStore extends JsonFileStore<ApiToken> {

  private static final String FILE = "api-tokens.json";
  private static final String LOCK_FILE = "api-tokens.lock";

  private final Map<String, ApiToken> tokens = new ConcurrentHashMap<>();

  public ApiTokenStore(XyzConfiguration configuration, ObjectMapper objectMapper) {
    super(configuration, objectMapper);
  }

  /** Other instances sharing the directory may have created or revoked tokens. */
  @Scheduled(fixedDelayString = "${xyz.layerSyncSeconds:10}000")
  void sync() {
    syncIfChanged();
  }

  public void add(ApiToken token) throws IOException {
    withLockedReloadAndWrite(
        () -> {
          if (tokens.putIfAbsent(token.id(), token) != null) {
            throw new IllegalStateException("Token id collision; try again.");
          }
        });
  }

  public void remove(String id) throws IOException {
    withLockedReloadAndWrite(
        () -> {
          if (tokens.remove(id) == null) {
            throw new NoSuchElementException("Token '" + id + "' not found.");
          }
        });
  }

  /** Records last-use times (kept in memory between flushes), keeping newer ones from disk. */
  public void recordLastUsed(Map<String, java.time.Instant> lastUsed) throws IOException {
    withLockedReloadAndWrite(
        () ->
            lastUsed.forEach(
                (id, when) ->
                    tokens.computeIfPresent(
                        id,
                        (k, t) ->
                            t.lastUsedAt() == null || t.lastUsedAt().isBefore(when)
                                ? t.withLastUsedAt(when)
                                : t)));
  }

  public Optional<ApiToken> find(String id) {
    return Optional.ofNullable(tokens.get(id));
  }

  public List<ApiToken> list() {
    return new ArrayList<>(tokens.values());
  }

  @Override
  protected String fileName() {
    return FILE;
  }

  @Override
  protected String lockFileName() {
    return LOCK_FILE;
  }

  @Override
  protected TypeReference<List<ApiToken>> listTypeRef() {
    return new TypeReference<>() {};
  }

  @Override
  protected List<ApiToken> snapshot() {
    return new ArrayList<>(tokens.values());
  }

  @Override
  protected void applyLoaded(List<ApiToken> loaded) {
    tokens.clear();
    loaded.forEach(t -> tokens.put(t.id(), t));
  }
}
