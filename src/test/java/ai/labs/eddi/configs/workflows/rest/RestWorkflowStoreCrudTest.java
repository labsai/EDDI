/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.workflows.rest;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.any;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration.WorkflowStep;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.runtime.client.configuration.ResourceClientLibrary;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.*;

import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ForbiddenException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Additional unit tests for {@link RestWorkflowStore} — CRUD operations,
 * schema, descriptors, resource update, and duplicate flows. Existing tests in
 * {@link RestWorkflowStoreTest} cover cascade-delete scenarios.
 */
class RestWorkflowStoreCrudTest {

    private static final String WORKFLOW_ID = "aabbccddee1122334455";

    private IWorkflowStore workflowStore;
    private ResourceClientLibrary resourceClientLibrary;
    private IDocumentDescriptorStore documentDescriptorStore;
    private IJsonSchemaCreator jsonSchemaCreator;
    private RestWorkflowStore sut;

    @BeforeEach
    void setUp() {
        workflowStore = mock(IWorkflowStore.class);
        resourceClientLibrary = mock(ResourceClientLibrary.class);
        documentDescriptorStore = mock(IDocumentDescriptorStore.class);
        jsonSchemaCreator = mock(IJsonSchemaCreator.class);
        sut = new RestWorkflowStore(workflowStore, resourceClientLibrary, documentDescriptorStore, jsonSchemaCreator,
                permissiveGuard());
        try {
            // The workflow is live at v1: a cascade only runs against the CURRENT
            // version, since it deletes referenced configs before the version check.
            when(workflowStore.getCurrentResourceId(WORKFLOW_ID)).thenReturn(dummyResourceId(WORKFLOW_ID, 1));
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    private IResourceStore.IResourceId dummyResourceId(String id, int version) {
        return new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return id;
            }
            @Override
            public Integer getVersion() {
                return version;
            }
        };
    }

    // ─── readJsonSchema ────────────────────────────────────────────────────────

    @Nested
    @DisplayName("readJsonSchema")
    class ReadJsonSchema {

        @Test
        @DisplayName("should return JSON schema successfully")
        void success() throws Exception {
            when(jsonSchemaCreator.generateSchema(WorkflowConfiguration.class)).thenReturn("{}");

            Response response = sut.readJsonSchema();

            assertEquals(200, response.getStatus());
            assertEquals("{}", response.getEntity());
        }

        @Test
        @DisplayName("should propagate exception when schema creation fails")
        void schemaFails() throws Exception {
            when(jsonSchemaCreator.generateSchema(WorkflowConfiguration.class))
                    .thenThrow(new RuntimeException("schema error"));

            assertThrows(RuntimeException.class, () -> sut.readJsonSchema());
        }
    }

    // ─── readWorkflowDescriptors ───────────────────────────────────────────────

    @Nested
    @DisplayName("readWorkflowDescriptors")
    class ReadDescriptors {

        @Test
        @DisplayName("should delegate to document descriptor store")
        void standard() throws Exception {
            when(documentDescriptorStore.readDescriptors(eq("ai.labs.workflow"), eq("filter"), eq(0), eq(20), eq(false), any()))
                    .thenReturn(List.of(new DocumentDescriptor()));

            List<DocumentDescriptor> result = sut.readWorkflowDescriptors("filter", 0, 20);

            assertEquals(1, result.size());
        }

        @Test
        @DisplayName("should query workflows containing a resource URI")
        void containingResource() throws Exception {
            String containingUri = "eddi://ai.labs.rules/rulestore/rulesets/abc123456789012345?version=1";
            when(workflowStore.getWorkflowDescriptorsContainingResource(containingUri, false))
                    .thenReturn(List.of(new DocumentDescriptor()));

            List<DocumentDescriptor> result = sut.readWorkflowDescriptors("", 0, 20, containingUri, false);

            assertEquals(1, result.size());
        }

        @Test
        @DisplayName("should reject malformed resource URI")
        void malformedUri() {
            // Malformed URI — malformedResourceUri is thrown
            // BadRequestException
            assertThrows(BadRequestException.class, () -> sut.readWorkflowDescriptors("", 0, 20, "not-a-valid-uri", false));
        }

