package org.lockard.xyztilecache.geocoder;

import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** The registered source connectors, by source id. */
@Component
public class GeocoderSources {

  private final Map<GeocoderArea.Source, SourceConnector> connectors =
      new EnumMap<>(GeocoderArea.Source.class);

  public GeocoderSources(List<SourceConnector> connectors) {
    for (SourceConnector c : connectors) this.connectors.put(c.id(), c);
  }

  /**
   * @throws IllegalArgumentException if the source is missing or has no connector
   */
  public SourceConnector get(GeocoderArea.Source source) {
    SourceConnector c = source == null ? null : connectors.get(source);
    if (c == null) {
      throw new IllegalArgumentException(
          "source must be one of "
              + connectors.keySet().stream()
                  .map(Enum::name)
                  .sorted()
                  .collect(Collectors.joining(", "))
              + ".");
    }
    return c;
  }

  public Collection<SourceConnector> all() {
    return connectors.values();
  }
}
