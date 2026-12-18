package org.lockard.xyztilecache.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;

class ExternalToolTest {

  @Test
  void keepsTheLastLinesAndTheExitStatus() throws Exception {
    var result =
        ExternalTool.run(
            new ProcessBuilder("sh", "-c", "for i in 1 2 3 4; do echo $i; done; exit 3"),
            "sh",
            p -> {},
            2);
    assertThat(result.exit()).isEqualTo(3);
    assertThat(result.output()).containsExactly("3", "4");
    assertThat(result.ok()).isFalse();
  }

  @Test
  void runOrThrowReportsTheOutputOfAFailedRun() {
    assertThatThrownBy(
            () -> ExternalTool.runOrThrow(List.of("sh", "-c", "echo broken >&2; exit 1"), "sh"))
        .isInstanceOf(IOException.class)
        .hasMessage("sh exited 1: broken");
  }

  @Test
  void aMissingToolIsReportedAsUnavailable() {
    assertThatThrownBy(
            () -> ExternalTool.runOrThrow(List.of("no-such-tool-xyz"), "the missing tool"))
        .isInstanceOf(ExternalTool.ToolUnavailableException.class)
        .hasMessageContaining("no-such-tool-xyz");
  }

  @Test
  void attachSeesTheRunningProcessSoItCanBeKilled() throws Exception {
    var result =
        ExternalTool.run(new ProcessBuilder("sleep", "30"), "sleep", Process::destroyForcibly, 10);
    assertThat(result.ok()).isFalse();
  }
}
