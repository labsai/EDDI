/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.descriptors.rest;

import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.configs.descriptors.ConfigResourceTypes;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.IRestDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.OperatorMarker;
import ai.labs.eddi.configs.patch.PatchInstruction;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.descriptors.model.SimpleDocumentDescriptor;
import ai.labs.eddi.utils.RestUtilities;
import ai.labs.eddi.utils.PageBounds;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.jboss.logging.Logger;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * @author ginccc
 */

@ApplicationScoped
@OrgBound
public class RestDocumentDescriptorStore implements IRestDocumentDescriptorStore {
    private final IDocumentDescriptorStore documentDescriptorStore;
    private final ResourceAccessGuard accessGuard;
    private final ConfigResourceTypes configTypes;

    private static final Logger log = Logger.getLogger(RestDocumentDescriptorStore.class);

    @Inject
    public RestDocumentDescriptorStore(IDocumentDescriptorStore documentDescriptorStore, ResourceAccessGuard accessGuard,
            ConfigResourceTypes configTypes) {
        this.documentDescriptorStore = documentDescriptorStore;
        this.accessGuard = accessGuard;
        this.configTypes = configTypes;
    }

    /**
     * Refuses a listing that is not of one configuration type.
     * <p>
     * The type is matched as a prefix of the resource URI, so a blank type listed
     * every descriptor in the collection and {@code ai.labs.conversation} listed
     * conversations — searchable by their owner's user id. This endpoint is the
     * cross-<em>configuration</em> listing; conversations have their own, owner
     * filtered, at {@code /conversationstore/conversations}.
     */
    private void requireConfigType(String type) {
        if (!configTypes.isConfigType(type)) {
            throw new BadRequestException("'type' must name a configuration resource type, one of " + configTypes.types());
        }
    }

    /**
     * Answers "not found" for an id whose descriptor is not a configuration
     * descriptor — a conversation, above all. Its descriptor lives in the same
     * collection but has fields this API does not model, so reading it here
     * disclosed it and writing it back stripped its owner. Decided against the
     * current descriptor, before any access check, so the answer is the same for
     * every caller and says nothing about what the id is.
     */
    private void requireConfigDescriptor(String id) {
        if (id == null || id.isBlank()) {
            return; // the operation fails on its own terms
        }
        DocumentDescriptor current;
        try {
            current = documentDescriptorStore.readCurrentDescriptor(id);
        } catch (IResourceStore.ResourceNotFoundException e) {
            return; // the operation answers its own 404
        } catch (IResourceStore.ResourceStoreException e) {
            log.error(e.getLocalizedMessage(), e);
            throw new InternalServerErrorException(e.getLocalizedMessage(), e);
        }
        if (current != null && !configTypes.isConfigDescriptor(current)) {
            throw new NotFoundException("No configuration resource with id " + id);
        }
    }

    @Override
    public List<DocumentDescriptor> readDescriptors(String type, String filter, Integer index, Integer limit, String space, String ownership) {
        requireConfigType(type);
        PageBounds.require(index, limit);
        try {
            // The cross-resource listing: it takes the descriptor type as a query
            // parameter rather than deriving it from a store, which makes it the one
            // endpoint that can enumerate every configuration type in the deployment. It
            // has to carry the caller's scope for the same reason each typed store does.
            List<DocumentDescriptor> descriptors = documentDescriptorStore.readDescriptors(type, filter, index, limit, false,
                    accessGuard.listingScope(space, ownership));
            accessGuard.redactAllForCaller(descriptors);
            return descriptors;
        } catch (IResourceStore.ResourceStoreException e) {
            log.error(e.getLocalizedMessage(), e);
            throw new InternalServerErrorException(e.getLocalizedMessage(), e);
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw new NotFoundException(e.getLocalizedMessage(), e);
        }
    }

