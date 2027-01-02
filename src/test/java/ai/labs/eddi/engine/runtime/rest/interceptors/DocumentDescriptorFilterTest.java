/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.rest.interceptors;

import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import ai.labs.eddi.engine.org.OrgTestRequests;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.descriptors.model.ResourceDescriptor;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jboss.resteasy.reactive.server.ServerResponseFilter;
import org.jboss.resteasy.reactive.server.core.LazyResponse;
import org.jboss.resteasy.reactive.server.core.ResteasyReactiveRequestContext;
import org.jboss.resteasy.reactive.server.jaxrs.ContainerResponseContextImpl;
import org.jboss.resteasy.reactive.server.spi.ResteasyReactiveContainerRequestContext;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;
import static org.mockito.Mockito.doAnswer;

/**
 * Unit tests for {@link DocumentDescriptorFilter}.
 */
class DocumentDescriptorFilterTest {

    private IDocumentDescriptorStore documentDescriptorStore;
    private IConversationDescriptorStore conversationDescriptorStore;
    private DocumentDescriptorFilter filter;
    private UriInfo uriInfo;
    private ResourceAccessGuard resourceAccessGuard;

    @BeforeEach
    void setUp() throws Exception {
        documentDescriptorStore = mock(IDocumentDescriptorStore.class);
        conversationDescriptorStore = mock(IConversationDescriptorStore.class);
        uriInfo = mock(UriInfo.class);
        // A guard that stamps nothing: these tests are about descriptor bookkeeping,
        // and
        // the ownership stamping it would otherwise apply has its own tests.
        resourceAccessGuard = mock(ResourceAccessGuard.class);
        when(resourceAccessGuard.stampNewDescriptor(any())).thenAnswer(invocation -> invocation.getArgument(0));
        // The interface's own advanceDescriptor, over the reads and writes stubbed
        // here.
        when(documentDescriptorStore.advanceDescriptor(any(), any(), any())).thenCallRealMethod();
        IResourceStore.IResourceId current = mock(IResourceStore.IResourceId.class);
        when(current.getVersion()).thenReturn(1);
        when(documentDescriptorStore.getCurrentResourceId("aabbccdd11223344eeff5566")).thenReturn(current);
        filter = new DocumentDescriptorFilter(documentDescriptorStore, conversationDescriptorStore, resourceAccessGuard,
                OrgTestRequests.singleMode());

        // Inject UriInfo
        Field uriInfoField = DocumentDescriptorFilter.class.getDeclaredField("uriInfo");
        uriInfoField.setAccessible(true);
        uriInfoField.set(filter, uriInfo);
    }

    /**
     * Quarkus skips a cancellable response filter once the client has disconnected,
     * although the configuration was stored: the descriptor then missed a version.
     */
    @Test
    @DisplayName("runs even when the client gave up waiting for the answer")
    void runsAfterTheClientDisconnected() throws Exception {
        // The request type matters as well: for a plain ContainerRequestContext Quarkus
        // passes a wrapper that hides whether there is a response.
        var declared = DocumentDescriptorFilter.class
                .getMethod("filterResponse", ResteasyReactiveContainerRequestContext.class, ContainerResponseContext.class)
                .getAnnotation(ServerResponseFilter.class);

        assertNotNull(declared);
        assertFalse(declared.cancellable());
    }

    /**
     * The client disconnected before the resource method ran: there is no response,
     * and the framework's response context throws when asked for its status.
     */
    @Test
    @DisplayName("does nothing for a request that never got a response")
    void skipsARequestWithoutAResponse() {
        var reactiveContext = mock(ResteasyReactiveRequestContext.class);
        var request = mock(ResteasyReactiveContainerRequestContext.class);
        when(request.getServerRequestContext()).thenReturn(reactiveContext);

        for (String method : new String[]{"GET", "POST", "PUT", "DELETE"}) {
            when(request.getMethod()).thenReturn(method);
            assertDoesNotThrow(() -> filter.filterResponse(request, new ContainerResponseContextImpl(reactiveContext)));
        }

        verifyNoInteractions(documentDescriptorStore, conversationDescriptorStore);
    }

