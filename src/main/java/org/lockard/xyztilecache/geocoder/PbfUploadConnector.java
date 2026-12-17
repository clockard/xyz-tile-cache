package org.lockard.xyztilecache.geocoder;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import org.springframework.stereotype.Component;

/** An uploaded OSM extract; without a bbox the area covers all of it. */
@Component
public class PbfUploadConnector implements SourceConnector {

  private final OsmExtractFiles files;

  public PbfUploadConnector(OsmExtractFiles files) {
    this.files = files;
  }

  @Override
  public GeocoderArea.Source id() {
    return GeocoderArea.Source.PBF_UPLOAD;
  }

  @Override
  public String label() {
    return "Upload an OSM extract";
  }

  @Override
  public List<String> inputs() {
    return List.of("file");
  }

  @Override
  public Description describe(GeocoderArea area) {
    return new Description(
        "Upload & Index",
        area.bbox() == null
            ? "Uploads the .osm.pbf (or .osm) file and indexes all of it."
            : "Uploads the .osm.pbf (or .osm) file and indexes the part inside the area.",
        List.of());
  }

  @Override
  public boolean buildsOnCreate() {
    return false;
  }

  @Override
  public boolean rebuildable() {
    return false;
  }

  @Override
  public void validate(GeocoderArea area) {}

  @Override
  public void checkBuildable(GeocoderArea area) {
    if (files.sourceFile(area.id()).isEmpty()) {
      throw new IllegalStateException(
          "Upload an OSM extract first (POST /geocoder/areas/" + area.id() + "/upload).");
    }
  }

  @Override
  public FeatureReader open(GeocoderArea area, Path workDir, BuildProgress progress)
      throws IOException, InterruptedException {
    Path source =
        files
            .sourceFile(area.id())
            .orElseThrow(() -> new IOException("The uploaded extract is gone."));
    return files.reader(source, area.bbox(), workDir, progress);
  }
}
