/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.EmbeddedFileFixtures.Attached;
import ai.labs.eddi.modules.ingestion.extract.EmbeddedFileFixtures.File;
import ai.labs.eddi.modules.ingestion.extract.document.AudioBlock;
import ai.labs.eddi.modules.ingestion.extract.document.AudioSink;
import ai.labs.eddi.modules.ingestion.extract.document.Block;
import ai.labs.eddi.modules.ingestion.extract.document.BlockOptions;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;
import ai.labs.eddi.modules.ingestion.extract.document.EmbeddedFileInfo;
import ai.labs.eddi.modules.ingestion.extract.document.ExtractedAudio;
import ai.labs.eddi.modules.ingestion.extract.document.ImageSink;
import ai.labs.eddi.modules.ingestion.extract.document.NoteBlock;
import ai.labs.eddi.modules.ingestion.extract.document.TextBlock;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Embedded files: listed from annotations and the name tree, typed by their
 * bytes, and only audio extracted — within the per-file bound, the decode
 * budget and the duration cap.
 */
@DisplayName("PdfStructureExtractor — embedded files and audio")
class PdfEmbeddedFilesTest {

    private final PdfStructureExtractor extractor = new PdfStructureExtractor();

    @TempDir
    Path dir;

    /** Keeps everything it is given, and records what it was told. */
    static final class RecordingSink implements AudioSink {
        final List<ExtractedAudio> accepted = new ArrayList<>();
        final List<String> refused = new ArrayList<>();

        @Override
        public ImageSink.Kept accept(ExtractedAudio audio) {
            accepted.add(audio);
            return ImageSink.Kept.KEPT;
        }

        @Override
        public void notExtracted(int page, String reason) {
            refused.add(reason);
        }
    }

    /**
     * Page 2 attaches song.mp3 (5 s); the name tree holds an executable named
     * x.mp3, a nested PDF that itself embeds inner.mp3, and intro.mp3 (3 s).
     */
    static byte[] mixed() {
        byte[] nested = EmbeddedFileFixtures.pdf(1, List.of(), List.of(File.of("inner.mp3", EmbeddedFileFixtures.mp3(2))));
        return EmbeddedFileFixtures.pdf(3, List.of(new Attached(2, 300, File.of("song.mp3", EmbeddedFileFixtures.mp3(5)))),
                List.of(File.of("x.mp3", EmbeddedFileFixtures.exe()), File.of("report.pdf", nested),
                        File.of("intro.mp3", EmbeddedFileFixtures.mp3(3))));
    }

    private static DocumentUnit unit(int first, int last) {
        return new DocumentUnit("u", "Unit", 1, null, first, last, 0, 0, 0, 0);
    }

    private static BlockOptions audio(AudioSink sink, int maxSeconds) {
        return BlockOptions.textOnly().withAudio(new BlockOptions.Audio(50, maxSeconds, sink));
    }

    @Nested
    @DisplayName("listing")
    class Listing {

        @Test
        @DisplayName("annotations then the name tree, typed by bytes: the .mp3 executable is not audio, the nested PDF is not opened")
        void listsByBytes() {
            PdfStructureExtractor.EmbeddedFiles files = extractor.embeddedFiles(mixed(), ExtractionLimits.defaults(), 50);

            assertFalse(files.truncated());
            List<EmbeddedFileInfo> list = files.files();
            assertEquals(List.of("song.mp3", "x.mp3", "report.pdf", "intro.mp3"), list.stream().map(EmbeddedFileInfo::name).toList());
            assertEquals(2, list.get(0).page());
            assertEquals("audio/mpeg", list.get(0).mimeType());
            assertEquals(5.0, list.get(0).seconds(), 0.01);
            assertNull(list.get(1).mimeType(), "an executable is never audio, whatever its name");
            assertFalse(list.get(1).audio());
            assertNull(list.get(1).page());
            assertEquals("application/pdf", list.get(2).mimeType());
            assertTrue(list.stream().noneMatch(f -> f.name().equals("inner.mp3")), "a nested PDF is never recursed into");
            assertEquals("audio/mpeg", list.get(3).mimeType());
        }

        @Test
        @DisplayName("one stream listed under two names in the name tree is one file")
        void sameStreamTwice() {
            byte[] pdf = EmbeddedFileFixtures.pdfWithFileListedTwice(File.of("clip.mp3", EmbeddedFileFixtures.mp3(3)));
            var sink = new RecordingSink();

            List<EmbeddedFileInfo> listed = extractor.embeddedFiles(pdf, ExtractionLimits.defaults(), 50).files();
            extractor.blocks(pdf, unit(1, 1), audio(sink, 600), ExtractionLimits.defaults());

            assertEquals(1, listed.size(), listed.toString());
            assertEquals(1, sink.accepted.size(), "the clip is stored and counted once");
        }

