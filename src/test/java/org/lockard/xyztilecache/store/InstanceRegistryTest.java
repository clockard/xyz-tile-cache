package org.lockard.xyztilecache.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.config.XyzConfiguration;

class InstanceRegistryTest {

  @TempDir Path baseDir;

  private InstanceRegistry registry(int syncSeconds) {
    XyzConfiguration configuration = new XyzConfiguration();
    configuration.setBaseTileDirectory(baseDir.toString());
    configuration.setLayerSyncSeconds(syncSeconds);
    return new InstanceRegistry(configuration);
  }

  @Test
  void anInstanceIsAliveToItselfAndToTheOthersWhileItRuns() {
    InstanceRegistry a = registry(10);
    InstanceRegistry b = registry(10);
    a.start();
    b.start();
    try {
      assertThat(a.id()).isNotEqualTo(b.id());
      assertThat(a.isAlive(a.id())).isTrue();
      assertThat(a.isAlive(b.id())).isTrue();
      assertThat(b.isAlive(a.id())).isTrue();
    } finally {
      a.stop();
      b.stop();
    }
  }

  @Test
  void anInstanceThatStoppedIsDead() {
    InstanceRegistry a = registry(10);
    InstanceRegistry b = registry(10);
    a.start();
    b.start();
    a.stop();
    try {
      assertThat(b.isAlive(a.id())).isFalse();
      assertThat(baseDir.resolve(InstanceRegistry.DIRECTORY).resolve(a.id())).doesNotExist();
    } finally {
      b.stop();
    }
  }

  @Test
  void anInstanceThatStoppedWritingIsDeadAfterThreeTicks_andItsFileIsRemoved() throws Exception {
    InstanceRegistry b = registry(10);
    b.beat();
    Path crashed = baseDir.resolve(InstanceRegistry.DIRECTORY).resolve("crashed");
    Files.writeString(crashed, "x");

    Files.setLastModifiedTime(crashed, FileTime.from(Instant.now().minusSeconds(25)));
    assertThat(b.isAlive("crashed")).as("two ticks late").isTrue();

    Files.setLastModifiedTime(crashed, FileTime.from(Instant.now().minusSeconds(35)));
    assertThat(b.isAlive("crashed")).as("more than three ticks late").isFalse();
    b.beat();
    assertThat(crashed).doesNotExist();
  }

  @Test
  void noIdAndAnIdThatIsNoFileNameAreNoRunningInstance() {
    InstanceRegistry b = registry(10);
    b.beat();

    assertThat(b.isAlive(null)).isFalse();
    assertThat(b.isAlive("")).isFalse();
    assertThat(b.isAlive("../layers.json")).isFalse();
    assertThat(b.isAlive("never-started")).isFalse();
  }
}