    /** The write this filter stays non-cancellable for. */
    @Test
    @DisplayName("still writes the descriptor when the client left after the resource was stored")
    void writesTheDescriptorOnceThereIsAResponse() throws Exception {
        String id = "aabbccdd11223344eeff5566";
        var stored = Response.created(URI.create("eddi://ai.labs.rules/rulestore/rulesets/" + id + "?version=1")).build();
        var reactiveContext = mock(ResteasyReactiveRequestContext.class);
        when(reactiveContext.getResponse()).thenReturn(new LazyResponse.Existing(stored));
        var request = mock(ResteasyReactiveContainerRequestContext.class);
        when(request.getServerRequestContext()).thenReturn(reactiveContext);
        when(request.getMethod()).thenReturn("POST");
        when(uriInfo.getPath()).thenReturn("/rulestore/rulesets");
        when(documentDescriptorStore.readDescriptor(id, 1)).thenThrow(new IResourceStore.ResourceNotFoundException("none yet"));

        filter.filterResponse(request, new ContainerResponseContextImpl(reactiveContext));

        verify(documentDescriptorStore).createDescriptor(eq(id), eq(1), any(), eq(ChangeKind.CREATE));
    }

    @Nested
    @DisplayName("filter — skip non-success responses")
    class SkipNonSuccess {

        @Test
        @DisplayName("should skip 4xx responses")
        void skips4xx() throws Exception {
            var request = mock(ContainerRequestContext.class);
            var response = mock(ContainerResponseContext.class);
            when(response.getStatus()).thenReturn(404);

            filter.filter(request, response);

            verify(documentDescriptorStore, never()).createDescriptor(any(), anyInt(), any(), any());
        }

        @Test
        @DisplayName("should skip 5xx responses")
        void skips5xx() throws Exception {
            var request = mock(ContainerRequestContext.class);
            var response = mock(ContainerResponseContext.class);
            when(response.getStatus()).thenReturn(500);

            filter.filter(request, response);

            verify(documentDescriptorStore, never()).createDescriptor(any(), anyInt(), any(), any());
        }

        @Test
        @DisplayName("should skip 1xx responses")
        void skips1xx() throws Exception {
            var request = mock(ContainerRequestContext.class);
            var response = mock(ContainerResponseContext.class);
            when(response.getStatus()).thenReturn(100);

            filter.filter(request, response);

            verify(documentDescriptorStore, never()).createDescriptor(any(), anyInt(), any(), any());
        }

        @Test
        @DisplayName("should skip 3xx responses")
        void skips3xx() throws Exception {
            var request = mock(ContainerRequestContext.class);
            var response = mock(ContainerResponseContext.class);
            when(response.getStatus()).thenReturn(301);

            filter.filter(request, response);

            verify(documentDescriptorStore, never()).createDescriptor(any(), anyInt(), any(), any());
        }

        @Test
        @DisplayName("should skip GET requests")
        void skipsGet() throws Exception {
            var request = mock(ContainerRequestContext.class);
            var response = mock(ContainerResponseContext.class);
            when(response.getStatus()).thenReturn(200);
            when(request.getMethod()).thenReturn("GET");

            filter.filter(request, response);

            verify(documentDescriptorStore, never()).createDescriptor(any(), anyInt(), any(), any());
        }

        @Test
        @DisplayName("should skip HEAD requests")
        void skipsHead() throws Exception {
            var request = mock(ContainerRequestContext.class);
            var response = mock(ContainerResponseContext.class);
            when(response.getStatus()).thenReturn(200);
            when(request.getMethod()).thenReturn("HEAD");

            filter.filter(request, response);

            verify(documentDescriptorStore, never()).createDescriptor(any(), anyInt(), any(), any());
        }

        @Test
        @DisplayName("should skip OPTIONS requests")
        void skipsOptions() throws Exception {
            var request = mock(ContainerRequestContext.class);
            var response = mock(ContainerResponseContext.class);
            when(response.getStatus()).thenReturn(200);
            when(request.getMethod()).thenReturn("OPTIONS");

            filter.filter(request, response);

            verify(documentDescriptorStore, never()).createDescriptor(any(), anyInt(), any(), any());
        }
    }

    @Nested
    @DisplayName("createNewVersionOfResource (private)")
    class CreateNewVersionOfResource {

        @Test
        @DisplayName("should append version to URI without existing version")
        void appendsVersion() throws Exception {
            Method method = DocumentDescriptorFilter.class.getDeclaredMethod(
                    "createNewVersionOfResource", URI.class, Integer.class);
            method.setAccessible(true);

            URI result = (URI) method.invoke(null,
                    URI.create("eddi://ai.labs.agent/agentstore/agents/abc123"), 2);

            assertEquals("eddi://ai.labs.agent/agentstore/agents/abc123?version=2", result.toString());
        }

        @Test
        @DisplayName("should replace existing version in URI")
        void replacesVersion() throws Exception {
            Method method = DocumentDescriptorFilter.class.getDeclaredMethod(
                    "createNewVersionOfResource", URI.class, Integer.class);
            method.setAccessible(true);

            URI result = (URI) method.invoke(null,
                    URI.create("eddi://ai.labs.agent/agentstore/agents/abc123?version=1"), 3);

            assertEquals("eddi://ai.labs.agent/agentstore/agents/abc123?version=3", result.toString());
        }

