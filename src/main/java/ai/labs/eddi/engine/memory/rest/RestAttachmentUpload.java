/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory.rest;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.attachments.AttachmentUrlFetcher;
import ai.labs.eddi.engine.attachments.AttachmentUrlFetcher.FetchRefused;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.Attachment;
import ai.labs.eddi.engine.attachments.LargeUploadSettings;
import ai.labs.eddi.engine.attachments.MimeValidator;
import ai.labs.eddi.engine.attachments.QuotaMode;
import ai.labs.eddi.engine.attachments.blob.BlobStreams;
import ai.labs.eddi.engine.attachments.blob.StreamedUpload;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.job.DocumentProcessing;
import ai.labs.eddi.engine.documents.job.DocumentProcessing.Status;
import ai.labs.eddi.engine.documents.library.team.TeamGrantPruner;
import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.descriptor.model.ConversationDescriptor;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.security.ConversationAccessGuard;
import ai.labs.eddi.engine.security.RequestBodyLimitGuard;
import ai.labs.eddi.modules.ingestion.extract.PdfWindowReader;
import ai.labs.eddi.modules.llm.impl.DocumentUploadPolicy;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor.AttachmentExtractionException;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor.OutlinePart;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentManifest;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.security.ForbiddenException;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.container.AsyncResponse;
import jakarta.ws.rs.container.CompletionCallback;
import jakarta.ws.rs.container.Suspended;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.context.ManagedExecutor;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;
import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.RestForm;
import org.jboss.resteasy.reactive.multipart.FileUpload;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.net.URI;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;
import static ai.labs.eddi.utils.RestUtilities.extractResourceId;

/**
 * REST endpoint for uploading and listing binary attachments on a conversation.
 * <p>
 * Accepts multipart file uploads and stores them via the configured
 * {@link IAttachmentStore} (GridFS or PostgreSQL BYTEA). Returns a storage
 * reference that can be used in subsequent conversation turns to forward
 * attachments to multimodal LLM models.
 * <p>
 * <strong>Access control:</strong> every endpoint here is conversation-scoped
 * and takes the conversationId from the path. {@code IAttachmentStore} only
 * verifies that the NAMED conversation owns the blob — a check the caller
 * satisfies by choosing the name — so it says nothing about the CALLER. Each
 * method therefore asserts caller-owns-conversation through
 * {@link ConversationAccessGuard} first, the same gate {@code RestAgentEngine}
 * uses.
 *
 * @since 6.0.0
 */
@Path("/conversations")
@Tag(name = "Conversations / Attachments", description = "Upload and manage binary conversation attachments")
@RolesAllowed({"eddi-admin", "eddi-editor", "eddi-user"})
@OrgBound
public class RestAttachmentUpload {

    private static final Logger LOGGER = Logger.getLogger(RestAttachmentUpload.class);

    /**
     * Allowed pattern for the optional tenantId query parameter. Alphanumeric plus
     * dash/underscore, max 64 characters.
     */
    private static final Pattern TENANT_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{1,64}$");

    /** The code of a {@code 500} or {@code 503} of an upload. */
    private static final String UPLOAD_FAILED = "ATTACHMENT_UPLOAD_FAILED";

    /** The code of a {@code 500} of every other operation. */
    private static final String STORE_ERROR = "ATTACHMENT_STORE_ERROR";

    private final IAttachmentStore attachmentStore;
    private final ConversationAccessGuard conversationAccessGuard;
    private final IConversationDescriptorStore conversationDescriptorStore;
    private final ManagedExecutor managedExecutor;
    private final long maxUploadBytes;
    private final long maxForwardBytes;
    private final MeterRegistry meterRegistry;

    /**
     * The structure a background job stored, for {@link #getStructure}. Never asked
     * to extract one: a GET reads what is stored. {@code null} (direct
     * construction): no units.
     */
    @Inject
    DocumentStructureService documentStructureService;

    /** Where a document's processing stands; {@code null}: unknown. */
    @Inject
    DocumentProcessing documentProcessing;

    /** Withdraws grants on documents of teams the user has left (WP-5b.3). */
    @Inject
    TeamGrantPruner teamGrantPruner;

    /**
     * Counts the pages of an uploaded PDF, so the card rule can compare them with
     * {@code large.thresholdPages} before the file is ever loaded again.
     * {@code null} (direct construction): no count is recorded.
     */
    @Inject
    AttachmentTextExtractor pageCounter;

    /**
     * The large-upload switch (WP-4.5). {@code null} (direct construction) or
     * {@code eddi.attachments.large.max-size-bytes=0}: off — the multipart route
     * refuses anything above {@code eddi.attachments.max-size-bytes} as before, and
     * {@code from-url} answers 404.
     */
    @Inject
    LargeUploadSettings largeUploads;

    /** Downloads for {@code from-url}; {@code null}: the route answers 404. */
    @Inject
    AttachmentUrlFetcher urlFetcher;

    /**
     * Whether the conversation's agent wants a large document processed on upload;
     * {@code null}: never requested at upload (the first turn still does it).
     */
    @Inject
    DocumentUploadPolicy uploadPolicy;

    /**
     * Where a permanent delete records that it has begun; {@code null} (direct
     * construction): not asked.
     */
    @Inject
    ErasureGuard erasureGuard;

    /**
     * What the HTTP layer lets through, for {@link #getAttachmentLimits};
     * {@code null} (direct construction): the configured limits are reported as
     * they are.
     */
    @Inject
    RequestBodyLimitGuard bodyLimitGuard;

    /** {@code eddi.attachments.max-per-turn}; not positive: no cap. */
    @ConfigProperty(name = "eddi.attachments.max-per-turn", defaultValue = "5")
    int maxPerTurn = 5;

    @Inject
    public RestAttachmentUpload(IAttachmentStore attachmentStore,
            ConversationAccessGuard conversationAccessGuard,
            IConversationDescriptorStore conversationDescriptorStore,
            ManagedExecutor managedExecutor,
            @ConfigProperty(name = "eddi.attachments.max-size-bytes",
                            defaultValue = "20971520") long maxUploadBytes,
            @ConfigProperty(name = "eddi.attachments.max-forward-bytes",
                            defaultValue = "10485760") long maxForwardBytes,
            MeterRegistry meterRegistry) {
        this.attachmentStore = attachmentStore;
        this.conversationAccessGuard = conversationAccessGuard;
        this.conversationDescriptorStore = conversationDescriptorStore;
        this.managedExecutor = managedExecutor;
        this.maxUploadBytes = maxUploadBytes;
        this.maxForwardBytes = maxForwardBytes;
        this.meterRegistry = meterRegistry;
    }

