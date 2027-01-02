/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.rest.interceptors;

import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.descriptor.model.ConversationDescriptor;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.descriptors.model.ResourceDescriptor;
import ai.labs.eddi.engine.org.OrgRequest;
import ai.labs.eddi.engine.org.OrgResolutionException;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.utils.RestUtilities;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.server.ServerResponseFilter;
import org.jboss.resteasy.reactive.server.core.ResteasyReactiveRequestContext;
import org.jboss.resteasy.reactive.server.spi.ResteasyReactiveContainerRequestContext;

import java.net.URI;
import java.util.Date;

import static ai.labs.eddi.configs.descriptors.IRestDocumentDescriptorStore.DESCRIPTOR_STORE_PATH;
import static ai.labs.eddi.configs.descriptors.ResourceUtilities.createDocumentDescriptor;
import static ai.labs.eddi.engine.exception.SneakyThrow.sneakyThrow;
import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Keeps the descriptors in step with what a configuration request stored.
 * <p>
 * Declared with {@link ServerResponseFilter} rather than as a {@code @Provider}
 * {@code ContainerResponseFilter} for {@code cancellable = false}: Quarkus
 * skips a cancellable response filter, the default and the only choice for a
 * provider, once the client has closed the connection. The configuration is
 * stored by then, so a client that gave up on a slow save left its descriptor a
 * version behind. The price is that the filter also runs for a request that has
 * no response at all — see {@link #hasNoResponse}.
 *
 * @author ginccc
 */
public class DocumentDescriptorFilter {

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

    /**
     * The request parameter has to be Quarkus's own type: for a plain
     * {@link ContainerRequestContext} it passes a wrapper that does not lead to the
     * server request {@link #hasNoResponse} looks at.
     */
    @ServerResponseFilter(cancellable = false)
    public void filterResponse(ResteasyReactiveContainerRequestContext contextRequest, ContainerResponseContext contextResponse) {
        if (!hasNoResponse(contextRequest)) {
            filter(contextRequest, contextResponse);
        }
    }

    void filter(ContainerRequestContext contextRequest, ContainerResponseContext contextResponse) {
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

    /**
     * Whether the client disconnected before this request got a response. Quarkus
     * then skips the resource method, or the step that turns a plain return value
     * into a response, but still runs this filter; asking the response context for
     * a status throws a {@link NullPointerException} in that state.
     * <p>
     * Nothing is missed by stopping here: a method that returns a {@link Response},
     * as the configuration stores' writes do, has its response as soon as it
     * returns, whether or not the client is still there.
     */
    private static boolean hasNoResponse(ResteasyReactiveContainerRequestContext contextRequest) {
        return contextRequest.getServerRequestContext() instanceof ResteasyReactiveRequestContext context
                && context.getResponse() == null;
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
                                && isResourceIdValid(resourceId)) {
                            if (isConversationResource(resourceLocationUri)) {
                                updateConversationDescriptor(resourceId);
                            } else {
                                advanceDescriptor(resourceId.getId(), createdResourceURI);
                            }
                        }
                    }
                }

                if (isDELETE(invokedHttpMethod) && addressesResourceItself(uriInfo.getPath())) {
                    URI deletedResource = pathAndVersionOnly(uriInfo.getRequestUri());
                    IResourceStore.IResourceId resourceId = RestUtilities.extractResourceId(deletedResource);
                    if (isResourceIdValid(resourceId)) {
                        markDeleted(deletedResource.getPath(), resourceId);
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
     * Moves a configuration's descriptor on to the version this request stored,
     * from wherever it is: one that missed earlier versions catches up. A store
     * that already moved it ({@link IDocumentDescriptorStore#advanceDescriptor}
     * too) is not followed by a second move or a second change-log row.
     * <p>
     * The configuration is stored by the time this runs, so a descriptor that is
     * missing, or that other writers kept moving, is logged and does not turn the
     * answer into a 404 or 400: the next save moves it. None is created here, as
     * that would make whoever edits an unowned configuration its owner.
     */
    private void advanceDescriptor(String id, URI stored) throws IResourceStore.ResourceStoreException {
        try {
            documentDescriptorStore.advanceDescriptor(id, stored, ChangeKind.UPDATE);
        } catch (IResourceStore.ResourceNotFoundException | IResourceStore.ResourceModifiedException e) {
            log.warnf("Stored %s, but its descriptor could not be moved to that version: %s", sanitize(stored.toString()),
                    sanitize(e.getMessage()));
        }
    }

    /**
     * The conversation counterpart, one version at a time. No conversation endpoint
     * answers a PUT or PATCH with a versioned Location today (a conversation
     * descriptor stays at version 0), so this only serves one that will.
     */
    private void updateConversationDescriptor(IResourceStore.IResourceId resourceId)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException {
        int fromVersion = resourceId.getVersion() - 1;
        ConversationDescriptor descriptor = conversationDescriptorStore.readDescriptor(resourceId.getId(), fromVersion);
        descriptor.setLastModifiedOn(new Date(System.currentTimeMillis()));
        descriptor.setResource(createNewVersionOfResource(descriptor.getResource(), resourceId.getVersion()));
        conversationDescriptorStore.updateDescriptor(resourceId.getId(), fromVersion, descriptor);
    }

    /**
     * Flags the descriptor of the resource this DELETE addressed.
     * <p>
     * A configuration's is flagged at the descriptor's own current version: it can
     * lag the resource, and looking it up at the resource's version answered a
     * completed delete with a 404. One that does not exist has nothing to flag.
     */
    private void markDeleted(String deletedPath, IResourceStore.IResourceId deleted)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        String id = deleted.getId();
        if (isConversationResource(deletedPath)) {
            ConversationDescriptor descriptor = conversationDescriptorStore.readDescriptor(id, deleted.getVersion());
            if (describes(descriptor, deletedPath)) {
                descriptor.setDeleted(true);
                conversationDescriptorStore.setDescriptor(id, deleted.getVersion(), descriptor);
            }
            return;
        }
        try {
            Integer version = documentDescriptorStore.getCurrentResourceId(id).getVersion();
            DocumentDescriptor descriptor = documentDescriptorStore.readDescriptor(id, version);
            if (describes(descriptor, deletedPath)) {
                // RestVersionInfo has normally flagged it already and recorded the
                // delete; repeating the write must not record a second one.
                ChangeKind kind = descriptor.isDeleted() ? ChangeKind.NONE : ChangeKind.DELETE;
                descriptor.setDeleted(true);
                documentDescriptorStore.setDescriptor(id, version, descriptor, kind);
            }
        } catch (IResourceStore.ResourceNotFoundException e) {
            log.debugf("Deleted %s, which has no descriptor to flag: %s", sanitize(deletedPath), sanitize(e.getMessage()));
        }
    }

    /**
     * Whether {@code descriptor} is of the resource at {@code deletedPath}. Path
     * depth alone also matches DELETE /spacestore/variables/{key}, and a key
     * spelled like another owner's configuration id marked THAT descriptor deleted.
     */
    private static boolean describes(ResourceDescriptor descriptor, String deletedPath) {
        URI described = descriptor.getResource();
        return described == null || described.getPath() == null || deletedPath.endsWith(described.getPath());
    }

    private static boolean isConversationResource(String uri) {
        return uri.contains("conversation");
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