        @Test
        @DisplayName("should handle version bump from 1 to 2")
        void versionBump() throws Exception {
            Method method = DocumentDescriptorFilter.class.getDeclaredMethod(
                    "createNewVersionOfResource", URI.class, Integer.class);
            method.setAccessible(true);

            URI result = (URI) method.invoke(null,
                    URI.create("eddi://ai.labs.agent/agentstore/agents/aabbcc?version=1"), 2);

            assertEquals("eddi://ai.labs.agent/agentstore/agents/aabbcc?version=2", result.toString());
        }

        @Test
        @DisplayName("should handle high version number")
        void highVersion() throws Exception {
            Method method = DocumentDescriptorFilter.class.getDeclaredMethod(
                    "createNewVersionOfResource", URI.class, Integer.class);
            method.setAccessible(true);

            URI result = (URI) method.invoke(null,
                    URI.create("eddi://ai.labs.agent/agentstore/agents/abc123?version=99"), 100);

            assertEquals("eddi://ai.labs.agent/agentstore/agents/abc123?version=100", result.toString());
        }
    }

    @Nested
    @DisplayName("isDescriptorStore (private)")
    class IsDescriptorStore {

        @Test
        @DisplayName("should return true for descriptor store path")
        void descriptorPath() throws Exception {
            Method method = DocumentDescriptorFilter.class.getDeclaredMethod(
                    "isDescriptorStore", String.class);
            method.setAccessible(true);

            assertTrue((boolean) method.invoke(null, "/descriptorstore/descriptors/something"));
        }

        @Test
        @DisplayName("should return false for non-descriptor path")
        void nonDescriptorPath() throws Exception {
            Method method = DocumentDescriptorFilter.class.getDeclaredMethod(
                    "isDescriptorStore", String.class);
            method.setAccessible(true);

            assertFalse((boolean) method.invoke(null, "agentstore/agents/123"));
        }

        @Test
        @DisplayName("should return false for null path")
        void nullPath() throws Exception {
            Method method = DocumentDescriptorFilter.class.getDeclaredMethod(
                    "isDescriptorStore", String.class);
            method.setAccessible(true);

            assertFalse((boolean) method.invoke(null, (String) null));
        }

        @Test
        @DisplayName("should return false for empty string")
        void emptyPath() throws Exception {
            Method method = DocumentDescriptorFilter.class.getDeclaredMethod(
                    "isDescriptorStore", String.class);
            method.setAccessible(true);

            assertFalse((boolean) method.invoke(null, ""));
        }
    }

    @Nested
    @DisplayName("isResourceIdValid (private)")
    class IsResourceIdValid {

        @Test
        @DisplayName("should return true for valid resource ID")
        void valid() throws Exception {
            Method method = DocumentDescriptorFilter.class.getDeclaredMethod(
                    "isResourceIdValid", IResourceStore.IResourceId.class);
            method.setAccessible(true);

            var resourceId = new IResourceStore.IResourceId() {
                @Override
                public String getId() {
                    return "aabbccdd11223344eeff5566";
                }

                @Override
                public Integer getVersion() {
                    return 1;
                }
            };

            assertTrue((boolean) method.invoke(null, resourceId));
        }

        @Test
        @DisplayName("should return false for null resource ID")
        void nullId() throws Exception {
            Method method = DocumentDescriptorFilter.class.getDeclaredMethod(
                    "isResourceIdValid", IResourceStore.IResourceId.class);
            method.setAccessible(true);

            assertFalse((boolean) method.invoke(null, (IResourceStore.IResourceId) null));
        }

        @Test
        @DisplayName("should return false for version 0")
        void zeroVersion() throws Exception {
            Method method = DocumentDescriptorFilter.class.getDeclaredMethod(
                    "isResourceIdValid", IResourceStore.IResourceId.class);
            method.setAccessible(true);

            var resourceId = new IResourceStore.IResourceId() {
                @Override
                public String getId() {
                    return "aabbccdd11223344eeff5566";
                }

                @Override
                public Integer getVersion() {
                    return 0;
                }
            };

            assertFalse((boolean) method.invoke(null, resourceId));
        }

        @Test
        @DisplayName("should return false for negative version")
        void negativeVersion() throws Exception {
            Method method = DocumentDescriptorFilter.class.getDeclaredMethod(
                    "isResourceIdValid", IResourceStore.IResourceId.class);
            method.setAccessible(true);

            var resourceId = new IResourceStore.IResourceId() {
                @Override
                public String getId() {
                    return "aabbccdd11223344eeff5566";
                }

                @Override
                public Integer getVersion() {
                    return -1;
                }
            };

            assertFalse((boolean) method.invoke(null, resourceId));
        }

