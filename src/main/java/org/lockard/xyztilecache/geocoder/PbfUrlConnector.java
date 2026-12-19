package org.lockard.xyztilecache.geocoder;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import org.springframework.stereotype.Component;

/** An OSM extract the server downloads (e.g. from Geofabrik), clipped to the area's bbox. */
@Component
public class PbfUrlConnector implements SourceConnector {

  private final OsmExtractFiles files;
  private final org.lockard.xyztilecache.config.XyzConfiguration configuration;

  public PbfUrlConnector(
      OsmExtractFiles files, org.lockard.xyztilecache.config.XyzConfiguration configuration) {
    this.files = files;
    this.configuration = configuration;
  }

  @Override
  public Description describe(GeocoderArea area) {
    String clip =
        area.bbox() == null
            ? "indexes all of it"
            : "indexes the part inside the area (the current map view)";
    List<String> warnings = new java.util.ArrayList<>();
    warnings.add("The whole file is downloaded and kept, however small the area.");
    if (configuration.isOffline()) {
      warnings.add("Offline: only an extract already on disk can be used.");
    }
    return new Description(
        "Download & Index",
        "Downloads " + area.pbfUrl() + " on the server and " + clip + ".",
        warnings);
  }

  @Override
  public GeocoderArea.Source id() {
    return GeocoderArea.Source.PBF_URL;
  }

  @Override
  public String label() {
    return "OSM extract from a URL";
  }

  @Override
  public List<String> inputs() {
    return List.of("url", "bbox");
  }

  @Override
  public void validate(GeocoderArea a) {
    if (a.pbfUrl() == null) throw new IllegalArgumentException("pbfUrl is required.");
    URI uri;
    try {
      uri = URI.create(a.pbfUrl());
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("pbfUrl is not a valid URL.");
    }
    String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
    if (!scheme.equals("http") && !scheme.equals("https") || uri.getHost() == null) {
      throw new IllegalArgumentException("pbfUrl must be an http(s) URL.");
    }
  }

  @Override
  public FeatureReader open(GeocoderArea area, Path workDir, BuildProgress progress)
      throws IOException, InterruptedException {
    Path source =
        files.fetch(area.id(), OsmExtractFiles.get(area.pbfUrl()), area.pbfUrl(), progress);
    return files.reader(source, area.bbox(), workDir, progress);
  }
}