        /**
         * The reverse-reference overload declares {@code filter}, {@code index} and
         * {@code limit} — with {@code @DefaultValue("20")} on limit, advertising paging
         * — and used to drop all three: a paging client got the whole list back on
         * every page. The agent-store twin got tests for this; the workflow side is the
         * one where a wrong argument order at the call site would go unseen, because
         * the only other test here returns a single-element list.
         */
        @Test
        @DisplayName("index and limit actually page the result")
        void pagesTheResult() throws Exception {
            String containingUri = "eddi://ai.labs.rules/rulestore/rulesets/abc123456789012345?version=1";
            when(workflowStore.getWorkflowDescriptorsContainingResource(containingUri, false))
                    .thenReturn(List.of(named("a"), named("b"), named("c"), named("d"), named("e")));

            assertEquals(List.of("a", "b"), names(sut.readWorkflowDescriptors(null, 0, 2, containingUri, false)));
            assertEquals(List.of("c", "d"), names(sut.readWorkflowDescriptors(null, 1, 2, containingUri, false)));
            assertEquals(List.of("e"), names(sut.readWorkflowDescriptors(null, 2, 2, containingUri, false)));
            assertTrue(sut.readWorkflowDescriptors(null, 9, 2, containingUri, false).isEmpty(),
                    "past the end must be empty, not the full list");
        }

        @Test
        @DisplayName("filter narrows the result")
        void filtersTheResult() throws Exception {
            String containingUri = "eddi://ai.labs.rules/rulestore/rulesets/abc123456789012345?version=1";
            when(workflowStore.getWorkflowDescriptorsContainingResource(containingUri, false))
                    .thenReturn(List.of(named("support workflow"), named("Sales Workflow"), named("triage")));

            assertEquals(List.of("Sales Workflow"), names(sut.readWorkflowDescriptors("sales", 0, 20, containingUri, false)));
        }

        private DocumentDescriptor named(String name) {
            DocumentDescriptor descriptor = new DocumentDescriptor();
            descriptor.setName(name);
            return descriptor;
        }

        private List<String> names(List<DocumentDescriptor> descriptors) {
            return descriptors.stream().map(DocumentDescriptor::getName).toList();
        }
    }

    // ─── readWorkflow ──────────────────────────────────────────────────────────

    @Nested
    @DisplayName("readWorkflow")
    class ReadWorkflow {

        @Test
        @DisplayName("should return workflow configuration")
        void success() throws Exception {
            var config = new WorkflowConfiguration();
            when(workflowStore.read(WORKFLOW_ID, 1)).thenReturn(config);

            WorkflowConfiguration result = sut.readWorkflow(WORKFLOW_ID, 1);

            assertNotNull(result);
        }
    }

    // ─── createWorkflow ────────────────────────────────────────────────────────

    @Nested
    @DisplayName("createWorkflow")
    class CreateWorkflow {

        @Test
        @DisplayName("should create and return 201")
        void success() throws Exception {
            var config = new WorkflowConfiguration();
            when(workflowStore.create(any())).thenReturn(dummyResourceId(WORKFLOW_ID, 1));

            Response response = sut.createWorkflow(config);

            assertEquals(201, response.getStatus());
        }
    }

    // ─── updateWorkflow ────────────────────────────────────────────────────────

    @Nested
    @DisplayName("updateWorkflow")
    class UpdateWorkflow {

        @Test
        @DisplayName("should update and return OK")
        void success() throws Exception {
            var config = new WorkflowConfiguration();
            when(workflowStore.update(eq(WORKFLOW_ID), eq(1), any())).thenReturn(2);

            Response response = sut.updateWorkflow(WORKFLOW_ID, 1, config);

            assertEquals(200, response.getStatus());
        }
    }

    // ─── updateResourceInWorkflow ──────────────────────────────────────────────

    @Nested
    @DisplayName("updateResourceInWorkflow")
    class UpdateResourceInWorkflow {

        @Test
        @DisplayName("should update resource URI in workflow step config")
        void updatesStepConfigUri() throws Exception {
            var config = new WorkflowConfiguration();
            var step = new WorkflowStep();
            step.setType(URI.create("eddi://ai.labs.rules"));
            step.setConfig(new HashMap<>(Map.of("uri", "eddi://ai.labs.rules/rulestore/rulesets/111111111111111111111111?version=1")));
            config.getWorkflowSteps().add(step);

            when(workflowStore.read(WORKFLOW_ID, 1)).thenReturn(config);
            when(workflowStore.update(eq(WORKFLOW_ID), eq(1), any())).thenReturn(2);

            URI newResourceUri = URI.create("eddi://ai.labs.rules/rulestore/rulesets/111111111111111111111111?version=2");
            Response response = sut.updateResourceInWorkflow(WORKFLOW_ID, 1, newResourceUri);

            assertEquals(200, response.getStatus());
        }