        @Test
        @DisplayName("should return false when id is null")
        void nullIdField() throws Exception {
            Method method = DocumentDescriptorFilter.class.getDeclaredMethod(
                    "isResourceIdValid", IResourceStore.IResourceId.class);
            method.setAccessible(true);

            var resourceId = new IResourceStore.IResourceId() {
                @Override
                public String getId() {
                    return null;
                }

                @Override
                public Integer getVersion() {
                    return 1;
                }
            };

            assertFalse((boolean) method.invoke(null, resourceId));
        }
    }

    @Nested
    @DisplayName("HTTP method helpers (private)")
    class HttpMethodHelpers {

        @Test
        @DisplayName("should detect PUT correctly")
        void detectsPut() throws Exception {
            Method method = DocumentDescriptorFilter.class.getDeclaredMethod("isPUT", String.class);
            method.setAccessible(true);

            assertTrue((boolean) method.invoke(null, "PUT"));
            assertTrue((boolean) method.invoke(null, "put"));
            assertFalse((boolean) method.invoke(null, "GET"));
        }

        @Test
        @DisplayName("should detect POST correctly")
        void detectsPost() throws Exception {
            Method method = DocumentDescriptorFilter.class.getDeclaredMethod("isPOST", String.class);
            method.setAccessible(true);

            assertTrue((boolean) method.invoke(null, "POST"));
            assertFalse((boolean) method.invoke(null, "GET"));
        }

        @Test
        @DisplayName("should detect DELETE correctly")
        void detectsDelete() throws Exception {
            Method method = DocumentDescriptorFilter.class.getDeclaredMethod("isDELETE", String.class);
            method.setAccessible(true);

            assertTrue((boolean) method.invoke(null, "DELETE"));
            assertFalse((boolean) method.invoke(null, "POST"));
        }

        @Test
        @DisplayName("should detect PATCH correctly")
        void detectsPatch() throws Exception {
            Method method = DocumentDescriptorFilter.class.getDeclaredMethod("isPATCH", String.class);
            method.setAccessible(true);

            assertTrue((boolean) method.invoke(null, "PATCH"));
            assertFalse((boolean) method.invoke(null, "PUT"));
        }
    }

    @Nested
    @DisplayName("filter — POST 201 creates descriptor")
    class PostCreatesDescriptor {

        @Test
        @DisplayName("writes the descriptor bound to the request's org (a response filter runs outside the resource's binding)")
        void writesTheDescriptorUnderTheRequestOrg() throws Exception {
            var request = mock(ContainerRequestContext.class);
            var response = mock(ContainerResponseContext.class);
            when(response.getStatus()).thenReturn(201);
            when(request.getMethod()).thenReturn("POST");
            when(response.getHeaderString("Location")).thenReturn("eddi://ai.labs.agent/agentstore/agents/abcdef1234567890ab?version=1");
            when(documentDescriptorStore.readDescriptor("abcdef1234567890ab", 1))
                    .thenThrow(new IResourceStore.ResourceNotFoundException("Not found"));
            AtomicReference<Optional<OrgId>> boundOrg = new AtomicReference<>();
            doAnswer(invocation -> {
                boundOrg.set(OrgContext.current());
                return null;
            }).when(documentDescriptorStore).createDescriptor(any(), anyInt(), any(), any());

            filter.filter(request, response);

            assertEquals(Optional.of(OrgId.DEFAULT), boundOrg.get());
            assertEquals(Optional.empty(), OrgContext.current(), "the binding ends with the filter");
        }

        @Test
        @DisplayName("resolves no org for a response it writes nothing for (a read, a failure)")
        void resolvesNoOrgWithoutDescriptorWork() throws Exception {
            var refusing = OrgTestRequests.refusing();
            var noOrgFilter = new DocumentDescriptorFilter(documentDescriptorStore, conversationDescriptorStore, resourceAccessGuard, refusing);
            var request = mock(ContainerRequestContext.class);
            var response = mock(ContainerResponseContext.class);
            when(request.getMethod()).thenReturn("GET");
            when(response.getStatus()).thenReturn(200);
            noOrgFilter.filter(request, response);
            when(request.getMethod()).thenReturn("POST");
            when(response.getStatus()).thenReturn(500);
            noOrgFilter.filter(request, response);

            assertEquals(0, refusing.resolutions());
        }

