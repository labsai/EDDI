/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.snippets.rest;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.health.HealthChangeMarkers;
import ai.labs.eddi.configs.snippets.IPromptSnippetStore;
import ai.labs.eddi.configs.snippets.IRestPromptSnippetStore;
import ai.labs.eddi.configs.snippets.model.PromptSnippet;
import ai.labs.eddi.configs.rest.RestVersionInfo;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import ai.labs.eddi.modules.llm.impl.PromptSnippetService;
import jakarta.ws.rs.core.Response;
import java.util.List;

import static ai.labs.eddi.engine.exception.SneakyThrow.sneakyThrow;

/**
 * REST implementation for prompt snippet CRUD.
 *
 * @author ginccc
 * @since 6.0.0
 */
@ApplicationScoped
@OrgBound
public class RestPromptSnippetStore implements IRestPromptSnippetStore {
    private final IPromptSnippetStore snippetStore;
    private final RestVersionInfo<PromptSnippet> restVersionInfo;
    private final PromptSnippetService snippetService;

    /**
     * Agent Health change markers; field-injected and null-checked so the unit
     * tests that build this class by hand need not provide one.
     */
    @Inject
    Instance<HealthChangeMarkers> healthMarkers;

    @Inject
    public RestPromptSnippetStore(IPromptSnippetStore snippetStore, IDocumentDescriptorStore documentDescriptorStore,
            PromptSnippetService snippetService,
            ResourceAccessGuard resourceAccessGuard) {
        this.snippetStore = snippetStore;
        this.restVersionInfo = new RestVersionInfo<>(resourceURI, snippetStore, documentDescriptorStore, resourceAccessGuard);
        this.snippetService = snippetService;
    }

    @Override
    public List<DocumentDescriptor> readSnippetDescriptors(String filter, Integer index, Integer limit) {
        return restVersionInfo.readDescriptors(filter, index, limit);
    }

    @Override
    public PromptSnippet readSnippet(String id, Integer version) {
        restVersionInfo.requireViewAccess(id);
        try {
            return snippetStore.read(id, version);
        } catch (IResourceStore.ResourceNotFoundException | IResourceStore.ResourceStoreException e) {
            throw sneakyThrow(e);
        }
    }

    @Override
    public Response updateSnippet(String id, Integer version, PromptSnippet snippet) {
        Response response = restVersionInfo.update(id, version, snippet);
        snippetService.invalidateCache();
        markSnippetChange();
        return response;
    }

    @Override
    public Response createSnippet(PromptSnippet snippet) {
        Response response = restVersionInfo.create(snippet);
        snippetService.invalidateCache();
        markSnippetChange();
        return response;
    }

    @Override
    public Response deleteSnippet(String id, Integer version, Boolean permanent) {
        Response response = restVersionInfo.delete(id, version, permanent);
        snippetService.invalidateCache();
        markSnippetChange();
        return response;
    }

    private void markSnippetChange() {
        if (healthMarkers != null && healthMarkers.isResolvable()) {
            healthMarkers.get().snippetChanged();
        }
    }

    @Override
    public String getResourceURI() {
        return restVersionInfo.getResourceURI();
    }

    @Override
    public void requireCurrentVersionAccess(String id) {
        restVersionInfo.requireViewAccess(id);
    }

    @Override
    public IResourceStore.IResourceId getCurrentResourceId(String id) throws IResourceStore.ResourceNotFoundException {
        return snippetStore.getCurrentResourceId(id);
    }
}
