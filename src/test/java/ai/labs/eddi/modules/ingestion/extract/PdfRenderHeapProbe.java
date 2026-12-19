/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.document.ImageBlock;

import java.time.Duration;
import java.util.List;

/**
 * Run in a child JVM with a small heap by {@link PdfRenderHeapTest}: renders a
 * page stacked with nested transparency groups and a self-masking soft mask, at
 * the largest rendering size, and prints {@code OK <outcome>}; exits 5 when the
 * render ran out of memory.
 *
 * <p>
 * Arguments: page width and height in user units, group depth.
 */
public final class PdfRenderHeapProbe {

    private PdfRenderHeapProbe() {
    }

    /**
     * 0 for a finished render or a finished non-OOM failure, 5 for an
     * OutOfMemoryError, 6 for a render that did not finish (timed out or refused).
     */
    static int exitCode(RenderExecutor.Outcome<PdfPageRenderer.Result> outcome) {
        if (outcome instanceof RenderExecutor.Failed<PdfPageRenderer.Result> failed && failed.cause() instanceof OutOfMemoryError) {
            return 5;
        }
        if (outcome instanceof RenderExecutor.TimedOut<PdfPageRenderer.Result> || outcome instanceof RenderExecutor.Busy<PdfPageRenderer.Result>) {
            return 6;
        }
        return 0;
    }

    public static void main(String[] args) {
        float width = Float.parseFloat(args[0]);
        float height = Float.parseFloat(args[1]);
        int depth = Integer.parseInt(args[2]);
        byte[] pdf = RenderFixtures.nestedGroupsAndSelfMask(width, height, depth);
        var size = PdfPageRenderer.size(width, height, 200, 4096, 40_000_000);
        var outcome = new PdfPageRenderer().render(pdf, List.of(new PdfPageRenderer.Request(1, null, "p-1", ImageBlock.Origin.PAGE_RENDER, size)),
                Duration.ofSeconds(120), ExtractionLimits.defaults(), 40_000_000);
        int code = exitCode(outcome);
        if (code != 0) {
            System.out.println(code == 5 ? "OOM" : "UNFINISHED " + outcome);
            System.exit(code);
        }
        String what = outcome instanceof RenderExecutor.Done<PdfPageRenderer.Result> done && done.value() != null
                ? "rendered " + done.value().images().getFirst()
                : outcome.toString();
        System.out.println("OK " + size.width() + "x" + size.height() + " " + what);
    }
}