        @Test
        @DisplayName("a caller without an org (a platform-plane endpoint) keeps its response and gets no descriptor")
        void aCallerWithoutAnOrgKeepsItsResponse() throws Exception {
            var refusing = OrgTestRequests.refusing();
            var noOrgFilter = new DocumentDescriptorFilter(documentDescriptorStore, conversationDescriptorStore, resourceAccessGuard, refusing);
            Field uriInfoField = DocumentDescriptorFilter.class.getDeclaredField("uriInfo");
            uriInfoField.setAccessible(true);
            uriInfoField.set(noOrgFilter, uriInfo);
            var request = mock(ContainerRequestContext.class);
            var response = mock(ContainerResponseContext.class);
            when(response.getStatus()).thenReturn(201);
            when(request.getMethod()).thenReturn("POST");

            assertDoesNotThrow(() -> noOrgFilter.filter(request, response));

            assertEquals(1, refusing.resolutions());
            verify(documentDescriptorStore, never()).createDescriptor(any(), anyInt(), any(), any());
        }

        @Test
        @DisplayName("should create descriptor for new resource on POST 201")
        void createsDescriptor() throws Exception {
            var request = mock(ContainerRequestContext.class);
            var response = mock(ContainerResponseContext.class);
            when(response.getStatus()).thenReturn(201);
            when(request.getMethod()).thenReturn("POST");
            when(response.getHeaderString("Location"))
                    .thenReturn("eddi://ai.labs.agent/agentstore/agents/abcdef1234567890ab?version=1");

            when(documentDescriptorStore.readDescriptor("abcdef1234567890ab", 1))
                    .thenThrow(new IResourceStore.ResourceNotFoundException("Not found"));

            filter.filter(request, response);

            verify(documentDescriptorStore).createDescriptor(eq("abcdef1234567890ab"), eq(1), any(), any());
        }

        @Test
        @DisplayName("should skip descriptor creation for conversation URIs")
        void skipsConversationUri() throws Exception {
            var request = mock(ContainerRequestContext.class);
            var response = mock(ContainerResponseContext.class);
            when(response.getStatus()).thenReturn(201);
            when(request.getMethod()).thenReturn("POST");
            when(response.getHeaderString("Location"))
                    .thenReturn("eddi://ai.labs.conversation/conversationstore/conversations/abcdef1234567890ab?version=1");

            filter.filter(request, response);

            verify(documentDescriptorStore, never()).createDescriptor(any(), anyInt(), any(), any());
        }

        @Test
        @DisplayName("should not duplicate descriptor if one already exists")
        void doesNotDuplicateDescriptor() throws Exception {
            var request = mock(ContainerRequestContext.class);
            var response = mock(ContainerResponseContext.class);
            when(response.getStatus()).thenReturn(201);
            when(request.getMethod()).thenReturn("POST");
            when(response.getHeaderString("Location"))
                    .thenReturn("eddi://ai.labs.agent/agentstore/agents/aabbccdd11223344eeff5566?version=1");

            // readDescriptor does NOT throw → descriptor already exists
            var existingDescriptor = mock(DocumentDescriptor.class);
            doReturn(existingDescriptor).when(documentDescriptorStore)
                    .readDescriptor("aabbccdd11223344eeff5566", 1);

            filter.filter(request, response);

            verify(documentDescriptorStore, never()).createDescriptor(any(), anyInt(), any(), any());
        }

        @Test
        @DisplayName("should skip POST with 200 status (not 201)")
        void skipsPost200() throws Exception {
            var request = mock(ContainerRequestContext.class);
            var response = mock(ContainerResponseContext.class);
            when(response.getStatus()).thenReturn(200);
            when(request.getMethod()).thenReturn("POST");
            when(response.getHeaderString("Location"))
                    .thenReturn("eddi://ai.labs.agent/agentstore/agents/aabbccdd11223344eeff5566?version=1");

            filter.filter(request, response);

            verify(documentDescriptorStore, never()).createDescriptor(any(), anyInt(), any(), any());
        }

        @Test
        @DisplayName("should skip POST with null Location header")
        void skipsNullLocation() throws Exception {
            var request = mock(ContainerRequestContext.class);
            var response = mock(ContainerResponseContext.class);
            when(response.getStatus()).thenReturn(201);
            when(request.getMethod()).thenReturn("POST");
            when(response.getHeaderString("Location")).thenReturn(null);

            filter.filter(request, response);

            verify(documentDescriptorStore, never()).createDescriptor(any(), anyInt(), any(), any());
        }

