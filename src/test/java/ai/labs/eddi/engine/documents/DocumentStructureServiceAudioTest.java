/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.modules.ingestion.extract.EmbeddedFileFixtures;
import ai.labs.eddi.modules.ingestion.extract.EmbeddedFileFixtures.Attached;
import ai.labs.eddi.modules.ingestion.extract.EmbeddedFileFixtures.File;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.ingestion.extract.UnreadableDocumentException;
import ai.labs.eddi.modules.ingestion.extract.document.AudioBlock;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentManifest;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;
import ai.labs.eddi.modules.ingestion.extract.document.EmbeddedFileInfo;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.ingestion.extract.document.SplitStrategy;
import ai.labs.eddi.modules.ingestion.extract.document.TextBlock;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * {@link DocumentStructureService#blocks} with {@code audio.extract}: audio
 * stored as {@code AUDIO} blobs of the root, everything else only listed. Over
 * an in-memory store with the real stores' ownership and dedup rules and the
 * real extractor. Ids are 24-hex.
 */
@DisplayName("DocumentStructureService — embedded files and AUDIO blobs")
class DocumentStructureServiceAudioTest {

    private static final String OWNER = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String PDF = "6560a1b2c3d4e5f6a7b8c9d0";

    private static final EffectiveDocumentsConfig.Audio ON = new EffectiveDocumentsConfig.Audio(true, 10, 2, 600);
    private static final EffectiveDocumentsConfig.Audio OFF = new EffectiveDocumentsConfig.Audio(false, 10, 2, 600);

    private InMemoryAttachmentStore store;
    private PdfStructureExtractor extractor;
    private SimpleMeterRegistry meters;
    private DocumentStructureService service;

    /**
     * Page 2 attaches song.mp3; the name tree holds x.mp3 (an executable),
     * report.pdf and intro.mp3.
     */
    static byte[] mixed() {
        byte[] nested = EmbeddedFileFixtures.pdf(1, List.of(), List.of(File.of("inner.mp3", EmbeddedFileFixtures.mp3(2))));
        return EmbeddedFileFixtures.pdf(3, List.of(new Attached(2, 300, File.of("song.mp3", EmbeddedFileFixtures.mp3(5)))),
                List.of(File.of("x.mp3", EmbeddedFileFixtures.exe()), File.of("report.pdf", nested),
                        File.of("intro.mp3", EmbeddedFileFixtures.mp3(3))));
    }

    @BeforeEach
    void setUp() {
        store = spy(new InMemoryAttachmentStore().put(PDF, "talk.pdf", "application/pdf", mixed(), OWNER));
        extractor = spy(new PdfStructureExtractor());
        meters = new SimpleMeterRegistry();
        service = new DocumentStructureService(store, extractor, DocumentSettings.of(Map.of(), DocumentBounds.none()), meters);
    }

    private static AttachmentSelector pages(String range) {
        return new AttachmentSelector(PDF, range, null, null);
    }

    private UnitBlocks blocks(String range, EffectiveDocumentsConfig.Audio audio) {
        return service.blocks(pages(range), OWNER, SplitConfig.defaults(), null, audio, null);
    }

    private double count(String meter, String tag, String value) {
        Counter found = meters.find(meter).tag(tag, value).counter();
        return found == null ? 0 : found.count();
    }

    @Test
    @DisplayName("audio.extract false: no file is enumerated, nothing stored, nothing listed")
    void offCostsNothing() throws Exception {
        UnitBlocks read = blocks("1-3", OFF);
        blocks("1-3", null);

        assertTrue(read.blocks().stream().noneMatch(AudioBlock.class::isInstance));
        assertTrue(read.audioRefs().isEmpty());
        verify(extractor, never()).embeddedFiles(any(), any(), anyInt());
        assertTrue(store.derivedRefs(PDF, Derivation.Kind.AUDIO).isEmpty());
        assertFalse(service.manifest(PDF, OWNER, SplitConfig.defaults()).embeddedFilesListed());
    }

    @Test
    @DisplayName("audio is stored as AUDIO blobs of the root; the executable and the nested PDF are listed, never stored")
    void onlyAudioIsStored() throws Exception {
        UnitBlocks read = blocks("1-3", ON);

        assertEquals(2, read.blocks().stream().filter(AudioBlock.class::isInstance).count());
        assertEquals(2, read.audioRefs().size());
        assertEquals(2, store.derivedRefs(PDF, Derivation.Kind.AUDIO).size());
        assertTrue(store.derivedRefs(PDF, Derivation.Kind.EMBEDDED).isEmpty());

        var mimes = ArgumentCaptor.forClass(String.class);
        var contents = ArgumentCaptor.forClass(byte[].class);
        verify(store, atLeastOnce()).storeDerived(contents.capture(), mimes.capture(), anyString(), any(), anyString());
        for (int i = 0; i < mimes.getAllValues().size(); i++) {
            String mime = mimes.getAllValues().get(i);
            byte[] bytes = contents.getAllValues().get(i);
            assertTrue(mime.equals("audio/mpeg") || mime.equals("application/json"), mime);
            assertFalse(bytes.length > 1 && bytes[0] == 'M' && bytes[1] == 'Z', "an executable is never stored");
            assertFalse(new String(Arrays.copyOf(bytes, Math.min(5, bytes.length))).startsWith("%PDF"), "a nested PDF is never stored");
        }
        Derivation song = store.getDerivation(read.audioRefs().get("a-2-1"), OWNER).orElseThrow();
        assertEquals("audio:a-2-1", song.unitId());
        assertEquals(2, song.page());
        assertEquals("audio-a-2-1.mp3", store.getMetadata(read.audioRefs().get("a-2-1"), OWNER).filename(),
                "the blob's name is generated, never the document's");
        assertEquals(2, count(DocumentStructureService.METER_IMAGES_EXTRACTED, "origin", "EMBEDDED_AUDIO"));
    }

    @Test
    @DisplayName("the first audio read lists the files into the manifest once, with audio counts per unit")
    void listsOnce() throws Exception {
        blocks("1-1", ON);
        blocks("2-3", ON);

        verify(extractor, times(1)).embeddedFiles(any(), any(), anyInt());
        DocumentManifest manifest = service.manifest(PDF, OWNER, SplitConfig.defaults());
        assertTrue(manifest.embeddedFilesListed());
        List<EmbeddedFileInfo> files = manifest.embeddedFiles();
        assertEquals(List.of("song.mp3", "x.mp3", "report.pdf", "intro.mp3"), files.stream().map(EmbeddedFileInfo::name).toList());
        assertNull(files.get(1).mimeType());
        assertEquals(2, manifest.units().stream().filter(u -> u.parentId() == null).mapToInt(DocumentUnit::audioCount).sum());

        var fresh = new DocumentStructureService(store, extractor, DocumentSettings.of(Map.of(), DocumentBounds.none()), meters);
        assertTrue(fresh.manifest(PDF, OWNER, SplitConfig.defaults()).embeddedFilesListed(), "kept in the stored manifest");
    }

    @Test
    @DisplayName("found again rather than stored twice")
    void foundAgain() throws Exception {
        UnitBlocks first = blocks("2-2", ON);
        UnitBlocks again = blocks("2-2", ON);
        assertEquals(first.audioRefs(), again.audioRefs());
        assertEquals(1, store.derivedRefs(PDF, Derivation.Kind.AUDIO).size());
    }

    @Test
    @DisplayName("past audio.maxFiles a file becomes a placeholder with an error")
    void maxFiles() throws Exception {
        UnitBlocks read = blocks("1-3", new EffectiveDocumentsConfig.Audio(true, 1, 2, 600));

        assertEquals(1, store.derivedRefs(PDF, Derivation.Kind.AUDIO).size());
        assertEquals(List.of("An audio file attached to 'talk.pdf' was not included: this agent takes at most 1 audio file from one document."),
                read.errors());
        assertTrue(read.blocks().stream().anyMatch(b -> b instanceof TextBlock t && t.text().startsWith("[Audio 'intro.mp3' attached to")));
    }

    @Test
    @DisplayName("a document whose files cannot be listed is recorded so, once, and still read")
    void listingFailure() {
        doThrow(new UnreadableDocumentException("too much")).when(extractor).embeddedFiles(any(), any(), anyInt());
        blocks("1-1", ON);
        blocks("2-2", ON);
        verify(extractor, times(1)).embeddedFiles(any(), any(), anyInt());
        DocumentManifest manifest = service.manifest(PDF, OWNER, SplitConfig.defaults());
        assertTrue(manifest.embeddedFilesListed());
        assertTrue(manifest.warnings().contains(DocumentStructureService.WARNING_FILES_NOT_LISTED));
    }

    @Test
    @DisplayName("a manifest stored before files were listed still loads, as not listed")
    void oldManifestLoads() throws Exception {
        String json = "{\"rootRef\":null,\"sha256\":\"s\",\"pageCount\":1,\"splitUsed\":\"PAGES\",\"units\":[],\"embeddedFiles\":[],"
                + "\"warnings\":[],\"repeatedImages\":null}";
        var mapper = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        DocumentManifest manifest = mapper.readValue(json, DocumentManifest.class);
        assertFalse(manifest.embeddedFilesListed());
        assertEquals(SplitStrategy.PAGES, manifest.splitUsed());
    }

    @Test
    @DisplayName("audioSecondsIn counts name-tree files on page 1 and unknown durations at the given length")
    void secondsPerUnit() {
        var files = List.of(new EmbeddedFileInfo("a.mp3", "audio/mpeg", 1, 3, 5.0), new EmbeddedFileInfo("b.mp3", "audio/mpeg", 1, null, null),
                new EmbeddedFileInfo("c.exe", null, 1, 1, null));
        assertEquals(600.0, DocumentStructureService.audioSecondsIn(files, 1, 2, 600), 0.001);
        assertEquals(605.0, DocumentStructureService.audioSecondsIn(files, 1, 3, 600), 0.001);
        assertEquals(1, DocumentStructureService.audioIn(files, 2, 3));
    }
}
