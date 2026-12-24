/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rest;

import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.configs.IRestVersionInfo;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.patch.ConfigJsonPatcher;
import ai.labs.eddi.engine.security.spaces.AccessScope;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.datastore.AbstractResourceStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.utils.PageBounds;
import ai.labs.eddi.utils.RestUtilities;
import ai.labs.eddi.utils.RuntimeUtilities;
import org.jboss.logging.Logger;

import jakarta.ws.rs.core.Response;
import java.net.URI;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

import static ai.labs.eddi.engine.exception.SneakyThrow.sneakyThrow;
import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * The shared CRUD body behind all sixteen configuration resource types.
 *
 * <h3>This is where the authoring surface is guarded</h3> Every
 * {@code IRest*Store} delegates its list / read / update / delete here, so one
 * {@link ResourceAccessGuard} covers all sixteen types rather than each store
 * remembering to check. MCP tools that hold an injected facade inherit it
 * through the same beans; MCP tools that resolve a store through
 * {@code IRestInterfaceFactory} make a loopback HTTP call instead and are
 * subject to the endpoint's checks, not this object's.
 * <p>
 * The engine deliberately does <em>not</em> pass through this class: since the
 * runtime/authoring split, {@code ResourceClientLibrary.getResource} and the
 * runtime store services read {@link IResourceStore} directly. A conversation
 * turn runs under the chatting user's identity, and requiring them to own the
 * agent's configuration would break every shared agent.
 *
 * @author ginccc
 */
public class RestVersionInfo<T> implements IRestVersionInfo {
    private static final Logger LOGGER = Logger.getLogger(RestVersionInfo.class);

    private final String resourceURI;
    private final IResourceStore<T> resourceStore;
    protected final IDocumentDescriptorStore documentDescriptorStore;
    private final ResourceAccessGuard accessGuard;
    private final String resourceTypeLabel;

    public RestVersionInfo(String resourceURI, IResourceStore<T> resourceStore, IDocumentDescriptorStore documentDescriptorStore,
            ResourceAccessGuard accessGuard) {
        this.resourceURI = resourceURI;
        this.resourceStore = resourceStore;
        this.documentDescriptorStore = documentDescriptorStore;
        this.accessGuard = accessGuard;
        this.resourceTypeLabel = toResourceTypeLabel(resourceURI);
    }

    /**
     * "ai.labs.agent" reads as noise in a 403 body; "agent" does not. Falls back to
     * the raw descriptor type if the URI is not in the expected shape.
     */
    private static String toResourceTypeLabel(String resourceURI) {
        String type = RestUtilities.extractDescriptorType(resourceURI);
        if (type == null || type.isBlank()) {
            return "resource";
        }
        int lastDot = type.lastIndexOf('.');
        return lastDot >= 0 && lastDot < type.length() - 1 ? type.substring(lastDot + 1) : type;
    }

    /**
     * The descriptors of the resources <em>this</em> store owns, restricted to what
     * the caller may see.
     * <p>
     * Prefer this over {@link #readDescriptors(String, String, Integer, Integer)}:
     * the descriptor type is derived from the store's own {@code resourceURI}, so a
     * listing can never silently query a namespace the store does not write to.
     */
    public List<DocumentDescriptor> readDescriptors(String filter, Integer index, Integer limit) {
        return readDescriptors(RestUtilities.extractDescriptorType(resourceURI), filter, index, limit);
    }

    /**
     * As {@link #readDescriptors(String, Integer, Integer)}, narrowed to one space.
     * <p>
     * The narrowing happens in the query for the same reason the access predicate
     * does: filtering a page after the fact returns short pages, and page 2 of
     * "everything" is not page 2 of "this space". It can only ever remove rows —
     * see {@link AccessScope#withinSpace}.
     */
    public List<DocumentDescriptor> readDescriptors(String filter, Integer index, Integer limit, String space) {
        return readDescriptors(filter, index, limit, space, null);
    }

    /**
     * As {@link #readDescriptors(String, Integer, Integer, String)}, further
     * narrowed by who owns the resource — see {@link AccessScope#withOwnership}. An
     * ownership value other than {@code mine}, {@code shared} or blank is a 400.
     */
    public List<DocumentDescriptor> readDescriptors(String filter, Integer index, Integer limit, String space, String ownership) {
        return readDescriptors(RestUtilities.extractDescriptorType(resourceURI), filter, index, limit,
                accessGuard.listingScope(space, ownership));
    }

