/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import ai.labs.eddi.datastore.mongo.GridFsAttachmentStore;
import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.datastore.postgres.PostgresAttachmentStore;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig.PageRender;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig.TableFormat;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig.TableImage;
import ai.labs.eddi.modules.ingestion.extract.ExtractionLimits;
import ai.labs.eddi.modules.ingestion.extract.RenderFixtures;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

/**
 * Two nodes that share one database, MongoDB or PostgreSQL, and both have a
 * document's manifest in their caches: what one of them writes into it is not
 * lost when the other writes, nor passed over when the other reads.
 */
@DisplayName("one document's manifest, written by two nodes")
class DocumentManifestNodesIT extends MongoTestBase {

    static Stream<Arguments> databases() {
        Supplier<IAttachmentStore> mongo = () -> withRoom(new GridFsAttachmentStore(getDatabase()));
        Supplier<IAttachmentStore> postgres = () -> withRoom(new PostgresAttachmentStore(PostgresTestBase.createDataSourceInstance()));
        return Stream.of(Arguments.of("mongo", mongo), Arguments.of("postgres", postgres));
    }

    /** As the configuration would: without it, a store takes no byte. */
    private static IAttachmentStore withRoom(IAttachmentStore store) {
        try {
            Field max = store.getClass().getDeclaredField("maxSizeBytes");
            max.setAccessible(true);
            max.set(store, 1_000_000L);
            return store;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final String NAMED = "Drawing these pages of this PDF took longer than 30 seconds, so they are no longer rendered as images: ";

    private final RenderFixtures.Played played = new RenderFixtures.Played();
    private final DocumentSettings settings = DocumentSettings.of(Map.of(), DocumentBounds.none());
    private final String conversation = UUID.randomUUID().toString().replace("-", "").substring(0, 24);

    private DocumentStructureService node(IAttachmentStore store) {
        return new DocumentStructureService(store, played.extractor(), settings);
    }

    private void draw(DocumentStructureService node, String pdf, int page) {
        node.blocks(new AttachmentSelector(pdf, page + "-" + page, null, null), conversation, SplitConfig.defaults(),
                new EffectiveDocumentsConfig.Images(null, PageRender.ALWAYS, 20, 1568, 48, 72),
                new EffectiveDocumentsConfig.Tables(TableImage.NEVER, TableFormat.MARKDOWN, 60), ExtractionLimits.defaults());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("databases")
    void nothingIsLost(String name, Supplier<IAttachmentStore> database) throws Exception {
        IAttachmentStore store = database.get();
        String pdf = store.store(RenderFixtures.scans(9), "application/pdf", "scan.pdf", conversation, "default", null).storageRef();
        for (int page : new int[]{5, 7, 9}) {
            played.costs.put(page, Duration.ofHours(1));
        }
        DocumentStructureService a = node(store);
        DocumentStructureService b = node(store);
        a.manifest(pdf, conversation, SplitConfig.defaults());
        b.manifest(pdf, conversation, SplitConfig.defaults());

        draw(a, pdf, 5);
        draw(b, pdf, 5);
        assertEquals(List.of(List.of(5)), played.reads, "the second node knows of it");

        played.meanwhile = () -> {
            draw(a, pdf, 9);
            a.manifest(pdf, conversation, SplitConfig.defaults(), true);
        };
        draw(b, pdf, 7);

        var stored = node(store).manifest(pdf, conversation, SplitConfig.defaults());
        assertTrue(stored.warnings().contains(NAMED + "5, 7, 9."), stored.warnings().toString());
        assertTrue(stored.embeddedFilesListed());
        assertEquals(1, store.listDerived(pdf, Derivation.Kind.MANIFEST, conversation).size());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("databases")
    @DisplayName("a stored manifest that cannot be read is asked for once more, and never replaced by what one node knows")
    void notReadable(String name, Supplier<IAttachmentStore> database) throws Exception {
        IAttachmentStore store = database.get();
        String pdf = store.store(RenderFixtures.scans(9), "application/pdf", "scan.pdf", conversation, "default", null).storageRef();
        for (int page : new int[]{5, 7, 9}) {
            played.costs.put(page, Duration.ofHours(1));
        }
        DocumentStructureService a = node(store);
        IAttachmentStore shaky = spy(store);
        DocumentStructureService b = node(shaky);
        a.manifest(pdf, conversation, SplitConfig.defaults());
        b.manifest(pdf, conversation, SplitConfig.defaults());
        draw(a, pdf, 5);

        played.meanwhile = () -> failing(shaky, 1);
        draw(b, pdf, 7);
        assertEquals(List.of(NAMED + "5, 7."), named(node(store), pdf), "the second look answered");

        played.meanwhile = () -> failing(shaky, Integer.MAX_VALUE);
        draw(b, pdf, 9);
        assertEquals(List.of(NAMED + "5, 7."), named(node(store), pdf), "nothing written");
        assertEquals(List.of(NAMED + "5, 7, 9."), named(b, pdf), "this node remembers it");

        failing(shaky, 0);
        b.manifest(pdf, conversation, SplitConfig.defaults(), true);
        assertEquals(List.of(NAMED + "5, 7, 9."), named(node(store), pdf), "stored with the next finding");
    }

    private static void failing(IAttachmentStore store, int times) {
        AtomicInteger left = new AtomicInteger(times);
        try {
            doAnswer(call -> {
                if (left.getAndDecrement() > 0) {
                    throw new AttachmentStoreException("Failed to query", new IOException("connection reset"));
                }
                return call.callRealMethod();
            }).when(store).findDerived(any(), eq(Derivation.Kind.MANIFEST), any(), any());
        } catch (AttachmentStoreException e) {
            throw new IllegalStateException(e);
        }
    }

    private List<String> named(DocumentStructureService node, String pdf) {
        return node.manifest(pdf, conversation, SplitConfig.defaults()).warnings().stream().filter(RenderVerdicts::isOne).toList();
    }
}
