/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.agenttests.rest;

import ai.labs.eddi.configs.agenttests.IAgentTestSuiteStore;
import ai.labs.eddi.configs.agenttests.IRestAgentTestSuiteStore;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.rest.RestVersionInfo;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.agenttests.AgentTestSecrets;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.SpaceReferenceGuard;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.core.Response;

import java.util.List;
import java.util.Map;

/**
 * REST implementation for agent test suite CRUD.
 *
 * @since 6.5.0
 */
@ApplicationScoped
@OrgBound
public class RestAgentTestSuiteStore implements IRestAgentTestSuiteStore {
    private final IAgentTestSuiteStore suiteStore;
    private final RestVersionInfo<AgentTestSuite> restVersionInfo;
    private final AgentTestSecrets testSecrets;
    private final SpaceReferenceGuard spaceReferenceGuard;

    @Inject
    public RestAgentTestSuiteStore(IAgentTestSuiteStore suiteStore, IDocumentDescriptorStore documentDescriptorStore,
            ResourceAccessGuard resourceAccessGuard, AgentTestSecrets testSecrets, SpaceReferenceGuard spaceReferenceGuard) {
        this.suiteStore = suiteStore;
        this.testSecrets = testSecrets;
        this.spaceReferenceGuard = spaceReferenceGuard;
        this.restVersionInfo = new RestVersionInfo<>(resourceURI, suiteStore, documentDescriptorStore, resourceAccessGuard);
    }

    @Override
    public List<DocumentDescriptor> readTestSuiteDescriptors(String filter, Integer index, Integer limit) {
        return restVersionInfo.readDescriptors(filter, index, limit);
    }

    @Override
    public AgentTestSuite readTestSuite(String id, Integer version) {
        // The shared read: view access, null/negative checks, and version 0 meaning
        // "current" exactly as update and delete already treat it.
        return restVersionInfo.read(id, version);
    }

    @Override
    public Response updateTestSuite(String id, Integer version, AgentTestSuite suite) {
        // Before anything is said about a secret, also to somebody who may use it.
        restVersionInfo.requireEditAccess(id);
        requireUsableSecrets(suite);
        return restVersionInfo.update(id, version, suite);
    }

    @Override
    public Response createTestSuite(AgentTestSuite suite) {
        requireUsableSecrets(suite);
        return restVersionInfo.create(suite);
    }

    /**
     * Tells the author at once about a secret no run of the suite could use; a run
     * checks it again. An author who may not use the secrets themselves learns
     * nothing about them here: the run's own access check answers them.
     */
    private void requireUsableSecrets(AgentTestSuite suite) {
        if (suite == null || suite.cases() == null) {
            return;
        }
        List<Map<String, String>> secretContexts = suite.cases().stream().filter(c -> c != null && c.secretContext() != null)
                .map(AgentTestSuite.TestCase::secretContext).toList();
        if (secretContexts.isEmpty()) {
            return;
        }
        try {
            spaceReferenceGuard.requireMayUse(secretContexts, "agent test suite");
        } catch (ForbiddenException e) {
            return;
        }
        String refused = testSecrets.restrictedReferenceIn(suite);
        if (refused != null) {
            throw new BadRequestException(refused);
        }
    }

    @Override
    public Response deleteTestSuite(String id, Integer version, Boolean permanent) {
        return restVersionInfo.delete(id, version, permanent);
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
        return suiteStore.getCurrentResourceId(id);
    }
}
