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

    public static void main(String[] args) {
        float width = Float.parseFloat(args[0]);
        float height = Float.parseFloat(args[1]);
        int depth = Integer.parseInt(args[2]);
        byte[] pdf = RenderFixtures.nestedGroupsAndSelfMask(width, height, depth);
        var size = PdfPageRenderer.size(width, height, 200, 4096, 40_000_000);
        var outcome = new PdfPageRenderer().render(pdf, List.of(new PdfPageRenderer.Request(1, null, "p-1", ImageBlock.Origin.PAGE_RENDER, size)),
                Duration.ofSeconds(120), ExtractionLimits.defaults(), 40_000_000);
        if (outcome instanceof RenderExecutor.Failed<PdfPageRenderer.Result> failed && failed.cause() instanceof OutOfMemoryError) {
            System.out.println("OOM");
            System.exit(5);
        }
        if (outcome instanceof RenderExecutor.TimedOut<PdfPageRenderer.Result> || outcome instanceof RenderExecutor.Busy<PdfPageRenderer.Result>) {
            // unfinished work is not a passed heap check
            System.out.println("UNFINISHED " + outcome);
            System.exit(6);
        }
        String what = outcome instanceof RenderExecutor.Done<PdfPageRenderer.Result> done && done.value() != null
                ? "rendered " + done.value().images().getFirst()
                : outcome.toString();
        System.out.println("OK " + size.width() + "x" + size.height() + " " + what);
    }
}