    @Override
    public DocumentDescriptor readDescriptor(String id, Integer version) {
        // The level is decided against the CURRENT descriptor and carried into the
        // redaction below, because the version being read may be an older one whose
        // recorded owner and grants predate a transfer or a re-share.
        requireConfigDescriptor(id);
        AccessLevel callerLevel = accessGuard.requireAccess(id, AccessLevel.VIEW, "resource");
        try {
            // Redaction mutates in place; the return value is deliberately unused so the
            // response can never become whatever a decorator (or a test double) returns.
            DocumentDescriptor descriptor = documentDescriptorStore.readDescriptor(id, version);
            accessGuard.redactUnlessOwner(descriptor, callerLevel);
            return descriptor;
        } catch (IResourceStore.ResourceStoreException e) {
            log.error(e.getLocalizedMessage(), e);
            throw new InternalServerErrorException(e.getLocalizedMessage(), e);
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw new NotFoundException(e.getLocalizedMessage(), e);
        }
    }

    @Override
    public SimpleDocumentDescriptor readSimpleDescriptor(String id, @Parameter(name = "version", required = true, example = "1") Integer version) {
        DocumentDescriptor documentDescriptor = readDescriptor(id, version);
        return new SimpleDocumentDescriptor(documentDescriptor.getName(), documentDescriptor.getDescription());
    }

    /**
     * Applies a partial update to a descriptor.
     * <p>
     * <b>SET merges.</b> Only the fields the patch actually carries are written;
     * everything else is left alone. This endpoint calls itself "Partial update"
     * and used to assign both fields unconditionally, so a caller sending just
     * {@code description} — exactly what the documentation describes — wiped the
     * descriptor's {@code name} and got a 204 for it. The agent then rendered as
     * unnamed everywhere it was listed, and recovering it meant knowing to re-send
     * both fields.
     * <p>
     * <b>DELETE clears.</b> With no document, or one naming no fields, it clears
     * both, as before; when the document names fields, it clears exactly those.
     */
    @Override
    public void patchDescriptor(String id, Integer version, PatchInstruction<DocumentDescriptor> patchInstruction) {
        // A body that is not the PatchInstruction wrapper deserialises to an
        // instruction
        // with a null operation, which used to be dereferenced — a client-side shape
        // error surfaced as a 500 error page naming a line of Java. Say what was
        // expected instead.
        // Renaming somebody else's agent is a modification of it, even though the
        // configuration document is untouched — the name is what everyone identifies it
        // by in every listing. A conversation is not a configuration resource: its
        // descriptor carries its owner, and writing it back through this shape
        // dropped it — so it is refused before anything is read for writing.
        requireConfigDescriptor(id);
        accessGuard.requireAccess(id, AccessLevel.EDIT, "resource");

        if (patchInstruction == null || patchInstruction.getOperation() == null) {
            throw new BadRequestException("A patch body must be a PatchInstruction: "
                    + "{\"operation\":\"SET|DELETE\",\"document\":{\"name\":\"…\",\"description\":\"…\"}}");
        }
        requireOnlyNameAndDescription(patchInstruction.getDocument());
        if (patchInstruction.getOperation() == PatchInstruction.PatchOperation.SET) {
            requireMayWriteMarker(id, patchInstruction.getDocument());
        }

        try {
            version = patchTargetVersion(id, version);
            DocumentDescriptor patch = patchInstruction.getDocument();
            boolean set = patchInstruction.getOperation() == PatchInstruction.PatchOperation.SET;
            if (set && patch == null) {
                throw new BadRequestException("A SET patch must carry a 'document' with the fields to update.");
            }

            documentDescriptorStore.modifyDescriptor(id, version, stored -> {
                if (set) {
                    if (patch.getName() != null) {
                        stored.setName(patch.getName());
                    }
                    if (patch.getDescription() != null) {
                        stored.setDescription(patch.getDescription());
                    }
                } else {
                    boolean namesFields = patch != null && (patch.getName() != null || patch.getDescription() != null);
                    if (!namesFields || patch.getName() != null) {
                        stored.setName("");
                    }
                    if (!namesFields || patch.getDescription() != null) {
                        stored.setDescription("");
                    }
                }
                // Name/description only; ownership is untouched here. The index is rebuilt so
                // a descriptor predating it converges on this write rather than waiting for
                // the backfill migration.
                accessGuard.stampModification(stored);
                return stored;
            }, ChangeKind.RENAME);
        } catch (IResourceStore.ResourceModifiedException e) {
            // A PUT on the resource moved the descriptor on after patchTargetVersion.
            throw conflict("The descriptor of '" + id + "' moved on while it was being patched; nothing was changed. Re-read and patch again.");
        } catch (IResourceStore.ResourceStoreException e) {
            log.error(e.getLocalizedMessage(), e);
            throw new InternalServerErrorException(e.getLocalizedMessage(), e);
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw new NotFoundException(e.getLocalizedMessage(), e);
        }
    }