        private static final String RULES = "eddi://ai.labs.rules/rulestore/rulesets/";
        private static final String ID = "111111111111111111111111";

        private Object repoint(String storedUri, String target) throws Exception {
            var config = new WorkflowConfiguration();
            var step = new WorkflowStep();
            step.setType(URI.create("eddi://ai.labs.rules"));
            step.setConfig(new HashMap<>(Map.of("uri", storedUri)));
            config.getWorkflowSteps().add(step);
            when(workflowStore.read(WORKFLOW_ID, 1)).thenReturn(config);
            lenient().when(workflowStore.update(eq(WORKFLOW_ID), eq(1), any())).thenReturn(2);
            sut.updateResourceInWorkflow(WORKFLOW_ID, 1, URI.create(target));
            return step.getConfig().get("uri").toString();
        }

        @Test
        @DisplayName("every spelling of the same resource is repointed")
        void everySpellingOfTheResource() throws Exception {
            String next = RULES + ID + "?version=2";
            for (String spelling : List.of(RULES + ID + "?version=1", RULES + ID, "/rulestore/rulesets/" + ID + "?version=1",
                    "rulestore/rulesets/" + ID + "?version=1", "eddi://ai.labs.behavior/rulestore/rulesets/" + ID + "?version=1")) {
                assertEquals(next, repoint(spelling, next), spelling);
            }
        }

        @Test
        @DisplayName("a reference that only begins like the resource is left alone")
        void otherResourcesAreLeftAlone() throws Exception {
            String next = RULES + ID + "?version=2";
            for (String other : List.of(RULES + ID + "11?version=1", "/rulestore/rulesets/" + ID + "11?version=1",
                    "eddi://ai.labs.output/outputstore/outputsets/" + ID + "?version=1", "/outputstore/outputsets/" + ID, "not a uri", "")) {
                assertEquals(other, repoint(other, next), other);
            }
            assertEquals(RULES + ID + "?version=1", repoint(RULES + ID + "?version=1", RULES + "?version=2"));
        }

        @Test
        @DisplayName("a relative URI is refused, because the engine could not load what it would leave behind")
        void relativeTargetIsRefused() throws Exception {
            assertEquals(RULES + ID + "?version=1", repoint(RULES + ID + "?version=1", "/rulestore/rulesets/" + ID + "?version=2"));
            assertEquals("/rulestore/rulesets/" + ID, repoint("/rulestore/rulesets/" + ID, "/rulestore/rulesets/" + ID + "?version=2"));
        }

        @Test
        @DisplayName("a URI without ?version is a 400, not a 500")
        void uriWithoutVersionIsRejected() throws Exception {
            // Same defect as the agent-store variant: substring(0, lastIndexOf('?'))
            // throws when there is no '?'. Both sit on the re-point cascade an
            // approval-gated agent must walk, so a caller has to get an actionable 400.
            var config = new WorkflowConfiguration();
            var step = new WorkflowStep();
            step.setType(URI.create("eddi://ai.labs.rules"));
            step.setConfig(new HashMap<>(Map.of("uri", "eddi://ai.labs.rules/rulestore/rulesets/111111111111111111111111?version=1")));
            config.getWorkflowSteps().add(step);
            lenient().when(workflowStore.read(WORKFLOW_ID, 1)).thenReturn(config);

            URI noVersion = URI.create("eddi://ai.labs.rules/rulestore/rulesets/111111111111111111111111");
            Response response = sut.updateResourceInWorkflow(WORKFLOW_ID, 1, noVersion);

            assertEquals(400, response.getStatus());
            verify(workflowStore, never()).update(eq(WORKFLOW_ID), eq(1), any());
        }

