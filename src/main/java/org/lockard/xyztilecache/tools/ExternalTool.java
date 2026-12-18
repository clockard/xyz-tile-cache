package org.lockard.xyztilecache.tools;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs command-line tools (GDAL, the {@code pmtiles} CLI): start, read the output, wait. The one
 * place a process is started, so a missing tool, a failed run and a cancel look the same
 * everywhere.
 */
public final class ExternalTool {

  private static final Logger LOGGER = LoggerFactory.getLogger(ExternalTool.class);

  /** Lines of output kept for error messages. */
  public static final int TAIL_LINES = 50;

  private ExternalTool() {}

  /** The tool could not be started at all (not installed, not on the PATH). */
  public static class ToolUnavailableException extends IOException {
    public ToolUnavailableException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /**
   * A finished run.
   *
   * @param output the last lines it printed (all of them when the run asked for no limit)
   */
  public record Result(int exit, List<String> output) {
    public boolean ok() {
      return exit == 0;
    }

    public String text() {
      return String.join("\n", output).trim();
    }
  }

  /**
   * Runs {@code cmd} with stderr merged into stdout and throws, with the end of its output, unless
   * it exits 0.
   */
  public static Result runOrThrow(List<String> cmd, String label)
      throws IOException, InterruptedException {
    Result result =
        run(new ProcessBuilder(cmd).redirectErrorStream(true), label, p -> {}, TAIL_LINES);
    if (!result.ok()) {
      throw new IOException("%s exited %d: %s".formatted(label, result.exit(), result.text()));
    }
    return result;
  }

  /**
   * Runs a process to completion.
   *
   * @param attach receives the process once started, e.g. to kill it on cancel
   * @param keepLines lines of output to keep, from the end; {@link Integer#MAX_VALUE} for all
   * @throws ToolUnavailableException when the process cannot be started
   */
  public static Result run(
      ProcessBuilder builder, String label, Consumer<Process> attach, int keepLines)
      throws IOException, InterruptedException {
    LOGGER.debug("Running {}.", String.join(" ", builder.command()));
    Process process;
    try {
      process = builder.start();
    } catch (IOException e) {
      throw new ToolUnavailableException(
          "'" + builder.command().getFirst() + "' (" + label + ") is not available.", e);
    }
    attach.accept(process);
    Deque<String> kept = new ArrayDeque<>();
    try (BufferedReader reader =
        new BufferedReader(
            new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
      String line;
      while ((line = reader.readLine()) != null) {
        LOGGER.trace("{}: {}", label, line);
        kept.addLast(line);
        if (kept.size() > keepLines) kept.removeFirst();
      }
    } catch (IOException e) {
      // A killed process closes its output; report it through the exit status instead.
      LOGGER.debug("{}: output closed: {}", label, e.getMessage());
    }
    try {
      return new Result(process.waitFor(), List.copyOf(kept));
    } catch (InterruptedException e) {
      process.destroyForcibly();
      throw e;
    }
  }
}