    public List<DocumentDescriptor> readDescriptors(String type, String filter, Integer index, Integer limit) {
        return readDescriptors(type, filter, index, limit, accessGuard.listingScope());
    }

    private List<DocumentDescriptor> readDescriptors(String type, String filter, Integer index, Integer limit,
                                                     AccessScope scope) {
        // A page is a page: ?limit=2147483647 used to return every descriptor at once.
        PageBounds.require(index, limit);
        try {
            // Filtered in the query rather than on the returned page: post-filtering
            // returns short pages and forces the scan-budgeted back-fill that conversation
            // listing has to do, where no such predicate exists.
            List<DocumentDescriptor> descriptors = documentDescriptorStore.readDescriptors(type, filter, index, limit, false,
                    scope);
            // The scope decides WHICH rows come back; this decides how much of each row a
            // non-owner gets to read. Without it every listing serialises the grant list.
            accessGuard.redactAllForCaller(descriptors);
            return descriptors;
        } catch (IResourceStore.ResourceStoreException | IResourceStore.ResourceNotFoundException e) {
            throw sneakyThrow(e);
        }
    }

    /**
     * Asserts the caller may read this resource. Exposed for the stores whose read
     * methods bypass {@link #read} because they take extra filter arguments —
     * {@code RestOutputStore.readOutputSet} and
     * {@code RestDictionaryStore.readExpressions} among them — so those cannot be
     * left unguarded by accident.
     */
    public void requireViewAccess(String id) {
        accessGuard.requireAccess(id, AccessLevel.VIEW, resourceTypeLabel);
    }

    @Override
    public void requireCurrentVersionAccess(String id) {
        requireViewAccess(id);
    }

    /** Asserts the caller may modify this resource. */
    public void requireEditAccess(String id) {
        accessGuard.requireAccess(id, AccessLevel.EDIT, resourceTypeLabel);
    }

    /**
     * Asserts the caller may delete or re-share this resource.
     * <p>
     * {@link #delete} applies this itself, but a cascading delete tears down
     * referenced resources <em>before</em> deleting the resource named in the
     * request — so a cascade must check first, or an unauthorised caller destroys
     * the graph on the way to being refused.
     */
    public void requireOwnAccess(String id) {
        accessGuard.requireAccess(id, AccessLevel.OWN, resourceTypeLabel);
    }

    public Response create(T document) {
        RuntimeUtilities.checkNotNull(document, "document");

        try {
            IResourceStore.IResourceId resourceId = resourceStore.create(document);
            URI createdUri = RestUtilities.createURI(resourceURI, resourceId.getId(), versionQueryParam, resourceId.getVersion());
            return Response.created(createdUri).location(createdUri)
                    .header("X-Resource-URI", createdUri.toString()).build();
        } catch (IResourceStore.ResourceStoreException e) {
            throw sneakyThrow(e);
        }
    }

    /**
     * Creates a new resource and returns the {@link IResourceStore.IResourceId}
     * directly, bypassing the JAX-RS {@link Response} wrapper entirely.
     * <p>
     * For in-process callers (CDI direct calls, import service, duplicate
     * operations) that want the id and version, not an HTTP envelope to unwrap
     * again. It is <em>not</em> a workaround for {@code Response.getLocation()}:
     * that works for {@code eddi://} URIs, as
     * {@code RestWorkflowStoreCrudTest.duplicateDeepCopyWithParserDictionaries}
     * demonstrates against the real JAX-RS {@code RuntimeDelegate}.
     *
     * @param document
     *            the resource to create
     * @return the created resource's ID and version
     */
    public IResourceStore.IResourceId createDocument(T document) {
        RuntimeUtilities.checkNotNull(document, "document");

        try {
            return resourceStore.create(document);
        } catch (IResourceStore.ResourceStoreException e) {
            throw sneakyThrow(e);
        }
    }

    public T read(String id, Integer version) {
        RuntimeUtilities.checkNotNull(id, "id");
        RuntimeUtilities.checkNotNull(version, "version");
        RuntimeUtilities.checkNotNegative(version, "version");

        // Checked against the CURRENT descriptor, not the addressed version: ownership
        // and sharing belong to the resource, so reading an old version of a resource
        // that was since re-shared must not be decided against stale sharing.
        requireViewAccess(id);

        // After the access check, and by the same rule update/delete follow: version 0
        // means "current". Reading it literally made GET ?version=0 a 404 while
        // PUT ?version=0 and DELETE ?version=0 acted on the current version, so no
        // single convention worked across the three verbs.
        version = validateParameters(id, version);

        try {
            return resourceStore.read(id, version);
        } catch (IResourceStore.ResourceNotFoundException | IResourceStore.ResourceStoreException e) {
            throw sneakyThrow(e);
        }
    }