        @Test
        @DisplayName("a query without a version parameter cannot unpin the stored reference")
        void queryWithoutVersionParameterIsRejected() throws Exception {
            // Same defect as the agent-store variant: '?other=2' satisfies a bare
            // '?'-presence check, matches the stored versioned reference, and replaces it
            // with a versionless one.
            var config = new WorkflowConfiguration();
            var step = new WorkflowStep();
            step.setType(URI.create("eddi://ai.labs.rules"));
            step.setConfig(new HashMap<>(Map.of("uri", "eddi://ai.labs.rules/rulestore/rulesets/111111111111111111111111?version=1")));
            config.getWorkflowSteps().add(step);
            lenient().when(workflowStore.read(WORKFLOW_ID, 1)).thenReturn(config);

            for (String query : List.of("?other=2", "?version=", "?version=abc", "?versionx=2", "?")) {
                URI bad = URI.create("eddi://ai.labs.rules/rulestore/rulesets/111111111111111111111111" + query);
                assertEquals(400, sut.updateResourceInWorkflow(WORKFLOW_ID, 1, bad).getStatus(), "must refuse: " + query);
            }
            verify(workflowStore, never()).update(eq(WORKFLOW_ID), eq(1), any());
        }

        @Test
        @DisplayName("should update resource URI in extension element config")
        void updatesExtensionConfigUri() throws Exception {
            var config = new WorkflowConfiguration();
            var step = new WorkflowStep();
            step.setType(URI.create("eddi://ai.labs.parser"));

            Map<String, Object> extElement = new HashMap<>();
            extElement.put("config", new HashMap<>(Map.of("uri", "eddi://ai.labs.dictionary/dictionarystore/222222222222222222222222?version=1")));
            List<Map<String, Object>> extensions = new ArrayList<>();
            extensions.add(extElement);
            step.getExtensions().put("dictionaries", extensions);
            config.getWorkflowSteps().add(step);

            when(workflowStore.read(WORKFLOW_ID, 1)).thenReturn(config);
            when(workflowStore.update(eq(WORKFLOW_ID), eq(1), any())).thenReturn(2);

            URI newUri = URI.create("eddi://ai.labs.dictionary/dictionarystore/222222222222222222222222?version=2");
            Response response = sut.updateResourceInWorkflow(WORKFLOW_ID, 1, newUri);

            assertEquals(200, response.getStatus());
        }

        @Test
        @DisplayName("should return 400 when no matching resource URI found")
        void noMatch() throws Exception {
            var config = new WorkflowConfiguration();
            var step = new WorkflowStep();
            step.setType(URI.create("eddi://ai.labs.rules"));
            step.setConfig(new HashMap<>(Map.of("uri", "eddi://ai.labs.rules/rulestore/rulesets/333333333333333333333333?version=1")));
            config.getWorkflowSteps().add(step);

            when(workflowStore.read(WORKFLOW_ID, 1)).thenReturn(config);

            URI newUri = URI.create("eddi://ai.labs.rules/rulestore/rulesets/111111111111111111111111?version=2");
            Response response = sut.updateResourceInWorkflow(WORKFLOW_ID, 1, newUri);

            assertEquals(400, response.getStatus());
        }

        /**
         * Stored shapes the endpoint used to blind-cast: {@code "extensions": null}, an
         * extension value that is an object rather than an array, and a
         * present-but-null {@code "uri"}. Each turned this endpoint into a 500 — and it
         * is the endpoint the re-point cascade walks for every config edit, so one
         * malformed step blocked re-pointing the whole workflow.
         */
        @Test
        @DisplayName("malformed stored steps are skipped, not a 500")
        void malformedStepsDoNotCrash() throws Exception {
            var config = new WorkflowConfiguration();

            var nullExtensions = new WorkflowStep();
            nullExtensions.setType(URI.create("eddi://ai.labs.parser"));
            nullExtensions.setExtensions(null);
            config.getWorkflowSteps().add(nullExtensions);

            var objectValuedExtension = new WorkflowStep();
            objectValuedExtension.setType(URI.create("eddi://ai.labs.parser"));
            objectValuedExtension.getExtensions().put("dictionaries", new HashMap<String, Object>());
            config.getWorkflowSteps().add(objectValuedExtension);

            var nullUri = new WorkflowStep();
            nullUri.setType(URI.create("eddi://ai.labs.rules"));
            var configMap = new HashMap<String, Object>();
            configMap.put("uri", null);
            nullUri.setConfig(configMap);
            config.getWorkflowSteps().add(nullUri);

            // The one well-formed step, so the update still has something to re-point.
            var good = new WorkflowStep();
            good.setType(URI.create("eddi://ai.labs.rules"));
            good.setConfig(new HashMap<>(Map.of("uri", "eddi://ai.labs.rules/rulestore/rulesets/111111111111111111111111?version=1")));
            config.getWorkflowSteps().add(good);

            when(workflowStore.read(WORKFLOW_ID, 1)).thenReturn(config);
            when(workflowStore.update(eq(WORKFLOW_ID), eq(1), any())).thenReturn(2);

            URI newResourceUri = URI.create("eddi://ai.labs.rules/rulestore/rulesets/111111111111111111111111?version=2");
            Response response = sut.updateResourceInWorkflow(WORKFLOW_ID, 1, newResourceUri);

            assertEquals(200, response.getStatus());
            assertEquals(newResourceUri, good.getConfig().get("uri"));
        }
    }

