/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.rest.interceptors;

import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IDescriptorStore;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.descriptor.model.ConversationDescriptor;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.descriptors.model.ResourceDescriptor;
import ai.labs.eddi.engine.org.OrgRequest;
import ai.labs.eddi.engine.org.OrgResolutionException;
import ai.labs.eddi.engine.security.spaces.DescriptorAccess;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.utils.RestUtilities;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.UriInfo;
import jakarta.ws.rs.ext.Provider;
import org.jboss.logging.Logger;

import java.net.URI;
import java.util.Date;

import static ai.labs.eddi.configs.descriptors.IRestDocumentDescriptorStore.DESCRIPTOR_STORE_PATH;
import static ai.labs.eddi.configs.descriptors.ResourceUtilities.createDocumentDescriptor;
import static ai.labs.eddi.engine.exception.SneakyThrow.sneakyThrow;
import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * @author ginccc
 */

@Provider
public class DocumentDescriptorFilter implements ContainerResponseFilter {

    /**
     * Root of every export/import/sync endpoint — see {@link #isBackupEndpoint}.
     */
    private static final String BACKUP_PATH_PREFIX = "backup";

    private final IDocumentDescriptorStore documentDescriptorStore;
    private final IConversationDescriptorStore conversationDescriptorStore;
    private final ResourceAccessGuard resourceAccessGuard;
    private final OrgRequest orgRequest;

    private static final Logger log = Logger.getLogger(DocumentDescriptorFilter.class);

    @Inject
    UriInfo uriInfo;

    @Inject
    public DocumentDescriptorFilter(IDocumentDescriptorStore documentDescriptorStore, IConversationDescriptorStore conversationDescriptorStore,
            ResourceAccessGuard resourceAccessGuard, OrgRequest orgRequest) {
        this.documentDescriptorStore = documentDescriptorStore;
        this.conversationDescriptorStore = conversationDescriptorStore;
        this.resourceAccessGuard = resourceAccessGuard;
        this.orgRequest = orgRequest;
    }

    @Override
    public void filter(ContainerRequestContext contextRequest, ContainerResponseContext contextResponse) {
        int httpStatus = contextResponse.getStatus();
        var method = contextRequest.getMethod();
        if (httpStatus < 200 || httpStatus >= 300 || !(isPUT(method) || isPATCH(method) || isPOST(method) || isDELETE(method))) {
            return; // nothing to write, so no org to resolve
        }
        // a response filter runs after the resource method, outside its org binding
        // (plan §6.2)
        try {
            orgRequest.runBound(() -> writeDescriptors(contextRequest, contextResponse));
        } catch (OrgResolutionException e) {
            // The request resolves the same way every time, so an org-plane resource
            // method that succeeded had an org. No org means a platform-plane endpoint,
            // which writes no descriptors; the response it already committed stands.
            log.debugf("No org for %s %s; no descriptors to write", method, sanitize(uriInfo.getPath()));
        }
    }