    public Response update(String id, Integer version, T document) {
        requireEditAccess(id);
        version = validateParameters(id, version);
        RuntimeUtilities.checkNotNull(document, "document");

        try {
            Integer newVersion = resourceStore.update(id, version, document);
            URI newResourceUri = RestUtilities.createURI(resourceURI, id, versionQueryParam, newVersion);
            return Response.ok().location(newResourceUri).build();
        } catch (IResourceStore.ResourceStoreException | IResourceStore.ResourceModifiedException | IResourceStore.ResourceNotFoundException e) {
            throw sneakyThrow(e);
        }
    }

    /**
     * Applies an RFC 6902 JSON Patch to version {@code version} of a stored
     * document and stores the result as a new version — {@link #update}'s contract,
     * reached by describing the change instead of re-sending the document.
     * <p>
     * Everything {@link #update} enforces still applies, because it is what this
     * calls: edit access, the version check (a stale {@code version} is the same
     * {@code 409} with the current resource URI), the store write, and the
     * {@code Location} of the new version. On top of that the patched document is
     * parsed strictly ({@link ConfigJsonPatcher}) and then run through
     * {@code validator}, which is the store's own pre-write check — the one its
     * {@code PUT} runs — so nothing a {@code PUT} would refuse is storable here. A
     * patch is applied to the stored document as the REST mapper serialises it,
     * which is exactly what a {@code GET} of that version returns, references and
     * all, and never needs the caller to hold a copy.
     *
     * @param validator
     *            the store's pre-write validation. Returns a response to refuse
     *            with (which is returned as-is), or {@code null} to proceed; it may
     *            instead throw
     * @throws jakarta.ws.rs.BadRequestException
     *             (400) for a body that is not a patch, an operation that fails — a
     *             {@code test} that does not hold, a path that does not resolve —
     *             or a patched document the model rejects
     */
    public Response patch(String id, Integer version, String patchBody, Class<T> type, ConfigJsonPatcher patcher,
                          Function<T, Response> validator) {
        return patch(id, version, patchBody, type, patcher, Set.of(), validator);
    }

    /**
     * {@link #patch(String, Integer, String, Class, ConfigJsonPatcher, Function)}
     * for a store whose redacted read skips {@code readSkippedPaths} — the patch
     * must judge credential relocation by the same rules that read applies.
     */
    public Response patch(String id, Integer version, String patchBody, Class<T> type, ConfigJsonPatcher patcher,
                          Set<String> readSkippedPaths, Function<T, Response> validator) {
        requireEditAccess(id);
        version = validateParameters(id, version);
        // Before the patch is applied rather than only when the store write fails:
        // a patch is meaningful against the version it was written for, and applying
        // it to anything else is how a lost update starts. The same 409 either way.
        requireCurrentVersion(id, version);

        T current;
        try {
            current = resourceStore.read(id, version);
        } catch (IResourceStore.ResourceNotFoundException | IResourceStore.ResourceStoreException e) {
            throw sneakyThrow(e);
        }

        // Read unredacted so an unchanged credential survives the write, but applied so
        // a caller whose reads are redacted cannot copy or move a credential into a
        // field they can read back - see ConfigJsonPatcher.apply.
        T patched = patcher.apply(current, patchBody, type, !accessGuard.isAdmin(), readSkippedPaths);
        Response refusal = validator != null ? validator.apply(patched) : null;
        if (refusal != null) {
            return refusal;
        }
        return update(id, version, patched);
    }

    public Response delete(String id, Integer version) {
        return delete(id, version, false);
    }

    /**
     * Deleting requires {@link AccessLevel#OWN}, not {@code EDIT}.
     * <p>
     * A teammate sharing a space gets {@code EDIT}, so they can change a
     * colleague's agent but not remove it. Deletion and re-sharing both change who
     * can reach the resource at all, and both stay with whoever made it — plus
     * administrators, whom {@code seesEverything()} admits.
     */
    public Response delete(String id, Integer version, boolean permanent) {
        return delete(id, version, permanent, false);
    }