    // ─── getResourceURI / getCurrentResourceId ─────────────────────────────────

    @Nested
    @DisplayName("Utility methods")
    class UtilityMethods {

        @Test
        @DisplayName("getResourceURI should return the resource URI")
        void getResourceUri() {
            String uri = sut.getResourceURI();

            assertNotNull(uri);
            assertTrue(uri.contains("workflow"));
        }

        @Test
        @DisplayName("getCurrentResourceId should delegate to workflowStore")
        void getCurrentResourceId() throws Exception {
            when(workflowStore.getCurrentResourceId(WORKFLOW_ID)).thenReturn(dummyResourceId(WORKFLOW_ID, 3));

            IResourceStore.IResourceId result = sut.getCurrentResourceId(WORKFLOW_ID);

            assertEquals(WORKFLOW_ID, result.getId());
            assertEquals(3, result.getVersion());
        }
    }

    // ─── deleteWorkflow cascade with ResourceStoreException ────────────────────

    @Nested
    @DisplayName("deleteWorkflow cascade error handling")
    class DeleteCascadeErrorHandling {

        @Test
        @DisplayName("should log warning and still delete when ResourceStoreException occurs during cascade")
        void cascadeWithResourceStoreException() throws Exception {
            when(workflowStore.getCurrentResourceId("aabbccddeeff112233445566"))
                    .thenReturn(dummyResourceId("aabbccddeeff112233445566", 1));
            when(workflowStore.read("aabbccddeeff112233445566", 1))
                    .thenThrow(new IResourceStore.ResourceStoreException("DB failure"));

            // Should not throw — logs warning and proceeds to delete
            assertDoesNotThrow(() -> sut.deleteWorkflow("aabbccddeeff112233445566", 1, true, true));
        }

        @Test
        @DisplayName("should log warning and still delete when ResourceNotFoundException occurs during cascade")
        void cascadeWithResourceNotFoundException() throws Exception {
            when(workflowStore.getCurrentResourceId("aabbccddeeff112233445566"))
                    .thenReturn(dummyResourceId("aabbccddeeff112233445566", 1));
            when(workflowStore.read("aabbccddeeff112233445566", 1))
                    .thenThrow(new IResourceStore.ResourceNotFoundException("not found"));

            assertDoesNotThrow(() -> sut.deleteWorkflow("aabbccddeeff112233445566", 1, true, true));
            verify(resourceClientLibrary, never()).deleteResource(any(), anyBoolean());
        }
    }

    // ─── duplicateWorkflow ─────────────────────────────────────────────────────

    @Nested
    @DisplayName("duplicateWorkflow")
    class DuplicateWorkflow {

        @Test
        @DisplayName("should duplicate workflow without deep copy (deepCopy=false)")
        void duplicateShallowCopy() throws Exception {
            var config = new WorkflowConfiguration();
            var step = new WorkflowStep();
            step.setType(URI.create("eddi://ai.labs.rules"));
            step.setConfig(new HashMap<>(Map.of("uri", "eddi://ai.labs.rules/rulestore/rulesets/beh1?version=1")));
            config.getWorkflowSteps().add(step);

            when(workflowStore.read(WORKFLOW_ID, 1)).thenReturn(config);
            when(workflowStore.create(any())).thenReturn(dummyResourceId("newwf112233445566aabb", 1));

            // Stub descriptor read for createDocumentDescriptorForDuplicate
            when(documentDescriptorStore.readDescriptor(eq(WORKFLOW_ID), eq(1)))
                    .thenReturn(new DocumentDescriptor());

            Response response = sut.duplicateWorkflow(WORKFLOW_ID, 1, false);

            assertEquals(201, response.getStatus());
            // With deepCopy=false, should NOT duplicate sub-resources
            verify(resourceClientLibrary, never()).duplicateResource(any());
        }