        @Test
        @DisplayName("at most max-enumerated files, and the cut is reported")
        void capped() {
            PdfStructureExtractor.EmbeddedFiles files = extractor.embeddedFiles(mixed(), ExtractionLimits.defaults(), 2);
            assertEquals(2, files.files().size());
            assertTrue(files.truncated());
        }

        @Test
        @DisplayName("a document without embedded files lists none")
        void none() {
            assertTrue(extractor.embeddedFiles(PdfFixtures.plain(2), ExtractionLimits.defaults(), 50).files().isEmpty());
        }
    }

    @Nested
    @DisplayName("audio in blocks")
    class Blocks {

        @Test
        @DisplayName("an annotation's audio stands at its place; the name tree's audio trails a unit from page 1; nothing else reaches the sink")
        void audioInReadingOrder() {
            var sink = new RecordingSink();
            List<Block> blocks = extractor.blocks(mixed(), unit(1, 3), audio(sink, 600), ExtractionLimits.defaults());

            assertEquals(List.of("song.mp3", "intro.mp3"), sink.accepted.stream().map(ExtractedAudio::name).toList());
            assertTrue(sink.refused.isEmpty(), "the executable and the nested PDF are never treated as audio: " + sink.refused);
            assertTrue(blocks.stream().noneMatch(b -> b instanceof TextBlock t && (t.text().contains("x.mp3") || t.text().contains("report.pdf"))),
                    blocks.toString());
            assertTrue(sink.accepted.stream().allMatch(a -> a.mimeType().equals("audio/mpeg")));
            List<AudioBlock> audio = blocks.stream().filter(AudioBlock.class::isInstance).map(AudioBlock.class::cast).toList();
            assertEquals(2, audio.size());
            AudioBlock song = audio.get(0);
            assertEquals(2, song.page());
            assertEquals(5.0, song.seconds(), 0.01);
            assertEquals("a-2-1", song.audioId());
            // between the page's two lines of text
            int at = blocks.indexOf(song);
            assertTrue(((TextBlock) blocks.get(at - 1)).text().contains("page 2 before"), blocks.toString());
            assertTrue(((TextBlock) blocks.get(at + 1)).text().contains("page 2 after"), blocks.toString());
            assertEquals("intro.mp3", audio.get(1).label());
            assertEquals(audio.get(1), blocks.getLast(), "the name tree's audio trails the unit");
        }

        @Test
        @DisplayName("read from a file a page at a time, the same blocks and the same files handed over as from an array")
        void windowsAgree() throws Exception {
            byte[] pdf = mixed();
            Path file = Files.write(dir.resolve("mixed.pdf"), pdf);
            var reading = PdfWindowReader.Options.of(Files.createDirectories(dir.resolve("scratch")), null, null);
            var whole = new RecordingSink();
            var windowed = new RecordingSink();

            List<Block> fromArray = extractor.blocks(pdf, unit(1, 3), audio(whole, 600), ExtractionLimits.defaults());
            List<Block> fromFile = extractor.blocks(file, unit(1, 3), audio(windowed, 600), ExtractionLimits.defaults(), reading, 1);

            assertEquals(fromArray, fromFile);
            assertEquals(whole.accepted.stream().map(ExtractedAudio::audioId).toList(),
                    windowed.accepted.stream().map(ExtractedAudio::audioId).toList());
            assertEquals(2, windowed.accepted.size());
        }

        @Test
        @DisplayName("a later window with no enumeration allowance left still reports that files were left out")
        void truncationInLaterWindow() throws Exception {
            byte[] pdf = mixed();
            Path file = Files.write(dir.resolve("capped.pdf"), pdf);
            var reading = PdfWindowReader.Options.of(Files.createDirectories(dir.resolve("scratch2")), null, null);
            var sink = new RecordingSink();

            List<Block> blocks = extractor.blocks(file, unit(1, 3),
                    BlockOptions.textOnly().withAudio(new BlockOptions.Audio(1, 600, sink)), ExtractionLimits.defaults(), reading, 1);

            assertEquals(List.of("song.mp3"), sink.accepted.stream().map(ExtractedAudio::name).toList());
            assertTrue(blocks.stream().anyMatch(b -> b instanceof NoteBlock n && n.text().contains("embeds more files than are looked at")),
                    blocks.toString());
        }