        @Test
        @DisplayName("should skip POST with non-URI Location header")
        void skipsNonUriLocation() throws Exception {
            var request = mock(ContainerRequestContext.class);
            var response = mock(ContainerResponseContext.class);
            when(response.getStatus()).thenReturn(201);
            when(request.getMethod()).thenReturn("POST");
            // Location without "://" scheme is not processed
            when(response.getHeaderString("Location")).thenReturn("relative/path/only");

            filter.filter(request, response);

            verify(documentDescriptorStore, never()).createDescriptor(any(), anyInt(), any(), any());
        }
    }

    @Nested
    @DisplayName("filter — DELETE marks descriptor as deleted")
    class DeleteDescriptor {

        @Test
        @DisplayName("should mark descriptor as deleted on DELETE")
        void marksDeleted() throws Exception {
            var request = mock(ContainerRequestContext.class);
            var response = mock(ContainerResponseContext.class);
            when(response.getStatus()).thenReturn(200);
            when(request.getMethod()).thenReturn("DELETE");
            when(response.getHeaderString("Location")).thenReturn(null);
            when(uriInfo.getRequestUri())
                    .thenReturn(URI.create("http://localhost:7070/agentstore/agents/aabbccdd11223344eeff5566?version=1"));
            when(uriInfo.getPath()).thenReturn("/agentstore/agents/aabbccdd11223344eeff5566");

            var descriptor = mock(DocumentDescriptor.class);
            doReturn(descriptor).when(documentDescriptorStore)
                    .readDescriptor("aabbccdd11223344eeff5566", 1);

            filter.filter(request, response);

            verify(descriptor).setDeleted(true);
            verify(documentDescriptorStore).setDescriptor(eq("aabbccdd11223344eeff5566"), eq(1), eq(descriptor), eq(ChangeKind.DELETE));
        }

        @Test
        @DisplayName("a descriptor RestVersionInfo already flagged is written again but recorded once, not twice")
        void alreadyFlaggedRecordsNothing() throws Exception {
            var request = mock(ContainerRequestContext.class);
            var response = mock(ContainerResponseContext.class);
            when(response.getStatus()).thenReturn(200);
            when(request.getMethod()).thenReturn("DELETE");
            when(response.getHeaderString("Location")).thenReturn(null);
            when(uriInfo.getRequestUri())
                    .thenReturn(URI.create("http://localhost:7070/agentstore/agents/aabbccdd11223344eeff5566?version=1"));
            when(uriInfo.getPath()).thenReturn("/agentstore/agents/aabbccdd11223344eeff5566");

            var descriptor = mock(DocumentDescriptor.class);
            when(descriptor.isDeleted()).thenReturn(true);
            doReturn(descriptor).when(documentDescriptorStore)
                    .readDescriptor("aabbccdd11223344eeff5566", 1);

            filter.filter(request, response);

            verify(documentDescriptorStore).setDescriptor(eq("aabbccdd11223344eeff5566"), eq(1), eq(descriptor), eq(ChangeKind.NONE));
        }

        @Test
        @DisplayName("a slash in an unrelated query parameter cannot redirect the deleted flag to another descriptor")
        void queryCannotSelectAnotherDescriptor() throws Exception {
            var request = mock(ContainerRequestContext.class);
            var response = mock(ContainerResponseContext.class);
            when(response.getStatus()).thenReturn(200);
            when(request.getMethod()).thenReturn("DELETE");
            when(response.getHeaderString("Location")).thenReturn(null);
            when(uriInfo.getRequestUri()).thenReturn(URI.create(
                    "http://localhost:7070/outputstore/outputsets/aabbccdd11223344eeff5566?x=/ffffffffffffffffffffffff&version=1"));
            when(uriInfo.getPath()).thenReturn("/outputstore/outputsets/aabbccdd11223344eeff5566");

            var descriptor = mock(DocumentDescriptor.class);
            doReturn(descriptor).when(documentDescriptorStore).readDescriptor("aabbccdd11223344eeff5566", 1);

            filter.filter(request, response);

            verify(documentDescriptorStore, never()).readDescriptor(eq("ffffffffffffffffffffffff"), anyInt());
            verify(documentDescriptorStore).setDescriptor(eq("aabbccdd11223344eeff5566"), eq(1), eq(descriptor), any());
        }