        @Test
        @DisplayName("should duplicate workflow with deep copy including parser dictionaries")
        void duplicateDeepCopyWithParserDictionaries() throws Exception {
            var config = new WorkflowConfiguration();

            // Parser step with dictionary
            var parserStep = new WorkflowStep();
            parserStep.setType(URI.create("eddi://ai.labs.parser"));

            Map<String, Object> dictEntry = new HashMap<>();
            dictEntry.put("type", "eddi://ai.labs.parser.dictionaries.regular");
            dictEntry.put("config",
                    new HashMap<>(Map.of("uri", "eddi://ai.labs.dictionary/dictionarystore/dictionaries/222222222222222222222222?version=1")));
            List<Map<String, Object>> dictionaries = new ArrayList<>();
            dictionaries.add(dictEntry);
            parserStep.getExtensions().put("dictionaries", dictionaries);
            config.getWorkflowSteps().add(parserStep);

            // Rules step
            var rulesStep = new WorkflowStep();
            rulesStep.setType(URI.create("eddi://ai.labs.rules"));
            rulesStep.setConfig(new HashMap<>(Map.of("uri", "eddi://ai.labs.rules/rulestore/rulesets/333333333333333333333333?version=1")));
            config.getWorkflowSteps().add(rulesStep);

            when(workflowStore.read(WORKFLOW_ID, 1)).thenReturn(config);
            when(workflowStore.create(any())).thenReturn(dummyResourceId("newwf112233445566aabb", 1));

            // Stub descriptor reads for createDocumentDescriptorForDuplicate
            when(documentDescriptorStore.readDescriptor(anyString(), any()))
                    .thenReturn(new DocumentDescriptor());

            // Mock duplicate responses with valid Location headers
            Response dictDupResponse = Response.created(
                    URI.create("eddi://ai.labs.dictionary/dictionarystore/dictionaries/444444444444444444444444?version=1"))
                    .build();
            Response ruleDupResponse = Response.created(
                    URI.create("eddi://ai.labs.rules/rulestore/rulesets/555555555555555555555555?version=1"))
                    .build();

            when(resourceClientLibrary.duplicateResource(
                    URI.create("eddi://ai.labs.dictionary/dictionarystore/dictionaries/222222222222222222222222?version=1")))
                    .thenReturn(dictDupResponse);
            when(resourceClientLibrary.duplicateResource(
                    URI.create("eddi://ai.labs.rules/rulestore/rulesets/333333333333333333333333?version=1")))
                    .thenReturn(ruleDupResponse);

            Response response = sut.duplicateWorkflow(WORKFLOW_ID, 1, true);

            assertEquals(201, response.getStatus());
            // With deepCopy=true, should duplicate both resources
            verify(resourceClientLibrary).duplicateResource(
                    URI.create("eddi://ai.labs.dictionary/dictionarystore/dictionaries/222222222222222222222222?version=1"));
            verify(resourceClientLibrary).duplicateResource(
                    URI.create("eddi://ai.labs.rules/rulestore/rulesets/333333333333333333333333?version=1"));
        }

        @Test
        @DisplayName("should throw ServiceException when duplicateResource returns null location header")
        void duplicateResourceNullLocation() throws Exception {
            var config = new WorkflowConfiguration();
            var step = new WorkflowStep();
            step.setType(URI.create("eddi://ai.labs.rules"));
            step.setConfig(new HashMap<>(Map.of("uri", "eddi://ai.labs.rules/rulestore/rulesets/333333333333333333333333?version=1")));
            config.getWorkflowSteps().add(step);

            when(workflowStore.read(WORKFLOW_ID, 1)).thenReturn(config);

            // Return a response WITHOUT Location header
            Response noLocationResponse = Response.ok().build();
            when(resourceClientLibrary.duplicateResource(any())).thenReturn(noLocationResponse);

            // Stub descriptor read for createDocumentDescriptorForDuplicate
            when(documentDescriptorStore.readDescriptor(anyString(), any()))
                    .thenReturn(new DocumentDescriptor());

            // duplicateResource should throw ServiceException wrapped by sneakyThrow
            assertThrows(Exception.class, () -> sut.duplicateWorkflow(WORKFLOW_ID, 1, true));
        }