    /**
     * {@link #delete(String, Integer, boolean)} with the in-use guard's override.
     *
     * @param force
     *            delete a workflow an agent lists, or a configuration a workflow
     *            uses, anyway (the endpoint's {@code force} query parameter)
     */
    public Response delete(String id, Integer version, boolean permanent, boolean force) {
        accessGuard.requireAccess(id, AccessLevel.OWN, resourceTypeLabel);
        version = validateParameters(id, version);
        if (permanent) {
            // Before the in-use check, which needs the live version to be the one
            // addressed (see below): a stale claim is refused with nothing touched.
            requireCurrentVersion(id, version);
        }
        // 409 while an agent still lists this workflow or a workflow step still points
        // at this configuration, unless force. Refused before anything is touched. A
        // permanent delete removes every stored version, so all of them are checked,
        // not only those up to the version the request names.
        // The newest version is read only when the check will run (a guarded type, no
        // force): a store error there must not fail a delete that never needed it.
        boolean checked = !force && resourceURI != null && ResourceInUseGuard.isGuarded(resourceURI);
        ResourceInUseGuard.requireUnusedOrForced(resourceURI, id, permanent && checked ? newestStoredVersion(id, version) : version, permanent,
                force);

        try {
            if (permanent) {
                // A permanent delete is ID-scoped — deleteAllPermanently drops every
                // version and every history row — while `version` used to be accepted
                // and then ignored on this branch. That made DELETE ?version=1
                // &permanent=true from a stale tab erase a resource that is at v2,
                // with no 409 anywhere, which is precisely the check the soft path
                // gets for free from HistorizedResourceStore.delete. Refuse the stale
                // claim before anything is destroyed (checked above, before the in-use
                // check).
                resourceStore.deleteAllPermanently(id);
                // Flagged at the DESCRIPTOR's current version, not at the version the
                // request addressed: descriptors outlive the resource (see below), so
                // flagging a history row left the current descriptor saying
                // deleted=false and the listing still showing a resource whose every
                // version had just been erased.
                markDescriptorDeleted(id, currentDescriptorVersion(id, version), ChangeKind.DELETE_PERMANENT);
            } else {
                resourceStore.delete(id, version);
                // Resolved the same way as the permanent branch, and for the same
                // reason: descriptor versions advance independently of the resource's
                // (DocumentDescriptorFilter bumps them on metadata edits), so a
                // resource at v2 whose descriptor has moved to v4 had its v2 descriptor
                // row flagged while the CURRENT v4 row stayed deleted=false — the
                // phantom listing this flagging exists to remove, surviving on the soft
                // path because only the permanent one resolved the descriptor.
                markDescriptorDeleted(id, currentDescriptorVersion(id, version), ChangeKind.DELETE);
            }
            return Response.ok().build();
        } catch (IResourceStore.ResourceStoreException | IResourceStore.ResourceModifiedException | IResourceStore.ResourceNotFoundException e) {
            throw sneakyThrow(e);
        }
    }

    /**
     * The in-use refusal of a permanent delete without {@code force}, for a caller
     * that removes something else before it deletes.
     */
    public void requireUnusedByAnyVersion(String id, Integer version) {
        if (resourceURI != null && ResourceInUseGuard.isGuarded(resourceURI)) {
            ResourceInUseGuard.requireUnusedOrForced(resourceURI, id, newestStoredVersion(id, version), true, false);
        }
    }

    /**
     * Refuses a permanent delete addressed at anything but the resource's live
     * version.
     *
     * <p>
     * A resource with no live version at all is <em>allowed</em> through: purging
     * the history left behind by a soft delete is the documented two-step flow, and
     * there is no current version for the request to be stale against.
     * </p>
     *
     * <p>
     * Raises the 409 {@link RestUtilities#createConflictException} builds, carrying
     * the current resource URI, when the resource is live at a different version.
     * </p>
     */
    private void requireCurrentVersion(String id, Integer version) {
        IResourceStore.IResourceId current;
        try {
            current = resourceStore.getCurrentResourceId(id);
        } catch (IResourceStore.ResourceNotFoundException e) {
            return;
        }
        // A null answer means the same thing the exception does — no live version —
        // and some store implementations report it that way. Dereferencing it here
        // would NPE in the middle of a destructive operation.
        if (current == null || current.getVersion() == null) {
            return;
        }
        if (!current.getVersion().equals(version)) {
            throw RestUtilities.createConflictException(resourceURI, current);
        }
    }