        @Test
        @DisplayName("a DELETE elsewhere whose key is spelled like a configuration id leaves that configuration's descriptor alone")
        void deleteOfAnotherKindOfResourceDoesNotMarkAConfigurationDeleted() throws Exception {
            var request = mock(ContainerRequestContext.class);
            var response = mock(ContainerResponseContext.class);
            when(response.getStatus()).thenReturn(204);
            when(request.getMethod()).thenReturn("DELETE");
            when(response.getHeaderString("Location")).thenReturn(null);
            when(uriInfo.getRequestUri()).thenReturn(URI.create("http://localhost:7070/spacestore/variables/aabbccdd11223344eeff5566?version=1"));
            when(uriInfo.getPath()).thenReturn("/spacestore/variables/aabbccdd11223344eeff5566");

            var descriptor = mock(DocumentDescriptor.class);
            when(descriptor.getResource()).thenReturn(URI.create("eddi://ai.labs.output/outputstore/outputsets/aabbccdd11223344eeff5566?version=1"));
            doReturn(descriptor).when(documentDescriptorStore).readDescriptor("aabbccdd11223344eeff5566", 1);

            filter.filter(request, response);

            verify(descriptor, never()).setDeleted(true);
            verify(documentDescriptorStore, never()).setDescriptor(anyString(), anyInt(), any(), any());
        }

        @Test
        @DisplayName("a DELETE of a sub-resource leaves the descriptor alone — its last segment is not a configuration id")
        void subResourceDeleteDoesNotTouchDescriptors() throws Exception {
            // The upload-file delete: a 32-hex file id that extractResourceId accepts.
            // Looking it up as a descriptor answered a completed delete with a 400 on
            // MongoDB ("hexString has 24 characters").
            var request = mock(ContainerRequestContext.class);
            var response = mock(ContainerResponseContext.class);
            when(response.getStatus()).thenReturn(200);
            when(request.getMethod()).thenReturn("DELETE");
            when(response.getHeaderString("Location")).thenReturn(null);
            String path = "/ragstore/rags/aabbccdd11223344eeff5566/sources/9de1cbd7-51a8-494d-944c-373dae4e1285"
                    + "/files/5ed7a19cf16085bf04ac188c943345ef";
            when(uriInfo.getRequestUri()).thenReturn(URI.create("http://localhost:7070" + path + "?version=1"));
            when(uriInfo.getPath()).thenReturn(path);
            when(documentDescriptorStore.readDescriptor(anyString(), anyInt()))
                    .thenThrow(new IllegalArgumentException("state should be: hexString has 24 characters"));

            assertDoesNotThrow(() -> filter.filter(request, response));

            verify(documentDescriptorStore, never()).readDescriptor(anyString(), anyInt());
            verify(documentDescriptorStore, never()).setDescriptor(anyString(), anyInt(), any(), any());
        }

        @Test
        @DisplayName("only {store}/{collection}/{id} addresses a configuration resource itself")
        void addressesResourceItself() {
            assertTrue(DocumentDescriptorFilter.addressesResourceItself("/agentstore/agents/aabbccdd11223344eeff5566"));
            assertTrue(DocumentDescriptorFilter.addressesResourceItself("ragstore/rags/aabbccdd11223344eeff5566/"));
            assertFalse(DocumentDescriptorFilter.addressesResourceItself("/ragstore/rags/aabbccdd11223344eeff5566/sources/s1/documents"));
            assertFalse(DocumentDescriptorFilter.addressesResourceItself(
                    "/ragstore/rags/aabbccdd11223344eeff5566/sources/s1/files/5ed7a19cf16085bf04ac188c943345ef"));
            assertFalse(DocumentDescriptorFilter.addressesResourceItself("/agentstore/agents"));
            assertFalse(DocumentDescriptorFilter.addressesResourceItself(""));
            assertFalse(DocumentDescriptorFilter.addressesResourceItself(null));
        }
    }

    @Nested
    @DisplayName("filter — PUT/PATCH updates descriptor")
    class PutPatchUpdates {

        @Test
        @DisplayName("should update descriptor version on PUT")
        void updatesOnPut() throws Exception {
            var request = mock(ContainerRequestContext.class);
            var response = mock(ContainerResponseContext.class);
            when(response.getStatus()).thenReturn(200);
            when(request.getMethod()).thenReturn("PUT");
            when(response.getHeaderString("Location"))
                    .thenReturn("eddi://ai.labs.agent/agentstore/agents/aabbccdd11223344eeff5566?version=2");
            when(uriInfo.getPath()).thenReturn("/agentstore/agents/aabbccdd11223344eeff5566");

            var descriptor = mock(DocumentDescriptor.class);
            when(descriptor.getResource())
                    .thenReturn(URI.create("eddi://ai.labs.agent/agentstore/agents/aabbccdd11223344eeff5566?version=1"));
            doReturn(descriptor).when(documentDescriptorStore)
                    .readDescriptor("aabbccdd11223344eeff5566", 1);

            filter.filter(request, response);

            verify(descriptor).setLastModifiedOn(any());
            verify(descriptor).setResource(any());
            verify(documentDescriptorStore).updateDescriptor(eq("aabbccdd11223344eeff5566"), eq(1), eq(descriptor), eq(ChangeKind.UPDATE));
        }

