/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.rest.interceptors;

import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.configs.changes.ConfigChangeContext;
import ai.labs.eddi.configs.changes.ConfigChangeRecorder;
import ai.labs.eddi.configs.changes.IConfigChangeStore;
import ai.labs.eddi.configs.changes.mongo.ConfigChangeStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.descriptors.mongo.DocumentDescriptorStore;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.rest.RestVersionInfo;
import ai.labs.eddi.datastore.HistorizedResourceStore;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.mongo.MongoResourceStorageFactory;
import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.datastore.postgres.PostgresConfigChangeStore;
import ai.labs.eddi.datastore.postgres.PostgresResourceStorageFactory;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.datastore.serialization.DocumentBuilder;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.org.OrgTestRequests;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A configuration whose descriptor missed a version, against the real stores on
 * MongoDB and PostgreSQL: the configuration goes through
 * {@link RestVersionInfo}, its answer through {@link DocumentDescriptorFilter},
 * as on an HTTP request. Every save after the miss used to be stored and
 * answered with 404.
 */
@DisplayName("A descriptor that missed a version catches up — MongoDB and PostgreSQL alike")
class DescriptorCatchUpParityTest extends MongoTestBase {

    private static final String TYPE = "eddi://ai.labs.rag/ragstore/rags/";

    enum Backend {
        MONGO, POSTGRES
    }

    private ConfigChangeRecorder recorder;
    private IConfigChangeStore changes;
    private final UriInfo uriInfo = mock(UriInfo.class);
    private DocumentDescriptorStore descriptors;
    private RestVersionInfo<RagConfiguration> rags;
    private DocumentDescriptorFilter filter;
    private String id;

    /** A configuration at version 1 with its descriptor, both created over REST. */
    private void given(Backend backend) {
        IResourceStorageFactory factory = backend == Backend.MONGO
                ? new MongoResourceStorageFactory(getDatabase())
                : new PostgresResourceStorageFactory(PostgresTestBase.createDataSourceInstance(), jsonSerialization);
        var builder = new DocumentBuilder(jsonSerialization);
        changes = backend == Backend.MONGO
                ? new ConfigChangeStore(getDatabase())
                : new PostgresConfigChangeStore(PostgresTestBase.createDataSourceInstance());
        // The real recorder over the real change log: how many rows a version gets is
        // decided there, not by how often it is asked.
        recorder = spy(new ConfigChangeRecorder(changes, new ConfigChangeContext(null, null, null), new SimpleMeterRegistry(), null,
                null));
        descriptors = new DocumentDescriptorStore(factory, builder, recorder);
        ResourceAccessGuard guard = mock(ResourceAccessGuard.class);
        when(guard.stampNewDescriptor(any())).thenAnswer(invocation -> invocation.getArgument(0));
        rags = new RestVersionInfo<>(TYPE, new HistorizedResourceStore<>(factory.create("rags", builder, RagConfiguration.class)), descriptors,
                guard);
        filter = new DocumentDescriptorFilter(descriptors, mock(IConversationDescriptorStore.class), guard, OrgTestRequests.singleMode());
        filter.uriInfo = uriInfo;

        Response created = rags.create(named("v1"));
        String path = created.getLocation().getPath();
        id = path.substring(path.lastIndexOf('/') + 1);
        answer("POST", 1, created);
    }

    private static RagConfiguration named(String name) {
        var rag = new RagConfiguration();
        rag.setName(name);
        return rag;
    }

    /** Sends what the store answered through the response filter. */
    private void answer(String method, int version, Response stored) {
        when(uriInfo.getPath()).thenReturn("/ragstore/rags/" + id);
        when(uriInfo.getRequestUri()).thenReturn(URI.create("http://localhost:7070/ragstore/rags/" + id + "?version=" + version));
        var request = mock(ContainerRequestContext.class);
        when(request.getMethod()).thenReturn(method);
        var response = mock(ContainerResponseContext.class);
        int status = stored.getStatus();
        String location = stored.getLocation() == null ? null : stored.getLocation().toString();
        when(response.getStatus()).thenReturn(status);
        when(response.getHeaderString("Location")).thenReturn(location);
        filter.filter(request, response);
    }

    /** The write lands, its descriptor update does not. */
    private void saveMissingTheDescriptor(int version) {
        assertEquals(200, rags.update(id, version, named("missed")).getStatus());
    }

    private void assertDescribed(int version) throws Exception {
        assertEquals(URI.create(TYPE + id + "?version=" + version), descriptors.readDescriptor(id, version).getResource());
    }

    @ParameterizedTest
    @EnumSource(Backend.class)
    void theNextSaveMovesTheDescriptorThroughEveryVersionItMissed(Backend backend) throws Exception {
        given(backend);
        saveMissingTheDescriptor(1);
        saveMissingTheDescriptor(2);
        assertEquals(1, descriptors.getCurrentResourceId(id).getVersion());

        answer("PUT", 3, rags.update(id, 3, named("v4")));

        assertEquals(4, rags.getCurrentResourceId(id).getVersion());
        assertEquals(4, descriptors.getCurrentResourceId(id).getVersion(), "deployment looks a descriptor up by the resource's version");
        for (int version = 1; version <= 4; version++) {
            assertDescribed(version);
        }
        verify(recorder, times(1)).record(ChangeKind.UPDATE, URI.create(TYPE + id + "?version=4"), 3);
        verify(recorder, never()).record(ChangeKind.UPDATE, URI.create(TYPE + id + "?version=3"), 2);

        answer("PATCH", 4, rags.update(id, 4, named("v5")));
        assertDescribed(5);
    }

