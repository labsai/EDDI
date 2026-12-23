/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Tests that PostgresResourceStorageFactory correctly creates storage
 * instances.
 */
class PostgresResourceStorageFactoryTest {

    @Test
    void shouldImplementFactoryInterface() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        @SuppressWarnings("unchecked")
        Instance<DataSource> dataSourceInstance = mock(Instance.class);
        when(dataSourceInstance.get()).thenReturn(dataSource);

        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        IJsonSerialization jsonSerialization = mock(IJsonSerialization.class);

        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        PostgresResourceStorageTest.answerOrgColumnPresent(connection);

        PostgresResourceStorageFactory factory = new PostgresResourceStorageFactory(dataSourceInstance, jsonSerialization);

        assertInstanceOf(IResourceStorageFactory.class, factory);
    }

    @Test
    void shouldCreatePostgresStorage() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        @SuppressWarnings("unchecked")
        Instance<DataSource> dataSourceInstance = mock(Instance.class);
        when(dataSourceInstance.get()).thenReturn(dataSource);

        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        IJsonSerialization jsonSerialization = mock(IJsonSerialization.class);
        IDocumentBuilder documentBuilder = mock(IDocumentBuilder.class);

        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        PostgresResourceStorageTest.answerOrgColumnPresent(connection);

        PostgresResourceStorageFactory factory = new PostgresResourceStorageFactory(dataSourceInstance, jsonSerialization);

        IResourceStorage<String> storage = factory.create("test_collection", documentBuilder, String.class);

        assertNotNull(storage);
        assertInstanceOf(PostgresResourceStorage.class, storage);
    }

    @Test
    void shouldMaterialiseIndexHintsInsteadOfDiscardingThem() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        @SuppressWarnings("unchecked")
        Instance<DataSource> dataSourceInstance = mock(Instance.class);
        when(dataSourceInstance.get()).thenReturn(dataSource);

        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        IJsonSerialization jsonSerialization = mock(IJsonSerialization.class);
        IDocumentBuilder documentBuilder = mock(IDocumentBuilder.class);

        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        PostgresResourceStorageTest.answerOrgColumnPresent(connection);
        // The catalogue knows no earlier release's index: a fresh database.
        PreparedStatement lookup = mock(PreparedStatement.class);
        when(connection.prepareStatement(anyString())).thenReturn(lookup);
        when(lookup.executeQuery()).thenReturn(mock(ResultSet.class));

        PostgresResourceStorageFactory factory = new PostgresResourceStorageFactory(dataSourceInstance, jsonSerialization);
        factory.create("descriptors", documentBuilder, String.class, "lastModifiedOn");

        // The factory used to accept `indexes` and silently drop it, so callers
        // that passed real hints (AgentStore, WorkflowStore, DescriptorStore) got
        // sequential scans with no way to tell.
        ArgumentCaptor<String> executed = ArgumentCaptor.forClass(String.class);
        verify(statement, atLeastOnce()).execute(executed.capture());
        assertTrue(String.join("\n", executed.getAllValues()).contains("data ->> 'lastModifiedOn'"),
                "expected an expression index for the declared field, got: " + executed.getAllValues());
    }

    @Test
    void shouldExposeDataSource() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        @SuppressWarnings("unchecked")
        Instance<DataSource> dataSourceInstance = mock(Instance.class);
        when(dataSourceInstance.get()).thenReturn(dataSource);

        IJsonSerialization jsonSerialization = mock(IJsonSerialization.class);

        PostgresResourceStorageFactory factory = new PostgresResourceStorageFactory(dataSourceInstance, jsonSerialization);

        assertSame(dataSource, factory.getDataSource());
    }
}
