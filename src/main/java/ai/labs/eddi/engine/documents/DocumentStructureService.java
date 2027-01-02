/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import ai.labs.eddi.engine.attachments.AttachmentOwnerChanged;
import ai.labs.eddi.engine.attachments.AttachmentRootDeleted;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentDerivedCapException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentNotFoundException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentQuotaExceededException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentTooLargeForMemoryException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.StoredFileProblem;
import ai.labs.eddi.engine.documents.SelectorException.Reason;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.modules.ingestion.extract.ExtractionBusyException;
import ai.labs.eddi.modules.ingestion.extract.ExtractionLimits;
import ai.labs.eddi.modules.ingestion.extract.ImageLimits;
import ai.labs.eddi.modules.ingestion.extract.PdfPageRenderer;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.ingestion.extract.TableText;
import ai.labs.eddi.modules.ingestion.extract.UnreadableDocumentException;
import ai.labs.eddi.modules.ingestion.extract.document.AudioSink;
import ai.labs.eddi.modules.ingestion.extract.document.Block;
import ai.labs.eddi.modules.ingestion.extract.document.BlockOptions;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentManifest;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;
import ai.labs.eddi.modules.ingestion.extract.document.EmbeddedFileInfo;
import ai.labs.eddi.modules.ingestion.extract.document.ExtractedAudio;
import ai.labs.eddi.modules.ingestion.extract.document.ExtractedImage;
import ai.labs.eddi.modules.ingestion.extract.document.ImageBlock;
import ai.labs.eddi.modules.ingestion.extract.document.ImageSink;
import ai.labs.eddi.modules.ingestion.extract.document.RenderTime;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.ingestion.extract.document.SplitStrategy;
import ai.labs.eddi.modules.ingestion.extract.document.TableBlock;
import ai.labs.eddi.utils.LogSanitizer;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * The structure of a stored PDF, and <em>the only place a unit label becomes
 * pages</em>.
 * <p>
 * {@link #manifest} returns a document's {@link DocumentManifest} under a split
 * configuration. It is persisted as a {@link Derivation.Kind#MANIFEST} derived
 * blob of the root, keyed {@code unitId = "manifest:" + split.hash()}, written
 * through {@link IAttachmentStore#storeDerived} with the <em>requesting</em>
 * conversation — the store gives it the root's owner, so a manifest a grantee
 * caused belongs to the file's owner. Two owners with the same bytes have two
 * roots and so two manifests: nothing is shared by content.
 * <p>
 * A node-local cache keyed {@code (ownerKey, rootRef, split hash)} sits in
 * front of the store. It is never authoritative and never consulted before the
 * store has confirmed that the requesting conversation may read the file: every
 * call asks the store first. Its values hold no storage reference. An entry is
 * flushed per root on {@link AttachmentRootDeleted} and
 * {@link AttachmentOwnerChanged}, and otherwise leaves by expiry; the store
 * check before every read is what decides whether a caller may have the answer.
 * <p>
 * {@link #resolve} applies the selector rule ({@link SelectorResolver}): pages
 * are authoritative; a unit without pages becomes the pages of that unit under
 * the given split; a unit carrying another split's hash and no pages is an
 * error.
 * <p>
 * <b>Documents a background job read</b> ({@link DocumentParts}): a manifest
 * not stored yet under a split is assembled from the job's parts once they
 * cover every page, and a unit's text is taken from the job's text parts — in
 * both cases without opening the PDF, which for a large document cannot be
 * loaded at all.
 *
 * @since 6.7.0
 */
@ApplicationScoped
public class DocumentStructureService {

    private static final Logger LOGGER = Logger.getLogger(DocumentStructureService.class);

    /** The {@code unitId} prefix of a stored manifest. */
    public static final String MANIFEST_UNIT_PREFIX = "manifest:";

    /** The MIME type of a stored manifest. */
    static final String MANIFEST_MIME = "application/json";

    /** The only MIME type that has a structure today. */
    static final String PDF = "application/pdf";

    /** Version of the persisted manifest envelope. */
    static final int STORED_VERSION = 1;

    static final Duration CACHE_EXPIRY = Duration.ofMinutes(30);
    static final long CACHE_MAX_ENTRIES = 2_000;

    private static final String NOT_FOUND = "not found";

    private static final ObjectMapper JSON = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    /**
     * What is persisted: the split hash is part of the payload so that two splits
     * that cut a file identically still store different bytes — the store
     * de-duplicates by content, and a de-duplicated blob is not findable under the
     * second split's key.
     */
    record StoredManifest(int version, String split, DocumentManifest manifest) {
    }

    record Key(String ownerKey, String rootRef, String split) {
    }

    private final Instance<IAttachmentStore> storeInstance;
    private final IAttachmentStore directStore;
    private final PdfStructureExtractor extractor;
    private final DocumentSettings settings;
    private final MeterRegistry meterRegistry;
    private final Cache<Key, DocumentManifest> cache = Caffeine.newBuilder().expireAfterAccess(CACHE_EXPIRY)
            .maximumSize(CACHE_MAX_ENTRIES).build();
    /** One writer of a document's manifest at a time on this node. */
    private final Lock[] manifestLocks = Stream.generate(ReentrantLock::new).limit(64).toArray(Lock[]::new);
    /**
     * How long a writer waits for another one of this node, which may hang in the
     * store; then it goes on beside it, as a writer of another node would.
     */
    private Duration manifestLockWait = Duration.ofSeconds(5);
    private RenderTries renderTries = new RenderTries(InstantSource.system(), CACHE_MAX_ENTRIES);

    @Inject
    public DocumentStructureService(Instance<IAttachmentStore> attachmentStore, PdfStructureExtractor extractor,
            DocumentSettings settings, MeterRegistry meterRegistry) {
        this.storeInstance = attachmentStore;
        this.directStore = null;
        this.extractor = extractor;
        this.settings = settings;
        this.meterRegistry = meterRegistry;
    }

    /**
     * Direct construction, for tests and code without a CDI context.
     *
     * @param attachmentStore
     *            the store, or {@code null} — every call then fails as "not found"
     */
    public DocumentStructureService(IAttachmentStore attachmentStore, PdfStructureExtractor extractor, DocumentSettings settings) {
        this(attachmentStore, extractor, settings, new SimpleMeterRegistry());
    }

    /** Direct construction with the registry the meters go to. */
    public DocumentStructureService(IAttachmentStore attachmentStore, PdfStructureExtractor extractor, DocumentSettings settings,
            MeterRegistry meterRegistry) {
        this.storeInstance = null;
        this.directStore = attachmentStore;
        this.extractor = extractor;
        this.settings = settings != null ? settings : DocumentSettings.none();
        this.meterRegistry = meterRegistry != null ? meterRegistry : new SimpleMeterRegistry();
    }

    private IAttachmentStore store() {
        if (storeInstance != null) {
            return storeInstance.isResolvable() ? storeInstance.get() : null;
        }
        return directStore;
    }

    /**
     * The manifest of a stored PDF under {@code split}: from the cache, else the
     * stored {@code MANIFEST} blob, else extracted and stored.
     *
     * @param storageRef
     *            the PDF (a root, or a view of one: its root is described)
     * @param conversationId
     *            the conversation asking — the authorization boundary
     * @param split
     *            how to cut it; {@code null} for {@link SplitConfig#defaults()}
     * @return the manifest; its {@code rootRef} is the root's reference
     * @throws SelectorException
     *             {@link Reason#NOT_FOUND} when the conversation cannot read the
     *             file, {@link Reason#NOT_PDF}, or {@link Reason#UNREADABLE}
     */
    public DocumentManifest manifest(String storageRef, String conversationId, SplitConfig split) {
        return manifest(storageRef, conversationId, split, false, ReadTime.NO_TURN);
    }

    /**
     * {@link #manifest(String, String, SplitConfig)}, with the document's embedded
     * files listed first when {@code listEmbeddedFiles} is set and they have not
     * been: what an agent that takes audio needs to estimate a unit, and what no
     * other agent pays for.
     */
    public DocumentManifest manifest(String storageRef, String conversationId, SplitConfig split, boolean listEmbeddedFiles) {
        return manifest(storageRef, conversationId, split, listEmbeddedFiles, ReadTime.NO_TURN);
    }

    /**
     * {@link #manifest(String, String, SplitConfig, boolean)} for a turn, whose
     * remaining time a pass over the file may use ({@link #passLimits}).
     */
    public DocumentManifest manifest(String storageRef, String conversationId, SplitConfig split, boolean listEmbeddedFiles, ReadTime time) {
        SplitConfig config = split != null ? split : SplitConfig.defaults();
        IAttachmentStore store = requireStore();
        String root = rootOf(store, storageRef, conversationId);
        DocumentManifest manifest = manifestOfRoot(store, root, conversationId, config, time);
        if (listEmbeddedFiles && !manifest.embeddedFilesListed()) {
            byte[] bytes = load(store, root, conversationId, "embedded files");
            manifest = listEmbeddedFiles(store, root, conversationId, config, manifest, bytes, time);
        }
        return manifest;
    }

    /**
     * The manifest of a stored PDF under {@code split} when it can be had without
     * opening the file: from the cache, a stored {@code MANIFEST}, or assembled
     * from a background job's parts. Empty otherwise — the file itself is never
     * loaded, so this is safe for a document too large to load (WP-4.4a).
     *
     * @throws SelectorException
     *             {@link Reason#NOT_FOUND} when the conversation cannot read the
     *             file
     */
    public Optional<DocumentManifest> availableManifest(String storageRef, String conversationId, SplitConfig split) {
        SplitConfig config = split != null ? split : SplitConfig.defaults();
        IAttachmentStore store = requireStore();
        String root = rootOf(store, storageRef, conversationId);
        return Optional.ofNullable(manifestOfRoot(store, root, conversationId, config, null));
    }

    /**
     * The outline a background job stored for a stored PDF (stage 0), read as
     * {@code conversationId}: page count and top-level sections. Empty when there
     * is none. Never opens the file.
     *
     * @throws SelectorException
     *             {@link Reason#NOT_FOUND} when the conversation cannot read the
     *             file
     */
    public Optional<PdfStructureExtractor.OutlinePart> availableOutline(String storageRef, String conversationId) {
        IAttachmentStore store = requireStore();
        String root = rootOf(store, storageRef, conversationId);
        return DocumentParts.outline(store, root, conversationId);
    }

    /**
     * {@link #resolve(String, String, String, String, String, SplitConfig)} without
     * a carried split hash.
     */
    public AttachmentSelector resolve(String storageRef, String conversationId, String unitOrNull, String pagesOrNull,
                                      SplitConfig split) {
        return resolve(storageRef, conversationId, unitOrNull, pagesOrNull, null, split);
    }

    /**
     * The ONLY place a unit label becomes pages. Returns a selector with pages, and
     * — when a unit was resolved — unit and split set; pages that were given are
     * kept and never re-derived from the unit.
     *
     * @param storageRef
     *            the stored PDF; a part is always of a root
     * @param conversationId
     *            the conversation asking — the authorization boundary
     * @param unitOrNull
     *            a unit label such as {@code u3}
     * @param pagesOrNull
     *            a page range {@code "<from>-<to>"}
     * @param carriedSplitOrNull
     *            the split hash that came with the unit, if any
     * @param split
     *            the receiving split; {@code null} for
     *            {@link SplitConfig#defaults()}
     * @throws SelectorException
     *             with a model-safe message
     */
    public AttachmentSelector resolve(String storageRef, String conversationId, String unitOrNull, String pagesOrNull,
                                      String carriedSplitOrNull, SplitConfig split) {
        return resolve(storageRef, conversationId, unitOrNull, pagesOrNull, carriedSplitOrNull, split, ReadTime.NO_TURN);
    }

    /**
     * {@link #resolve(String, String, String, String, String, SplitConfig)} for a
     * turn, whose remaining time a pass over the file may use.
     */
    public AttachmentSelector resolve(String storageRef, String conversationId, String unitOrNull, String pagesOrNull,
                                      String carriedSplitOrNull, SplitConfig split, ReadTime time) {
        boolean noPart = isBlank(unitOrNull) && isBlank(pagesOrNull);
        if (noPart) {
            return AttachmentSelector.wholeFile(storageRef);
        }
        SplitConfig config = split != null ? split : SplitConfig.defaults();
        IAttachmentStore store = requireStore();
        String root = rootOf(store, storageRef, conversationId);
        if (isView(store, storageRef, conversationId)) {
            throw new SelectorException(Reason.NOT_PDF, "only a stored PDF can be sent in parts, not a view of one");
        }
        requirePdf(store, root, conversationId);
        SelectorResolver.DocumentFacts facts = new SelectorResolver.DocumentFacts() {
            @Override
            public int pageCount() {
                Integer known = null;
                try {
                    known = store.pageCount(root, conversationId);
                } catch (AttachmentStoreException | RuntimeException e) {
                    throw unread(e);
                }
                return known != null && known > 0 ? known : manifestOfRoot(store, root, conversationId, config, time).pageCount();
            }

            @Override
            public DocumentManifest manifest() {
                return manifestOfRoot(store, root, conversationId, config, time);
            }
        };
        return SelectorResolver.resolve(root, unitOrNull, pagesOrNull, carriedSplitOrNull, config.hash(), facts);
    }

    /**
     * The resolver the conversation applies to a {@code storageRef} attachment that
     * names a part ({@code pages}, {@code unit}, {@code split} fields of
     * {@code attachment_N}) when a turn arrives: with {@code split} as the
     * receiving split.
     */
    public AttachmentContextExtractor.PartResolver partResolver(SplitConfig split) {
        return partResolver(split, ReadTime.NO_TURN);
    }

    /** {@link #partResolver(SplitConfig)} for a turn that has {@code time}. */
    public AttachmentContextExtractor.PartResolver partResolver(SplitConfig split, ReadTime time) {
        return (storageRef, conversationId, unit, pages, carriedSplit) -> resolve(storageRef, conversationId, unit, pages,
                carriedSplit, split, time);
    }

    // --- WP-2b.2b: a part's blocks and its IMAGE blobs ---

    /** Meter: images taken from documents and stored, by {@code origin}. */
    public static final String METER_IMAGES_EXTRACTED = "eddi.document.images.extracted";

    /**
     * Meter: time taken to work out a document's structure (its manifest), by the
     * split {@code strategy} that cut it.
     */
    public static final String METER_STRUCTURE_DURATION = "eddi.document.structure.duration";

    /** Meter: document content refused or left out, by {@code reason}. */
    public static final String METER_REFUSED = "eddi.document.refused";

    /** Longest edge an agent may ask images to keep; a larger value is clamped. */
    public static final int MAX_EDGE_PX_CEILING = 4096;

    /**
     * The {@code unitId} prefix of a stored image:
     * {@code image:<imageId>:<maxEdgePx>}.
     */
    public static final String IMAGE_UNIT_PREFIX = "image:";

    /**
     * Part of a stored PDF as blocks in reading order: its text, and — when
     * {@code images.mode} is set — its embedded images, each stored once as a
     * derived {@link Derivation.Kind#IMAGE} blob of the file and found again by
     * {@code (imageId, maxEdgePx)} on a later call.
     *
     * <p>
     * The first call with images on also counts the document's images
     * ({@link PdfStructureExtractor#imageCensus}): the repeated ones (logos) are
     * kept in the manifest and left out of every unit, and each unit's
     * {@code imageCount} is filled. Calls without images never pay for that.
     *
     * <p>
     * An image that cannot be stored — the file's per-source cap, the owner's
     * quota, {@code eddi.documents.images.max-per-document} — becomes a placeholder
     * block, and the reason is in {@link UnitBlocks#errors()} for the caller's
     * {@code attachments:errors}.
     *
     * @param selector
     *            the file and the part: its pages, else its unit under
     *            {@code split}, else the whole file (at most
     *            {@link ExtractionLimits#maxParts()} pages are read)
     * @param conversationId
     *            the conversation asking — the authorization boundary
     * @param split
     *            the receiving split; {@code null} for
     *            {@link SplitConfig#defaults()}
     * @param images
     *            the agent's effective {@code images} block; {@code null}, or a
     *            {@code null} mode, takes no image
     * @throws SelectorException
     *             as {@link #resolve} does, and {@link Reason#UNREADABLE}
     */
    public UnitBlocks blocks(AttachmentSelector selector, String conversationId, SplitConfig split,
                             EffectiveDocumentsConfig.Images images) {
        return blocks(selector, conversationId, split, images, ExtractionLimits.defaults());
    }

    /**
     * {@link #blocks(AttachmentSelector, String, SplitConfig, EffectiveDocumentsConfig.Images)}
     * under the given reading bounds: a caller that puts the blocks into a prompt
     * reads no more characters than it would send as text.
     *
     * @param limits
     *            what reading the part may cost; {@code null} for
     *            {@link ExtractionLimits#defaults()}
     */
    public UnitBlocks blocks(AttachmentSelector selector, String conversationId, SplitConfig split,
                             EffectiveDocumentsConfig.Images images, ExtractionLimits limits) {
        return blocks(selector, conversationId, split, images, (EffectiveDocumentsConfig.Audio) null, (EffectiveDocumentsConfig.Tables) null, limits);
    }

    /**
     * {@link #blocks(AttachmentSelector, String, SplitConfig, EffectiveDocumentsConfig.Images, ExtractionLimits)}
     * with the part's embedded audio files too, when {@code audio.extract} is set:
     * each stored once as a derived {@link Derivation.Kind#AUDIO} blob of the file,
     * keyed {@code audio:<audioId>}, and at most {@code audio.maxFiles} per
     * document. The first such call lists the document's embedded files into its
     * manifest and fills each unit's {@code audioCount}; a call without audio never
     * enumerates an embedded file. Only files whose bytes are audio are ever
     * stored: an executable, archive, nested PDF or any other file is listed in the
     * manifest and nothing more.
     *
     * @param audio
     *            the agent's effective {@code audio} block; {@code null}, or
     *            {@code extract} false, takes no audio
     */
    public UnitBlocks blocks(AttachmentSelector selector, String conversationId, SplitConfig split,
                             EffectiveDocumentsConfig.Images images, EffectiveDocumentsConfig.Audio audio, ExtractionLimits limits) {
        return blocks(selector, conversationId, split, images, audio, null, limits);
    }

    /**
     * {@link #blocks(AttachmentSelector, String, SplitConfig, EffectiveDocumentsConfig.Images, ExtractionLimits)},
     * also rendering what {@code images.pageRender} and {@code tables.image} ask
     * for ({@link PdfStructureExtractor}): scanned pages, vector figures, every
     * page, ruled table regions. Each rendering is stored once as a derived
     * {@code IMAGE} blob, keyed {@code image:<imageId>@<dpi>:<maxEdgePx>}, and
     * found again rather than rendered again.
     *
     * <ul>
     * <li>Nothing is rendered when this server cannot render
     * ({@link PdfPageRenderer#availability()}): the settings count as
     * {@code NEVER}.</li>
     * <li>At most {@code eddi.documents.render.max-pages-per-window} renderings per
     * call and {@code eddi.documents.render.max-pages-per-document} stored per
     * document; past either, placeholders.</li>
     * <li>The resolution is the agent's {@code renderDpi}, at most
     * {@code eddi.documents.render.max-dpi}.</li>
     * <li>A page that had nearly the whole of
     * {@code eddi.documents.render.deadline-seconds} to itself and was not finished
     * is not drawn again under this split: a warning in the document's manifest
     * names it, and later calls get a placeholder for it. The other pages are still
     * drawn, those never tried first. One that had less time is only left alone for
     * a while, on this node ({@link RenderTries}).</li>
     * <li>Once four pages are named and nothing of the document was ever drawn,
     * calls for several pages draw nothing; once more than {@value #MAX_SLOW_PAGES}
     * are named, or when opening the document alone took the whole time, nothing of
     * it is drawn any more. A rendering stored before is always shown.</li>
     * </ul>
     *
     * @param tables
     *            the agent's effective {@code tables} block; {@code null} renders
     *            no table region and detects no table. With a {@code format} (and
     *            {@code eddi.documents.tables.enabled}), tables are detected
     *            ({@link #tableOptions}) and each longer than {@code maxInlineRows}
     *            is stored once as a derived CSV ({@link UnitBlocks#tableRefs()})
     */
    public UnitBlocks blocks(AttachmentSelector selector, String conversationId, SplitConfig split,
                             EffectiveDocumentsConfig.Images images, EffectiveDocumentsConfig.Tables tables, ExtractionLimits limits) {
        return blocks(selector, conversationId, split, images, null, tables, limits);
    }

    /**
     * Reads a part with everything {@code audio}, {@code images} and {@code tables}
     * ask for; each of the narrower overloads above passes {@code null} for the
     * rest.
     */
    public UnitBlocks blocks(AttachmentSelector selector, String conversationId, SplitConfig split,
                             EffectiveDocumentsConfig.Images images, EffectiveDocumentsConfig.Audio audio,
                             EffectiveDocumentsConfig.Tables tables, ExtractionLimits limits) {
        return blocks(selector, conversationId, split, images, audio, tables, limits, ReadTime.NO_TURN);
    }

    /**
     * {@link #blocks(AttachmentSelector, String, SplitConfig, EffectiveDocumentsConfig.Images, EffectiveDocumentsConfig.Audio, EffectiveDocumentsConfig.Tables, ExtractionLimits)}
     * for a turn.
     *
     * @param time
     *            what the running turn leaves. Drawing the part's pages, the wait
     *            for a render thread included, ends with
     *            {@link ReadTime#rendersUntil}, and takes at most
     *            {@code eddi.documents.render.deadline-seconds}. A page that did
     *            not fit in less than that limit is left out of this read only: it
     *            says nothing about the page. Reading the file takes what
     *            {@link #passLimits} allows
     */
    public UnitBlocks blocks(AttachmentSelector selector, String conversationId, SplitConfig split,
                             EffectiveDocumentsConfig.Images images, EffectiveDocumentsConfig.Audio audio,
                             EffectiveDocumentsConfig.Tables tables, ExtractionLimits limits, ReadTime time) {
        if (selector == null) {
            throw new SelectorException(Reason.NOT_FOUND, NOT_FOUND);
        }
        SplitConfig config = split != null ? split : SplitConfig.defaults();
        IAttachmentStore store = requireStore();
        String root = rootOf(store, selector.storageRef(), conversationId);
        if (isView(store, selector.storageRef(), conversationId)) {
            throw new SelectorException(Reason.NOT_PDF, "only a stored PDF can be read in parts, not a view of one");
        }
        requirePdf(store, root, conversationId);
        DocumentManifest manifest = manifestOfRoot(store, root, conversationId, config, time);
        DocumentUnit unit = unitFor(selector, root, conversationId, config, manifest, time);
        boolean withImages = images != null && images.mode() != null;
        // Stored text parts hold text and notes only: a read that takes audio goes to
        // the file, and so does one that detects tables: a stored part holds no table
        // structure, so answering from it would say a table is not there.
        boolean audioRead = audio != null && audio.extract();
        boolean tableRead = tableOptions(tables) != null;
        AttachmentStoreException partsUnread = null;
        if (!withImages && !audioRead && !tableRead) {
            try {
                Optional<UnitBlocks> fromParts = blocksFromParts(store, root, conversationId, unit, manifest.pageCount(),
                        limits != null ? limits : ExtractionLimits.defaults());
                if (fromParts.isPresent()) {
                    return fromParts.get();
                }
            } catch (AttachmentStoreException e) {
                partsUnread = e;
            }
        }
        byte[] bytes;
        try {
            bytes = load(store, root, conversationId, "pages");
        } catch (SelectorException e) {
            // Its stored text is all there is of a file too large to load: that this text
            // cannot be read is the reason, not the size.
            throw partsUnread != null && e.getCause() instanceof AttachmentTooLargeForMemoryException ? unread(partsUnread) : e;
        }
        if (withImages && !manifest.imagesCounted()) {
            manifest = countImages(store, root, conversationId, config, manifest, bytes, time);
        }
        boolean withAudio = audio != null && audio.extract();
        if (withAudio && !manifest.embeddedFilesListed()) {
            manifest = listEmbeddedFiles(store, root, conversationId, config, manifest, bytes, time);
        }
        BlockOptions.Pages pages = renderPages(images);
        boolean tableRegions = tables != null && tables.image() != null && tables.image() != EffectiveDocumentsConfig.TableImage.NEVER;
        boolean withRenders = (pages != BlockOptions.Pages.NONE || tableRegions) && renderAvailability.get().available();
        if (withRenders) {
            // Another node may have given pages up since this one read the manifest.
            manifest = current(merged(manifest, loadStored(store, root, conversationId, config).manifest()));
        }
        String name = withImages || withAudio || withRenders ? fileName(store, root, conversationId) : null;
        StoringSink sink = withImages || withRenders ? new StoringSink(store, root, conversationId, name, images) : null;
        BlockOptions.Images embedded = withImages
                ? new BlockOptions.Images(sink.maxPerUnit, sink.maxEdgePx, Math.max(0, images.minEdgePx()), settings.imagesMaxPixels(),
                        Set.copyOf(manifest.repeatedImages() != null ? manifest.repeatedImages() : List.of()), sink)
                : null;
        BlockOptions.Renders renders = withRenders
                ? renders(pages, tableRegions, images, manifest, sink, time,
                        unit.firstPage() == unit.lastPage())
                : null;
        BlockOptions.Tables tableOptions = tableOptions(tables);
        BlockOptions options = BlockOptions.of(embedded, renders, tableOptions);
        AudioStoringSink audioSink = withAudio ? new AudioStoringSink(store, root, conversationId, name, audio) : null;
        if (audioSink != null) {
            options = options.withAudio(new BlockOptions.Audio(settings.embeddedFilesMaxEnumerated(), Math.max(0, audio.maxDurationSeconds()),
                    audioSink));
        }
        List<Block> blocks;
        try {
            blocks = extractor.blocks(bytes, unit, options, passLimits(limits, time));
        } catch (ExtractionBusyException e) {
            throw new SelectorException(Reason.UNREADABLE, BUSY, e);
        } catch (UnreadableDocumentException e) {
            // The extractor's messages describe the file, never quote it.
            throw new SelectorException(Reason.UNREADABLE, e.getMessage(), e);
        }
        if (sink != null && sink.timedOut) {
            warn(store, root, conversationId, config, manifest, RenderVerdicts.disabled(sink.time.limit()));
        } else if (sink != null && sink.slowPage != null) {
            warn(store, root, conversationId, config, manifest, RenderVerdicts.slowPage(sink.slowPage, sink.time.limit()));
        }
        List<String> errors = new ArrayList<>();
        if (sink != null) {
            errors.addAll(sink.errors);
        }
        if (audioSink != null) {
            errors.addAll(audioSink.errors);
        }
        Map<String, String> tableRefs = tableOptions == null
                ? Map.of()
                : storeLongTables(store, root, conversationId, blocks, tables != null && tables.maxInlineRows() > 0 ? tables.maxInlineRows() : 60,
                        errors);
        return new UnitBlocks(blocks, sink != null ? sink.refs : Map.of(), audioSink != null ? audioSink.refs : Map.of(), errors,
                tableRefs);
    }

    /** Says nothing about the file, so it is never kept with it. */
    private static final String BUSY = "Too many files are being read right now. Try again in a moment.";

    // --- WP-8.3: structural tables and their files ---

    /**
     * The {@code unitId} prefix of a stored table:
     * {@code table:<tableId>:<FORMAT>@<lastPage>.<rows>}.
     */
    public static final String TABLE_UNIT_PREFIX = "table:";

    /** The file-name prefix of a stored table. */
    static final String TABLE_FILE_PREFIX = "table-";

    /** Characters one table file holds at most; the rest is cut, with a note. */
    public static final int MAX_TABLE_FILE_CHARS = 4_000_000;

    /**
     * The extractor's table setting for an agent's effective {@code tables}: null
     * (no detection) when the operator turned tables off
     * ({@code eddi.documents.tables.enabled}), when the caller passes no
     * {@code tables} block, or when it has no format.
     */
    BlockOptions.Tables tableOptions(EffectiveDocumentsConfig.Tables tables) {
        if (tables == null || tables.format() == null || !settings.tablesEnabled()) {
            return null;
        }
        return BlockOptions.Tables.defaults((float) settings.tablesMinConfidence(),
                tables.image() == EffectiveDocumentsConfig.TableImage.LOW_CONFIDENCE);
    }

    /**
     * Stores every table longer than {@code maxInlineRows} as a derived CSV, once;
     * a table that cannot be stored adds an error and stays inline only.
     */
    private Map<String, String> storeLongTables(IAttachmentStore store, String root, String conversationId, List<Block> blocks,
                                                int maxInlineRows, List<String> errors) {
        Map<String, String> refs = new LinkedHashMap<>();
        String fileName = null;
        for (Block block : blocks) {
            if (block instanceof TableBlock table && table.rows().size() > maxInlineRows) {
                if (fileName == null) {
                    fileName = fileName(store, root, conversationId);
                }
                StoredTable stored = storeTable(store, root, conversationId, fileName, table, TableText.Format.CSV);
                if (stored.storageRef() != null) {
                    refs.put(table.tableId(), stored.storageRef());
                } else {
                    errors.add("Table " + table.tableId() + " of '" + fileName + "' was not stored as a file: " + stored.refusal() + ".");
                }
            }
        }
        return refs;
    }

    /**
     * A table stored as a file, or why not.
     *
     * @param storageRef
     *            the derived {@code TABLE} blob, or null when refused
     * @param refusal
     *            why it was not stored, model-safe; null when stored
     * @param truncated
     *            whether the file holds only the first part of the table
     */
    public record StoredTable(String storageRef, String fileName, String mimeType, long sizeBytes, boolean truncated, String refusal) {
        static StoredTable refused(String why) {
            return new StoredTable(null, null, null, 0, false, why);
        }
    }

    /**
     * Stores {@code table} of the stored PDF {@code storageRef} as a derived
     * {@link Derivation.Kind#TABLE} file in {@code format}, keyed
     * {@code table:<tableId>:<FORMAT>@<lastPage>.<rows>}: found again rather than
     * stored twice, counted against the file's per-source caps and charged to its
     * owner, like an extracted image.
     *
     * @throws SelectorException
     *             {@link Reason#NOT_FOUND} when the conversation cannot read the
     *             file
     */
    public StoredTable storeTable(String storageRef, String conversationId, TableBlock table, TableText.Format format) {
        IAttachmentStore store = requireStore();
        String root = rootOf(store, storageRef, conversationId);
        return storeTable(store, root, conversationId, fileName(store, root, conversationId), table, format);
    }

    private StoredTable storeTable(IAttachmentStore store, String root, String conversationId, String documentName, TableBlock table,
                                   TableText.Format format) {
        TableText.Format chosen = format != null ? format : TableText.Format.CSV;
        // The id alone does not identify the file: a read of one page and a read of
        // the pages a table continues over give the same id and different rows, so the
        // key carries the table's last page and row count too.
        String key = TABLE_UNIT_PREFIX + table.tableId() + ":" + chosen.name() + "@" + table.lastPage() + "." + table.rows().size();
        String name = TABLE_FILE_PREFIX + table.tableId() + chosen.extension();
        try {
            Optional<IAttachmentStore.Attachment> existing = store.findDerived(root, Derivation.Kind.TABLE, key, conversationId);
            if (existing.isPresent()) {
                IAttachmentStore.Attachment found = existing.get();
                // Whether the stored file was cut at the cap is read again from the table,
                // so a second export or a delegation keeps the warning.
                boolean cut = TableText.write(table, chosen, Integer.MAX_VALUE, MAX_TABLE_FILE_CHARS).length() >= MAX_TABLE_FILE_CHARS;
                return new StoredTable(found.storageRef(), name, chosen.mimeType(), found.sizeBytes(), cut, null);
            }
        } catch (AttachmentStoreException | RuntimeException e) {
            // not found again: stored again, and the store de-duplicates the bytes
        }
        String text = TableText.write(table, chosen, Integer.MAX_VALUE, MAX_TABLE_FILE_CHARS);
        boolean truncated = text.length() >= MAX_TABLE_FILE_CHARS;
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        try {
            IAttachmentStore.Attachment kept = store.storeDerived(bytes, chosen.mimeType(), name,
                    Derivation.of(root, Derivation.Kind.TABLE, key).withPage(table.firstPage()), conversationId);
            return new StoredTable(kept.storageRef(), name, chosen.mimeType(), bytes.length, truncated, null);
        } catch (AttachmentDerivedCapException e) {
            meterRegistry.counter(METER_REFUSED, "reason", "TABLE_DERIVED_CAP").increment();
            return StoredTable.refused("the file has reached its limit of stored views (" + e.getCap() + ")");
        } catch (AttachmentQuotaExceededException e) {
            meterRegistry.counter(METER_REFUSED, "reason", "TABLE_QUOTA").increment();
            return StoredTable.refused("the storage quota of the file's owner is full");
        } catch (AttachmentStoreException | RuntimeException e) {
            LOGGER.debugf("A table of '%s' could not be stored: %s", LogSanitizer.sanitize(documentName), e.getClass().getSimpleName());
            meterRegistry.counter(METER_REFUSED, "reason", "TABLE_NOT_STORED").increment();
            return StoredTable.refused("it could not be stored");
        }
    }

    // --- WP-2b.4: page and region rendering ---

    /** Whether this server can render pages; replaceable in tests. */
    private Supplier<PdfPageRenderer.Availability> renderAvailability = PdfPageRenderer::availability;

    /** Replaceable in tests: what is remembered by the test's clock. */
    void renderTries(RenderTries tries) {
        this.renderTries = tries;
    }

    void manifestLockWait(Duration wait) {
        this.manifestLockWait = wait;
    }

    void renderAvailability(Supplier<PdfPageRenderer.Availability> availability) {
        this.renderAvailability = availability;
    }

    /** Why a page is not rendered that did not fit into the operator's limit. */
    static final String PAGE_TOO_SLOW = "drawing this page took too long before, so it is not rendered";

    /** Why a read of several pages draws none when only such pages were found. */
    static final String ONLY_SLOW_PAGES = "every page of this document that was tried took too long to draw; ask for a single page to have it "
            + "tried";

    /** Why a page is not rendered once rendering is disabled for the document. */
    static final String RENDER_DISABLED = "rendering this document took too long before, so its pages are not rendered";

    /**
     * Why a page is not rendered once the document's renderings reach their cap.
     */
    static final String RENDER_DOCUMENT_CAP = "this document's limit of %d rendered pages and regions was reached";

    /** The file-name prefix of a stored rendering. */
    static final String RENDER_FILE_PREFIX = "render-";

    /**
     * The extractor's render setting for an effective {@code images.pageRender}.
     */
    static BlockOptions.Pages renderPages(EffectiveDocumentsConfig.Images images) {
        if (images == null || images.pageRender() == null) {
            return BlockOptions.Pages.NONE;
        }
        return switch (images.pageRender()) {
            case NEVER -> BlockOptions.Pages.NONE;
            case SCANNED -> BlockOptions.Pages.SCANNED;
            case VECTOR -> BlockOptions.Pages.VECTOR;
            case ALWAYS -> BlockOptions.Pages.ALWAYS;
        };
    }

    private BlockOptions.Renders renders(BlockOptions.Pages pages, boolean tableRegions, EffectiveDocumentsConfig.Images images,
                                         DocumentManifest manifest, StoringSink sink, ReadTime turn, boolean singlePage) {
        int maxDpi = settings.renderMaxDpi();
        int asked = images != null && images.renderDpi() > 0 ? images.renderDpi() : DEFAULT_RENDER_DPI;
        int dpi = Math.min(asked, maxDpi);
        // Whatever is said here, a rendering stored before is still shown.
        String limitReached = null;
        String maxReached = null;
        int maxRenders = Math.min(settings.renderMaxPagesPerWindow(), sink.maxPerUnit);
        int storedRenders = sink.storedRenders();
        RenderVerdicts verdicts = RenderVerdicts.of(manifest.warnings());
        if (verdicts.disabledUnder() != RenderVerdicts.NONE) {
            limitReached = RENDER_DISABLED;
        } else {
            int perDocument = settings.renderMaxPagesPerDocument();
            int left = perDocument - storedRenders;
            // Renderings are images: the document's image cap and the part's maxPerUnit
            // hold for them too, decided before anything is rendered, not after.
            int imagesLeft = sink.maxPerDocument - sink.storedImages();
            String documentCap = left <= imagesLeft
                    ? RENDER_DOCUMENT_CAP.formatted(perDocument)
                    : "this document's limit of " + sink.maxPerDocument + " images was reached";
            if (Math.min(left, imagesLeft) <= 0) {
                limitReached = documentCap;
            } else if (Math.min(left, imagesLeft) <= maxRenders) {
                maxReached = documentCap; // asking again brings no more, unlike after the read's own limit
            }
            maxRenders = Math.max(0, Math.min(maxRenders, Math.min(left, imagesLeft)));
        }
        RenderTime time = new RenderTime(settings.renderDeadline(), turn.forRenders(), turn.rendersUntil());
        if (limitReached == null && time.noTimeLeft()) {
            limitReached = PdfStructureExtractor.RENDER_NO_TIME;
        }
        sink.time = time;
        sink.slowPages.addAll(verdicts.pages().keySet());
        sink.singlePage = singlePage;
        sink.pageCount = manifest.pageCount();
        // Known on every node, unlike what RenderTries has: none of its pages could be
        // drawn so far
        sink.onlySlowPages = storedRenders == 0 && sink.slowPages.size() >= RenderTries.MAX_CUT_IN_A_ROW;
        return new BlockOptions.Renders(pages, tableRegions, dpi, sink.maxEdgePx, settings.imagesMaxPixels(), maxRenders, time, maxReached,
                limitReached, sink);
    }

    /** The built-in {@code images.renderDpi}. */
    static final int DEFAULT_RENDER_DPI = 110;

    /**
     * Adds a warning about renderings to the document's manifest under this split,
     * which every later call reads, on every node: a page that did not fit into the
     * operator's whole limit, or that the document is not rendered any more.
     */
    private void warn(IAttachmentStore store, String root, String conversationId, SplitConfig config, DocumentManifest manifest,
                      String warning) {
        List<String> warnings = new ArrayList<>(manifest.warnings());
        warnings.add(warning);
        keep(store, root, conversationId, config, new DocumentManifest(root, manifest.sha256(), manifest.pageCount(), manifest.splitUsed(),
                manifest.units(), manifest.embeddedFiles(), warnings, manifest.repeatedImages(), manifest.embeddedFilesListed()));
        LOGGER.infof("Rendering timed out for a stored PDF in conversation '%s': %s", LogSanitizer.sanitize(conversationId), warning);
    }

    /**
     * Two versions of one document's manifest under one split, as one: nothing
     * either of them found out is lost. {@code mine} decides the units; what the
     * other counted in them, or listed, is taken over when it cut the document
     * alike and got further, with what it warned of it: a count that could not be
     * made does not replace one that was. What both say of drawings that took too
     * long is joined ({@link RenderVerdicts}).
     *
     * @param other
     *            may be null
     */
    static DocumentManifest merged(DocumentManifest mine, DocumentManifest other) {
        if (other == null || other.equals(withRoot(mine, other.rootRef()))) {
            return mine;
        }
        boolean alike = mine.pageCount() == other.pageCount() && mine.units().size() == other.units().size();
        for (int i = 0; alike && i < mine.units().size(); i++) {
            DocumentUnit a = mine.units().get(i);
            DocumentUnit b = other.units().get(i);
            alike = Objects.equals(a.id(), b.id()) && a.firstPage() == b.firstPage() && a.lastPage() == b.lastPage();
        }
        boolean images = alike && imagesDone(other) > imagesDone(mine);
        boolean files = alike && filesDone(other) > filesDone(mine);
        List<DocumentUnit> units = new ArrayList<>(mine.units().size());
        for (int i = 0; i < mine.units().size(); i++) {
            DocumentUnit u = mine.units().get(i);
            units.add(!images && !files
                    ? u
                    : new DocumentUnit(u.id(), u.title(), u.level(), u.parentId(), u.firstPage(), u.lastPage(), u.estimatedTokens(),
                            images ? other.units().get(i).imageCount() : u.imageCount(), u.tableCount(),
                            files ? other.units().get(i).audioCount() : u.audioCount()));
        }
        Set<String> warnings = new LinkedHashSet<>();
        for (String warning : mine.warnings()) {
            if (!(images && OF_IMAGES.contains(warning)) && !(files && OF_FILES.contains(warning)) && !RenderVerdicts.isOne(warning)) {
                warnings.add(warning);
            }
        }
        for (String warning : alike ? other.warnings() : List.<String>of()) {
            if ((images || !OF_IMAGES.contains(warning)) && (files || !OF_FILES.contains(warning)) && !RenderVerdicts.isOne(warning)) {
                warnings.add(warning);
            }
        }
        warnings.addAll(RenderVerdicts.of(Stream.concat(mine.warnings().stream(), other.warnings().stream()).toList()).warnings());
        return new DocumentManifest(mine.rootRef(), mine.sha256(), mine.pageCount(), mine.splitUsed(), units,
                files ? other.embeddedFiles() : mine.embeddedFiles(), List.copyOf(warnings),
                images ? other.repeatedImages() : mine.repeatedImages(), mine.embeddedFilesListed() || files);
    }

    /** How far the images were counted: 0 not at all, 3 all of them. */
    private static int imagesDone(DocumentManifest manifest) {
        return !manifest.imagesCounted() ? 0 : done(manifest, WARNING_IMAGES_NOT_COUNTED, WARNING_IMAGES_PARTLY_COUNTED);
    }

    /** How far the embedded files were listed: 0 not at all, 3 all of them. */
    private static int filesDone(DocumentManifest manifest) {
        return !manifest.embeddedFilesListed() ? 0 : done(manifest, WARNING_FILES_NOT_LISTED, WARNING_FILES_PARTLY_LISTED);
    }

    private static int done(DocumentManifest manifest, String failed, String partly) {
        return manifest.warnings().contains(failed) ? 1 : manifest.warnings().contains(partly) ? 2 : 3;
    }

    /**
     * The manifest without what was judged under a clearly shorter limit than the
     * operator gives a drawing now. It stays stored, and holds again when the limit
     * is lowered.
     */
    private DocumentManifest current(DocumentManifest manifest) {
        RenderVerdicts all = RenderVerdicts.of(manifest.warnings());
        RenderVerdicts valid = all.under(settings.renderDeadline());
        if (valid.equals(all)) {
            return manifest;
        }
        List<String> warnings = new ArrayList<>(manifest.warnings());
        warnings.removeIf(RenderVerdicts::isOne);
        warnings.addAll(valid.warnings());
        return new DocumentManifest(manifest.rootRef(), manifest.sha256(), manifest.pageCount(), manifest.splitUsed(), manifest.units(),
                manifest.embeddedFiles(), warnings, manifest.repeatedImages(), manifest.embeddedFilesListed());
    }

    /**
     * A unit's text from the text parts a background job stored, when they cover
     * the pages to read; empty otherwise. Never opens the PDF.
     *
     * @throws AttachmentStoreException
     *             when a stored part cannot be read
     */
    private static Optional<UnitBlocks> blocksFromParts(IAttachmentStore store, String root, String conversationId, DocumentUnit unit,
                                                        int pageCount, ExtractionLimits limits)
            throws AttachmentStoreException {
        int last = (int) Math.min(unit.lastPage(), (long) unit.firstPage() + limits.maxParts() - 1);
        Optional<List<Block>> text = DocumentParts.text(store, root, conversationId, unit.firstPage(), last);
        if (text.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(new UnitBlocks(PdfStructureExtractor.blocksFromText(unit, text.get(), pageCount, limits), Map.of(), List.of()));
        } catch (UnreadableDocumentException e) {
            throw new SelectorException(Reason.UNREADABLE, e.getMessage(), e);
        }
    }

    /**
     * The unit to read: the manifest's unit with exactly the selector's pages (the
     * named unit first), else pages without a title, so no mid-page note is written
     * for them.
     */
    private DocumentUnit unitFor(AttachmentSelector selector, String root, String conversationId, SplitConfig config,
                                 DocumentManifest manifest, ReadTime time) {
        int first;
        int last;
        if (selector.isWholeFile()) {
            first = 1;
            last = manifest.pageCount();
        } else {
            AttachmentSelector resolved = resolve(root, conversationId, selector.unit(), selector.pages(), selector.split(), config,
                    time);
            SelectorResolver.PageRange range = SelectorResolver.parsePages(resolved.pages());
            first = range.from();
            last = range.to();
        }
        DocumentUnit match = null;
        for (DocumentUnit candidate : manifest.units()) {
            if (candidate.firstPage() == first && candidate.lastPage() == last
                    && (match == null || candidate.id().equals(selector.unit()))) {
                match = candidate;
            }
        }
        return match != null ? match : new DocumentUnit(null, null, 1, null, first, last, 0, 0, 0, 0);
    }

    /**
     * Counts the document's images once and keeps the result in its manifest:
     * repeated images, and each unit's {@code imageCount}. A document whose images
     * cannot be counted is recorded as counted with nothing repeated and counts of
     * 0, with a warning — so a file that defeats the count costs that pass once,
     * not on every read — and is read without the repeated-image filter.
     */
    private DocumentManifest countImages(IAttachmentStore store, String root, String conversationId, SplitConfig config,
                                         DocumentManifest manifest, byte[] bytes, ReadTime time) {
        PdfStructureExtractor.ImageCensus census;
        String warning = null;
        try {
            census = extractor.imageCensus(bytes, passLimits(null, time));
            warning = census.truncated() ? WARNING_IMAGES_PARTLY_COUNTED : null;
        } catch (ExtractionBusyException e) {
            // Nothing was learnt about the file: the next read asks again.
            return manifest;
        } catch (UnreadableDocumentException e) {
            LOGGER.debugf("The images of a stored PDF could not be counted: %s", LogSanitizer.sanitize(e.getMessage()));
            census = new PdfStructureExtractor.ImageCensus(List.of(), new int[0], true);
            warning = WARNING_IMAGES_NOT_COUNTED;
        }
        List<DocumentUnit> units = new ArrayList<>(manifest.units().size());
        for (DocumentUnit u : manifest.units()) {
            units.add(new DocumentUnit(u.id(), u.title(), u.level(), u.parentId(), u.firstPage(), u.lastPage(), u.estimatedTokens(),
                    census.figures(u.firstPage(), u.lastPage()), u.tableCount(), u.audioCount()));
        }
        List<String> warnings = new ArrayList<>(manifest.warnings());
        if (warning != null) {
            warnings.add(warning);
        }
        DocumentManifest counted = new DocumentManifest(root, manifest.sha256(), manifest.pageCount(), manifest.splitUsed(), units,
                manifest.embeddedFiles(), warnings, census.repeatedImages(), manifest.embeddedFilesListed());
        return keep(store, root, conversationId, config, counted);
    }

    /**
     * Persists what a call found out about a document, under its split, and
     * refreshes the cache entry, so that it is paid for once.
     * <p>
     * The caller's manifest may be as old as the pass over the file it just made.
     * So the stored one is read again, past the cache, and joined with it
     * ({@link #merged}); on one node one writer at a time, unless one takes longer
     * than {@link #manifestLockWait}. When the store cannot say what it holds,
     * nothing is written, since that could replace what other nodes found out: this
     * node remembers it, and stores it with the next finding. The store has no
     * conditional write: of two nodes that write within the same moment, the later
     * one can still overwrite what the earlier one added after it was read. That
     * costs a read of the document once more (a count, a page drawn for its whole
     * limit), which then adds it again.
     *
     * @return the joined manifest
     */
    private DocumentManifest keep(IAttachmentStore store, String root, String conversationId, SplitConfig config, DocumentManifest mine) {
        return keep(store, root, conversationId, config, new Key(ownerKey(store, root, conversationId), root, config.hash()), mine);
    }

    private DocumentManifest keep(IAttachmentStore store, String root, String conversationId, SplitConfig config, Key key,
                                  DocumentManifest mine) {
        Lock lock = manifestLocks[Math.floorMod(key.hashCode(), manifestLocks.length)];
        boolean locked = false;
        try {
            locked = lock.tryLock(manifestLockWait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            Stored stored = loadStored(store, root, conversationId, config);
            DocumentManifest joined = withRoot(merged(merged(mine, cache.getIfPresent(key)), stored.manifest()), null);
            if (stored.known() && !joined.equals(stored.manifest())) {
                persist(store, root, conversationId, MANIFEST_UNIT_PREFIX + key.split(), key.split(), joined);
            }
            // Joined again: without the lock another writer may have been here meanwhile.
            return current(withRoot(cache.asMap().merge(key, joined, (known, now) -> merged(now, known)), root));
        } finally {
            if (locked) {
                lock.unlock();
            }
        }
    }

    private static String ownerKey(IAttachmentStore store, String root, String conversationId) {
        OwnerRef owner;
        try {
            owner = store.ownerOf(root, conversationId);
        } catch (AttachmentStoreException | RuntimeException e) {
            throw unread(e);
        }
        if (owner == null) {
            throw new SelectorException(Reason.NOT_FOUND, NOT_FOUND);
        }
        return owner.ownerKey() != null ? owner.ownerKey() : "";
    }

    /**
     * Lists the document's embedded files once and keeps the list in its manifest,
     * with each unit's {@code audioCount}: a file an annotation attaches counts in
     * the units holding its page, a name-tree file in the units holding page 1,
     * which it trails. A document whose files cannot be listed is recorded as
     * listed with none and a warning, so a file that defeats the listing costs it
     * once, not on every read.
     */
    private DocumentManifest listEmbeddedFiles(IAttachmentStore store, String root, String conversationId, SplitConfig config,
                                               DocumentManifest manifest, byte[] bytes, ReadTime time) {
        List<EmbeddedFileInfo> files;
        String warning = null;
        try {
            PdfStructureExtractor.EmbeddedFiles listed = extractor.embeddedFiles(bytes, passLimits(null, time),
                    settings.embeddedFilesMaxEnumerated());
            files = listed.files();
            warning = listed.truncated() ? WARNING_FILES_PARTLY_LISTED : null;
        } catch (ExtractionBusyException e) {
            // Nothing was learnt about the file: the next read asks again.
            return manifest;
        } catch (UnreadableDocumentException e) {
            LOGGER.debugf("The embedded files of a stored PDF could not be listed: %s", LogSanitizer.sanitize(e.getMessage()));
            files = List.of();
            warning = WARNING_FILES_NOT_LISTED;
        }
        List<DocumentUnit> units = new ArrayList<>(manifest.units().size());
        for (DocumentUnit u : manifest.units()) {
            units.add(new DocumentUnit(u.id(), u.title(), u.level(), u.parentId(), u.firstPage(), u.lastPage(), u.estimatedTokens(),
                    u.imageCount(), u.tableCount(), audioIn(files, u.firstPage(), u.lastPage())));
        }
        List<String> warnings = new ArrayList<>(manifest.warnings());
        if (warning != null) {
            warnings.add(warning);
        }
        DocumentManifest listed = new DocumentManifest(root, manifest.sha256(), manifest.pageCount(), manifest.splitUsed(), units, files,
                warnings, manifest.repeatedImages(), true);
        return keep(store, root, conversationId, config, listed);
    }

    /**
     * The audio files anchored on pages {@code first..last}; a name-tree file is
     * anchored on page 1.
     */
    public static int audioIn(List<EmbeddedFileInfo> files, int first, int last) {
        int count = 0;
        for (EmbeddedFileInfo file : files) {
            int page = file.page() != null ? file.page() : 1;
            if (file.audio() && page >= first && page <= last) {
                count++;
            }
        }
        return count;
    }

    /**
     * The seconds of audio anchored on pages {@code first..last}; a file whose
     * duration is unknown counts as {@code unknownSeconds}.
     */
    public static double audioSecondsIn(List<EmbeddedFileInfo> files, int first, int last, double unknownSeconds) {
        double seconds = 0;
        for (EmbeddedFileInfo file : files) {
            int page = file.page() != null ? file.page() : 1;
            if (file.audio() && page >= first && page <= last) {
                seconds += file.seconds() != null ? file.seconds() : unknownSeconds;
            }
        }
        return seconds;
    }

    static final String WARNING_FILES_PARTLY_LISTED = "This PDF embeds more files than are listed: the list of embedded files "
            + "and the audio counts are incomplete.";

    static final String WARNING_FILES_NOT_LISTED = "This PDF's embedded files could not be listed: audio counts are 0.";

    static final String WARNING_IMAGES_PARTLY_COUNTED = "Only part of this PDF's images were looked at when its images were "
            + "counted: image counts are low, and an image repeated only further on is not recognised as repeated.";

    static final String WARNING_IMAGES_NOT_COUNTED = "This PDF's images could not be counted: image counts are 0, and "
            + "logos and other repeated images are not recognised.";

    private static final Set<String> OF_IMAGES = Set.of(WARNING_IMAGES_NOT_COUNTED, WARNING_IMAGES_PARTLY_COUNTED);
    private static final Set<String> OF_FILES = Set.of(WARNING_FILES_NOT_LISTED, WARNING_FILES_PARTLY_LISTED);

    private static String fileName(IAttachmentStore store, String root, String conversationId) {
        try {
            IAttachmentStore.Attachment meta = store.getMetadata(root, conversationId);
            return meta != null && meta.filename() != null ? meta.filename() : "the document";
        } catch (AttachmentStoreException | RuntimeException e) {
            return "the document";
        }
    }

    /**
     * Stores each image the extractor hands over as an {@code IMAGE} blob of the
     * root, keyed {@code image:<imageId>:<maxEdgePx>}: found again rather than
     * stored twice, refused past the per-document cap, and degraded to a
     * placeholder with an error when the store refuses it. One per call.
     */
    private final class StoringSink implements ImageSink {
        private final IAttachmentStore store;
        private final String root;
        private final String conversationId;
        private final String fileName;
        final int maxPerDocument;
        final int maxPerUnit;
        final int maxEdgePx;
        private int stored = -1;
        final Map<String, String> refs = new LinkedHashMap<>();
        final List<String> errors = new ArrayList<>();
        private final Set<String> refused = new HashSet<>();
        /** Whether the operator's whole limit was not enough to open the document. */
        boolean timedOut;
        /** The page this call found too slow for the operator's whole limit. */
        Integer slowPage;
        /** Whether this call kept a rendering. */
        private boolean rendered;
        /** What {@link #renders} knows of the read; null: it renders nothing. */
        private RenderTime time;
        private final Set<Integer> slowPages = new TreeSet<>();
        private boolean onlySlowPages;
        private int pageCount;
        private boolean singlePage;

        /**
         * @param images
         *            the agent's images block; null takes the built-in sizes (a call
         *            that only renders table regions)
         */
        StoringSink(IAttachmentStore store, String root, String conversationId, String fileName, EffectiveDocumentsConfig.Images images) {
            this.store = store;
            this.root = root;
            this.conversationId = conversationId;
            this.fileName = fileName;
            this.maxPerDocument = settings.imagesMaxPerDocument();
            int perUnit = images != null ? images.maxPerUnit() : 20;
            this.maxPerUnit = Math.min(Math.max(0, perUnit), maxPerDocument);
            int edge = images != null && images.maxEdgePx() > 0 ? images.maxEdgePx() : ImageLimits.DEFAULT_MAX_EDGE_PX;
            this.maxEdgePx = Math.min(edge, MAX_EDGE_PX_CEILING);
        }

        /**
         * The derived key: {@code image:<imageId>:<maxEdgePx>} for an embedded image,
         * {@code image:<imageId>@<dpi>:<maxEdgePx>} for a rendering.
         */
        private String key(String imageId, ImageBlock.Origin origin, int renderDpi) {
            return origin == ImageBlock.Origin.EMBEDDED
                    ? IMAGE_UNIT_PREFIX + imageId + ":" + maxEdgePx
                    : IMAGE_UNIT_PREFIX + imageId + "@" + renderDpi + ":" + maxEdgePx;
        }

        @Override
        public boolean has(String imageId, int renderDpi) {
            String key = key(imageId, ImageBlock.Origin.PAGE_RENDER, renderDpi);
            try {
                Optional<IAttachmentStore.Attachment> existing = store.findDerived(root, Derivation.Kind.IMAGE, key, conversationId);
                if (existing.isPresent()) {
                    refs.put(imageId, existing.get().storageRef());
                    return true;
                }
            } catch (AttachmentStoreException | RuntimeException e) {
                // not found: rendered again
            }
            return false;
        }

        @Override
        public String whyNotRendered(int page) {
            if (slowPages.contains(page)) {
                return PAGE_TOO_SLOW;
            }
            Duration given = time.drawingAfter(Duration.ZERO);
            String paused = renderTries.paused(root, page, given, time.limit());
            if (paused != null) {
                return paused;
            }
            // A page asked for by itself is tried: the ones before it say little of it.
            if (singlePage) {
                return null;
            }
            return onlySlowPages ? ONLY_SLOW_PAGES : renderTries.documentPaused(root, pageCount, given) ? RenderTries.DOCUMENT_PAUSED : null;
        }

        @Override
        public Duration renderTimeHad(int page) {
            return renderTries.longest(root, page);
        }

        @Override
        public boolean renderFailedBefore(int page) {
            return renderTries.failedLast(root, page);
        }

        @Override
        public void renderFailed(int page, Duration took) {
            renderTries.failed(root, page, took);
        }

        @Override
        public void renderCut(int page, Duration had, boolean alone, Duration given) {
            boolean decided = alone && !time.shortened(given) && time.nearlyWhole(had);
            renderTries.cut(root, page, had, given, alone, !rendered);
            if (!decided) {
                if (!rendered) {
                    meterRegistry.counter(METER_REFUSED, "reason", "RENDER_CUT_BY_TURN").increment();
                }
                return;
            }
            meterRegistry.counter(METER_REFUSED, "reason", "RENDER_TIMEOUT").increment();
            if (page == RenderTries.OPENING) {
                timedOut = true;
            } else {
                slowPage = page;
                slowPages.add(page);
            }
        }

        @Override
        public Kept accept(ExtractedImage image) {
            Kept kept = keep(image);
            if (kept.kept() && image.origin() != ImageBlock.Origin.EMBEDDED) {
                rendered = true;
                renderTries.drawn(root, image.page());
            }
            return kept;
        }

        private Kept keep(ExtractedImage image) {
            String key = key(image.imageId(), image.origin(), image.renderDpi());
            try {
                Optional<IAttachmentStore.Attachment> existing = store.findDerived(root, Derivation.Kind.IMAGE, key, conversationId);
                if (existing.isPresent()) {
                    refs.put(image.imageId(), existing.get().storageRef());
                    return Kept.KEPT;
                }
            } catch (AttachmentStoreException | RuntimeException e) {
                // not found again: stored again, and the store de-duplicates the bytes
            }
            if (stored < 0) {
                stored = storedImages();
            }
            if (stored >= maxPerDocument) {
                return refused(image, "IMAGE_PER_DOCUMENT_CAP", "this document's limit of " + maxPerDocument + " images was reached");
            }
            String extension = "image/png".equals(image.mimeType()) ? ".png" : ".jpg";
            String prefix = image.origin() == ImageBlock.Origin.EMBEDDED ? "image-" : RENDER_FILE_PREFIX;
            try {
                IAttachmentStore.Attachment kept = store.storeDerived(image.bytes(), image.mimeType(), prefix + image.imageId() + extension,
                        Derivation.of(root, Derivation.Kind.IMAGE, key).withPage(image.page()), conversationId);
                stored++;
                refs.put(image.imageId(), kept.storageRef());
                meterRegistry.counter(METER_IMAGES_EXTRACTED, "origin", image.origin().name()).increment();
                return Kept.KEPT;
            } catch (AttachmentDerivedCapException e) {
                return refused(image, "IMAGE_DERIVED_CAP", "the file has reached its limit of stored views (" + e.getCap() + ")");
            } catch (AttachmentQuotaExceededException e) {
                return refused(image, "IMAGE_QUOTA", "the storage quota of the file's owner is full");
            } catch (AttachmentStoreException | RuntimeException e) {
                LOGGER.debugf("An image of a stored PDF could not be stored: %s", LogSanitizer.sanitize(e.getMessage()));
                return refused(image, "IMAGE_NOT_STORED", "it could not be stored");
            }
        }

        @Override
        public void notExtracted(int page, String reason) {
            meterRegistry.counter(METER_REFUSED, "reason", "IMAGE_" + reason).increment();
        }

        private Kept refused(ExtractedImage image, String reason, String why) {
            if (!refused.add(image.imageId())) {
                return Kept.refused(why); // the part was read again, without the pages that take too much
            }
            meterRegistry.counter(METER_REFUSED, "reason", reason).increment();
            errors.add("An image on page " + image.page() + " of '" + fileName + "' was not included: " + why + ".");
            return Kept.refused(why);
        }

        /**
         * Renderings of the file stored so far, by any agent; unknown counts as none.
         */
        int storedRenders() {
            try {
                return (int) store.listDerived(root, Derivation.Kind.IMAGE, conversationId).stream()
                        .filter(a -> a.filename() != null && a.filename().startsWith(RENDER_FILE_PREFIX)).count();
            } catch (AttachmentStoreException | RuntimeException e) {
                return 0;
            }
        }

        /** Images of the file stored so far, by any agent; unknown counts as none. */
        int storedImages() {
            try {
                return store.listDerived(root, Derivation.Kind.IMAGE, conversationId).size();
            } catch (AttachmentStoreException | RuntimeException e) {
                return 0;
            }
        }
    }

    /**
     * The {@code unitId} prefix of a stored audio file: {@code audio:<audioId>}.
     */
    public static final String AUDIO_UNIT_PREFIX = "audio:";

    /**
     * The {@code origin} tag {@value #METER_IMAGES_EXTRACTED} counts a stored audio
     * file under: one meter for media taken from documents, so the dashboards need
     * no new series.
     */
    static final String ORIGIN_EMBEDDED_AUDIO = "EMBEDDED_AUDIO";

    /**
     * Stores each audio file the extractor hands over as an {@code AUDIO} blob of
     * the root, keyed {@code audio:<audioId>}: found again rather than stored
     * twice, refused past {@code audio.maxFiles} per document, and degraded to a
     * placeholder with an error when the store refuses it. The blob's name is
     * generated, never the name the document gives. One per call.
     */
    private final class AudioStoringSink implements AudioSink {
        private final IAttachmentStore store;
        private final String root;
        private final String conversationId;
        private final String fileName;
        private final int maxFiles;
        private int stored = -1;
        final Map<String, String> refs = new LinkedHashMap<>();
        final List<String> errors = new ArrayList<>();
        private final Set<String> refused = new HashSet<>();

        AudioStoringSink(IAttachmentStore store, String root, String conversationId, String fileName, EffectiveDocumentsConfig.Audio audio) {
            this.store = store;
            this.root = root;
            this.conversationId = conversationId;
            this.fileName = fileName;
            this.maxFiles = Math.max(0, audio.maxFiles());
        }

        @Override
        public ImageSink.Kept accept(ExtractedAudio audio) {
            String key = AUDIO_UNIT_PREFIX + audio.audioId();
            try {
                Optional<IAttachmentStore.Attachment> existing = store.findDerived(root, Derivation.Kind.AUDIO, key, conversationId);
                if (existing.isPresent()) {
                    refs.put(audio.audioId(), existing.get().storageRef());
                    return ImageSink.Kept.KEPT;
                }
            } catch (AttachmentStoreException | RuntimeException e) {
                // not found again: stored again, and the store de-duplicates the bytes
            }
            if (stored < 0) {
                stored = storedAudio();
            }
            if (stored >= maxFiles) {
                return refused(audio, "AUDIO_PER_DOCUMENT_CAP", "this agent takes at most " + maxFiles
                        + (maxFiles == 1 ? " audio file" : " audio files") + " from one document");
            }
            try {
                IAttachmentStore.Attachment kept = store.storeDerived(audio.bytes(), audio.mimeType(),
                        "audio-" + audio.audioId() + extension(audio.mimeType()),
                        Derivation.of(root, Derivation.Kind.AUDIO, key).withPage(Math.max(1, audio.page())), conversationId);
                stored++;
                refs.put(audio.audioId(), kept.storageRef());
                meterRegistry.counter(METER_IMAGES_EXTRACTED, "origin", ORIGIN_EMBEDDED_AUDIO).increment();
                return ImageSink.Kept.KEPT;
            } catch (AttachmentDerivedCapException e) {
                return refused(audio, "AUDIO_DERIVED_CAP", "the file has reached its limit of stored views (" + e.getCap() + ")");
            } catch (AttachmentQuotaExceededException e) {
                return refused(audio, "AUDIO_QUOTA", "the storage quota of the file's owner is full");
            } catch (AttachmentStoreException | RuntimeException e) {
                LOGGER.debugf("An audio file of a stored PDF could not be stored: %s", LogSanitizer.sanitize(e.getMessage()));
                return refused(audio, "AUDIO_NOT_STORED", "it could not be stored");
            }
        }

        @Override
        public void notExtracted(int page, String reason) {
            meterRegistry.counter(METER_REFUSED, "reason", "AUDIO_" + reason).increment();
        }

        private ImageSink.Kept refused(ExtractedAudio audio, String reason, String why) {
            if (!refused.add(audio.audioId())) {
                return ImageSink.Kept.refused(why);
            }
            meterRegistry.counter(METER_REFUSED, "reason", reason).increment();
            errors.add("An audio file " + (audio.page() > 0 ? "on page " + audio.page() + " of '" : "attached to '") + fileName
                    + "' was not included: " + why + ".");
            return ImageSink.Kept.refused(why);
        }

        /**
         * Audio files of the file stored so far, by any agent; unknown counts as none.
         */
        private int storedAudio() {
            try {
                return store.listDerived(root, Derivation.Kind.AUDIO, conversationId).size();
            } catch (AttachmentStoreException | RuntimeException e) {
                return 0;
            }
        }
    }

    private static String extension(String mimeType) {
        return switch (mimeType) {
            case "audio/mpeg" -> ".mp3";
            case "audio/wav" -> ".wav";
            case "audio/ogg" -> ".ogg";
            case "audio/flac" -> ".flac";
            default -> ".bin";
        };
    }

    /**
     * The split an agent gets when it configures none: the operator defaults
     * ({@code eddi.documents.defaults.split.*}), else the built-in ones. The
     * receiving split at turn intake, where no task is known — so a client that
     * sends a unit without pages gets it resolved under this split, not under the
     * task's own {@code split.*}. Everything server code hands on carries pages,
     * which the receiver keeps.
     */
    public SplitConfig deploymentSplit() {
        return splitConfig(EffectiveDocumentsConfig.resolve(null, settings).split());
    }

    /** The extractor's split configuration for an effective {@code split} block. */
    public static SplitConfig splitConfig(EffectiveDocumentsConfig.Split split) {
        if (split == null) {
            return SplitConfig.defaults();
        }
        SplitStrategy strategy = split.strategy() == null
                ? SplitStrategy.AUTO
                : SplitStrategy.valueOf(split.strategy().name().toUpperCase(Locale.ROOT));
        return new SplitConfig(strategy, split.pagesPerUnit(), split.maxUnitTokens(), split.minUnitTokens(), split.maxUnits());
    }

    /** Drops every cached manifest of one owner. */
    public void evictOwner(String ownerKey) {
        if (ownerKey != null) {
            cache.asMap().keySet().removeIf(k -> ownerKey.equals(k.ownerKey()));
        }
    }

    /** Drops every cached manifest of one root. */
    public void evictRoot(String rootRef) {
        if (rootRef != null) {
            cache.asMap().keySet().removeIf(k -> rootRef.equals(k.rootRef()));
            renderTries.forget(rootRef);
        }
    }

    void onRootDeleted(@Observes AttachmentRootDeleted event) {
        try {
            evictRoot(event.rootRef());
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not evict the cached structure of a deleted attachment: %s", LogSanitizer.sanitize(e.getMessage()));
        }
    }

    void onOwnerChanged(@Observes AttachmentOwnerChanged event) {
        try {
            evictRoot(event.rootRef());
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not evict the cached structure of an attachment whose owner changed: %s",
                    LogSanitizer.sanitize(e.getMessage()));
        }
    }

    /** Number of cached manifests, for tests. */
    long cachedCount() {
        cache.cleanUp();
        return cache.estimatedSize();
    }

    /**
     * What one pass over a file may spend: {@code limits}, or the defaults, with
     * the time of a pass — the default 60 seconds, or what the turn still has when
     * that is longer, and never more than
     * {@code eddi.documents.structure.read-deadline-seconds}. A shorter time given
     * in {@code limits} stands.
     */
    ExtractionLimits passLimits(ExtractionLimits limits, ReadTime time) {
        Duration standard = ExtractionLimits.defaults().maxDuration();
        ExtractionLimits base = limits != null ? limits : ExtractionLimits.defaults();
        Duration pass = time.forPass(standard, settings.readDeadline());
        boolean ownShorter = base.maxDuration().compareTo(standard) < 0 && base.maxDuration().compareTo(pass) < 0;
        return ownShorter ? base : base.withMaxDuration(pass);
    }

    /**
     * @param extractIn
     *            the time to extract a manifest that is neither stored nor
     *            assembled from parts; {@code null} returns {@code null} instead
     *            and never loads the file
     */
    private DocumentManifest manifestOfRoot(IAttachmentStore store, String root, String conversationId, SplitConfig config,
                                            ReadTime extractIn) {
        // The store answers first, on every call: a cache hit must never answer a
        // conversation that cannot read the file.
        Key key = new Key(ownerKey(store, root, conversationId), root, config.hash());
        DocumentManifest cached = cache.getIfPresent(key);
        if (cached != null) {
            return current(withRoot(cached, root));
        }
        DocumentManifest manifest = loadStored(store, root, conversationId, config).manifest();
        if (manifest == null) {
            // A job's parts first: assembling them never opens the file.
            manifest = DocumentParts.manifest(store, root, conversationId, config, extractor).orElse(null);
            if (manifest == null && extractIn == null) {
                return null;
            }
            if (manifest == null) {
                requirePdf(store, root, conversationId);
                manifest = extract(store, root, conversationId, config, extractIn);
            }
            return keep(store, root, conversationId, config, key, manifest);
        }
        // Joined, not put: a warning written since it was loaded stays.
        return current(withRoot(cache.asMap().merge(key, withRoot(manifest, null), DocumentStructureService::merged), root));
    }

    /**
     * What a look at the store found.
     *
     * @param manifest
     *            null when there is none, or it is not known
     * @param known
     *            whether the store could say; false: there may be one
     */
    private record Stored(DocumentManifest manifest, boolean known) {
        private static final Stored NONE = new Stored(null, true);
        private static final Stored NOT_KNOWN = new Stored(null, false);
    }

    /** The manifest as it is stored now, past the cache; asked twice at most. */
    private static Stored loadStored(IAttachmentStore store, String root, String conversationId, SplitConfig config) {
        Stored first = loadStored(store, root, conversationId, config, false);
        return first.known() ? first : loadStored(store, root, conversationId, config, true);
    }

    private static Stored loadStored(IAttachmentStore store, String root, String conversationId, SplitConfig config, boolean again) {
        String hash = config.hash();
        try {
            Optional<IAttachmentStore.Attachment> stored = store.findDerived(root, Derivation.Kind.MANIFEST, MANIFEST_UNIT_PREFIX + hash,
                    conversationId);
            if (stored.isEmpty()) {
                return Stored.NONE;
            }
            StoredManifest envelope = JSON.readValue(store.load(stored.get().storageRef(), conversationId), StoredManifest.class);
            if (envelope == null || envelope.manifest() == null || !hash.equals(envelope.split())) {
                return Stored.NONE;
            }
            return new Stored(envelope.manifest(), true);
        } catch (IOException e) {
            // Never authoritative: one that is not a manifest is rebuilt.
            LOGGER.debugf("A stored manifest is not readable and is rebuilt: %s", LogSanitizer.sanitize(e.getMessage()));
            return Stored.NONE;
        } catch (AttachmentStoreException | RuntimeException e) {
            // Gone, or without a part of its bytes: another writer may be replacing it, so
            // only what the second look says counts.
            boolean lost = again
                    && (StoredFileProblem.of(e).filter(StoredFileProblem.DAMAGED::equals).isPresent() || e instanceof AttachmentNotFoundException);
            LOGGER.debugf("A stored manifest could not be read (%s): %s", lost ? "rebuilt" : "it may be there",
                    LogSanitizer.sanitize(e.getMessage()));
            return lost ? Stored.NONE : Stored.NOT_KNOWN;
        }
    }

    private DocumentManifest extract(IAttachmentStore store, String root, String conversationId, SplitConfig config, ReadTime time) {
        byte[] bytes = load(store, root, conversationId, "structure");
        DocumentManifest manifest;
        long started = System.nanoTime();
        try {
            manifest = extractor.manifest(bytes, root, config, passLimits(null, time));
            SplitStrategy used = manifest.splitUsed() != null ? manifest.splitUsed() : config.strategy();
            meterRegistry.timer(METER_STRUCTURE_DURATION, "strategy", used != null ? used.name() : "UNKNOWN")
                    .record(Duration.ofNanos(System.nanoTime() - started));
        } catch (ExtractionBusyException e) {
            throw new SelectorException(Reason.UNREADABLE, BUSY, e);
        } catch (UnreadableDocumentException e) {
            // The extractor's messages describe the file, never quote it.
            throw new SelectorException(Reason.UNREADABLE, e.getMessage(), e);
        }
        try {
            store.setPageCount(root, manifest.pageCount());
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not record the page count of an attachment: %s", LogSanitizer.sanitize(e.getMessage()));
        }
        return manifest;
    }

    private void persist(IAttachmentStore store, String root, String conversationId, String unitId, String hash,
                         DocumentManifest manifest) {
        try {
            byte[] json = JSON.writeValueAsBytes(new StoredManifest(STORED_VERSION, hash, withRoot(manifest, null)));
            store.storeDerived(json, MANIFEST_MIME, "manifest-" + hash + ".json", Derivation.of(root, Derivation.Kind.MANIFEST, unitId),
                    conversationId);
        } catch (AttachmentStoreException | JsonProcessingException | RuntimeException e) {
            // A cap refusal or a race with a delete: the manifest still answers this
            // call, it just is not kept.
            LOGGER.debugf("A manifest was not stored: %s", LogSanitizer.sanitize(e.getMessage()));
        }
    }

    private static DocumentManifest withRoot(DocumentManifest m, String root) {
        return new DocumentManifest(root, m.sha256(), m.pageCount(), m.splitUsed(), m.units(), m.embeddedFiles(), m.warnings(),
                m.repeatedImages(), m.embeddedFilesListed());
    }

    private IAttachmentStore requireStore() {
        IAttachmentStore store = store();
        if (store == null) {
            throw new SelectorException(Reason.NOT_FOUND, NOT_FOUND);
        }
        return store;
    }

    private static String rootOf(IAttachmentStore store, String storageRef, String conversationId) {
        if (isBlank(storageRef) || isBlank(conversationId)) {
            throw new SelectorException(Reason.NOT_FOUND, NOT_FOUND);
        }
        try {
            String root = store.rootOf(storageRef, conversationId);
            if (isBlank(root)) {
                throw new SelectorException(Reason.NOT_FOUND, NOT_FOUND);
            }
            return root;
        } catch (AttachmentStoreException | RuntimeException e) {
            throw unread(e);
        }
    }

    /**
     * Whether a reference names a derived view rather than a root. Asked of the
     * store, not by comparing references: a store may accept more than one spelling
     * of a root's reference.
     */
    private static boolean isView(IAttachmentStore store, String storageRef, String conversationId) {
        try {
            return store.getDerivation(storageRef, conversationId).isPresent();
        } catch (AttachmentStoreException | RuntimeException e) {
            throw unread(e);
        }
    }

    private static void requirePdf(IAttachmentStore store, String root, String conversationId) {
        IAttachmentStore.Attachment meta;
        try {
            meta = store.getMetadata(root, conversationId);
        } catch (AttachmentStoreException | RuntimeException e) {
            throw unread(e);
        }
        if (meta == null || meta.mimeType() == null || !PDF.equals(meta.mimeType().strip().toLowerCase(Locale.ROOT))) {
            throw new SelectorException(Reason.NOT_PDF, "only a PDF can be sent in parts");
        }
    }

    /** The file, whole, to read its {@code what} from. */
    private static byte[] load(IAttachmentStore store, String root, String conversationId, String what) {
        try {
            return store.load(root, conversationId);
        } catch (AttachmentTooLargeForMemoryException e) {
            // The conversation can read the file; it is this part of it that cannot be
            // read, whole in memory, above the guard. "Not found" would be a wrong answer.
            throw new SelectorException(Reason.UNREADABLE,
                    "the file is too large to read its %s: %d bytes, limit %d".formatted(what, e.getSizeBytes(), e.getLimitBytes()), e);
        } catch (AttachmentStoreException | RuntimeException e) {
            throw unread(e);
        }
    }

    /**
     * What the store's {@code failure} is to the caller: lost bytes and a store
     * that does not answer are named; everything else it reports is the same answer
     * whether the file does not exist or cannot be read here.
     */
    private static SelectorException unread(Exception failure) {
        if (failure instanceof SelectorException answered) {
            return answered;
        }
        return StoredFileProblem.orThrow(failure).map(problem -> new SelectorException(Reason.UNREADABLE, problem.sentence(), failure))
                .orElseGet(() -> new SelectorException(Reason.NOT_FOUND, NOT_FOUND, failure));
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
