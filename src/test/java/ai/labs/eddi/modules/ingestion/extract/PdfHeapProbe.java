/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.document.BlockOptions;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;
import ai.labs.eddi.modules.ingestion.extract.document.ImageBlock;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor.AttachmentExtractionException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.logging.Handler;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * Reads PDFs every way the server does, several at once, in a JVM of its own.
 * {@link PdfHeapTest} decides its heap.
 */
public final class PdfHeapProbe {

    private PdfHeapProbe() {
    }

    /**
     * @param args
     *            the directory, how many files to read at once, and a directory to
     *            work in
     */
    public static void main(String[] args) throws Exception {
        for (Handler handler : Logger.getLogger("").getHandlers()) {
            Logger.getLogger("").removeHandler(handler);
        }
        List<Path> files;
        try (Stream<Path> listed = Files.list(Path.of(args[0]))) {
            files = listed.sorted().toList();
        }
        var chat = new AttachmentTextExtractor(50_000);
        int reads = 0;
        // as a chat turn is run
        try (ExecutorService threads = Executors.newFixedThreadPool(Integer.parseInt(args[1]), Thread.ofVirtual().factory())) {
            List<Future<?>> running = new ArrayList<>();
            for (Path file : files) {
                byte[] pdf = Files.readAllBytes(file);
                for (Read read : ways(chat, file, Path.of(args[2]))) {
                    reads++;
                    running.add(threads.submit(() -> System.out.println(file.getFileName() + ": " + outcome(read, pdf))));
                }
            }
            for (Future<?> one : running) {
                one.get();
            }
        }
        System.out.println("OK reads=" + reads);
    }

    /** Every way EDDI opens a PDF. */
    private static List<Read> ways(AttachmentTextExtractor chat, Path file, Path work) {
        ExtractionLimits limits = ExtractionLimits.defaults();
        var structure = new PdfStructureExtractor();
        var unit = new DocumentUnit("u1", "part", 1, null, 1, 1, 10, 0, 0, 0);
        var page = new PdfPageRenderer.Request(1, null, "page", ImageBlock.Origin.PAGE_RENDER, PdfPageRenderer.size(600, 800, 72, 1_000, 1_000_000));
        return List.of(pdf -> "pages " + chat.extractPdfInfo(pdf).numberOfPages(),
                pdf -> "chat " + chat.extractPdfText(pdf).length(),
                pdf -> "knowledge base " + ExtractionPool.shared().run(() -> new PdfTextExtractor().extract(pdf, limits), limits.maxDuration(),
                        limits.maxDuration(), () -> true).length(),
                pdf -> "parts " + structure.manifest(pdf, "ref", null, null).pageCount(),
                pdf -> "images " + structure.imageCensus(pdf, null).figuresPerPage().length,
                pdf -> "embedded files " + structure.embeddedFiles(pdf, null, 100).files().size(),
                pdf -> "blocks " + structure.blocks(pdf, unit, BlockOptions.textOnly(), null).size(),
                pdf -> "slice " + Files.size(new PdfSliceBuilder().slice(pdf, 1, 1, 100_000_000, work)),
                pdf -> "windows " + structure.manifest(file, "ref", null, null, PdfWindowReader.Options.of(work, limits, null), 10).pageCount(),
                pdf -> "drawn " + new PdfPageRenderer().render(pdf, List.of(page), Duration.ofSeconds(60), limits, 1_000_000).getClass()
                        .getSimpleName());
    }

    /** How many there are. */
    static final int WAYS = 10;

    private interface Read {
        String of(byte[] pdf) throws AttachmentExtractionException, IOException;
    }

    private static String outcome(Read read, byte[] pdf) {
        try {
            return read.of(pdf);
        } catch (AttachmentExtractionException | UnreadableDocumentException | ExtractionBusyException | IOException e) {
            return e.getMessage();
        }
    }
}