    /**
     * Ownership gate for every attachment endpoint. Always invoked on the REQUEST
     * thread, before any async hop — {@link ConversationAccessGuard} reads the
     * request-scoped {@code SecurityIdentity}, which is gone once the work moves
     * onto {@link ManagedExecutor}.
     * <p>
     * Two things must hold, and both are asserted here:
     * <ol>
     * <li><strong>The CALLER owns the conversation</strong> (finding A2).
     * {@code IAttachmentStore} only verifies that the conversation NAMED in the
     * path owns the blob, and the caller picks that name, so that check is
     * self-satisfying and says nothing about who is asking.
     * {@link ConversationAccessGuard#requireExistingConversationOwner} is the
     * shared gate for this.</li>
     * <li><strong>The conversation actually exists</strong> (fail-closed). Plain
     * {@link ConversationAccessGuard#requireConversationOwner} still admits an
     * <em>admin</em> to a conversation whose descriptor is missing (a non-admin
     * gets a 404): on {@code RestAgentEngine} that is harmless because the
     * operation itself then 404s, and it lets operators reach orphaned data. The
     * attachment store has no such backstop — it happily CREATES a record for any
     * id and serves it back — so an unknown conversationId turned these endpoints
     * into a shared, cross-user blob namespace: user A uploads under an invented
     * id, user B reads it back from the same invented id. A conversation that was
     * never created is not a legacy conversation; it is a 404.</li>
     * </ol>
     * The guard's {@code requireExistingConversationOwner} already folds the
     * existence check in, so the local descriptor read below is a deliberate second
     * gate: it keeps the fail-closed behaviour anchored in this endpoint rather
     * than depending on which guard method a future edit happens to call.
     * <p>
     * A database that is away fails this check first, with an unchecked exception:
     * that is a {@code 500} with {@code failureCode}, never an admission.
     */
    private String requireExistingConversationOwner(String conversationId, String failureCode) {
        try {
            return checkedConversationOwner(conversationId);
        } catch (WebApplicationException | SecurityException | IllegalArgumentException answered) {
            // Not found, denied, and an id that cannot be one: answers of their own.
            throw answered;
        } catch (RuntimeException e) {
            LOGGER.errorf(e, "Could not read conversation '%s' for an attachment operation", sanitize(conversationId));
            throw new InternalServerErrorException(Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                    .type(MediaType.APPLICATION_JSON)
                    .entity(Map.of("error", "The conversation could not be read. Please try again.", "code", failureCode))
                    .build(), e);
        }
    }

    private String checkedConversationOwner(String conversationId) {
        String owner = conversationAccessGuard.requireExistingConversationOwner(conversationId);
        try {
            ConversationDescriptor descriptor = conversationDescriptorStore.readDescriptor(conversationId, 0);
            if (descriptor == null) {
                throw new NotFoundException("Conversation '" + sanitize(conversationId) + "' not found");
            }
            // The guard's owner is the authoritative one: for a pre-v5.1.6 conversation
            // the descriptor records none and the guard resolves it from the memory.
            return owner != null ? owner : descriptor.getUserId();
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw new NotFoundException("Conversation '" + sanitize(conversationId) + "' not found");
        } catch (IResourceStore.ResourceStoreException e) {
            LOGGER.warnf("Could not verify conversation '%s' for an attachment operation: %s",
                    sanitize(conversationId), e.getMessage());
            throw new ForbiddenException("Access denied: unable to verify conversation");
        }
    }

    /**
     * On the request thread, whose token says which teams the caller is in: a
     * document the conversation opened from a team's library is not served any more
     * once its user has left that team.
     */
    private boolean withdrawGrantsOfTeamsLeft(String conversationId, String ownerUserId) {
        return teamGrantPruner == null || teamGrantPruner.beforeDownload(conversationId, ownerUserId);
    }

    /** When that could not be done, nothing is served. */
    private static Response grantsUnchecked() {
        return Response.status(Response.Status.SERVICE_UNAVAILABLE)
                .entity(Map.of("error", "Access to team documents could not be checked. Please try again.", "code", "UNAVAILABLE"))
                .build();
    }

    /**
     * What a client may attach on this server, for a file picker to check before it
     * sends anything. Sizes are those an upload can really have: capped by the HTTP
     * layer's body limit when that is lower than the configured one.
     *
     * @param maxSizeBytes
     *            the largest ordinary file
     * @param maxPerTurn
     *            how many files one message forwards; {@code 0}: no cap
     * @param largeMaxSizeBytes
     *            the largest file of a {@code largeMimeTypes} type; {@code 0} when
     *            large uploads are off or the HTTP layer cannot carry one
     * @param largeMimeTypes
     *            the types a large or fetched file may have; empty when large
     *            uploads are off
     * @param urlUploads
     *            whether {@code POST .../attachments/from-url} is available
     * @param maxJsonBodyBytes
     *            the largest request body an endpoint that takes files inline,
     *            base64-encoded in JSON, accepts (a group discussion's start);
     *            {@code 0} when unknown
     */
    public record AttachmentLimits(long maxSizeBytes, int maxPerTurn, long largeMaxSizeBytes, List<String> largeMimeTypes,
            boolean urlUploads, long maxJsonBodyBytes) {
    }

    @GET
    @Path("/attachment-limits")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(
               operationId = "getAttachmentLimits",
               summary = "What may be attached to a conversation",
               description = "The upload limits of this server, the same for every conversation: the largest ordinary file, the "
                       + "files one message forwards (0: no cap), the largest file and the types of a large upload (0 and none when "
                       + "large uploads are off), whether a document can be attached by URL and the largest request body an endpoint "
                       + "taking files inline accepts. Quotas are not included.")
    @APIResponse(responseCode = "200", description = "The limits.")
    public AttachmentLimits getAttachmentLimits() {
        long ordinary = reachable(maxUploadBytes, false);
        boolean largeOn = largeUploadsOn();
        long large = largeOn ? reachable(largeUploads.maxSizeBytes(), true) : 0;
        return new AttachmentLimits(ordinary, Math.max(0, maxPerTurn), large > ordinary ? large : 0,
                largeOn ? largeUploads.mimeTypes() : List.of(), largeOn && urlFetcher != null,
                bodyLimitGuard == null ? 0 : bodyLimitGuard.effectiveLimit());
    }

    private long reachable(long configuredBytes, boolean large) {
        return bodyLimitGuard == null ? Math.max(0, configuredBytes) : bodyLimitGuard.reachableUploadBytes(configuredBytes, large);
    }