    @ParameterizedTest
    @EnumSource(Backend.class)
    void aStaleSaveIsStillRefusedByTheStore(Backend backend) {
        given(backend);
        saveMissingTheDescriptor(1);

        assertThrows(IResourceStore.ResourceModifiedException.class, () -> rags.update(id, 1, named("stale")));
    }

    /** The answers of two saves can reach the filter in the other order. */
    @ParameterizedTest
    @EnumSource(Backend.class)
    void aSaveOvertakenByALaterOneIsRecordedAndAnswered(Backend backend) throws Exception {
        given(backend);
        Response first = rags.update(id, 1, named("v2"));
        Response second = rags.update(id, 2, named("v3"));

        answer("PUT", 2, second);
        answer("PUT", 1, first);

        assertEquals(3, descriptors.getCurrentResourceId(id).getVersion());
        assertDescribed(3);
        verify(recorder, times(1)).record(ChangeKind.UPDATE, first.getLocation(), 1);
        verify(recorder, times(1)).record(ChangeKind.UPDATE, second.getLocation(), 2);
    }

    @ParameterizedTest
    @EnumSource(Backend.class)
    void aSaveOfAConfigurationWithoutADescriptorIsNotAnError(Backend backend) {
        given(backend);
        descriptors.deleteAllDescriptor(id, ChangeKind.NONE);

        answer("PUT", 1, rags.update(id, 1, named("v2")));

        assertThrows(IResourceStore.ResourceNotFoundException.class, () -> descriptors.getCurrentResourceId(id),
                "creating one here would make the editor its owner");
    }

    @ParameterizedTest
    @EnumSource(Backend.class)
    void aDeleteFlagsALaggingDescriptor(Backend backend) throws Exception {
        given(backend);
        saveMissingTheDescriptor(1);

        answer("DELETE", 2, rags.delete(id, 2));

        DocumentDescriptor current = descriptors.readCurrentDescriptor(id);
        assertTrue(current.isDeleted());
        verify(recorder, times(1)).record(ChangeKind.DELETE, current.getResource(), null);
    }
    private long updateRows(int version) {
        return changes.history(id, 0, 50).stream().filter(row -> row.kind() == ChangeKind.UPDATE && row.resourceVersion() == version).count();
    }

    private DocumentDescriptor flaggedDeleted(int descriptorVersion) throws Exception {
        DocumentDescriptor descriptor = descriptors.readDescriptor(id, descriptorVersion);
        descriptor.setDeleted(true);
        return descriptor;
    }

    /**
     * A save read the descriptor, a DELETE flagged it, then the save promoted it.
     */
    @ParameterizedTest
    @EnumSource(Backend.class)
    void aPromotionReadBeforeADeleteDoesNotUndoIt(Backend backend) throws Exception {
        given(backend);
        Response saved = rags.update(id, 1, named("v2"));
        DocumentDescriptor readBeforeTheDelete = descriptors.readDescriptor(id, 1);
        descriptors.setDescriptor(id, 1, flaggedDeleted(1), ChangeKind.DELETE);

        readBeforeTheDelete.setResource(saved.getLocation());
        descriptors.updateDescriptor(id, 1, readBeforeTheDelete, ChangeKind.UPDATE);

        assertTrue(descriptors.readCurrentDescriptor(id).isDeleted());
    }

    /**
     * A DELETE read the descriptor version, a save promoted it, then the DELETE
     * flagged.
     */
    @ParameterizedTest
    @EnumSource(Backend.class)
    void aDeleteOvertakenByAPromotionFlagsTheCurrentDescriptor(Backend backend) throws Exception {
        given(backend);
        Response saved = rags.update(id, 1, named("v2"));
        DocumentDescriptor deleted = flaggedDeleted(1);
        answer("PUT", 1, saved);

        descriptors.setDescriptor(id, 1, deleted, ChangeKind.DELETE);

        assertEquals(2, descriptors.getCurrentResourceId(id).getVersion());
        assertTrue(descriptors.readCurrentDescriptor(id).isDeleted());
    }

    /**
     * A later save's catch-up has filled this save's version in, recording nothing,
     * and has not moved on yet.
     */
    @ParameterizedTest
    @EnumSource(Backend.class)
    void aSaveWhoseVersionALaterOneFilledInKeepsItsRow(Backend backend) throws Exception {
        given(backend);
        Response first = rags.update(id, 1, named("v2"));
        Response second = rags.update(id, 2, named("v3"));
        descriptors.advanceDescriptor(id, first.getLocation(), ChangeKind.NONE);
        assertEquals(0, updateRows(2), "the catch-up does not know who wrote it");

        answer("PUT", 1, first);
        answer("PUT", 2, second);

        assertEquals(1, updateRows(2));
        assertEquals(1, updateRows(3));
    }

    /** The store moved the descriptor in-process, a later save overtook it. */
    @ParameterizedTest
    @EnumSource(Backend.class)
    void aVersionClaimedTwiceGetsOneRow(Backend backend) throws Exception {
        given(backend);
        Response first = rags.update(id, 1, named("v2"));
        descriptors.advanceDescriptor(id, first.getLocation(), ChangeKind.UPDATE);
        Response second = rags.update(id, 2, named("v3"));
        descriptors.advanceDescriptor(id, second.getLocation(), ChangeKind.UPDATE);

        answer("PUT", 1, first);
        answer("PUT", 2, second);

        assertEquals(1, updateRows(2));
        assertEquals(1, updateRows(3));
    }

    @ParameterizedTest
    @EnumSource(Backend.class)
    void aSaveWithoutADescriptorStillHasItsRow(Backend backend) {
        given(backend);
        descriptors.deleteAllDescriptor(id, ChangeKind.NONE);

        answer("PUT", 1, rags.update(id, 1, named("v2")));

        assertEquals(1, updateRows(2));
    }
}