    /**
     * The newest version of {@code id} the store holds, a soft-deleted one
     * included: what {@code deleteAllPermanently} would remove up to. After a soft
     * delete the history can hold versions above the one a request names.
     * {@code null} when nothing is stored (nothing to check);
     * {@code addressedVersion} for a store that cannot say.
     *
     * @throws jakarta.ws.rs.WebApplicationException
     *             503 {@code IN_USE_CHECK_FAILED} when the store cannot answer, as
     *             for a failed in-use lookup: without the bound there is no check
     */
    Integer newestStoredVersion(String id, Integer addressedVersion) {
        if (!(resourceStore instanceof AbstractResourceStore<?> store)) {
            return addressedVersion;
        }
        try {
            return store.getNewestVersionIncludingDeleted(id);
        } catch (IResourceStore.ResourceNotFoundException e) {
            return null;
        } catch (RuntimeException e) {
            throw ResourceInUseGuard.newestVersionUnknown(resourceURI, id, e);
        }
    }

    /**
     * The version the resource's descriptor currently lives at, falling back to
     * {@code addressedVersion} when there is no descriptor row to ask.
     */
    private Integer currentDescriptorVersion(String id, Integer addressedVersion) {
        try {
            return documentDescriptorStore.getCurrentResourceId(id).getVersion();
        } catch (Exception e) {
            return addressedVersion;
        }
    }

    /**
     * Flags the resource's descriptor as deleted, here rather than only in
     * {@code DocumentDescriptorFilter}.
     *
     * <p>
     * That filter is a JAX-RS {@code ContainerResponseFilter}, so it runs for an
     * HTTP DELETE and for nothing else. Every in-process delete — the agent
     * cascade, the workflow cascade, the orphan purge — reaches the store through a
     * direct CDI call and never touched a descriptor, while the store layer itself
     * (neither {@code deleteAllPermanently} nor {@code HistorizedResourceStore
     * .delete}) touches one either. The result: a cascade-deleted rule set kept
     * {@code deleted=false}, so {@code readDescriptors(includeDeleted=false)} still
     * listed it, opening it answered 404, and the orphan scan kept re-reporting
     * resources it had already purged. Marking it at this level makes the two paths
     * converge; the filter then repeats the same idempotent write on the HTTP path.
     * </p>
     *
     * <p>
     * The descriptor is <em>flagged</em>, never removed, even for
     * {@code permanent=true}. {@code documentDescriptorStore.deleteAllDescriptor}
     * would be the tidier cleanup, but on the HTTP path
     * {@code DocumentDescriptorFilter} runs after this and reads the descriptor
     * back — a missing row there becomes a {@code NotFoundException}, so erasing it
     * would answer 404 to a delete that in fact succeeded.
     * </p>
     *
     * <p>
     * Best-effort by design: the resource IS gone by the time we get here, so a
     * descriptor that cannot be updated must not turn a completed delete into an
     * error response.
     * </p>
     */
    private void markDescriptorDeleted(String id, Integer version, ChangeKind kind) {
        try {
            DocumentDescriptor descriptor = documentDescriptorStore.readDescriptor(id, version);
            // A permanent delete of a resource that was soft-deleted before still
            // writes, so that it is recorded: the flag is already set, the change is not.
            if (descriptor != null && (!descriptor.isDeleted() || kind == ChangeKind.DELETE_PERMANENT)) {
                descriptor.setDeleted(true);
                documentDescriptorStore.setDescriptor(id, version, descriptor, kind);
            }
        } catch (Exception e) {
            // id is a path parameter and the store message quotes it back, so both are
            // sanitized before they reach the log: a newline in either would otherwise
            // forge a log record (CWE-117).
            LOGGER.warnf("Deleted %s '%s' (v%s) but could not flag its descriptor as deleted: %s", resourceTypeLabel, sanitize(id), version,
                    sanitize(e.getMessage()));
        }
    }

    public Integer validateParameters(String id, Integer version) {
        RuntimeUtilities.checkNotNull(id, "id");
        RuntimeUtilities.checkNotNull(version, "version");
        RuntimeUtilities.checkNotNegative(version, "version");

        if (version == 0) {
            version = getCurrentVersion(id);
        }
        return version;
    }

    @Override
    public String getResourceURI() {
        return resourceURI;
    }

    @Override
    public IResourceStore.IResourceId getCurrentResourceId(String id) throws IResourceStore.ResourceNotFoundException {
        return resourceStore.getCurrentResourceId(id);
    }
}