        /**
         * {@code WorkflowStore.create} only rejects null <em>elements</em>, so a stored
         * step without a {@code type}, or a dictionary entry without one, is legal.
         * deleteWorkflow guarded both; the deep-copy path dereferenced them and
         * answered 500 — after the sub-resources earlier in the loop had already been
         * created and persisted.
         */
        @Test
        @DisplayName("a step or dictionary without a type is skipped, not an NPE")
        void deepCopyToleratesMissingTypes() throws Exception {
            var config = new WorkflowConfiguration();

            var typelessStep = new WorkflowStep();
            typelessStep.setType(null);
            config.getWorkflowSteps().add(typelessStep);

            var parserStep = new WorkflowStep();
            parserStep.setType(URI.create("eddi://ai.labs.parser"));
            Map<String, Object> typelessDictionary = new HashMap<>();
            typelessDictionary.put("config",
                    new HashMap<>(Map.of("uri", "eddi://ai.labs.dictionary/dictionarystore/dictionaries/222222222222222222222222?version=1")));
            List<Map<String, Object>> dictionaries = new ArrayList<>();
            dictionaries.add(typelessDictionary);
            parserStep.getExtensions().put("dictionaries", dictionaries);
            config.getWorkflowSteps().add(parserStep);

            when(workflowStore.read(WORKFLOW_ID, 1)).thenReturn(config);
            when(workflowStore.create(any())).thenReturn(dummyResourceId("newwf112233445566aabb", 1));
            when(documentDescriptorStore.readDescriptor(anyString(), any())).thenReturn(new DocumentDescriptor());

            Response response = sut.duplicateWorkflow(WORKFLOW_ID, 1, true);

            assertEquals(201, response.getStatus());
            verify(resourceClientLibrary, never()).duplicateResource(any());
        }

        /**
         * Duplicating a caller-token configuration is refused with 403 for a non-author
         * (CallerTokenAuthorPolicy); a deep copy wrapped that refusal into a
         * ServiceException, so the editor saw 500 where the shallow copy said 403.
         */
        @Test
        @DisplayName("a deep copy keeps a sub-resource's 403 instead of answering 500")
        void deepCopyKeepsARefusal() throws Exception {
            var config = new WorkflowConfiguration();
            var step = new WorkflowStep();
            step.setType(URI.create("eddi://ai.labs.httpcalls"));
            step.setConfig(new HashMap<>(Map.of("uri", "eddi://ai.labs.httpcalls/httpcallsstore/httpcalls/333333333333333333333333?version=1")));
            config.getWorkflowSteps().add(step);
            when(workflowStore.read(WORKFLOW_ID, 1)).thenReturn(config);
            when(resourceClientLibrary.duplicateResource(any())).thenThrow(new ForbiddenException("caller-token author policy"));

            var refused = assertThrows(ForbiddenException.class, () -> sut.duplicateWorkflow(WORKFLOW_ID, 1, true));
            assertEquals(403, refused.getResponse().getStatus());
        }

        /**
         * {@code ?version=0} is the documented "current version" shorthand that PUT and
         * DELETE honour. {@code validateParameters}' normalised return value was
         * discarded here, so {@code workflowStore.read(id, 0)} matched nothing and the
         * endpoint answered 404.
         */
        @Test
        @DisplayName("version=0 duplicates the current version instead of 404")
        void versionZeroDuplicatesCurrent() throws Exception {
            var config = new WorkflowConfiguration();
            when(workflowStore.read(WORKFLOW_ID, 1)).thenReturn(config);
            when(workflowStore.create(any())).thenReturn(dummyResourceId("newwf112233445566aabb", 1));
            when(documentDescriptorStore.readDescriptor(anyString(), any())).thenReturn(new DocumentDescriptor());

            Response response = sut.duplicateWorkflow(WORKFLOW_ID, 0, false);

            assertEquals(201, response.getStatus());
            verify(workflowStore).read(WORKFLOW_ID, 1);
        }