    @POST
    @Path("/{conversationId}/attachments")
    @Consumes(MediaType.MULTIPART_FORM_DATA)
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(
               operationId = "uploadAttachment",
               summary = "Upload a file attachment",
               description = "Upload a binary file to attach to a conversation. "
                       + "Returns a storage reference usable in the "
                       + "'attachment_url' context field or via STORED content source.")
    @APIResponse(responseCode = "201", description = "Attachment stored. Response contains storageRef.")
    @APIResponse(responseCode = "400", description = "No file provided, file too large, MIME mismatch, or a quota.")
    @APIResponse(responseCode = "500", description = "Storage error (ATTACHMENT_UPLOAD_FAILED): the file was not refused and may be sent again.")
    public void uploadAttachment(
                                 @Parameter(description = "Conversation to attach the file to.")
                                 @PathParam("conversationId") String conversationId,
                                 @RestForm("file") FileUpload file,
                                 // Security note: tenantId is client-supplied and NOT
                                 // authenticated. It is sanitized (alphanumeric + dash/underscore,
                                 // max 64 chars) to prevent injection, but must not be used for
                                 // security-critical decisions (quota enforcement, data segregation)
                                 // until multi-tenancy auth wiring derives it from the principal.
                                 @Parameter(description = "Optional tenant identifier for multi-tenant isolation.")
                                 @QueryParam("tenantId") String tenantId,
                                 @Suspended AsyncResponse asyncResponse) {

        // On the request thread, before the async hop: the guard reads the caller's
        // SecurityIdentity, which is request-scoped.
        // The per-user quota counts against the conversation's OWNER — an admin
        // uploading into a user's conversation fills that user's quota, not their own.
        // The owner the guard resolved, not the descriptor's userId: a legacy
        // descriptor records none, and a null owner exempted the upload from the
        // per-user quota altogether.
        String ownerUserId = requireExistingConversationOwner(conversationId, UPLOAD_FAILED);

        CompletableFuture.runAsync(() -> {
            try {
                if (file == null || file.fileName() == null) {
                    asyncResponse.resume(Response.status(Response.Status.BAD_REQUEST)
                            .entity(Map.of("error", "No file provided"))
                            .build());
                    return;
                }

                // Sanitize optional tenantId
                String safeTenantId = sanitizeTenantId(tenantId);

                String fileName = file.fileName();
                // Null for a part without a type or with the generic one: the store then
                // records the type it detects, instead of refusing a PNG sent as
                // application/octet-stream as a mislabelled file.
                String mimeType = MimeValidator.declaredOrNull(file.contentType());

                // Early size guard — reject before reading into memory
                long fileSize = Files.size(file.uploadedFile());
                if (fileSize > maxUploadBytes && largeUploadsOn() && fileSize <= largeUploads.maxSizeBytes()) {
                    // WP-4.5: streamed from the temp file, never read into memory.
                    asyncResponse.resume(storeLarge(file.uploadedFile().toFile(), fileSize, mimeType, fileName, conversationId, safeTenantId,
                            ownerUserId));
                    return;
                }
                if (fileSize > maxUploadBytes) {
                    long limit = largeUploadsOn() ? largeUploads.maxSizeBytes() : maxUploadBytes;
                    LOGGER.warnf("Attachment rejected for conversation '%s': %s (%d bytes exceeds %d byte limit)",
                            sanitize(conversationId), sanitize(fileName), fileSize, limit);
                    asyncResponse.resume(Response.status(Response.Status.BAD_REQUEST)
                            .entity(Map.of(
                                    "error", String.format("File too large: %d bytes (max %d)", fileSize, limit),
                                    "code", "ATTACHMENT_TOO_LARGE"))
                            .build());
                    return;
                }

                byte[] bytes = Files.readAllBytes(file.uploadedFile());

                Attachment attachment = attachmentStore.store(
                        bytes, mimeType, fileName, conversationId, safeTenantId, ownerUserId);
                Response dropped = dropIfDeleted(attachment, conversationId);
                if (dropped != null) {
                    asyncResponse.resume(dropped);
                    return;
                }
                recordPageCount(attachment, bytes, ownerUserId);

                LOGGER.infof("Attachment uploaded for conversation '%s': %s (%s, %d bytes) → %s",
                        sanitize(conversationId), sanitize(fileName), attachment.mimeType(),
                        attachment.sizeBytes(), attachment.storageRef());

                asyncResponse.resume(Response.status(Response.Status.CREATED)
                        .entity(Map.of(
                                "storageRef", attachment.storageRef(),
                                "fileName", attachment.filename() != null ? attachment.filename() : "",
                                "mimeType", attachment.mimeType(),
                                "sizeBytes", attachment.sizeBytes(),
                                "conversationId", attachment.conversationId(),
                                // Uploads may be larger than what is inlined to the LLM: warn now,
                                // not silently at forward time. Oversize files remain retrievable
                                // via the readAttachment tool / download endpoint.
                                "forwardableInline", attachment.sizeBytes() <= maxForwardBytes))
                        .build());

            } catch (IAttachmentStore.AttachmentStoreException e) {
                asyncResponse.resume(notStored(e, conversationId));
            } catch (IOException e) {
                LOGGER.errorf(e, "Failed to read uploaded file for conversation '%s'",
                        sanitize(conversationId));
                asyncResponse.resume(Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                        .entity(Map.of(
                                "error", "Failed to process upload",
                                "code", UPLOAD_FAILED))
                        .build());
            } catch (Exception e) {
                LOGGER.errorf(e, "Unexpected error during attachment upload for conversation '%s'",
                        sanitize(conversationId));
                asyncResponse.resume(Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                        .entity(Map.of(
                                "error", "Internal error",
                                "code", UPLOAD_FAILED))
                        .build());
            }
        }, managedExecutor);
    }

    /**
     * The body of {@link #uploadAttachmentFromUrl}.
     *
     * @param url
     *            the file to fetch; {@code http} or {@code https}
     * @param fileName
     *            the name to store it under; {@code null}: the last segment of the
     *            URL's path
     */
    public record UrlUploadRequest(String url, String fileName) {
    }