        @Test
        @DisplayName("a unit that does not start on page 1 gets only its pages' attachments")
        void laterUnit() {
            var sink = new RecordingSink();
            List<Block> blocks = extractor.blocks(mixed(), unit(2, 3), audio(sink, 600), ExtractionLimits.defaults());
            assertEquals(List.of("song.mp3"), sink.accepted.stream().map(ExtractedAudio::name).toList());
            assertEquals(1, blocks.stream().filter(AudioBlock.class::isInstance).count());
        }

        @Test
        @DisplayName("without audio options no audio block is produced")
        void textOnly() {
            List<Block> blocks = extractor.blocks(mixed(), unit(1, 3), BlockOptions.textOnly(), ExtractionLimits.defaults());
            assertTrue(blocks.stream().noneMatch(AudioBlock.class::isInstance));
        }

        @Test
        @DisplayName("audio longer than maxDurationSeconds becomes a placeholder and is never handed over")
        void durationCap() {
            var sink = new RecordingSink();
            List<Block> blocks = extractor.blocks(mixed(), unit(2, 2), audio(sink, 4), ExtractionLimits.defaults());
            assertTrue(sink.accepted.isEmpty());
            assertEquals(List.of("TOO_LONG"), sink.refused);
            assertTrue(blocks.stream().anyMatch(b -> b instanceof TextBlock t
                    && t.text().equals("[Audio 'song.mp3' on page 2 not included: it plays longer than the 4 seconds one audio file may.]")),
                    blocks.toString());
        }
    }

    @Nested
    @DisplayName("bounds")
    class Bounds {

        @Test
        @DisplayName("a Flate bomb in an embedded audio file stops at the per-file bound; the document still reads")
        void flateBomb() {
            byte[] pdf = EmbeddedFileFixtures.audioFlateBomb(50L * 1024 * 1024);
            var limits = new ExtractionLimits(200_000, 500, 5_000, 64, 1024 * 1024, Duration.ofSeconds(60));
            var sink = new RecordingSink();

            // Without the raw-byte pre-scan, which would refuse the file before this
            // code is reached: the bound must hold on its own.
            List<Block> blocks = extractor.blocks(pdf, unit(1, 1), audio(sink, 600), limits, false);

            assertTrue(sink.accepted.isEmpty());
            assertEquals(1, sink.refused.size(), sink.refused.toString());
            assertTrue(blocks.stream().anyMatch(b -> b instanceof TextBlock t && t.text().startsWith("[Audio 'bomb.mp3' on page 1 not included")),
                    blocks.toString());
        }

        @Test
        @DisplayName("every byte read is charged to the armed decode budget, and a file is read only within what it has left")
        void decodeBudget() throws Exception {
            byte[] pdf = EmbeddedFileFixtures.pdf(1, List.of(new Attached(1, 300, File.of("song.mp3", EmbeddedFileFixtures.mp3(5)))),
                    List.of());
            var sink = new RecordingSink();
            Instant deadline = Instant.now().plusSeconds(60);
            try (PDDocument document = Loader.loadPDF(pdf); var budget = PdfDecodeBudget.open(200_000)) {
                // What the rest of the document took: 140,000 bytes are left — room for
                // the 80,000-byte file alone, not once the 65,536 bytes its type was read
                // from are charged too.
                PdfDecodeBudget.charge(60_000);
                var listing = PdfEmbeddedFileCollector.collect(document, 1, 1, false, 1, 50, deadline);

                List<Block> blocks = PdfEmbeddedFileCollector.takeAudio(listing.files(), new BlockOptions.Audio(50, 600, sink),
                        new PdfEmbeddedFileCollector.Allowance(10_000_000), 10_000_000, 1, deadline);

                assertTrue(sink.accepted.isEmpty(), "the file does not fit what the document has left to decode");
                assertEquals(List.of("OVER_BUDGET"), sink.refused);
                assertFalse(budget.exceeded(), "a read never asks for more than the budget has left");
                assertTrue(blocks.stream().anyMatch(b -> b instanceof TextBlock t
                        && t.text().contains("reading it would take more than this document may use")), blocks.toString());
            }
        }