        /**
         * {@code "extensions": null} is what Jackson leaves for an explicit JSON null.
         * The deep-copy walk dereferenced it, so one such stored step turned
         * {@code ?deepCopy=true} into a 500 — after the sub-resources earlier in the
         * loop had already been created and persisted.
         */
        @Test
        @DisplayName("a parser step with null extensions is skipped, not an NPE")
        void deepCopyToleratesNullExtensions() throws Exception {
            var config = new WorkflowConfiguration();

            var parserStep = new WorkflowStep();
            parserStep.setType(URI.create("eddi://ai.labs.parser"));
            parserStep.setExtensions(null);
            config.getWorkflowSteps().add(parserStep);

            when(workflowStore.read(WORKFLOW_ID, 1)).thenReturn(config);
            when(workflowStore.create(any())).thenReturn(dummyResourceId("newwf112233445566aabb", 1));
            when(documentDescriptorStore.readDescriptor(anyString(), any())).thenReturn(new DocumentDescriptor());

            Response response = sut.duplicateWorkflow(WORKFLOW_ID, 1, true);

            assertEquals(201, response.getStatus());
            verify(resourceClientLibrary, never()).duplicateResource(any());
        }
    }

    // ─── deleteResourceSafely edge cases ───────────────────────────────────────

    @Nested
    @DisplayName("deleteResourceSafely edge cases")
    class DeleteResourceSafelyTests {

        @Test
        @DisplayName("should skip deletion when resource is referenced by multiple workflows")
        void skipsDeletionForMultiReferencedResource() throws Exception {
            WorkflowConfiguration config = new WorkflowConfiguration();
            WorkflowStep ext = new WorkflowStep();
            ext.setType(URI.create("eddi://ai.labs.rules"));
            ext.setConfig(new HashMap<>(Map.of("uri", "eddi://ai.labs.rules/rulestore/rulesets/111111111111111111111111?version=1")));
            config.getWorkflowSteps().add(ext);

            when(workflowStore.getCurrentResourceId("aabbccddeeff112233445566"))
                    .thenReturn(dummyResourceId("aabbccddeeff112233445566", 1));
            when(workflowStore.read("aabbccddeeff112233445566", 1)).thenReturn(config);

            // Resource referenced by 3 workflows — should skip
            when(workflowStore.getWorkflowDescriptorsContainingResource(
                    eq("eddi://ai.labs.rules/rulestore/rulesets/111111111111111111111111?version=1"), eq(false)))
                    .thenReturn(List.of(new DocumentDescriptor(), new DocumentDescriptor(), new DocumentDescriptor()));

            sut.deleteWorkflow("aabbccddeeff112233445566", 1, true, true);

            verify(resourceClientLibrary, never()).deleteResource(any(), anyBoolean());
        }

        @Test
        @DisplayName("should log warning when deletion throws and continue")
        void logsWarningWhenDeletionThrows() throws Exception {
            WorkflowConfiguration config = new WorkflowConfiguration();
            WorkflowStep ext = new WorkflowStep();
            ext.setType(URI.create("eddi://ai.labs.output"));
            ext.setConfig(new HashMap<>(Map.of("uri", "eddi://ai.labs.output/outputstore/outputsets/222222222222222222222222?version=1")));
            config.getWorkflowSteps().add(ext);

            when(workflowStore.getCurrentResourceId("aabbccddeeff112233445566"))
                    .thenReturn(dummyResourceId("aabbccddeeff112233445566", 1));
            when(workflowStore.read("aabbccddeeff112233445566", 1)).thenReturn(config);
            when(workflowStore.getWorkflowDescriptorsContainingResource(anyString(), eq(false)))
                    .thenReturn(List.of(new DocumentDescriptor())); // single reference

            when(resourceClientLibrary.deleteResource(any(), anyBoolean()))
                    .thenThrow(new RuntimeException("Network error"));

            // Should not propagate — logs warning and continues
            assertDoesNotThrow(() -> sut.deleteWorkflow("aabbccddeeff112233445566", 1, true, true));
        }
    }

    /**
     * A guard that admits everything. {@code visibleOnly} filters with
     * {@code canAccess}, which a bare Mockito mock answers {@code false} to —
     * correct for a security check, wrong for a test that is not about the security
     * check.
     */
    private static ResourceAccessGuard permissiveGuard() {
        ResourceAccessGuard guard = mock(ResourceAccessGuard.class);
        lenient().when(guard.seesEverything()).thenReturn(true);
        lenient().when(guard.canAccess(any(), any())).thenReturn(true);
        // Without this the bare mock returns null from redactForCaller and visibleOnly
        // hands back a list of nulls — which every size-only assertion passes anyway.
        lenient().when(guard.redactForCaller(any())).thenAnswer(invocation -> invocation.getArgument(0));
        return guard;
    }
}