    @POST
    @Path("/{conversationId}/attachments/from-url")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(
               operationId = "uploadAttachmentFromUrl",
               summary = "Attach a document fetched from a URL",
               description = "Fetches an http or https URL on the server and stores the file as an attachment of the conversation, "
                       + "as an upload would. Only when large uploads are on (eddi.attachments.large.max-size-bytes > 0); only the "
                       + "types in eddi.attachments.large.mime-types (PDF by default), judged by the file's first bytes, never by "
                       + "the response's Content-Type. Every hop is checked against the server's SSRF policy (no private, loopback, "
                       + "link-local or metadata addresses). At most eddi.attachments.large.max-concurrent-url-fetches-per-user "
                       + "fetches per user at a time.")
    @APIResponse(responseCode = "201", description = "Attachment stored. Response contains storageRef and, for a large file, the processing state.")
    @APIResponse(responseCode = "400", description = "Bad URL, a refused address, a failed or too large download, a type not accepted, or a quota.")
    @APIResponse(responseCode = "404", description = "Uploads by URL are not enabled on this server, or the conversation does not exist.")
    @APIResponse(responseCode = "429", description = "Another download from a URL is still running for this user.")
    @APIResponse(responseCode = "500", description = "Storage error (ATTACHMENT_UPLOAD_FAILED): the file was not refused and may be sent again.")
    @APIResponse(responseCode = "503", description = "The working disk space for large documents is in use.")
    public void uploadAttachmentFromUrl(
                                        @Parameter(description = "Conversation to attach the file to.")
                                        @PathParam("conversationId") String conversationId,
                                        UrlUploadRequest body,
                                        @Parameter(description = "Optional tenant identifier for multi-tenant isolation.")
                                        @QueryParam("tenantId") String tenantId,
                                        @Suspended AsyncResponse asyncResponse) {
        // On the request thread: the caller must own the conversation.
        String ownerUserId = requireExistingConversationOwner(conversationId, UPLOAD_FAILED);
        if (!largeUploadsOn() || urlFetcher == null) {
            asyncResponse.resume(Response.status(Response.Status.NOT_FOUND)
                    .entity(Map.of("error", "Uploads by URL are not enabled on this server", "code", "URL_UPLOAD_DISABLED")).build());
            return;
        }
        if (ownerUserId == null) {
            asyncResponse.resume(refused("An upload by URL counts against the conversation's user, and this conversation has none.",
                    "ATTACHMENT_REJECTED"));
            return;
        }
        URI uri;
        AttachmentUrlFetcher.Slot slot;
        try {
            uri = AttachmentUrlFetcher.parse(body != null ? body.url() : null);
            slot = urlFetcher.acquireSlot(ownerUserId);
        } catch (FetchRefused e) {
            asyncResponse.resume(fetchRefused(e));
            return;
        }
        String fileName = fileNameFor(body.fileName(), uri);
        String safeTenantId = sanitizeTenantId(tenantId);
        try {
            CompletableFuture.runAsync(() -> {
                // Answered only once the download is deleted and the slot given back, so
                // a client that retries at once is not refused by its own finished fetch.
                Response answer;
                try (slot; AttachmentUrlFetcher.Download download = urlFetcher.fetch(uri)) {
                    answer = storeDownloaded(download, fileName, conversationId, safeTenantId, ownerUserId);
                } catch (FetchRefused e) {
                    answer = fetchRefused(e);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    answer = Response.status(Response.Status.SERVICE_UNAVAILABLE)
                            .entity(Map.of("error", "The download was interrupted", "code", UPLOAD_FAILED)).build();
                } catch (Exception e) {
                    LOGGER.errorf(e, "Unexpected error during an attachment upload by URL for conversation '%s'", sanitize(conversationId));
                    answer = Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                            .entity(Map.of("error", "Internal error", "code", UPLOAD_FAILED)).build();
                }
                asyncResponse.resume(answer);
            }, managedExecutor);
        } catch (RuntimeException e) {
            // The executor refused the task: the slot is not held by anything.
            slot.close();
            throw e;
        }
    }

    private boolean largeUploadsOn() {
        return largeUploads != null && largeUploads.enabled();
    }

    /**
     * A downloaded file: at or below {@code eddi.attachments.max-size-bytes} it is
     * stored as any upload (in memory, inline, the conversation's quotas); above it
     * it takes the large path. Either way only a type the large path accepts, and
     * only while the conversation still exists: a download may take minutes, and
     * the store creates a record for any id, so a file stored after the
     * conversation was deleted (or its user erased) would never be deleted with it.
     */
    private Response storeDownloaded(AttachmentUrlFetcher.Download download, String fileName, String conversationId, String tenantId,
                                     String ownerUserId)
            throws IOException, IResourceStore.ResourceStoreException {
        if (!conversationExists(conversationId)) {
            LOGGER.infof("Conversation '%s' was deleted while a file was fetched for it; the file is dropped", sanitize(conversationId));
            return Response.status(Response.Status.NOT_FOUND)
                    .entity(Map.of("error", "The conversation was deleted while the file was being fetched", "code", "CONVERSATION_NOT_FOUND"))
                    .build();
        }
        long size = download.size();
        if (size < 1) {
            return refused("The downloaded file is empty.", "ATTACHMENT_REJECTED");
        }
        if (size > maxUploadBytes) {
            return storeLarge(download.path().toFile(), size, null, fileName, conversationId, tenantId, ownerUserId);
        }
        String detected = sniff(download.path().toFile());
        if (!largeUploads.allowsMime(detected)) {
            return typeRefused(detected);
        }
        try {
            byte[] bytes = Files.readAllBytes(download.path());
            Attachment attachment = attachmentStore.store(bytes, detected, fileName, conversationId, tenantId, ownerUserId);
            Response dropped = dropIfDeleted(attachment, conversationId);
            if (dropped != null) {
                return dropped;
            }
            recordPageCount(attachment, bytes, ownerUserId);
            LOGGER.infof("Attachment fetched by URL for conversation '%s': %s (%s, %d bytes) → %s", sanitize(conversationId),
                    sanitize(fileName), attachment.mimeType(), attachment.sizeBytes(), attachment.storageRef());
            return Response.status(Response.Status.CREATED).entity(attachmentBody(attachment, null)).build();
        } catch (IAttachmentStore.AttachmentStoreException e) {
            return notStored(e, conversationId);
        }
    }

    /**
     * Whether the conversation is still there, read from the primary: a replica may
     * not have seen its deletion yet.
     */
    private boolean conversationExists(String conversationId) throws IResourceStore.ResourceStoreException {
        try {
            return conversationDescriptorStore.readDescriptorFromPrimary(conversationId, 0) != null;
        } catch (IResourceStore.ResourceNotFoundException e) {
            return false;
        }
    }