        @Test
        @DisplayName("a first read over the per-file bound is TOO_LARGE, not stored whole")
        void firstReadOverFileBound() throws Exception {
            var sink = new RecordingSink();
            List<Block> blocks = takeSmall(sink, 10_000, 10_000_000);
            assertTrue(sink.accepted.isEmpty());
            assertEquals(List.of("TOO_LARGE"), sink.refused);
            assertTrue(blocks.stream().anyMatch(b -> b instanceof TextBlock t && t.text().contains("larger than the 10000 bytes")),
                    blocks.toString());
        }

        @Test
        @DisplayName("a first read over the unit's remaining allowance is OVER_BUDGET, not stored whole")
        void firstReadOverAllowance() throws Exception {
            var sink = new RecordingSink();
            takeSmall(sink, 10_000_000, 10_000);
            assertTrue(sink.accepted.isEmpty());
            assertEquals(List.of("OVER_BUDGET"), sink.refused);
        }

        @Test
        @DisplayName("a 16,000-byte file within both bounds is still stored")
        void withinBothBounds() throws Exception {
            var sink = new RecordingSink();
            takeSmall(sink, 10_000_000, 10_000_000);
            assertEquals(1, sink.accepted.size());
        }

        private List<Block> takeSmall(RecordingSink sink, long maxFileBytes, long allowance) throws Exception {
            byte[] pdf = EmbeddedFileFixtures.pdf(1, List.of(new Attached(1, 300, File.of("song.mp3", EmbeddedFileFixtures.mp3(1)))),
                    List.of());
            Instant deadline = Instant.now().plusSeconds(60);
            try (PDDocument document = Loader.loadPDF(pdf)) {
                var listing = PdfEmbeddedFileCollector.collect(document, 1, 1, false, 1, 50, deadline);
                return PdfEmbeddedFileCollector.takeAudio(listing.files(), new BlockOptions.Audio(50, 600, sink),
                        new PdfEmbeddedFileCollector.Allowance(allowance), maxFileBytes, 1, deadline);
            }
        }

        @Test
        @DisplayName("a Flate stream cut short or damaged is DAMAGED, never stored; page text and the other file are kept")
        void damagedFlate() {
            var limits = new ExtractionLimits(200_000, 500, 5_000, 64, 1024 * 1024, Duration.ofSeconds(60));
            for (boolean corrupt : new boolean[]{false, true}) {
                var sink = new RecordingSink();
                List<Block> blocks = extractor.blocks(EmbeddedFileFixtures.audioFlateDamaged(corrupt), unit(1, 1), audio(sink, 600), limits,
                        false);
                assertEquals(List.of("DAMAGED"), sink.refused, "corrupt=" + corrupt);
                assertEquals(1, sink.accepted.size(), "the intact file is kept");
                assertEquals("good.mp3", sink.accepted.getFirst().name());
                assertTrue(blocks.stream().anyMatch(b -> b instanceof TextBlock t && t.text().contains("Audio 'bad.mp3'")
                        && t.text().contains("its data is damaged")), blocks.toString());
                assertTrue(blocks.stream().anyMatch(b -> b instanceof TextBlock t && t.text().contains("Text before the files")),
                        "page text is kept");
            }
        }

        @Test
        @DisplayName("the deadline is checked inside the Flate loop")
        void deadlineInFlateLoop() throws Exception {
            byte[] pdf = EmbeddedFileFixtures.pdf(1, List.of(new Attached(1, 300, File.of("song.mp3", EmbeddedFileFixtures.mp3(5)))),
                    List.of());
            try (PDDocument document = Loader.loadPDF(pdf)) {
                var listing = PdfEmbeddedFileCollector.collect(document, 1, 1, false, 1, 50, Instant.now().plusSeconds(60));
                var stream = listing.files().getFirst().stream();
                Instant past = Instant.now().minusSeconds(1);
                assertThrows(UnreadableDocumentException.class, () -> PdfEmbeddedFileCollector.read(stream, 1_000_000, past));
            }
        }

        @Test
        @DisplayName("the same file with room in the budget is taken")
        void decodeBudgetRoom() {
            byte[] pdf = EmbeddedFileFixtures.pdf(1, List.of(new Attached(1, 300, File.of("song.mp3", EmbeddedFileFixtures.mp3(5)))),
                    List.of());
            var limits = new ExtractionLimits(200_000, 500, 5_000, 64, 400 * 1024, Duration.ofSeconds(60));
            var sink = new RecordingSink();
            extractor.blocks(pdf, unit(1, 1), audio(sink, 600), limits, false);
            assertEquals(1, sink.accepted.size());
            assertEquals(80_000, sink.accepted.getFirst().bytes().length);
        }
    }
}
