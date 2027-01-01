/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.testing;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Runs a {@code main} class from the test classpath in a child JVM, for tests
 * that must prove a heap bound: the child gets its own {@code -Xmx}, whatever
 * heap surefire or failsafe run with, and needs no {@code pom.xml} change.
 * <p>
 * The classpath goes through an {@code @argfile} (on Windows it exceeds the
 * command-line limit), and the child's output goes to a file, so a full pipe
 * can never block it.
 */
public final class ChildJvm {

    /**
     * How the child ended.
     *
     * @param exitCode
     *            the exit code, or {@code -1} if it was killed on timeout
     * @param output
     *            stdout and stderr, interleaved
     * @param timedOut
     *            whether it was killed on timeout
     */
    public record Result(int exitCode, String output, boolean timedOut) {

        /** The last non-blank line of the output, or empty. */
        public String lastLine() {
            List<String> lines = output.lines().filter(line -> !line.isBlank()).toList();
            return lines.isEmpty() ? "" : lines.getLast().strip();
        }
    }

    private ChildJvm() {
    }

    /**
     * @param mainClass
     *            a class with a {@code main} method, on this JVM's classpath
     * @param jvmOptions
     *            e.g. {@code -Xmx128m}
     * @param args
     *            the program arguments
     * @param timeout
     *            after which the child is killed
     */
    public static Result run(Class<?> mainClass, List<String> jvmOptions, List<String> args, Duration timeout)
            throws IOException, InterruptedException {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        Path java = Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java");
        Path argFile = Files.createTempFile("eddi-child-jvm-", ".args");
        Path output = Files.createTempFile("eddi-child-jvm-", ".out");
        try {
            Files.writeString(argFile, "-cp\n" + quote(System.getProperty("java.class.path")) + "\n", StandardCharsets.UTF_8);
            List<String> command = new ArrayList<>();
            command.add(java.toString());
            // Redirected to a file, both streams would use the platform's encoding (on
            // Windows not UTF-8).
            command.add("-Dstdout.encoding=UTF-8");
            command.add("-Dstderr.encoding=UTF-8");
            command.addAll(jvmOptions);
            command.add("@" + argFile);
            command.add(mainClass.getName());
            command.addAll(args);
            Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start();
            try {
                if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(10, TimeUnit.SECONDS);
                    return new Result(-1, read(output), true);
                }
            } catch (InterruptedException e) {
                // Discarding the Process does not end the child: kill it, then let the
                // interruption propagate.
                process.destroyForcibly();
                // Wait for it to be gone (it holds the output file open, which Windows
                // would not delete), with the interrupt flag cleared for that wait and
                // restored after it.
                Thread.interrupted();
                try {
                    process.waitFor(10, TimeUnit.SECONDS);
                } catch (InterruptedException again) {
                    e.addSuppressed(again);
                }
                Thread.currentThread().interrupt();
                throw e;
            }
            return new Result(process.exitValue(), read(output), false);
        } finally {
            Files.deleteIfExists(argFile);
            Files.deleteIfExists(output);
        }
    }

    /**
     * Never throws on a byte that is not UTF-8 (a message of the JVM itself, or of
     * a native library): the output must not hide how the child ended.
     */
    private static String read(Path output) throws IOException {
        return new String(Files.readAllBytes(output), StandardCharsets.UTF_8);
    }

    /** In an argfile, a quoted token treats a backslash as an escape character. */
    private static String quote(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