    @SuppressWarnings("unchecked")
    private void writeDescriptors(ContainerRequestContext contextRequest, ContainerResponseContext contextResponse) {
        try {
            int httpStatus = contextResponse.getStatus();

            if (httpStatus < 200 || httpStatus >= 300) {
                return;
            }

            // Backup writes their own descriptors and must not be second-guessed here.
            // Import and sync call the configuration stores in-process, so nothing they
            // write passes through this filter; they keep the descriptors in step
            // themselves (RestImportService.createNewAgent,
            // UpgradeExecutor.bumpDescriptor).
            // What does reach this filter is their *own* answer, and a sync that
            // upgraded an existing agent answers 201 with that agent's new-version URI
            // — which looked exactly like a creation. The branch below then tried to
            // create a second descriptor under an id that already had one, and the
            // duplicate key turned a sync that had already written everything
            // correctly into a 500.
            if (isBackupEndpoint(uriInfo.getPath())) {
                return;
            }

            var invokedHttpMethod = contextRequest.getMethod();
            if ((isPUT(invokedHttpMethod) || isPATCH(invokedHttpMethod) || isPOST(invokedHttpMethod) || isDELETE(invokedHttpMethod))) {

                String resourceLocationUri = contextResponse.getHeaderString(HttpHeaders.LOCATION);
                if (resourceLocationUri != null) {
                    if (resourceLocationUri.contains("://")) {
                        URI createdResourceURI = URI.create(resourceLocationUri);
                        IResourceStore.IResourceId resourceId = RestUtilities.extractResourceId(createdResourceURI);

                        if (isPOST(invokedHttpMethod)) {
                            // the resource was created successfully
                            if (httpStatus == 201) {
                                if (isResourceIdValid(resourceId) && !resourceLocationUri.startsWith("eddi://ai.labs.conversation")) {
                                    try {
                                        documentDescriptorStore.readDescriptor(resourceId.getId(), resourceId.getVersion());
                                    } catch (IResourceStore.ResourceNotFoundException e) {
                                        // The only place a configuration descriptor is born, and therefore the only
                                        // place ownership can be stamped without every store having to remember to.
                                        documentDescriptorStore.createDescriptor(resourceId.getId(), resourceId.getVersion(),
                                                resourceAccessGuard.stampNewDescriptor(createDocumentDescriptor(createdResourceURI)),
                                                ChangeKind.CREATE);
                                    }
                                }
                            }

                            return;
                        }

                        if ((isPUT(invokedHttpMethod) || isPATCH(invokedHttpMethod)) && !isDescriptorStore(uriInfo.getPath())
                                && isResourceIdValid(resourceId) && !alreadyAdvanced(resourceLocationUri, resourceId)) {
                            var descriptorStore = getDescriptorStore(resourceLocationUri);
                            var resourceDescriptor = (ResourceDescriptor) descriptorStore.readDescriptor(resourceId.getId(),
                                    resourceId.getVersion() - 1);
                            resourceDescriptor.setLastModifiedOn(new Date(System.currentTimeMillis()));
                            resourceDescriptor.setResource(createNewVersionOfResource(resourceDescriptor.getResource(), resourceId.getVersion()));
                            // Carrying the descriptor object forward already carries ownership with it. The
                            // index is rebuilt anyway so that a descriptor written before this feature
                            // acquires one the first time it is touched, letting an existing deployment
                            // converge without waiting for the backfill migration.
                            if (resourceDescriptor instanceof DocumentDescriptor documentDescriptor) {
                                DescriptorAccess.rebuildIndex(documentDescriptor);
                            }
                            updateDescriptor(resourceLocationUri, resourceId.getId(), resourceId.getVersion() - 1, resourceDescriptor);
                        }
                    }
                }

                if (isDELETE(invokedHttpMethod) && addressesResourceItself(uriInfo.getPath())) {
                    URI deletedResource = pathAndVersionOnly(uriInfo.getRequestUri());
                    var descriptorStore = getDescriptorStore(deletedResource.getPath());
                    IResourceStore.IResourceId resourceId = RestUtilities.extractResourceId(deletedResource);
                    if (isResourceIdValid(resourceId)) {
                        ResourceDescriptor resourceDescriptor = (ResourceDescriptor) descriptorStore.readDescriptor(resourceId.getId(),
                                resourceId.getVersion());
                        // Only the descriptor of the resource this DELETE addressed. Path depth
                        // alone also matches DELETE /spacestore/variables/{key}, and a key spelled
                        // like another owner's configuration id marked THAT descriptor deleted.
                        URI described = resourceDescriptor.getResource();
                        if (described == null || described.getPath() == null || deletedResource.getPath().endsWith(described.getPath())) {
                            // RestVersionInfo has normally flagged it already and recorded the
                            // delete; repeating the write must not record a second one.
                            boolean alreadyDeleted = resourceDescriptor.isDeleted();
                            resourceDescriptor.setDeleted(true);
                            markDeleted(deletedResource.getPath(), resourceId.getId(), resourceId.getVersion(), resourceDescriptor,
                                    alreadyDeleted ? ChangeKind.NONE : ChangeKind.DELETE);
                        }
                    }
                }
            }
        } catch (IResourceStore.ResourceNotFoundException e) {
            log.debug(e.getLocalizedMessage(), e);
            throw new NotFoundException(e.getLocalizedMessage());
        } catch (IResourceStore.ResourceModifiedException e) {
            log.debug(e.getLocalizedMessage(), e);
            throw new BadRequestException(e.getLocalizedMessage());
        } catch (Exception e) {
            throw sneakyThrow(e);
        }
    }

    /**
     * Reduces a request URI to its path plus the {@code version} parameter — the
     * only parts the resource handler authorized.
     * <p>
     * {@link RestUtilities#extractResourceId} reads the last {@code /}-segment of
     * the whole string, query included, so {@code DELETE
     * /outputstore/outputsets/{a}?x=/{b}&version=1} picked {@code b} — a resource
     * the caller was never checked against — and marked <em>its</em> descriptor
     * deleted.
     */
    static URI pathAndVersionOnly(URI requestUri) {
        String version = null;
        String query = requestUri.getRawQuery();
        if (query != null) {
            for (String pair : query.split("&")) {
                if (pair.startsWith("version=")) {
                    version = pair.substring("version=".length());
                    break;
                }
            }
        }
        String path = requestUri.getRawPath();
        return URI.create(version == null ? path : path + "?version=" + version);
    }