    /**
     * Refuses a description carrying the Platform Operator's marker to anyone but
     * an administrator ({@link OperatorMarker}). Sending back the description that
     * is stored already is not refused: the Manager's rename sends name and
     * description together, so an editor the operator is shared with could not
     * rename it otherwise, and it gives no agent a marker it did not have.
     */
    private void requireMayWriteMarker(String id, DocumentDescriptor patch) {
        if (patch == null || !OperatorMarker.isIn(patch.getDescription()) || accessGuard.mayWriteOperatorMarker()) {
            return;
        }
        try {
            DocumentDescriptor current = documentDescriptorStore.readCurrentDescriptor(id);
            if (current != null && patch.getDescription().equals(current.getDescription())) {
                return;
            }
        } catch (IResourceStore.ResourceNotFoundException | IResourceStore.ResourceStoreException e) {
            log.debugf("No stored description to compare for %s: %s", sanitize(id), e.getMessage());
        }
        throw new WebApplicationException(OperatorMarker.REFUSAL, Response.status(Response.Status.FORBIDDEN)
                .entity(OperatorMarker.REFUSAL)
                .type(MediaType.TEXT_PLAIN)
                .build());
    }

    /**
     * Refuses a patch whose document sets anything besides {@code name} and
     * {@code description}.
     * <p>
     * Those two are all this endpoint applies, and everything else used to be
     * dropped with a 204 — so a client sending {@code visibility: "private"} was
     * told the change had gone through while the resource stayed exactly as visible
     * as before. A declared field counts as set when it is non-null
     * ({@code deleted}, a primitive, when it is {@code true}): none of the others
     * has a deserialisation default, so a body that does not mention them leaves
     * them null, and every in-process caller builds its patch from an empty
     * descriptor. A key the model does not declare at all counts as set too — see
     * {@link DocumentDescriptor#unmodeledFields()}. The answer names each field and
     * says where it is changed instead.
     */
    private static void requireOnlyNameAndDescription(DocumentDescriptor patch) {
        if (patch == null) {
            return; // SET answers its own 400; DELETE without a document clears both
        }
        Set<String> declared = new LinkedHashSet<>();
        addIfSet(declared, "resource", patch.getResource());
        addIfSet(declared, "createdBy", patch.getCreatedBy());
        addIfSet(declared, "createdOn", patch.getCreatedOn());
        addIfSet(declared, "lastModifiedBy", patch.getLastModifiedBy());
        addIfSet(declared, "lastModifiedOn", patch.getLastModifiedOn());
        addIfSet(declared, "deleted", patch.isDeleted() ? Boolean.TRUE : null);
        addIfSet(declared, "originId", patch.getOriginId());
        addIfSet(declared, "syncedVersion", patch.getSyncedVersion());
        addIfSet(declared, "ownerId", patch.getOwnerId());
        addIfSet(declared, "spaceId", patch.getSpaceId());
        addIfSet(declared, "visibility", patch.getVisibility());
        addIfSet(declared, "grants", patch.getGrants());
        addIfSet(declared, "accessIndex", patch.getAccessIndex());
        Set<String> unmodeled = patch.unmodeledFields();
        if (declared.isEmpty() && unmodeled.isEmpty()) {
            return;
        }

        List<String> named = new ArrayList<>(declared);
        // Keys the model does not declare are the caller's own text: sanitised,
        // shortened and capped before they are echoed.
        unmodeled.stream().limit(MAX_ECHOED_UNMODELED_FIELDS).map(key -> "'" + sanitize(abbreviate(key)) + "'").forEach(named::add);
        if (unmodeled.size() > MAX_ECHOED_UNMODELED_FIELDS) {
            named.add((unmodeled.size() - MAX_ECHOED_UNMODELED_FIELDS) + " more");
        }

        String shares = "/descriptorstore/descriptors/{id}/shares";
        StringBuilder message = new StringBuilder("This PATCH changes only name and description, but the document also sets ")
                .append(String.join(", ", named)).append(", so nothing was changed. Send only name and/or description.");
        if (declared.contains("visibility")) {
            message.append(" To change visibility: PUT ").append(shares).append("/visibility?visibility=private|space|internal|published.");
        }
        if (declared.contains("spaceId")) {
            message.append(" To move the resource to another of your spaces: PUT ").append(shares).append("/space?spaceId=….");
        }
        if (declared.contains("ownerId")) {
            message.append(" To transfer ownership (administrators): PUT ").append(shares).append("/owner?ownerId=….");
        }
        if (declared.contains("grants")) {
            message.append(" To share or stop sharing: POST or DELETE ").append(shares).append("?subject=….");
        }
        if (declared.contains("deleted")) {
            message.append(" To delete the resource: DELETE it on its own store.");
        }
        if (declared.stream().anyMatch(MAINTAINED_FIELDS::contains)) {
            message.append(" ").append(String.join(", ", MAINTAINED_FIELDS)).append(" are maintained by EDDI and cannot be set.");
        }
        if (!unmodeled.isEmpty()) {
            message.append(" Quoted names are not descriptor fields.");
        }
        throw new BadRequestException(message.toString());
    }

