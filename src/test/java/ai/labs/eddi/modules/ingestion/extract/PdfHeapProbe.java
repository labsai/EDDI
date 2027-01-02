/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor.AttachmentExtractionException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
     *            the directory, and how many files to read at once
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
                for (Read read : List.<Read>of(content -> "pages " + chat.extractPdfInfo(content).numberOfPages(),
                        content -> "chat " + chat.extractPdfText(content).length(),
                        content -> "knowledge base " + ExtractionPool.shared().run(
                                () -> new PdfTextExtractor().extract(content, ExtractionLimits.defaults()),
                                ExtractionLimits.defaults().maxDuration(), ExtractionLimits.defaults().maxDuration(), () -> true).length(),
                        content -> "parts " + new PdfStructureExtractor().manifest(content, "ref", null, null).pageCount())) {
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