    /**
     * The fence against a permanent delete that runs while a file is stored, asked
     * after the store committed: the delete records the conversation's tombstone
     * before it scans for attachments, so a file the scan could miss is committed
     * after the tombstone, and is removed here.
     *
     * @return {@code null} when the file stays; else the answer to send
     */
    private Response dropIfDeleted(Attachment attachment, String conversationId) {
        if (erasureGuard == null) {
            return null;
        }
        boolean deleted;
        boolean unknown = false;
        try {
            deleted = erasureGuard.isConversationErased(conversationId);
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not check whether conversation '%s' is being deleted; the uploaded file is removed: %s",
                    sanitize(conversationId), sanitize(e.getMessage()));
            deleted = true;
            unknown = true;
        }
        if (!deleted) {
            return null;
        }
        try {
            attachmentStore.delete(attachment.storageRef(), conversationId);
        } catch (IAttachmentStore.AttachmentStoreException | RuntimeException e) {
            LOGGER.errorf(e, "Attachment %s of conversation '%s', stored while the conversation was being deleted, could not be removed",
                    attachment.storageRef(), sanitize(conversationId));
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                    .entity(Map.of("error", "The conversation is being deleted and the uploaded file could not be removed",
                            "code", UPLOAD_FAILED))
                    .build();
        }
        if (unknown) {
            return Response.status(Response.Status.SERVICE_UNAVAILABLE)
                    .entity(Map.of("error", "The upload could not be verified; try again", "code", UPLOAD_FAILED))
                    .build();
        }
        LOGGER.infof("Conversation '%s' was deleted while a file was stored for it; the file is removed", sanitize(conversationId));
        return Response.status(Response.Status.NOT_FOUND)
                .entity(Map.of("error", "The conversation was deleted while the file was being stored", "code", "CONVERSATION_NOT_FOUND"))
                .build();
    }

    /**
     * The large path (WP-4.5): a file above {@code eddi.attachments.max-size-bytes}
     * and at most {@code eddi.attachments.large.max-size-bytes}, on disk already.
     * <ol>
     * <li>Its first bytes decide its type, which must be one of
     * {@code eddi.attachments.large.mime-types}; a declared type must be one too.
     * Nothing is reserved or stored for a file refused here.</li>
     * <li>It is streamed from the file into the store with
     * {@link QuotaMode#LARGE_PER_USER}: the store reserves the quota before the
     * first byte, checks the type again on the first bytes, computes the SHA-256
     * while the bytes stream, converts the reservation, and leaves nothing behind
     * on any failure. The file is never read into memory.</li>
     * <li>When the agent asks for it ({@code large.processOnUpload}), background
     * processing is requested; the answer carries the processing state.</li>
     * </ol>
     */
    private Response storeLarge(File file, long size, String declaredMime, String fileName, String conversationId, String tenantId,
                                String ownerUserId)
            throws IOException {
        if (ownerUserId == null) {
            return refused("A large upload counts against the conversation's user, and this conversation has none.", "ATTACHMENT_REJECTED");
        }
        String detected = sniff(file);
        if (!largeUploads.allowsMime(detected) || (declaredMime != null && !largeUploads.allowsMime(declaredMime))) {
            LOGGER.infof("Large attachment refused for conversation '%s': %s (declared %s, detected %s)", sanitize(conversationId),
                    sanitize(fileName), sanitize(declaredMime), detected);
            return typeRefused(detected);
        }
        Attachment attachment;
        try (InputStream in = Files.newInputStream(file.toPath())) {
            attachment = attachmentStore.store(in, size, detected, fileName, conversationId, tenantId, ownerUserId, null,
                    QuotaMode.LARGE_PER_USER);
        } catch (IAttachmentStore.AttachmentStoreException e) {
            return notStored(e, conversationId);
        }
        Response dropped = dropIfDeleted(attachment, conversationId);
        if (dropped != null) {
            return dropped;
        }
        LOGGER.infof("Large attachment uploaded for conversation '%s': %s (%s, %d bytes) → %s", sanitize(conversationId),
                sanitize(fileName), attachment.mimeType(), attachment.sizeBytes(), attachment.storageRef());
        return Response.status(Response.Status.CREATED).entity(attachmentBody(attachment, processingAfterUpload(attachment, conversationId,
                ownerUserId))).build();
    }

    /**
     * Requests background processing of a large upload when the conversation's
     * agent asks for it, else reports where it stands. Never fails the upload.
     */
    private Status processingAfterUpload(Attachment attachment, String conversationId, String ownerUserId) {
        if (documentProcessing == null) {
            return null;
        }
        try {
            if (uploadPolicy != null && agentProcessesOnUpload(conversationId)) {
                return documentProcessing.request(attachment.storageRef(), conversationId, ownerUserId);
            }
            return documentProcessing.status(attachment.storageRef());
        } catch (RuntimeException e) {
            LOGGER.debugf("The processing of a large upload could not be requested: %s", e.getClass().getSimpleName());
            return null;
        }
    }

    private boolean agentProcessesOnUpload(String conversationId) {
        try {
            ConversationDescriptor descriptor = conversationDescriptorStore.readDescriptor(conversationId, 0);
            if (descriptor == null || descriptor.getAgentResource() == null) {
                return false;
            }
            var agent = extractResourceId(descriptor.getAgentResource());
            return agent != null && uploadPolicy.processOnUpload(agent.getId(), agent.getVersion());
        } catch (IResourceStore.ResourceStoreException | IResourceStore.ResourceNotFoundException | RuntimeException e) {
            return false;
        }
    }

    /** What the upload endpoints answer for a stored attachment. */
    private Map<String, Object> attachmentBody(Attachment attachment, Status processing) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("storageRef", attachment.storageRef());
        body.put("fileName", attachment.filename() != null ? attachment.filename() : "");
        body.put("mimeType", attachment.mimeType());
        body.put("sizeBytes", attachment.sizeBytes());
        body.put("conversationId", attachment.conversationId());
        body.put("forwardableInline", attachment.sizeBytes() <= maxForwardBytes);
        if (processing != null) {
            body.put("processingState", processing.phase().label());
            body.put("processingMessage", processing.sentence());
        }
        return body;
    }

    /** The type the first bytes of {@code file} say it has. */
    private static String sniff(File file) throws IOException {
        byte[] head = new byte[StreamedUpload.SNIFF_BYTES];
        int filled;
        try (InputStream in = Files.newInputStream(file.toPath())) {
            filled = in.readNBytes(head, 0, head.length);
        }
        return MimeValidator.detectMime(filled == head.length ? head : Arrays.copyOf(head, filled));
    }

    private Response typeRefused(String detected) {
        return Response.status(Response.Status.BAD_REQUEST).entity(Map.of(
                "error", "A large or fetched file must be one of " + String.join(", ", largeUploads.mimeTypes()) + "; this one is "
                        + detected + " (judged by its first bytes)",
                "code", "ATTACHMENT_TYPE_NOT_ALLOWED")).build();
    }

    /**
     * The answer when the store took no file: {@code 400} with the store's reason
     * when it refused this one (a quota, the size, the content, or another upload
     * in the way), {@code 500} without one when the store itself failed: the file
     * is fine, and may be sent again.
     */
    private Response notStored(IAttachmentStore.AttachmentStoreException e, String conversationId) {
        if (e instanceof IAttachmentStore.AttachmentQuotaExceededException quota) {
            LOGGER.warnf("Attachment upload over the %s quota for conversation '%s': %s", quota.getScope(), sanitize(conversationId),
                    e.getMessage());
            meterRegistry.counter("eddi.attachments.quota.rejected", "scope", quota.getScope()).increment();
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", e.getMessage(), "code", "ATTACHMENT_REJECTED", "quota", quota.getScope())).build();
        }
        if (e instanceof IAttachmentStore.AttachmentRejectedException || e instanceof IAttachmentStore.AttachmentBusyException) {
            LOGGER.warnf("Attachment upload rejected for conversation '%s': %s", sanitize(conversationId), e.getMessage());
            return refused(e.getMessage(), "ATTACHMENT_REJECTED");
        }
        LOGGER.errorf(e, "Attachment store error storing an upload for conversation '%s'", sanitize(conversationId));
        return Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                .entity(Map.of("error", "Failed to store attachment", "code", UPLOAD_FAILED)).build();
    }

    private static Response refused(String message, String code) {
        return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", message, "code", code)).build();
    }

    private static Response fetchRefused(FetchRefused e) {
        return switch (e.reason()) {
            case USER_LIMIT -> busy(Response.Status.TOO_MANY_REQUESTS, e.getMessage());
            case DISK_BUDGET -> busy(Response.Status.SERVICE_UNAVAILABLE, e.getMessage());
            case REFUSED -> refused(e.getMessage(), "URL_UPLOAD_REFUSED");
        };
    }

    private static Response busy(Response.Status status, String message) {
        return Response.status(status).entity(Map.of("error", message, "code", "URL_UPLOAD_BUSY")).build();
    }

    /**
     * The caller's file name, or the last segment of the URL's path, or
     * {@code document}; never longer than 255 characters.
     */
    static String fileNameFor(String requested, URI uri) {
        String name = requested;
        if (name == null || name.isBlank()) {
            String path = uri.getPath();
            name = path == null ? null : path.substring(path.lastIndexOf('/') + 1);
        }
        if (name == null || name.isBlank()) {
            name = "document";
        }
        name = name.replaceAll("[\\\\/\\p{Cntrl}]", "_").strip();
        return name.length() > 255 ? name.substring(0, 255) : name;
    }

    @GET
    @Path("/{conversationId}/attachments")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(
               operationId = "listAttachments",
               summary = "List attachments for a conversation",
               description = "Returns metadata for all attachments stored against this conversation.")
    @APIResponse(responseCode = "200", description = "List of attachment metadata.")
    @APIResponse(responseCode = "500", description = "Storage error (ATTACHMENT_STORE_ERROR).")
    public void listAttachments(
                                @Parameter(description = "Conversation ID to list attachments for.")
                                @PathParam("conversationId") String conversationId,
                                @Suspended AsyncResponse asyncResponse) {
        requireExistingConversationOwner(conversationId, STORE_ERROR);

        CompletableFuture.runAsync(() -> {
            try {
                List<Attachment> attachments = attachmentStore.listByConversation(conversationId);
                asyncResponse.resume(Response.ok(attachments).build());
            } catch (Exception e) {
                LOGGER.errorf(e, "Failed to list attachments for conversation '%s'", sanitize(conversationId));
                asyncResponse.resume(Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                        .entity(Map.of("error", "Failed to list attachments", "code", STORE_ERROR)).build());
            }
        }, managedExecutor);
    }

    /**
     * {@code in} as the {@code size} bytes a response announces: it fails when it
     * ends before them, and never gives more, which a client would take for the
     * start of the next response.
     */
    private static InputStream exactly(InputStream in, long size) {
        return BlobStreams.whole(BlobStreams.limit(in, size), size);
    }

    private static void closeQuietly(InputStream in) {
        try {
            in.close();
        } catch (IOException e) {
            LOGGER.debugf("Could not close an attachment stream: %s", sanitize(e.getMessage()));
        }
    }

    /**
     * Reads one byte ahead: a store may notice only then that the bytes are gone,
     * and once the response has started, no error can be answered any more.
     */
    private static void requireFirstByte(PushbackInputStream in) throws IAttachmentStore.AttachmentStoreException {
        try {
            int first = in.read();
            if (first >= 0) {
                in.unread(first);
            }
        } catch (IOException | RuntimeException e) {
            throw new IAttachmentStore.AttachmentStoreException("The attachment's bytes could not be read", e);
        }
    }

    @GET
    @Path("/{conversationId}/attachments/{storageRef}")
    @Operation(
               operationId = "downloadAttachment",
               summary = "Download a single attachment",
               description = "Returns the raw bytes of one attachment, with their number in Content-Length. Access is checked against "
                       + "the owning conversation (owner or explicit grant); references are "
                       + "unguessable.")
    @APIResponse(responseCode = "200", description = "Attachment bytes with Content-Type and Content-Disposition.")
    @APIResponse(responseCode = "404", description = "Attachment not found, or not accessible to this conversation (the two are indistinguishable).")
    @APIResponse(responseCode = "500", description = "Storage error (ATTACHMENT_STORE_ERROR).")
    @APIResponse(responseCode = "503", description = "Access to team documents could not be checked (UNAVAILABLE); try again.")
    public void downloadAttachment(
                                   @Parameter(description = "Owning conversation ID.")
                                   @PathParam("conversationId") String conversationId,
                                   @Parameter(description = "Storage reference of the attachment.")
                                   @PathParam("storageRef") String storageRef,
                                   @Suspended AsyncResponse asyncResponse) {
        if (!withdrawGrantsOfTeamsLeft(conversationId, requireExistingConversationOwner(conversationId, STORE_ERROR))) {
            asyncResponse.resume(grantsUnchecked());
            return;
        }

        CompletableFuture.runAsync(() -> {
            // The stream of a large download is closed by the response once it is sent;
            // on any path that never sends it, it is closed here.
            InputStream streamed = null;
            boolean submitted = false;
            try {
                Attachment meta = attachmentStore.getMetadata(storageRef, conversationId);
                Object body;
                // -1: not known, no Content-Length is sent.
                long length;
                try {
                    byte[] bytes = attachmentStore.load(storageRef, conversationId);
                    body = bytes;
                    length = bytes.length;
                } catch (IAttachmentStore.AttachmentTooLargeForMemoryException aboveTheGuard) {
                    // Readable still: a guard lowered after the file was stored streams it.
                    length = meta.sizeBytes() > 0 ? meta.sizeBytes() : -1;
                    InputStream opened = attachmentStore.open(storageRef, conversationId);
                    PushbackInputStream in = new PushbackInputStream(length > 0 ? exactly(opened, length) : opened);
                    streamed = in;
                    requireFirstByte(in);
                    // A HEAD request gets the headers of a GET, and its body is never written.
                    asyncResponse.register((CompletionCallback) failure -> closeQuietly(in));
                    body = (StreamingOutput) out -> {
                        try (in) {
                            in.transferTo(out);
                        }
                    };
                }
                String downloadName = sanitizeContentDisposition(
                        meta.filename() != null ? meta.filename() : "attachment");
                Response.ResponseBuilder response = Response.ok(body)
                        .header("Content-Type", meta.mimeType() != null ? meta.mimeType() : "application/octet-stream")
                        .header("Content-Disposition", "attachment; filename=\"" + downloadName + "\"");
                if (length >= 0) {
                    // Streamed: when sending fails, the server may still end a chunked body
                    // properly, so only the length tells a client that bytes are missing.
                    // Loaded: the server adds the length to a GET by itself, not to a HEAD.
                    response.header("Content-Length", String.valueOf(length));
                }
                submitted = asyncResponse.resume(response.build());
            } catch (IAttachmentStore.AttachmentAccessDeniedException e) {
                // "Not yours" answers exactly as "does not exist" (404, same body), so a
                // prober cannot tell a reference that exists from one that does not.
                LOGGER.debugf("Attachment download denied for conversation '%s'", sanitize(conversationId));
                asyncResponse.resume(attachmentNotFound());
            } catch (IAttachmentStore.AttachmentNotFoundException e) {
                LOGGER.debugf("Attachment download not found for conversation '%s'", sanitize(conversationId));
                asyncResponse.resume(attachmentNotFound());
            } catch (IAttachmentStore.AttachmentStoreException e) {
                // A store/backend failure (not a missing blob) — surface as 500 and
                // log at ERROR so outages are not silently misreported as 404.
                LOGGER.errorf(e, "Attachment store error downloading attachment for conversation '%s'",
                        sanitize(conversationId));
                asyncResponse.resume(Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                        .entity(Map.of("error", "Failed to download attachment", "code", STORE_ERROR))
                        .build());
            } catch (Exception e) {
                LOGGER.errorf(e, "Failed to download attachment for conversation '%s'", sanitize(conversationId));
                asyncResponse.resume(Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                        .entity(Map.of("error", "Failed to download attachment", "code", STORE_ERROR)).build());
            } finally {
                if (streamed != null && !submitted) {
                    closeQuietly(streamed);
                }
            }
        }, managedExecutor);
    }

    /**
     * How long an upload waits for its page count, a free thread included: it is
     * done without one.
     */
    private static final Duration PAGE_COUNT_TIME = Duration.ofSeconds(15);

    /**
     * Records the page count of an uploaded PDF (WP-4.4a): the card rule compares
     * it with {@code large.thresholdPages} without loading the file, and an unknown
     * count leaves only the size to decide. The bytes are already in memory and
     * within {@code eddi.attachments.max-size-bytes}; the bounded extractor reads
     * them. Never fails the upload.
     */
    private void recordPageCount(Attachment attachment, byte[] bytes, String ownerUserId) {
        if (pageCounter == null || attachment == null || attachment.storageRef() == null || attachment.mimeType() == null
                || !attachment.mimeType().strip().toLowerCase(Locale.ROOT).startsWith("application/pdf")) {
            return;
        }
        try {
            int pages = pageCounter.countPages(bytes, Instant.now().plus(PAGE_COUNT_TIME), ownerUserId);
            if (pages > 0) {
                // what the file claims, which may be anything; no reader goes past the cap
                attachmentStore.setPageCount(attachment.storageRef(), Math.min(pages, PdfWindowReader.DEFAULT_MAX_PAGES));
            }
        } catch (AttachmentExtractionException | RuntimeException e) {
            LOGGER.debugf("The page count of an uploaded PDF could not be recorded: %s", e.getClass().getSimpleName());
        }
    }

    /**
     * One unit of a document's structure, as {@link #getStructure} returns it.
     *
     * @param id
     *            the unit's label under the deployment's split (e.g. {@code u3})
     */
    public record StructureUnit(String id, String title, int level, String parentId, int firstPage, int lastPage, int estimatedTokens) {
    }

    /**
     * One top-level section of a document's outline.
     */
    public record OutlineSection(String title, int firstPage, int lastPage) {
    }

    /**
     * What {@link #getStructure} returns. No storage reference: neither the file's
     * nor any of its derived parts'.
     *
     * @param pageCount
     *            the document's pages; {@code null} while unknown
     * @param state
     *            where its background processing stands: {@code not_started},
     *            {@code queued}, {@code running}, {@code ready}, {@code partial},
     *            {@code failed}, {@code cancelled} or {@code unavailable}
     * @param message
     *            the same in one sentence
     * @param failedWindows
     *            page windows that could not be read ({@code w<first>-<last>})
     * @param outline
     *            the top-level sections, when known
     * @param units
     *            the units under the deployment's split, when the structure is
     *            stored; empty otherwise
     */
    public record StructureResponse(String fileName, String mimeType, long sizeBytes, Integer pageCount, String state, String message,
            int pagesDone, Integer pagesTotal, List<String> failedWindows, List<OutlineSection> outline, List<StructureUnit> units) {
    }

    @GET
    @Path("/{conversationId}/attachments/{storageRef}/structure")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(
               operationId = "getAttachmentStructure",
               summary = "Structure and processing state of a PDF attachment",
               description = "Returns where the background reading of a PDF stands (state, pages read) and, once it is stored, "
                       + "its outline and units. Reads only what is stored: never opens the file. Access is checked against the "
                       + "conversation (owner or explicit grant). The response carries no storage reference.")
    @APIResponse(responseCode = "200", description = "The structure and processing state.")
    @APIResponse(responseCode = "400", description = "The attachment is not a PDF.")
    @APIResponse(responseCode = "404", description = "Attachment not found, or not accessible to this conversation (the two are indistinguishable).")
    @APIResponse(responseCode = "500", description = "Storage error (ATTACHMENT_STORE_ERROR).")
    @APIResponse(responseCode = "503", description = "Access to team documents could not be checked (UNAVAILABLE); try again.")
    public void getStructure(
                             @Parameter(description = "Conversation the attachment belongs to or is granted to.")
                             @PathParam("conversationId") String conversationId,
                             @Parameter(description = "Storage reference of the attachment.")
                             @PathParam("storageRef") String storageRef,
                             @Suspended AsyncResponse asyncResponse) {
        // On the request thread: the caller must own the conversation.
        if (!withdrawGrantsOfTeamsLeft(conversationId, requireExistingConversationOwner(conversationId, STORE_ERROR))) {
            asyncResponse.resume(grantsUnchecked());
            return;
        }

        CompletableFuture.runAsync(() -> {
            try {
                // The store decides whether this conversation may read the file (owner or
                // grant); the job store below is asked only after that.
                String root = attachmentStore.rootOf(storageRef, conversationId);
                if (root == null || root.isBlank()) {
                    asyncResponse.resume(attachmentNotFound());
                    return;
                }
                Attachment meta = attachmentStore.getMetadata(root, conversationId);
                if (meta == null) {
                    asyncResponse.resume(attachmentNotFound());
                    return;
                }
                if (meta.mimeType() == null || !meta.mimeType().strip().toLowerCase(Locale.ROOT).startsWith("application/pdf")) {
                    asyncResponse.resume(Response.status(Response.Status.BAD_REQUEST)
                            .entity(Map.of("error", "Only a PDF has a structure", "code", "NOT_A_PDF")).build());
                    return;
                }
                asyncResponse.resume(Response.ok(structureOf(root, conversationId, meta)).build());
            } catch (IAttachmentStore.AttachmentAccessDeniedException | IAttachmentStore.AttachmentNotFoundException e) {
                LOGGER.debugf("Attachment structure not available for conversation '%s'", sanitize(conversationId));
                asyncResponse.resume(attachmentNotFound());
            } catch (IAttachmentStore.AttachmentStoreException e) {
                LOGGER.errorf(e, "Attachment store error reading a structure for conversation '%s'", sanitize(conversationId));
                asyncResponse.resume(Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                        .entity(Map.of("error", "Failed to read the attachment structure", "code", STORE_ERROR)).build());
            } catch (Exception e) {
                LOGGER.errorf(e, "Failed to read an attachment structure for conversation '%s'", sanitize(conversationId));
                asyncResponse.resume(Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                        .entity(Map.of("error", "Failed to read the attachment structure", "code", STORE_ERROR)).build());
            }
        }, managedExecutor);
    }

    /**
     * The structure of a root the conversation may read: its processing state and
     * whatever structure is stored. Builds no structure and copies no reference.
     */
    private StructureResponse structureOf(String root, String conversationId, Attachment meta) throws IAttachmentStore.AttachmentStoreException {
        Status status = documentProcessing != null ? documentProcessing.status(root) : null;
        Integer pageCount = attachmentStore.pageCount(root, conversationId);
        List<OutlineSection> outline = List.of();
        List<StructureUnit> units = List.of();
        if (documentStructureService != null) {
            try {
                Optional<DocumentManifest> manifest = documentStructureService.availableManifest(root, conversationId,
                        documentStructureService.deploymentSplit());
                if (manifest.isPresent()) {
                    units = manifest.get().units().stream().map(u -> new StructureUnit(u.id(), u.title(), u.level(), u.parentId(),
                            u.firstPage(), u.lastPage(), u.estimatedTokens())).toList();
                    outline = manifest.get().units().stream().filter(u -> u.parentId() == null)
                            .map(u -> new OutlineSection(u.title(), u.firstPage(), u.lastPage())).toList();
                    pageCount = pageCount != null && pageCount > 0 ? pageCount : manifest.get().pageCount();
                } else {
                    Optional<OutlinePart> part = documentStructureService.availableOutline(root, conversationId);
                    if (part.isPresent()) {
                        if (part.get().sections() != null) {
                            outline = part.get().sections().stream().map(s -> new OutlineSection(s.title(), s.firstPage(), s.lastPage()))
                                    .toList();
                        }
                        pageCount = pageCount != null && pageCount > 0 ? pageCount : part.get().pageCount();
                    }
                }
            } catch (RuntimeException e) {
                LOGGER.debugf("No stored structure for an attachment of conversation '%s': %s", sanitize(conversationId),
                        e.getClass().getSimpleName());
            }
        }
        String state = status != null ? status.phase().label() : DocumentProcessing.Phase.UNAVAILABLE.label();
        String message = status != null ? status.sentence() : "the processing state is not known on this server.";
        return new StructureResponse(meta.filename(), meta.mimeType(), meta.sizeBytes(), pageCount != null && pageCount > 0 ? pageCount : null,
                state, message, status != null ? status.pagesDone() : 0, status != null ? status.pagesTotal() : null,
                status != null ? status.failedWindows() : List.of(), outline, units);
    }

    @DELETE
    @Path("/{conversationId}/attachments/{storageRef}")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(
               operationId = "deleteAttachment",
               summary = "Delete a single attachment",
               description = "Removes one attachment. Restricted to the owning conversation.")
    @APIResponse(responseCode = "200", description = "Attachment deleted.")
    @APIResponse(responseCode = "404", description = "Attachment not found, or not accessible to this conversation (the two are indistinguishable).")
    @APIResponse(responseCode = "500", description = "Storage error (ATTACHMENT_STORE_ERROR).")
    public void deleteAttachment(
                                 @Parameter(description = "Owning conversation ID.")
                                 @PathParam("conversationId") String conversationId,
                                 @Parameter(description = "Storage reference of the attachment.")
                                 @PathParam("storageRef") String storageRef,
                                 @Suspended AsyncResponse asyncResponse) {
        requireExistingConversationOwner(conversationId, STORE_ERROR);

        CompletableFuture.runAsync(() -> {
            try {
                boolean deleted = attachmentStore.delete(storageRef, conversationId);
                if (deleted) {
                    asyncResponse.resume(Response.ok(Map.of(
                            "storageRef", storageRef, "deleted", true)).build());
                } else {
                    asyncResponse.resume(attachmentNotFound());
                }
            } catch (IAttachmentStore.AttachmentAccessDeniedException e) {
                LOGGER.debugf("Attachment delete denied for conversation '%s'", sanitize(conversationId));
                asyncResponse.resume(attachmentNotFound());
            } catch (Exception e) {
                LOGGER.errorf(e, "Failed to delete attachment for conversation '%s'", sanitize(conversationId));
                asyncResponse.resume(Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                        .entity(Map.of("error", "Failed to delete attachment", "code", STORE_ERROR)).build());
            }
        }, managedExecutor);
    }

    @DELETE
    @Path("/{conversationId}/attachments")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(
               operationId = "deleteAttachments",
               summary = "Delete all attachments for a conversation",
               description = "Removes all stored attachments for a conversation (GDPR erasure).")
    @APIResponse(responseCode = "200", description = "Attachments deleted.")
    @APIResponse(responseCode = "500", description = "Storage error (ATTACHMENT_STORE_ERROR).")
    public void deleteAttachments(
                                  @Parameter(description = "Conversation ID to delete attachments for.")
                                  @PathParam("conversationId") String conversationId,
                                  @Suspended AsyncResponse asyncResponse) {
        requireExistingConversationOwner(conversationId, STORE_ERROR);

        CompletableFuture.runAsync(() -> {
            try {
                long deleted = attachmentStore.deleteByConversation(conversationId);
                asyncResponse.resume(Response.ok(Map.of(
                        "conversationId", conversationId,
                        "deletedCount", deleted)).build());
            } catch (Exception e) {
                LOGGER.errorf(e, "Failed to delete attachments for conversation '%s'", sanitize(conversationId));
                asyncResponse.resume(Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                        .entity(Map.of("error", "Failed to delete attachments", "code", STORE_ERROR)).build());
            }
        }, managedExecutor);
    }

    /**
     * Sanitize the optional tenant ID parameter: if it doesn't match the allowed
     * pattern, treat it as absent (null).
     */
    private static String sanitizeTenantId(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            return null;
        }
        if (!TENANT_ID_PATTERN.matcher(tenantId).matches()) {
            LOGGER.warnf("Rejected invalid tenantId: '%s'", sanitize(tenantId));
            return null;
        }
        return tenantId;
    }

    /**
     * The one answer for an attachment that is missing and for one the conversation
     * may not touch: same status, same body, nothing that names an owner or echoes
     * the reference.
     */
    private static Response attachmentNotFound() {
        return Response.status(Response.Status.NOT_FOUND)
                .entity(Map.of("error", "Attachment not found", "code", "ATTACHMENT_NOT_FOUND"))
                .build();
    }

    /**
     * Strip characters that could break out of the quoted
     * {@code Content-Disposition} filename or inject headers (quotes, backslashes,
     * control characters).
     */
    private static String sanitizeContentDisposition(String filename) {
        String cleaned = filename.replaceAll("[\"\\\\\\r\\n]", "_").trim();
        return cleaned.isEmpty() ? "attachment" : cleaned;
    }
}
