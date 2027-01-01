/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.perf;

/**
 * Command-line arguments of the benchmarks in this package. Not a test.
 */
final class BenchmarkArgs {

    private BenchmarkArgs() {
    }

    /**
     * The round count from the first argument, {@code defaultRounds} without one. A
     * malformed or non-positive argument ends the program with a usage line and
     * status 2 instead of a stack trace.
     */
    static int rounds(String[] args, int defaultRounds, Class<?> benchmark) {
        if (args.length == 0) {
            return defaultRounds;
        }
        try {
            int rounds = Integer.parseInt(args[0].trim());
            if (rounds > 0) {
                return rounds;
            }
        } catch (NumberFormatException e) {
            // reported below
        }
        System.err.printf("usage: java -cp <test classpath> %s [rounds]: rounds must be a positive integer, got '%s'%n",
                benchmark.getName(), args[0]);
        System.exit(2);
        return defaultRounds;
    }
}