    /** How many undeclared keys a refusal names before it counts the rest. */
    private static final int MAX_ECHOED_UNMODELED_FIELDS = 10;

    private static final int MAX_ECHOED_FIELD_NAME_LENGTH = 64;

    /** Fields EDDI writes itself; no endpoint sets them. In wire order. */
    private static final List<String> MAINTAINED_FIELDS = List.of("resource", "createdBy", "createdOn", "lastModifiedBy", "lastModifiedOn",
            "originId", "syncedVersion", "accessIndex");

    private static void addIfSet(Set<String> fields, String field, Object value) {
        if (value != null) {
            fields.add(field);
        }
    }

    private static String abbreviate(String key) {
        return key.length() <= MAX_ECHOED_FIELD_NAME_LENGTH ? key : key.substring(0, MAX_ECHOED_FIELD_NAME_LENGTH) + "…";
    }

    /**
     * The descriptor version a patch addressed at {@code version} must write.
     * <p>
     * A name is metadata of the resource, so a patch belongs on the current
     * descriptor. Addressing an older version used to rewrite that history row -
     * or, before the store wrote history rows at all, nothing - and answer 204
     * either way, so a rename from a stale tab silently went nowhere. It is a 409
     * now. Descriptor versions drift from resource versions (a merge import bumps
     * one before the other), so the version of the resource the current descriptor
     * points at is accepted as naming the current descriptor too; that is the
     * number every client holds.
     */
    private Integer patchTargetVersion(String id, Integer version)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        IResourceStore.IResourceId current = documentDescriptorStore.getCurrentResourceId(id);
        if (version == null || current == null || current.getVersion() == null || current.getVersion().equals(version)) {
            return version;
        }
        DocumentDescriptor currentDescriptor = documentDescriptorStore.readDescriptor(id, current.getVersion());
        IResourceStore.IResourceId live = currentDescriptor == null || currentDescriptor.getResource() == null
                ? null
                : RestUtilities.extractResourceId(currentDescriptor.getResource());
        if (live != null && live.getVersion() != null && live.getVersion().equals(version)) {
            return current.getVersion();
        }
        String message = "Version " + version + " of '" + id + "' is not its current version; patch the current version ("
                + (live != null && live.getVersion() != null ? live.getVersion() : current.getVersion()) + ").";
        throw conflict(message);
    }

    private static WebApplicationException conflict(String message) {
        return new WebApplicationException(message, Response.status(Response.Status.CONFLICT)
                .entity(message)
                .type(MediaType.TEXT_PLAIN)
                .build());
    }
}
