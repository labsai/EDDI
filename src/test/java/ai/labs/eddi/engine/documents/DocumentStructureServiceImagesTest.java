/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentDerivedCapException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentQuotaExceededException;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig.ImageMode;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig.PageRender;
import ai.labs.eddi.modules.ingestion.extract.PdfFixtures;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.ingestion.extract.UnreadableDocumentException;
import ai.labs.eddi.modules.ingestion.extract.document.Block;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentManifest;
import ai.labs.eddi.modules.ingestion.extract.document.ImageBlock;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.ingestion.extract.document.TextBlock;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * {@link DocumentStructureService#blocks}: a part's blocks, its images stored
 * as {@code IMAGE} blobs of the root. Over an in-memory store with the real
 * stores' ownership and dedup rules and the real extractor. Ids are 24-hex.
 */
@DisplayName("DocumentStructureService — blocks and IMAGE blobs")
class DocumentStructureServiceImagesTest {

    private static final String OWNER = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String GRANTEE = "64b7f0c2a1d3e4f5a6b7c8da";
    private static final String PDF = "6560a1b2c3d4e5f6a7b8c9d0";

    private static final EffectiveDocumentsConfig.Images ON = new EffectiveDocumentsConfig.Images(ImageMode.EMBEDDED,
            PageRender.NEVER, 20, 1568, 48, 110);
    private static final EffectiveDocumentsConfig.Images ABSENT = new EffectiveDocumentsConfig.Images(null,
            PageRender.NEVER, 20, 1568, 48, 110);

    private InMemoryAttachmentStore store;
    private PdfStructureExtractor extractor;
    private DocumentSettings settings;
    private SimpleMeterRegistry meters;
    private DocumentStructureService service;

    @BeforeEach
    void setUp() throws Exception {
        store = spy(new InMemoryAttachmentStore().put(PDF, "figures.pdf", "application/pdf", PdfFixtures.figures(3), OWNER));
        store.grantAccess(PDF, GRANTEE);
        extractor = spy(new PdfStructureExtractor());
        settings = spy(DocumentSettings.of(Map.of(), DocumentBounds.none()));
        meters = new SimpleMeterRegistry();
        service = new DocumentStructureService(store, extractor, settings, meters);
    }

    private static AttachmentSelector pages(String range) {
        return new AttachmentSelector(PDF, range, null, null);
    }

    private static List<String> imageIds(UnitBlocks blocks) {
        return blocks.blocks().stream().filter(ImageBlock.class::isInstance).map(b -> ((ImageBlock) b).imageId()).toList();
    }

    private double count(String meter, String tag, String value) {
        Counter found = meters.find(meter).tag(tag, value).counter();
        return found == null ? 0 : found.count();
    }

    @Test
    @DisplayName("with images.mode absent nothing is extracted, nothing stored and nothing counted")
    void absentModeExtractsNothing() throws Exception {
        UnitBlocks blocks = service.blocks(pages("1-3"), OWNER, SplitConfig.defaults(), ABSENT);

        assertTrue(blocks.blocks().stream().allMatch(TextBlock.class::isInstance));
        assertTrue(blocks.imageRefs().isEmpty());
        assertTrue(store.derivedRefs(PDF, Derivation.Kind.IMAGE).isEmpty());
        verify(extractor, never()).imageCensus(any(), any());
        assertFalse(service.manifest(PDF, OWNER, SplitConfig.defaults()).imagesCounted());

        service.blocks(pages("1-3"), OWNER, SplitConfig.defaults(), null);
        assertTrue(store.derivedRefs(PDF, Derivation.Kind.IMAGE).isEmpty());
    }

    @Test
    @DisplayName("images are stored once as IMAGE blobs of the root, owned by the root's owner, and found again")
    void storedAsImageBlobs() throws Exception {
        UnitBlocks first = service.blocks(pages("1-1"), GRANTEE, SplitConfig.defaults(), ON);

        assertEquals(List.of("i-1-2", "i-1-3"), imageIds(first));
        List<String> stored = store.derivedRefs(PDF, Derivation.Kind.IMAGE);
        assertEquals(2, stored.size());
        Derivation photo = store.getDerivation(first.imageRefs().get("i-1-2"), OWNER).orElseThrow();
        assertEquals(PDF, photo.rootRef());
        assertEquals("image:i-1-2:1568", photo.unitId());
        assertEquals(1, photo.page());
        assertEquals(OWNER, store.getMetadata(first.imageRefs().get("i-1-2"), OWNER).conversationId(),
                "a grantee's extraction belongs to the file's owner");
        assertTrue(first.errors().isEmpty());
        assertEquals(2, count(DocumentStructureService.METER_IMAGES_EXTRACTED, "origin", "EMBEDDED"));

        UnitBlocks again = service.blocks(pages("1-1"), OWNER, SplitConfig.defaults(), ON);

        assertEquals(first.imageRefs(), again.imageRefs());
        assertEquals(2, store.derivedRefs(PDF, Derivation.Kind.IMAGE).size(), "found again, not stored again");
        assertEquals(2, count(DocumentStructureService.METER_IMAGES_EXTRACTED, "origin", "EMBEDDED"));
    }

    @Test
    @DisplayName("blocks hold no storage reference; the refs travel beside them")
    void blocksAreRefFree() {
        UnitBlocks blocks = service.blocks(pages("1-1"), OWNER, SplitConfig.defaults(), ON);

        for (Block block : blocks.blocks()) {
            for (String ref : blocks.imageRefs().values()) {
                assertFalse(block.toString().contains(ref), block.toString());
            }
            assertFalse(block.toString().contains(PDF));
        }
    }

    @Test
    @DisplayName("the same image on two draws is stored once, and both blocks name it")
    void sameImageTwice() {
        UnitBlocks blocks = service.blocks(pages("2-2"), OWNER, SplitConfig.defaults(), ON);

        // The second draw is neither decoded nor handed to the sink again: it names
        // the image the first draw stored.
        assertEquals(List.of("i-2-2", "i-2-2"), imageIds(blocks));
        assertNotNull(blocks.imageRefs().get("i-2-2"));
        assertEquals(Set.of("i-2-2"), blocks.imageRefs().keySet());
        assertEquals(1, store.derivedRefs(PDF, Derivation.Kind.IMAGE).size());
        assertEquals(1, count(DocumentStructureService.METER_IMAGES_EXTRACTED, "origin", "EMBEDDED"));

        UnitBlocks again = service.blocks(pages("2-2"), OWNER, SplitConfig.defaults(), ON);
        assertEquals(blocks.imageRefs(), again.imageRefs());
    }

    @Test
    @DisplayName("the first call with images counts them once: the logo is kept as repeated and unit counts are filled")
    void countsImagesOnce() throws Exception {
        service.blocks(pages("1-1"), OWNER, SplitConfig.defaults(), ON);
        service.blocks(pages("2-3"), OWNER, SplitConfig.defaults(), ON);

        verify(extractor, times(1)).imageCensus(any(), any());
        DocumentManifest manifest = service.manifest(PDF, OWNER, SplitConfig.defaults());
        assertTrue(manifest.imagesCounted());
        assertEquals(3, manifest.repeatedImages().size(), "logo, rule and icon recur on every page");
        assertEquals(5, manifest.units().stream().filter(u -> u.parentId() == null).mapToInt(u -> u.imageCount()).sum());

        // A fresh service — another node, or after the cache expired — reads it from
        // the stored manifest
        var fresh = new DocumentStructureService(store, extractor, settings, meters);
        assertTrue(fresh.manifest(PDF, OWNER, SplitConfig.defaults()).imagesCounted());
        fresh.blocks(pages("1-1"), OWNER, SplitConfig.defaults(), ON);
        verify(extractor, times(1)).imageCensus(any(), any());
        String json = new String(store.load(store.derivedRefs(PDF, Derivation.Kind.MANIFEST).getLast(), OWNER),
                StandardCharsets.UTF_8);
        assertFalse(json.contains(PDF), "the stored manifest holds no storage reference");
    }

    @Test
    @DisplayName("a document whose images cannot be counted is recorded so, once, and still read")
    void censusFailureIsRecordedOnce() {
        doThrow(new UnreadableDocumentException("too much")).when(extractor).imageCensus(any(), any());

        UnitBlocks first = service.blocks(pages("1-1"), OWNER, SplitConfig.defaults(), ON);
        service.blocks(pages("2-2"), OWNER, SplitConfig.defaults(), ON);

        assertTrue(imageIds(first).contains("i-1-1"), "without the census the logo is not recognised");
        verify(extractor, times(1)).imageCensus(any(), any());
        DocumentManifest manifest = service.manifest(PDF, OWNER, SplitConfig.defaults());
        assertTrue(manifest.imagesCounted());
        assertTrue(manifest.warnings().contains(DocumentStructureService.WARNING_IMAGES_NOT_COUNTED), manifest.warnings().toString());
    }

    @Test
    @DisplayName("a per-source cap refusal degrades the image to a placeholder and an error")
    void derivedCap() throws Exception {
        doThrow(new AttachmentDerivedCapException("max-per-source", "cap")).when(store).storeDerived(any(),
                startsWith("image/"), anyString(), any(), anyString());

        UnitBlocks blocks = service.blocks(pages("1-1"), OWNER, SplitConfig.defaults(), ON);

        assertTrue(imageIds(blocks).isEmpty());
        assertTrue(blocks.blocks().stream().anyMatch(b -> b instanceof TextBlock t
                && t.text().equals("[Image on page 1 (Fig. 7 A photo) not included: the file has reached its limit of "
                        + "stored views (max-per-source).]")));
        assertEquals(List.of(
                "An image on page 1 of 'figures.pdf' was not included: the file has reached its limit of stored views "
                        + "(max-per-source).",
                "An image on page 1 of 'figures.pdf' was not included: the file has reached its limit of stored views "
                        + "(max-per-source)."),
                blocks.errors());
        assertEquals(2, count(DocumentStructureService.METER_REFUSED, "reason", "IMAGE_DERIVED_CAP"));
        assertEquals(0, count(DocumentStructureService.METER_IMAGES_EXTRACTED, "origin", "EMBEDDED"));
    }

    @Test
    @DisplayName("an owner over quota gets a placeholder too, never a failed turn")
    void quota() throws Exception {
        doThrow(new AttachmentQuotaExceededException("user", "quota")).when(store).storeDerived(any(), startsWith("image/"),
                anyString(), any(), anyString());

        UnitBlocks blocks = service.blocks(pages("1-1"), OWNER, SplitConfig.defaults(), ON);

        assertEquals(2, blocks.errors().size());
        assertTrue(blocks.errors().getFirst().endsWith("the storage quota of the file's owner is full."));
        assertEquals(2, count(DocumentStructureService.METER_REFUSED, "reason", "IMAGE_QUOTA"));
    }

    @Test
    @DisplayName("past eddi.documents.images.max-per-document the rest are placeholders")
    void perDocumentCap() {
        doReturn(1).when(settings).imagesMaxPerDocument();

        UnitBlocks blocks = service.blocks(pages("1-2"), OWNER, SplitConfig.defaults(), ON);

        // maxPerUnit is clamped to the per-document cap: one image is taken, the rest
        // wait
        assertEquals(List.of("i-1-2"), imageIds(blocks));
        assertEquals(1, store.derivedRefs(PDF, Derivation.Kind.IMAGE).size());

        UnitBlocks later = service.blocks(pages("2-2"), OWNER, SplitConfig.defaults(), ON);

        assertTrue(imageIds(later).isEmpty());
        assertEquals(1, store.derivedRefs(PDF, Derivation.Kind.IMAGE).size());
        assertTrue(later.errors().getFirst().endsWith("this document's limit of 1 images was reached."), later.errors().toString());
        assertTrue(count(DocumentStructureService.METER_REFUSED, "reason", "IMAGE_PER_DOCUMENT_CAP") >= 1);
    }

    @Test
    @DisplayName("an image the normalizer refuses is counted by its reason")
    void refusedReasonIsCounted() throws Exception {
        store.put("6560a1b2c3d4e5f6a7b8c9d4", "jpx.pdf", "application/pdf",
                PdfFixtures.singleImage("/Width 100 /Height 100 /BitsPerComponent 8 /ColorSpace /DeviceRGB", new byte[64],
                        "/JPXDecode"),
                OWNER);

        UnitBlocks blocks = service.blocks(new AttachmentSelector("6560a1b2c3d4e5f6a7b8c9d4", null, null, null), OWNER,
                SplitConfig.defaults(), ON);

        assertTrue(imageIds(blocks).isEmpty());
        assertTrue(blocks.errors().isEmpty(), "the placeholder says it; nothing failed to be stored");
        assertEquals(1, count(DocumentStructureService.METER_REFUSED, "reason", "IMAGE_UNSUPPORTED_FORMAT"));
    }

    @Test
    @DisplayName("an agent's maxEdgePx above the ceiling is clamped, and keys the stored image")
    void edgeCeiling() throws Exception {
        var huge = new EffectiveDocumentsConfig.Images(ImageMode.EMBEDDED, PageRender.NEVER, 20, 100_000, 48, 110);

        UnitBlocks blocks = service.blocks(pages("1-1"), OWNER, SplitConfig.defaults(), huge);

        Derivation photo = store.getDerivation(blocks.imageRefs().get("i-1-2"), OWNER).orElseThrow();
        assertEquals("image:i-1-2:" + DocumentStructureService.MAX_EDGE_PX_CEILING, photo.unitId());
    }

    @Test
    @DisplayName("a conversation that cannot read the file gets not found, and nothing is read")
    void notReadable() throws Exception {
        var e = assertThrows(SelectorException.class,
                () -> service.blocks(pages("1-1"), "64b7f0c2a1d3e4f5a6b7c8db", SplitConfig.defaults(), ON));

        assertEquals(SelectorException.Reason.NOT_FOUND, e.reason());
        verify(store, never()).load(eq(PDF), eq("64b7f0c2a1d3e4f5a6b7c8db"));
    }
}