        /**
         * A store that moves its own descriptor (a group, for its in-process MCP
         * callers) already named the new version: moving it again would fail on the
         * stale version and record the update twice.
         */
        @Test
        @DisplayName("leaves a descriptor the store already moved to the new version")
        void skipsADescriptorTheStoreAlreadyMoved() throws Exception {
            var request = mock(ContainerRequestContext.class);
            var response = mock(ContainerResponseContext.class);
            when(response.getStatus()).thenReturn(200);
            when(request.getMethod()).thenReturn("PUT");
            when(response.getHeaderString("Location"))
                    .thenReturn("eddi://ai.labs.group/groupstore/groups/aabbccdd11223344eeff5566?version=2");
            when(uriInfo.getPath()).thenReturn("/groupstore/groups/aabbccdd11223344eeff5566");
            var current = new DocumentDescriptor();
            current.setResource(URI.create("eddi://ai.labs.group/groupstore/groups/aabbccdd11223344eeff5566?version=2"));
            doReturn(current).when(documentDescriptorStore).readDescriptor("aabbccdd11223344eeff5566", 1);

            filter.filter(request, response);

            verify(documentDescriptorStore, never()).updateDescriptor(any(), anyInt(), any(), any());
        }

        @Test
        @DisplayName("should skip PUT for descriptor store paths")
        void skipsDescriptorStorePath() throws Exception {
            var request = mock(ContainerRequestContext.class);
            var response = mock(ContainerResponseContext.class);
            when(response.getStatus()).thenReturn(200);
            when(request.getMethod()).thenReturn("PUT");
            when(response.getHeaderString("Location"))
                    .thenReturn("eddi://ai.labs.descriptor/descriptorstore/descriptors/aabbccdd11223344eeff5566?version=2");
            when(uriInfo.getPath()).thenReturn("/descriptorstore/descriptors/aabbccdd11223344eeff5566");

            filter.filter(request, response);

            verify(documentDescriptorStore, never()).updateDescriptor(any(), anyInt(), any(), any());
        }
    }

    @Nested
    @DisplayName("filter — error handling")
    class ErrorHandling {

        @Test
        @DisplayName("a completed delete is not answered 404 because its descriptor is missing")
        void resourceNotFound() throws Exception {
            var request = mock(ContainerRequestContext.class);
            var response = mock(ContainerResponseContext.class);
            when(response.getStatus()).thenReturn(200);
            when(request.getMethod()).thenReturn("DELETE");
            when(response.getHeaderString("Location")).thenReturn(null);
            when(uriInfo.getRequestUri())
                    .thenReturn(URI.create("http://localhost/agentstore/agents/aabbccdd11223344eeff5566?version=1"));
            when(uriInfo.getPath()).thenReturn("/agentstore/agents/aabbccdd11223344eeff5566");

            doThrow(new IResourceStore.ResourceNotFoundException("Not found"))
                    .when(documentDescriptorStore).readDescriptor("aabbccdd11223344eeff5566", 1);

            assertDoesNotThrow(() -> filter.filter(request, response));
            verify(documentDescriptorStore, never()).setDescriptor(any(), anyInt(), any(), any());
        }

        @Test
        @DisplayName("a stored save is not answered 400 because other writers kept moving its descriptor")
        void resourceModified() throws Exception {
            var request = mock(ContainerRequestContext.class);
            var response = mock(ContainerResponseContext.class);
            when(response.getStatus()).thenReturn(200);
            when(request.getMethod()).thenReturn("PUT");
            when(response.getHeaderString("Location"))
                    .thenReturn("eddi://ai.labs.agent/agentstore/agents/aabbccdd11223344eeff5566?version=2");
            when(uriInfo.getPath()).thenReturn("/agentstore/agents/aabbccdd11223344eeff5566");

            var descriptor = mock(DocumentDescriptor.class);
            when(descriptor.getResource())
                    .thenReturn(URI.create("eddi://ai.labs.agent/agentstore/agents/aabbccdd11223344eeff5566?version=1"));
            doReturn(descriptor).when(documentDescriptorStore)
                    .readDescriptor("aabbccdd11223344eeff5566", 1);

            doThrow(new IResourceStore.ResourceModifiedException("Modified"))
                    .when(documentDescriptorStore).updateDescriptor(eq("aabbccdd11223344eeff5566"), eq(1), any(), any());

            assertDoesNotThrow(() -> filter.filter(request, response));
            verify(documentDescriptorStore, times(IDocumentDescriptorStore.ADVANCE_ATTEMPTS)).updateDescriptor(any(), anyInt(), any(), any());
        }
    }
}