    /**
     * Whether the store already moved the descriptor on to this version
     * ({@link IDocumentDescriptorStore#advanceDescriptor}), as one that records its
     * update for in-process callers too does. Moving it again would fail on the
     * stale version and record the update twice.
     */
    private boolean alreadyAdvanced(String resourceLocationUri, IResourceStore.IResourceId resourceId)
            throws IResourceStore.ResourceStoreException {
        if (isConversationResource(resourceLocationUri)) {
            return false;
        }
        try {
            return IDocumentDescriptorStore.describesAtLeast(documentDescriptorStore.readCurrentDescriptor(resourceId.getId()),
                    resourceId.getVersion());
        } catch (IResourceStore.ResourceNotFoundException e) {
            return false;
        }
    }

    @SuppressWarnings("rawtypes")
    /**
     * Writes the next descriptor version through the store that owns it: a
     * configuration descriptor write records an {@link ChangeKind#UPDATE} in the
     * change log, a conversation descriptor write records nothing.
     */
    private void updateDescriptor(String resourceUri, String id, Integer fromVersion, ResourceDescriptor descriptor)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException {
        if (isConversationResource(resourceUri)) {
            conversationDescriptorStore.updateDescriptor(id, fromVersion, (ConversationDescriptor) descriptor);
        } else {
            documentDescriptorStore.updateDescriptor(id, fromVersion, (DocumentDescriptor) descriptor, ChangeKind.UPDATE);
        }
    }

    /**
     * {@link #updateDescriptor} for the deleted flag, rewritten in place, recording
     * {@code kind}.
     */
    private void markDeleted(String resourceUri, String id, Integer version, ResourceDescriptor descriptor, ChangeKind kind)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        if (isConversationResource(resourceUri)) {
            conversationDescriptorStore.setDescriptor(id, version, (ConversationDescriptor) descriptor);
        } else {
            documentDescriptorStore.setDescriptor(id, version, (DocumentDescriptor) descriptor, kind);
        }
    }

    private static boolean isConversationResource(String uri) {
        return uri.contains("conversation");
    }

    private IDescriptorStore getDescriptorStore(String createdResourceURIString) {
        IDescriptorStore descriptorStore;
        if (isConversationResource(createdResourceURIString)) {
            descriptorStore = conversationDescriptorStore;
        } else {
            descriptorStore = documentDescriptorStore;
        }
        return descriptorStore;
    }

    private static URI createNewVersionOfResource(final URI resource, Integer version) {
        String resourceURIString = resource.toString();
        if (resourceURIString.contains("version")) {
            resourceURIString = resourceURIString.substring(0, resourceURIString.lastIndexOf("=") + 1);
            resourceURIString += version;
        } else {
            resourceURIString += "?version=" + version;
        }

        return URI.create(resourceURIString);
    }

    private static boolean isDescriptorStore(String uriPath) {
        return uriPath != null && uriPath.startsWith(DESCRIPTOR_STORE_PATH);
    }

    /**
     * Whether this response came from {@code /backup/**} — export, import or live
     * sync.
     * <p>
     * Matched with and without a leading slash because {@code UriInfo.getPath()} is
     * relative to the application root and JAX-RS implementations differ on whether
     * they keep the separator.
     */
    static boolean isBackupEndpoint(String uriPath) {
        if (uriPath == null) {
            return false;
        }
        String path = uriPath.startsWith("/") ? uriPath.substring(1) : uriPath;
        return path.equals(BACKUP_PATH_PREFIX) || path.startsWith(BACKUP_PATH_PREFIX + "/");
    }

    /**
     * Whether a request path addresses a configuration resource itself —
     * {@code {store}/{collection}/{id}} — rather than something beneath one.
     * <p>
     * A DELETE deeper than that removes a sub-resource, not the configuration, and
     * its last segment is not a configuration id. {@code DELETE
     * /ragstore/rags/{id}/sources/{sourceId}/files/{fileId}?version=1} ends in a
     * 32-hex file id that {@link RestUtilities#extractResourceId} accepts, so the
     * descriptor lookup ran on it after the file was already gone — and answered a
     * completed delete with a 400 ("hexString has 24 characters") on MongoDB, or a
     * 404 wherever the lookup merely misses.
     */
    static boolean addressesResourceItself(String uriPath) {
        if (uriPath == null) {
            return false;
        }
        String path = uriPath.startsWith("/") ? uriPath.substring(1) : uriPath;
        if (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return !path.isEmpty() && path.split("/").length == 3;
    }

    private static boolean isPUT(String resourceMethod) {
        return HttpMethod.PUT.equalsIgnoreCase(resourceMethod);
    }

    private static boolean isPATCH(String resourceMethod) {
        return HttpMethod.PATCH.equalsIgnoreCase(resourceMethod);
    }

    private static boolean isPOST(String resourceMethod) {
        return HttpMethod.POST.equalsIgnoreCase(resourceMethod);
    }

    private static boolean isDELETE(String resourceMethod) {
        return HttpMethod.DELETE.equalsIgnoreCase(resourceMethod);
    }

    private static boolean isResourceIdValid(IResourceStore.IResourceId resourceId) {
        return resourceId != null && resourceId.getId() != null && resourceId.getVersion() > 0;
    }
}
