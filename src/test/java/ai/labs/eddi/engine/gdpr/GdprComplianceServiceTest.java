/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.gdpr;

import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard;
import ai.labs.eddi.engine.audit.AuditHmac;
import ai.labs.eddi.configs.groups.ISharedArtifactStore;
import ai.labs.eddi.configs.groups.mongo.GroupConversationStore;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.IAuditStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.delegation.DelegationLedger;
import ai.labs.eddi.engine.documents.library.LibraryIdentity;
import ai.labs.eddi.engine.documents.library.gdpr.LibraryDocumentsGdprParticipant;
import ai.labs.eddi.engine.documents.library.gdpr.LibraryPendingDeletesGdprParticipant;
import ai.labs.eddi.engine.caching.CacheFactory;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.engine.memory.IConversationCheckpointStore;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.descriptor.model.ConversationDescriptor;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.runtime.IDatabaseLogs;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.engine.triggermanagement.IUserConversationStore;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.triggermanagement.model.UserConversation;
import ai.labs.eddi.engine.triggermanagement.rest.RestUserConversationStore;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.secrets.AutoVaultedSecrets;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.inject.Instance;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import ai.labs.eddi.engine.cluster.rpc.IClusterRpc;
import ai.labs.eddi.engine.cluster.KvKeys;
import java.time.Duration;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/**
 * Unit tests for {@link GdprComplianceService}. Verifies cascade deletion order
 * and export data aggregation.
 *
 * @author ginccc
 * @since 6.0.0
 */
class GdprComplianceServiceTest {

    private static final String USER_ID = "test-user-123";

    private IUserMemoryStore userMemoryStore;
    private IConversationMemoryStore conversationMemoryStore;
    private IUserConversationStore userConversationStore;
    private IDatabaseLogs databaseLogs;
    private IAuditStore auditStore;
    private AuditLedgerService auditLedgerService;
    private IHitlToolJournalStore hitlToolJournalStore;
    private GdprComplianceService service;
    private Instance<IAttachmentStore> attachmentStorageInstance;
    private IAttachmentStore attachmentStore;
    private IConversationDescriptorStore conversationDescriptorStore;
    private IConversationCheckpointStore checkpointStore;
    private GroupConversationStore groupConversationStore;
    private Instance<GroupConversationStore> groupConversationStoreInstance;
    private ISharedArtifactStore sharedArtifactStore;
    private Instance<ISharedArtifactStore> sharedArtifactStoreInstance;
    private IScheduleStore scheduleStore;
    private CacheFactory cacheFactory;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        userMemoryStore = mock(IUserMemoryStore.class);
        conversationMemoryStore = mock(IConversationMemoryStore.class);
        userConversationStore = mock(IUserConversationStore.class);
        databaseLogs = mock(IDatabaseLogs.class);
        auditStore = mock(IAuditStore.class);
        auditLedgerService = mock(AuditLedgerService.class);
        hitlToolJournalStore = mock(IHitlToolJournalStore.class);
        conversationDescriptorStore = mock(IConversationDescriptorStore.class);
        checkpointStore = mock(IConversationCheckpointStore.class);
        groupConversationStore = mock(GroupConversationStore.class);
        groupConversationStoreInstance = mock(Instance.class);
        when(groupConversationStoreInstance.isResolvable()).thenReturn(true);
        when(groupConversationStoreInstance.get()).thenReturn(groupConversationStore);
        sharedArtifactStore = mock(ISharedArtifactStore.class);
        sharedArtifactStoreInstance = mock(Instance.class);
        when(sharedArtifactStoreInstance.isResolvable()).thenReturn(true);
        when(sharedArtifactStoreInstance.get()).thenReturn(sharedArtifactStore);
        scheduleStore = mock(IScheduleStore.class);
        // A real cache factory, not a mock: the cache-invalidation test needs the
        // same Caffeine instance the REST store reads through.
        cacheFactory = new CacheFactory();

        attachmentStorageInstance = mock(Instance.class);
        attachmentStore = mock(IAttachmentStore.class);
        when(attachmentStorageInstance.isResolvable()).thenReturn(false);

        service = newService(attachmentStorageInstance);
    }

    /**
     * A service with restriction caching switched <em>on</em>
     * ({@code eddi.gdpr.restriction-cache-ttl-seconds=30}) — the single-node /
     * conversation-affinity optimisation, which is opt-in and not the shipped
     * default. The cache semantics below (publish on restrict, publish on
     * unrestrict, monotone-toward-restriction on a concurrent miss) only exist when
     * it is switched on, so they are pinned against a service that has it. The
     * default is pinned separately, by
     * {@code isProcessingRestricted_defaultConfiguration_*}.
     */
    private GdprComplianceService newService(Instance<IAttachmentStore> attachments) {
        return new GdprComplianceService(
                userMemoryStore, conversationMemoryStore,
                userConversationStore, databaseLogs, auditStore,
                auditLedgerService, attachments, hitlToolJournalStore,
                conversationDescriptorStore, checkpointStore,
                groupConversationStoreInstance, sharedArtifactStoreInstance, scheduleStore, cacheFactory, 30L);
    }

    /**
     * scope:"secret" values live in vault slots owned by the user. Erasure must
     * delete them — sweeping the default tenant plus every tenant the user's
     * conversations point into, read BEFORE those snapshots are deleted.
     */
    @Test
    @SuppressWarnings("unchecked")
    void deleteUserData_deletesAutoVaultedSecrets_inEveryTenantTheConversationsName() throws Exception {
        var cleaner = mock(AutoVaultedSecrets.class);
        Instance<AutoVaultedSecrets> cleanerInstance = mock(Instance.class);
        when(cleanerInstance.isResolvable()).thenReturn(true);
        when(cleanerInstance.get()).thenReturn(cleaner);
        var withVault = new GdprComplianceService(userMemoryStore, conversationMemoryStore, userConversationStore, databaseLogs, auditStore,
                auditLedgerService, attachmentStorageInstance, hitlToolJournalStore, conversationDescriptorStore, checkpointStore,
                groupConversationStoreInstance, sharedArtifactStoreInstance, scheduleStore, null, null, List.of(), cleanerInstance, cacheFactory,
                30L);

        when(conversationMemoryStore.getConversationIdsByUserId("user-1")).thenReturn(List.of("c1"));
        var snapshot = new ConversationMemorySnapshot();
        var vaulted = new Property("apiKey", "${vault:acme/agent.u0123456789abcdef.0123456789ab.apiKey}", Property.Scope.conversation);
        vaulted.setAutoVaulted(Boolean.TRUE);
        snapshot.setConversationProperties(new LinkedHashMap<>(Map.of("apiKey", vaulted)));
        when(conversationMemoryStore.loadConversationMemorySnapshot("c1")).thenReturn(snapshot);
        when(cleaner.deleteForUser(eq("user-1"), any())).thenReturn(3);

        var result = withVault.deleteUserData("user-1");

        var tenants = ArgumentCaptor.forClass(Collection.class);
        verify(cleaner).deleteForUser(eq("user-1"), tenants.capture());
        assertTrue(tenants.getValue().contains("acme"), "the tenant named by the conversation must be swept: " + tenants.getValue());
        assertEquals(3, result.autoVaultedSecretsDeleted());
        assertTrue(result.complete(), result.failedSteps().toString());
        // read before the snapshots are deleted
        var order = inOrder(conversationMemoryStore);
        order.verify(conversationMemoryStore).loadConversationMemorySnapshot("c1");
        order.verify(conversationMemoryStore).deleteConversationsByUserId("user-1");
    }

    @Test
    @SuppressWarnings("unchecked")
    void deleteUserData_secretSweepFailure_isReportedNotSwallowed() throws Exception {
        var cleaner = mock(AutoVaultedSecrets.class);
        Instance<AutoVaultedSecrets> cleanerInstance = mock(Instance.class);
        when(cleanerInstance.isResolvable()).thenReturn(true);
        when(cleanerInstance.get()).thenReturn(cleaner);
        var withVault = new GdprComplianceService(userMemoryStore, conversationMemoryStore, userConversationStore, databaseLogs, auditStore,
                auditLedgerService, attachmentStorageInstance, hitlToolJournalStore, conversationDescriptorStore, checkpointStore,
                groupConversationStoreInstance, sharedArtifactStoreInstance, scheduleStore, null, null, List.of(), cleanerInstance, cacheFactory,
                30L);
        when(conversationMemoryStore.getConversationIdsByUserId("user-1")).thenReturn(List.of());
        when(cleaner.deleteForUser(eq("user-1"), any())).thenThrow(new ISecretProvider.SecretProviderException("vault down"));

        var result = withVault.deleteUserData("user-1");

        assertTrue(result.failedSteps().contains("autoVaultedSecrets"), result.failedSteps().toString());
        assertFalse(result.complete());
        // The snapshots are the only record of a custom tenant the secrets live in —
        // deleting them now would leave a retry nothing to find.
        verify(conversationMemoryStore, never()).deleteConversationsByUserId("user-1");
        assertTrue(result.failedSteps().contains("conversations"), result.failedSteps().toString());
    }

    /**
     * A tenant named only in the undo history — the current property has since
     * moved to another one — must still be swept.
     */
    @Test
    @SuppressWarnings("unchecked")
    void deleteUserData_sweepsATenantOnlyTheUndoHistoryNames() throws Exception {
        var cleaner = mock(AutoVaultedSecrets.class);
        Instance<AutoVaultedSecrets> cleanerInstance = mock(Instance.class);
        when(cleanerInstance.isResolvable()).thenReturn(true);
        when(cleanerInstance.get()).thenReturn(cleaner);
        var withVault = new GdprComplianceService(userMemoryStore, conversationMemoryStore, userConversationStore, databaseLogs, auditStore,
                auditLedgerService, attachmentStorageInstance, hitlToolJournalStore, conversationDescriptorStore, checkpointStore,
                groupConversationStoreInstance, sharedArtifactStoreInstance, scheduleStore, null, null, List.of(), cleanerInstance, cacheFactory,
                30L);

        var memory = new ConversationMemory("aabbccddeeff112233445566", "agent", 1, "user-1");
        memory.getConversationProperties().put("apiKey", vaulted("${vault:acme/agent.u0123456789abcdef.0123456789ab.apiKey}"));
        memory.startNextStep();
        var baseline = memory.serializedProperties();
        memory.getConversationProperties().put("apiKey", vaulted("${vault:agent.u0123456789abcdef.ba9876543210.apiKey}"));
        memory.recordPropertyChanges(baseline);
        when(conversationMemoryStore.getConversationIdsByUserId("user-1")).thenReturn(List.of("c1"));
        when(conversationMemoryStore.loadConversationMemorySnapshot("c1")).thenReturn(ConversationMemoryUtilities.convertConversationMemory(memory));

        withVault.deleteUserData("user-1");

        var tenants = ArgumentCaptor.forClass(Collection.class);
        verify(cleaner).deleteForUser(eq("user-1"), tenants.capture());
        assertTrue(tenants.getValue().contains("acme"), "the tenant the undo history names must be swept: " + tenants.getValue());
    }

    private static Property vaulted(String reference) {
        var property = new Property("apiKey", reference, Property.Scope.conversation);
        property.setAutoVaulted(Boolean.TRUE);
        return property;
    }

    @Test
    void deleteUserData_cascadesAcrossAllStores() throws Exception {
        // Given
        when(userMemoryStore.countEntries(USER_ID)).thenReturn(5L);
        when(conversationMemoryStore.deleteConversationsByUserId(USER_ID))
                .thenReturn(3L);
        when(userConversationStore.deleteAllForUser(USER_ID)).thenReturn(2L);
        when(databaseLogs.pseudonymizeByUserId(eq(USER_ID), anyString()))
                .thenReturn(10L);
        when(auditStore.pseudonymizeByUserId(eq(USER_ID), anyString()))
                .thenReturn(15L);

        // When
        GdprDeletionResult result = service.deleteUserData(USER_ID);

        // Then
        assertEquals(USER_ID, result.userId());
        assertEquals(5, result.memoriesDeleted());
        assertEquals(3, result.conversationsDeleted());
        assertEquals(2, result.conversationMappingsDeleted());
        assertEquals(10, result.logsPseudonymized());
        assertEquals(15, result.auditEntriesPseudonymized());
        assertNotNull(result.completedAt());

        // Verify cascade order: all stores called (user memories twice: step 1 and
        // the re-sweep for writes that landed while the cascade ran)
        verify(userMemoryStore, times(2)).deleteAllForUser(USER_ID);
        verify(conversationMemoryStore).deleteConversationsByUserId(USER_ID);
        verify(userConversationStore).deleteAllForUser(USER_ID);
        verify(databaseLogs).pseudonymizeByUserId(eq(USER_ID), anyString());
        verify(auditStore).pseudonymizeByUserId(eq(USER_ID), anyString());
    }

    @Test
    void deleteUserData_deletesHitlToolJournalEntries() throws Exception {
        // Given — user has two conversations, each with journal entries
        when(userMemoryStore.countEntries(USER_ID)).thenReturn(0L);
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID))
                .thenReturn(List.of("conv-1", "conv-2"));
        when(hitlToolJournalStore.deleteByConversationId("conv-1")).thenReturn(2L);
        when(hitlToolJournalStore.deleteByConversationId("conv-2")).thenReturn(3L);
        when(conversationMemoryStore.deleteConversationsByUserId(USER_ID)).thenReturn(2L);
        when(userConversationStore.deleteAllForUser(USER_ID)).thenReturn(0L);
        when(databaseLogs.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);
        when(auditStore.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);

        // When
        service.deleteUserData(USER_ID);

        // Then — journal deletion runs per conversation, BEFORE conversations are
        // deleted
        var inOrder = inOrder(hitlToolJournalStore, conversationDescriptorStore, conversationMemoryStore);
        inOrder.verify(hitlToolJournalStore).deleteByConversationId("conv-1");
        inOrder.verify(hitlToolJournalStore).deleteByConversationId("conv-2");
        inOrder.verify(conversationDescriptorStore).deleteAllDescriptor("conv-1");
        inOrder.verify(conversationDescriptorStore).deleteAllDescriptor("conv-2");
        inOrder.verify(conversationMemoryStore).deleteConversationsByUserId(USER_ID);
    }

    @Test
    void deleteUserData_continuesWhenJournalDeleteFails() throws Exception {
        // Given — journal store throws, but the cascade must continue
        when(userMemoryStore.countEntries(USER_ID)).thenReturn(0L);
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID))
                .thenReturn(List.of("conv-1"));
        when(hitlToolJournalStore.deleteByConversationId("conv-1"))
                .thenThrow(new RuntimeException("Journal store unavailable"));
        when(conversationMemoryStore.deleteConversationsByUserId(USER_ID)).thenReturn(1L);
        when(userConversationStore.deleteAllForUser(USER_ID)).thenReturn(0L);
        when(databaseLogs.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);
        when(auditStore.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);

        // When — should not throw
        GdprDeletionResult result = service.deleteUserData(USER_ID);

        // Then — cascade continued past the journal failure, but kept the snapshots:
        // they are how a retry finds the journal entries still left
        assertNotNull(result);
        assertEquals(0, result.conversationsDeleted());
        verify(conversationMemoryStore, never()).deleteConversationsByUserId(USER_ID);
        verify(userConversationStore).deleteAllForUser(USER_ID);
        assertTrue(result.failedSteps().contains("hitlToolJournal"), result.failedSteps().toString());
        assertTrue(result.failedSteps().contains("conversations"), result.failedSteps().toString());
    }

    @Test
    void deleteUserData_pseudonymUsesConsistentHash() throws Exception {
        // Given
        when(userMemoryStore.countEntries(USER_ID)).thenReturn(0L);
        when(conversationMemoryStore.deleteConversationsByUserId(USER_ID))
                .thenReturn(0L);
        when(userConversationStore.deleteAllForUser(USER_ID)).thenReturn(0L);
        when(databaseLogs.pseudonymizeByUserId(eq(USER_ID), anyString()))
                .thenReturn(0L);
        when(auditStore.pseudonymizeByUserId(eq(USER_ID), anyString()))
                .thenReturn(0L);

        // When
        service.deleteUserData(USER_ID);

        // Then — same pseudonym used for both logs and audit
        var logsCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        var auditCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(databaseLogs).pseudonymizeByUserId(eq(USER_ID),
                logsCaptor.capture());
        verify(auditStore).pseudonymizeByUserId(eq(USER_ID),
                auditCaptor.capture());

        String logsPseudonym = logsCaptor.getValue();
        String auditPseudonym = auditCaptor.getValue();
        assertEquals(logsPseudonym, auditPseudonym,
                "Same pseudonym must be used across all stores");
        assertTrue(logsPseudonym.startsWith("gdpr-erased:"),
                "Pseudonym must have gdpr-erased: prefix");
    }

    @Test
    void deleteUserData_continuesOnPartialFailure() throws Exception {
        // Given — memory store throws, but others should still execute
        when(userMemoryStore.countEntries(USER_ID))
                .thenThrow(new RuntimeException("DB connection failed"));
        when(conversationMemoryStore.deleteConversationsByUserId(USER_ID))
                .thenReturn(2L);
        when(userConversationStore.deleteAllForUser(USER_ID)).thenReturn(1L);
        when(databaseLogs.pseudonymizeByUserId(eq(USER_ID), anyString()))
                .thenReturn(5L);
        when(auditStore.pseudonymizeByUserId(eq(USER_ID), anyString()))
                .thenReturn(8L);

        // When
        GdprDeletionResult result = service.deleteUserData(USER_ID);

        // Then — partial results, but no exception thrown
        assertEquals(0, result.memoriesDeleted()); // failed
        assertEquals(2, result.conversationsDeleted()); // succeeded
        assertEquals(1, result.conversationMappingsDeleted());
        assertEquals(5, result.logsPseudonymized());
        assertEquals(8, result.auditEntriesPseudonymized());
    }

    @Test
    @SuppressWarnings("unchecked")
    void deleteUserData_deletesAttachmentsWhenStorageAvailable() throws Exception {
        // Given — attachment storage is resolvable
        Instance<IAttachmentStore> attachInstance = mock(Instance.class);
        when(attachInstance.isResolvable()).thenReturn(true);
        var attachmentStorage = mock(IAttachmentStore.class);
        when(attachInstance.get()).thenReturn(attachmentStorage);
        when(attachmentStorage.deleteByConversation("conv-1")).thenReturn(2L);
        when(attachmentStorage.deleteByConversation("conv-2")).thenReturn(3L);

        var serviceWithAttachments = newService(attachInstance);

        when(userMemoryStore.countEntries(USER_ID)).thenReturn(0L);
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID))
                .thenReturn(List.of("conv-1", "conv-2"));
        when(conversationMemoryStore.deleteConversationsByUserId(USER_ID))
                .thenReturn(2L);
        when(userConversationStore.deleteAllForUser(USER_ID)).thenReturn(0L);
        when(databaseLogs.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);
        when(auditStore.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);

        // When
        serviceWithAttachments.deleteUserData(USER_ID);

        // Then
        verify(attachmentStorage).deleteByConversation("conv-1");
        verify(attachmentStorage).deleteByConversation("conv-2");
    }

    @Test
    @SuppressWarnings("unchecked")
    void deleteUserData_handlesAttachmentFailureGracefully() throws Exception {
        // Given — attachment storage throws
        Instance<IAttachmentStore> attachInstance = mock(Instance.class);
        when(attachInstance.isResolvable()).thenReturn(true);
        var attachmentStorage = mock(IAttachmentStore.class);
        when(attachInstance.get()).thenReturn(attachmentStorage);

        var serviceWithAttachments = newService(attachInstance);

        when(userMemoryStore.countEntries(USER_ID)).thenReturn(0L);
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID))
                .thenThrow(new RuntimeException("Attachment storage error"));
        when(conversationMemoryStore.deleteConversationsByUserId(USER_ID))
                .thenReturn(0L);
        when(userConversationStore.deleteAllForUser(USER_ID)).thenReturn(0L);
        when(databaseLogs.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);
        when(auditStore.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);

        // When — should not throw
        GdprDeletionResult result = serviceWithAttachments.deleteUserData(USER_ID);

        // Then — the cascade continues, but the snapshots are kept: they are the only
        // record a retry can find the conversations through.
        assertNotNull(result);
        verify(conversationMemoryStore, never()).deleteConversationsByUserId(USER_ID);
        assertTrue(result.failedSteps().contains("conversations"), result.failedSteps().toString());
        assertTrue(result.failedSteps().contains("conversationIdLookup"), result.failedSteps().toString());
    }

    @Test
    void deleteUserData_checkpointDeleteFails_keepsSnapshotsForTheRetry() throws Exception {
        // A checkpoint carries a copy of the properties and is found by conversation
        // id, which only the snapshot still lists once this run is over.
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID)).thenReturn(List.of("conv-1"));
        when(checkpointStore.deleteByConversationId("conv-1")).thenThrow(new RuntimeException("store down"));

        GdprDeletionResult result = service.deleteUserData(USER_ID);

        verify(conversationMemoryStore, never()).deleteConversationsByUserId(USER_ID);
        assertTrue(result.failedSteps().contains("conversationCheckpoints"), result.failedSteps().toString());
        assertTrue(result.failedSteps().contains("conversations"), result.failedSteps().toString());
        assertFalse(result.complete());
    }

    @Test
    @SuppressWarnings("unchecked")
    void deleteUserData_deletesDelegationAllowances_andKeepsSnapshotsWhenThatFails() throws Exception {
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID)).thenReturn(List.of("conv-1", "conv-2"));
        DelegationLedger ledger = mock(DelegationLedger.class);
        Instance<DelegationLedger> ledgers = mock(Instance.class);
        when(ledgers.isResolvable()).thenReturn(true);
        when(ledgers.get()).thenReturn(ledger);
        service.delegationLedger = ledgers;
        doThrow(new IllegalStateException("store down")).when(ledger).conversationDeleted("conv-1");

        GdprDeletionResult result = service.deleteUserData(USER_ID);

        verify(ledger).conversationDeleted("conv-2");
        verify(conversationMemoryStore, never()).deleteConversationsByUserId(USER_ID);
        assertTrue(result.failedSteps().contains("delegationAllowances"), result.failedSteps().toString());
        assertFalse(result.complete());
    }

    @Test
    @SuppressWarnings("unchecked")
    void deleteUserData_attachmentDeleteFails_keepsSnapshotsForTheRetry() throws Exception {
        // The snapshot is what lists the conversation under the user: deleting it
        // after its blobs failed to delete leaves a retry no id to find them by.
        Instance<IAttachmentStore> attachInstance = mock(Instance.class);
        when(attachInstance.isResolvable()).thenReturn(true);
        var attachmentStorage = mock(IAttachmentStore.class);
        when(attachInstance.get()).thenReturn(attachmentStorage);
        when(attachmentStorage.deleteByConversation("conv-1")).thenThrow(new RuntimeException("blob store down"));
        var serviceWithAttachments = newService(attachInstance);
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID)).thenReturn(List.of("conv-1"));

        GdprDeletionResult result = serviceWithAttachments.deleteUserData(USER_ID);

        verify(conversationMemoryStore, never()).deleteConversationsByUserId(USER_ID);
        assertTrue(result.failedSteps().contains("attachments"), result.failedSteps().toString());
        assertTrue(result.failedSteps().contains("conversations"), result.failedSteps().toString());
        assertFalse(result.complete());
    }

    @Test
    void deleteUserData_mappingIntentsUnreadable_keepsMappingsForTheRetry() throws Exception {
        // The intents are the cache keys; deleting the rows without them leaves the
        // cache serving the erased mapping and a retry nothing to evict.
        when(userConversationStore.getAllForUser(USER_ID)).thenThrow(new RuntimeException("db down"));

        GdprDeletionResult result = service.deleteUserData(USER_ID);

        verify(userConversationStore, never()).deleteAllForUser(USER_ID);
        assertTrue(result.failedSteps().contains("conversationMappings"), result.failedSteps().toString());
        assertFalse(result.complete());
    }

    @Test
    void exportUserData_aggregatesAllStores() throws Exception {
        // Given
        var memory1 = mock(UserMemoryEntry.class);
        when(userMemoryStore.getAllEntries(USER_ID))
                .thenReturn(List.of(memory1));

        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID))
                .thenReturn(List.of("conv-1"));

        var snapshot = new ConversationMemorySnapshot();
        snapshot.setAgentId("agent-1");
        snapshot.setAgentVersion(1);
        snapshot.setConversationState(ConversationState.ENDED);
        when(conversationMemoryStore.loadConversationMemorySnapshot("conv-1"))
                .thenReturn(snapshot);

        var userConv = mock(UserConversation.class);
        when(userConversationStore.getAllForUser(USER_ID))
                .thenReturn(List.of(userConv));

        // When
        UserDataExport export = service.exportUserData(USER_ID);

        // Then
        assertEquals(USER_ID, export.userId());
        assertNotNull(export.exportedAt());
        assertEquals(1, export.memories().size());
        assertEquals(1, export.conversations().size());
        assertEquals(1, export.managedConversations().size());

        var convExport = export.conversations().getFirst();
        assertEquals("conv-1", convExport.conversationId());
        assertEquals("agent-1", convExport.agentId());
        assertEquals(ConversationState.ENDED, convExport.state());
    }

    @Test
    void exportUserData_includesConversationTitleAndPin() throws Exception {
        // A title is derived conversation content (§2.5 of the frontend plan): it is
        // exported with the conversation it names — read live, else from the archived
        // copy a soft delete leaves.
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID)).thenReturn(List.of("conv-1", "conv-2"));
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.READY);
        when(conversationMemoryStore.loadConversationMemorySnapshot(anyString())).thenReturn(snapshot);
        var titled = new ConversationDescriptor();
        titled.setTitle("Trip to Rome");
        titled.setTitleSource(ConversationDescriptor.TitleSource.USER);
        titled.setPinned(true);
        when(conversationDescriptorStore.readDescriptorWithHistory("conv-1", 0)).thenReturn(titled);
        when(conversationDescriptorStore.readDescriptorWithHistory("conv-2", 0))
                .thenThrow(new IResourceStore.ResourceNotFoundException("gone"));

        UserDataExport export = service.exportUserData(USER_ID);

        assertEquals(2, export.conversations().size(), "a missing descriptor drops only the title, not the conversation");
        var first = export.conversations().getFirst();
        assertEquals("Trip to Rome", first.title());
        assertTrue(first.pinned());
        assertNull(export.conversations().get(1).title());
        assertFalse(export.conversations().get(1).pinned());
    }

    @Test
    void exportUserData_carriesNoVaultReferenceOfAFailedTurn() throws Exception {
        // #1744: the export goes to the data subject, who may not read the agent's
        // configuration.
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID)).thenReturn(List.of("conv-1"));
        var snapshot = new ConversationMemorySnapshot();
        var output = new ConversationOutput();
        output.put(MemoryKeys.TASK_ERRORS, List.of(Map.of("taskId", "x", "text", "header references ${vault:crm-key}")));
        snapshot.getConversationOutputs().add(output);
        when(conversationMemoryStore.loadConversationMemorySnapshot("conv-1")).thenReturn(snapshot);

        UserDataExport export = service.exportUserData(USER_ID);

        String exported = export.conversations().getFirst().toString();
        assertTrue(exported.contains("Task 'x' failed"), exported);
        assertFalse(exported.contains("crm-key"), exported);
    }

    @Test
    void deleteUserData_erasesConversationTitlesWithTheirDescriptors() throws Exception {
        // The title, its source and the pin live on the conversation descriptor only;
        // erasure removes every version of it (live and archived) per conversation.
        when(userMemoryStore.countEntries(USER_ID)).thenReturn(0L);
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID)).thenReturn(List.of("conv-1"));
        when(conversationMemoryStore.deleteConversationsByUserId(USER_ID)).thenReturn(1L);
        when(userConversationStore.deleteAllForUser(USER_ID)).thenReturn(0L);
        when(databaseLogs.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);
        when(auditStore.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);

        service.deleteUserData(USER_ID);

        verify(conversationDescriptorStore).deleteAllDescriptor("conv-1");
    }

    @Test
    void exportUserData_includesAttachmentMetadata() throws Exception {
        when(userMemoryStore.getAllEntries(USER_ID)).thenReturn(List.of());
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID)).thenReturn(List.of("conv-1"));
        when(conversationMemoryStore.loadConversationMemorySnapshot("conv-1")).thenReturn(null);
        when(userConversationStore.getAllForUser(USER_ID)).thenReturn(List.of());
        when(auditStore.getEntriesByUserId(eq(USER_ID), anyInt(), anyInt())).thenReturn(List.of());

        when(attachmentStorageInstance.isResolvable()).thenReturn(true);
        when(attachmentStorageInstance.get()).thenReturn(attachmentStore);
        when(attachmentStore.listByConversation("conv-1")).thenReturn(List.of(
                new IAttachmentStore.Attachment("ref-1", "report.pdf", "application/pdf", 2048, "conv-1")));

        UserDataExport export = service.exportUserData(USER_ID);

        assertEquals(1, export.attachments().size());
        var a = export.attachments().getFirst();
        assertEquals("conv-1", a.conversationId());
        assertEquals("ref-1", a.storageRef());
        assertEquals("report.pdf", a.fileName());
        assertEquals("application/pdf", a.mimeType());
        assertEquals(2048, a.sizeBytes());
    }

    @Test
    void exportUserData_handlesEmptyData() throws Exception {
        // Given — user has no data
        when(userMemoryStore.getAllEntries(USER_ID)).thenReturn(List.of());
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID))
                .thenReturn(List.of());
        when(userConversationStore.getAllForUser(USER_ID))
                .thenReturn(List.of());
        when(auditStore.getEntriesByUserId(eq(USER_ID), anyInt(), anyInt()))
                .thenReturn(List.of());

        // When
        UserDataExport export = service.exportUserData(USER_ID);

        // Then
        assertEquals(USER_ID, export.userId());
        assertTrue(export.memories().isEmpty());
        assertTrue(export.conversations().isEmpty());
        assertTrue(export.managedConversations().isEmpty());
        assertTrue(export.auditEntries().isEmpty());
    }

    @Test
    void exportUserData_skipsFailedSnapshotLoads() throws Exception {
        // Given — one snapshot loads fine, the other fails
        when(userMemoryStore.getAllEntries(USER_ID)).thenReturn(List.of());
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID))
                .thenReturn(List.of("conv-ok", "conv-fail"));

        var snapshot = new ConversationMemorySnapshot();
        snapshot.setAgentId("agent-1");
        snapshot.setAgentVersion(1);
        snapshot.setConversationState(ConversationState.READY);
        when(conversationMemoryStore.loadConversationMemorySnapshot("conv-ok"))
                .thenReturn(snapshot);
        when(conversationMemoryStore.loadConversationMemorySnapshot("conv-fail"))
                .thenThrow(new RuntimeException("Corrupt snapshot"));

        when(userConversationStore.getAllForUser(USER_ID)).thenReturn(List.of());
        when(auditStore.getEntriesByUserId(eq(USER_ID), anyInt(), anyInt()))
                .thenReturn(List.of());

        // When
        UserDataExport export = service.exportUserData(USER_ID);

        // Then — only the successful one is included
        assertEquals(1, export.conversations().size());
        assertEquals("conv-ok", export.conversations().getFirst().conversationId());
    }

    /**
     * Finding 12. The conversation block and the attachment block each called
     * {@code getConversationIdsByUserId} — a second full lookup of the same list on
     * an operation that is already the heaviest read in the system.
     */
    @Test
    void exportUserData_resolvesTheConversationIdListOnce() throws Exception {
        when(userMemoryStore.getAllEntries(USER_ID)).thenReturn(List.of());
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID)).thenReturn(List.of("conv-1"));
        when(conversationMemoryStore.loadConversationMemorySnapshot("conv-1")).thenReturn(null);
        when(userConversationStore.getAllForUser(USER_ID)).thenReturn(List.of());
        when(auditStore.getEntriesByUserId(eq(USER_ID), anyInt(), anyInt())).thenReturn(List.of());
        when(attachmentStorageInstance.isResolvable()).thenReturn(true);
        when(attachmentStorageInstance.get()).thenReturn(attachmentStore);
        when(attachmentStore.listByConversation("conv-1")).thenReturn(List.of());

        newService(attachmentStorageInstance).exportUserData(USER_ID);

        verify(conversationMemoryStore, times(1)).getConversationIdsByUserId(USER_ID);
    }

    /**
     * Finding 12. Each snapshot is a full document load and the whole bundle is
     * assembled in memory on the request thread, so the same cap that already
     * bounded the audit half of the response now bounds the conversation half. A
     * user with thousands of conversations otherwise held a JAX-RS worker for
     * minutes and produced a response measured in hundreds of megabytes.
     */
    @Test
    void exportUserData_capsTheNumberOfConversationSnapshots() throws Exception {
        var manyIds = new ArrayList<String>();
        for (int i = 0; i < GdprComplianceService.CONVERSATION_EXPORT_LIMIT + 25; i++) {
            manyIds.add("conv-" + i);
        }
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setAgentId("agent-1");
        snapshot.setAgentVersion(1);
        snapshot.setConversationState(ConversationState.READY);

        when(userMemoryStore.getAllEntries(USER_ID)).thenReturn(List.of());
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID)).thenReturn(manyIds);
        when(conversationMemoryStore.loadConversationMemorySnapshot(anyString())).thenReturn(snapshot);
        when(userConversationStore.getAllForUser(USER_ID)).thenReturn(List.of());
        when(auditStore.getEntriesByUserId(eq(USER_ID), anyInt(), anyInt())).thenReturn(List.of());

        UserDataExport export = service.exportUserData(USER_ID);

        assertEquals(GdprComplianceService.CONVERSATION_EXPORT_LIMIT, export.conversations().size());
        verify(conversationMemoryStore, times(GdprComplianceService.CONVERSATION_EXPORT_LIMIT))
                .loadConversationMemorySnapshot(anyString());
    }

    @Test
    void exportUserData_handlesMemoryStoreFailure() throws Exception {
        // Given — memory store throws
        when(userMemoryStore.getAllEntries(USER_ID))
                .thenThrow(new RuntimeException("Memory store unavailable"));
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID))
                .thenReturn(List.of());
        when(userConversationStore.getAllForUser(USER_ID)).thenReturn(List.of());
        when(auditStore.getEntriesByUserId(eq(USER_ID), anyInt(), anyInt()))
                .thenReturn(List.of());

        // When — should not throw
        UserDataExport export = service.exportUserData(USER_ID);

        // Then — memories empty but export still succeeds
        assertTrue(export.memories().isEmpty());
    }

    @Test
    void exportUserData_handlesManagedConversationFailure() throws Exception {
        // Given
        when(userMemoryStore.getAllEntries(USER_ID)).thenReturn(List.of());
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID))
                .thenReturn(List.of());
        when(userConversationStore.getAllForUser(USER_ID))
                .thenThrow(new RuntimeException("Store unavailable"));
        when(auditStore.getEntriesByUserId(eq(USER_ID), anyInt(), anyInt()))
                .thenReturn(List.of());

        // When
        UserDataExport export = service.exportUserData(USER_ID);

        // Then
        assertTrue(export.managedConversations().isEmpty());
    }

    // ==================== Audit entries in export ====================

    @Test
    void exportUserData_includesAuditEntries() throws Exception {
        // Given
        when(userMemoryStore.getAllEntries(USER_ID)).thenReturn(List.of());
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID))
                .thenReturn(List.of());
        when(userConversationStore.getAllForUser(USER_ID))
                .thenReturn(List.of());

        var auditEntry = new AuditEntry(
                "ae-1", "conv-1", "agent-1", 1, USER_ID, "unrestricted",
                0, "ai.labs.llm", "llm", 0, 150L,
                Map.of(), Map.of(),
                Map.of("model", "gpt-4"), null,
                List.of("chat_complete"), 0.003,
                Instant.now(), null, null);
        when(auditStore.getEntriesByUserId(eq(USER_ID), eq(0), eq(10_001)))
                .thenReturn(List.of(auditEntry));

        // When
        UserDataExport export = service.exportUserData(USER_ID);

        // Then
        assertEquals(1, export.auditEntries().size());
        var ae = export.auditEntries().getFirst();
        assertEquals("conv-1", ae.conversationId());
        assertEquals("agent-1", ae.agentId());
        assertEquals("llm", ae.taskType());
        assertEquals(150L, ae.durationMs());
    }

    @Test
    void exportUserData_handlesAuditStoreFailureGracefully() throws Exception {
        // Given — audit store throws, shouldn't prevent export
        when(userMemoryStore.getAllEntries(USER_ID)).thenReturn(List.of());
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID))
                .thenReturn(List.of());
        when(userConversationStore.getAllForUser(USER_ID))
                .thenReturn(List.of());
        when(auditStore.getEntriesByUserId(eq(USER_ID), anyInt(), anyInt()))
                .thenThrow(new RuntimeException("Audit DB unavailable"));

        // When
        UserDataExport export = service.exportUserData(USER_ID);

        // Then — export succeeds with empty audit entries
        assertNotNull(export);
        assertTrue(export.auditEntries().isEmpty());
    }

    // ==================== Processing restriction (Art. 18) ====================

    @Test
    void restrictProcessing_storesRestrictionFlag() throws Exception {
        // When
        service.restrictProcessing(USER_ID);

        // Then — should upsert a user memory entry with the restriction key
        verify(userMemoryStore).upsertReserved(argThat(entry -> "_gdpr_processing_restricted".equals(entry.key())
                && "true".equals(entry.value())
                && entry.userId().equals(USER_ID)));
    }

    @Test
    void restrictProcessing_removesALegacyAgentOwnedRowFirst() throws Exception {
        // The global upsert keeps an existing row's sourceAgentId; the enforcement
        // check refuses rows that have one, so the restriction would never apply.
        var legacy = new UserMemoryEntry("row-1", USER_ID, "_gdpr_processing_restricted", "true", "gdpr",
                Property.Visibility.global, "agent-x", List.of(), null, false, 0, Instant.now(), Instant.now());
        var unrelated = new UserMemoryEntry("row-2", USER_ID, "colour", "blue", "fact",
                Property.Visibility.global, "agent-x", List.of(), null, false, 0, Instant.now(), Instant.now());
        when(userMemoryStore.getAllEntries(USER_ID)).thenReturn(List.of(legacy, unrelated));

        service.restrictProcessing(USER_ID);

        var order = inOrder(userMemoryStore);
        order.verify(userMemoryStore).deleteEntry("row-1");
        order.verify(userMemoryStore).upsertReserved(any());
        verify(userMemoryStore, never()).deleteEntry("row-2");
    }

    @Test
    void restrictProcessing_writesAuditEntry() throws Exception {
        // When
        service.restrictProcessing(USER_ID);

        // Then — should submit an audit entry
        verify(auditLedgerService).submit(any());
    }

    @Test
    void restrictProcessing_throwsRuntimeExceptionOnFailure() throws Exception {
        // Given — upsert fails
        doThrow(new RuntimeException("DB error")).when(userMemoryStore).upsertReserved(any());

        // When/Then — should propagate as RuntimeException
        assertThrows(RuntimeException.class,
                () -> service.restrictProcessing(USER_ID));
    }

    @Test
    void unrestrictProcessing_deletesRestrictionFlag() throws Exception {
        // Given — restriction exists
        var entry = new UserMemoryEntry(
                "entry-id", USER_ID, "_gdpr_processing_restricted", "true",
                "gdpr", Property.Visibility.global,
                null, List.of(), null, false, 0,
                Instant.now(), Instant.now());
        when(userMemoryStore.getAllEntries(USER_ID))
                .thenReturn(List.of(entry));

        // When
        service.unrestrictProcessing(USER_ID);

        // Then — should delete the entry by ID
        verify(userMemoryStore).deleteEntry("entry-id");
    }

    /**
     * H9c. getByKey returns ONE row, and self/group rows are keyed per agent, so a
     * user can hold several rows under the restriction key — the admin's, plus rows
     * a model forged through rememberFact before the reserved-key guard existed.
     * Deleting only the first left the user locked out after an audited release.
     */
    @Test
    void unrestrictProcessing_removesEveryRowUnderTheKey() throws Exception {
        var adminRow = new UserMemoryEntry("admin-row", USER_ID, "_gdpr_processing_restricted", "true",
                "gdpr", Property.Visibility.global, null, List.of(), null, false, 0, Instant.now(), Instant.now());
        var forgedRow = new UserMemoryEntry("forged-row", USER_ID, "_gdpr_processing_restricted", "true",
                "fact", Property.Visibility.self, "agent-x", List.of(), "conv-1", false, 0, Instant.now(), Instant.now());
        var unrelated = new UserMemoryEntry("other-row", USER_ID, "favorite_color", "blue",
                "preference", Property.Visibility.self, "agent-x", List.of(), "conv-1", false, 0, Instant.now(), Instant.now());
        when(userMemoryStore.getAllEntries(USER_ID)).thenReturn(List.of(adminRow, forgedRow, unrelated));

        service.unrestrictProcessing(USER_ID);

        verify(userMemoryStore).deleteEntry("admin-row");
        verify(userMemoryStore).deleteEntry("forged-row");
        verify(userMemoryStore, never()).deleteEntry("other-row");
    }

    /**
     * H9c. A row a model wrote through rememberFact carries the model's category,
     * never "gdpr". Honouring it let an LLM lock its own user out with a GDPR 403
     * no admin had applied.
     */
    @Test
    void isProcessingRestricted_ignoresARowOutsideTheGdprCategory() throws Exception {
        when(userMemoryStore.getEntriesByCategory(USER_ID, "gdpr")).thenReturn(List.of());
        // Would have been the first match under the old getByKey lookup.
        var forged = new UserMemoryEntry("forged-row", USER_ID, "_gdpr_processing_restricted", "true",
                "fact", Property.Visibility.self, "agent-x", List.of(), "conv-1", false, 0, Instant.now(), Instant.now());
        lenient().when(userMemoryStore.getByKey(USER_ID, "_gdpr_processing_restricted")).thenReturn(Optional.of(forged));

        assertFalse(service.isProcessingRestricted(USER_ID));
    }

    /**
     * H9c. A forged "false" row that sorted first under getByKey hid the admin's
     * real restriction; every gdpr-category row under the key is considered now.
     */
    @Test
    void isProcessingRestricted_findsTheRestrictionAmongSeveralGdprRows() throws Exception {
        var stale = new UserMemoryEntry("stale", USER_ID, "_gdpr_processing_restricted", "false",
                "gdpr", Property.Visibility.self, "agent-x", List.of(), null, false, 0, Instant.now(), Instant.now());
        var real = new UserMemoryEntry("real", USER_ID, "_gdpr_processing_restricted", "true",
                "gdpr", Property.Visibility.global, null, List.of(), null, false, 0, Instant.now(), Instant.now());
        when(userMemoryStore.getEntriesByCategory(USER_ID, "gdpr")).thenReturn(List.of(stale, real));

        assertTrue(service.isProcessingRestricted(USER_ID));
    }

    /**
     * Review m4: only restrictProcessing writes the row with no source agent. A
     * gdpr-category row carrying one was forged through REST or MCP before the
     * reserved-key guard existed and must not lock the user out.
     */
    @Test
    void isProcessingRestricted_ignoresAGdprRowWithASourceAgent() throws Exception {
        var forged = new UserMemoryEntry("forged", USER_ID, "_gdpr_processing_restricted", "true",
                "gdpr", Property.Visibility.global, "agent-x", List.of(), null, false, 0, Instant.now(), Instant.now());
        when(userMemoryStore.getEntriesByCategory(USER_ID, "gdpr")).thenReturn(List.of(forged));

        assertFalse(service.isProcessingRestricted(USER_ID));
    }

    @Test
    void unrestrictProcessing_noopIfNotRestricted() throws Exception {
        // Given — no restriction exists
        when(userMemoryStore.getAllEntries(USER_ID))
                .thenReturn(List.of());

        // When
        service.unrestrictProcessing(USER_ID);

        // Then — deleteEntry should NOT be called
        verify(userMemoryStore, never()).deleteEntry(any());
    }

    @Test
    void unrestrictProcessing_throwsRuntimeExceptionOnFailure() throws Exception {
        // Given — the lookup fails
        when(userMemoryStore.getAllEntries(USER_ID))
                .thenThrow(new RuntimeException("DB error"));

        // When/Then
        assertThrows(RuntimeException.class,
                () -> service.unrestrictProcessing(USER_ID));
    }

    @Test
    void isProcessingRestricted_returnsTrueWhenRestricted() throws Exception {
        // Given
        var entry = new UserMemoryEntry(
                "entry-id", USER_ID, "_gdpr_processing_restricted", "true",
                "gdpr", Property.Visibility.global,
                null, List.of(), null, false, 0,
                Instant.now(), Instant.now());
        when(userMemoryStore.getEntriesByCategory(USER_ID, "gdpr"))
                .thenReturn(List.of(entry));

        // When/Then
        assertTrue(service.isProcessingRestricted(USER_ID));
    }

    @Test
    void isProcessingRestricted_returnsFalseWhenNotRestricted() throws Exception {
        // Given — no entry
        when(userMemoryStore.getEntriesByCategory(USER_ID, "gdpr"))
                .thenReturn(List.of());

        // When/Then
        assertFalse(service.isProcessingRestricted(USER_ID));
    }

    @Test
    void isProcessingRestricted_handlesBooleanValueType() throws Exception {
        // Given — value stored as Boolean true instead of String "true"
        var entry = new UserMemoryEntry(
                "entry-id", USER_ID, "_gdpr_processing_restricted", Boolean.TRUE,
                "gdpr", Property.Visibility.global,
                null, List.of(), null, false, 0,
                Instant.now(), Instant.now());
        when(userMemoryStore.getEntriesByCategory(USER_ID, "gdpr"))
                .thenReturn(List.of(entry));

        // When/Then — String.valueOf(Boolean.TRUE) == "true"
        assertTrue(service.isProcessingRestricted(USER_ID));
    }

    /**
     * Still fail-closed — the turn does not proceed — but no longer fail-dishonest.
     * Returning {@code true} here made every turn for every user a {@code 403}
     * carrying "Processing is restricted for this user (GDPR Art. 18)" whenever the
     * store hiccuped: a false legal statement about the user, and a status code
     * that hides the outage from monitoring keyed on 5xx. The distinct exception is
     * mapped to 503.
     */
    @Test
    void isProcessingRestricted_failsClosedButHonestlyOnException() throws Exception {
        // Given — store throws
        when(userMemoryStore.getEntriesByCategory(eq(USER_ID), any()))
                .thenThrow(new RuntimeException("Connection refused"));

        // When/Then — processing is still blocked, but as an availability failure
        assertThrows(ProcessingRestrictionUnavailableException.class,
                () -> service.isProcessingRestricted(USER_ID));
    }

    /**
     * The flag is read at conversation start and again on every say/sayStreaming,
     * so an uncached lookup is a store round trip per turn on the hottest path in
     * the system — for a value only an admin endpoint ever changes.
     */
    @Test
    void isProcessingRestricted_isCachedAcrossTurns() throws Exception {
        when(userMemoryStore.getEntriesByCategory(USER_ID, "gdpr"))
                .thenReturn(List.of());

        assertFalse(service.isProcessingRestricted(USER_ID));
        assertFalse(service.isProcessingRestricted(USER_ID));
        assertFalse(service.isProcessingRestricted(USER_ID));

        verify(userMemoryStore, times(1)).getEntriesByCategory(USER_ID, "gdpr");
    }

    /**
     * A cache that outlived a restriction would keep processing a user an admin has
     * just restricted, so both admin endpoints have to publish through it.
     */
    @Test
    void restrictProcessing_takesEffectImmediatelyDespiteTheCache() throws Exception {
        when(userMemoryStore.getEntriesByCategory(USER_ID, "gdpr"))
                .thenReturn(List.of());
        assertFalse(service.isProcessingRestricted(USER_ID), "precondition: cached as unrestricted");

        service.restrictProcessing(USER_ID);

        assertTrue(service.isProcessingRestricted(USER_ID),
                "the restriction must apply to the very next turn, not after the cache TTL");
    }

    /**
     * The other direction, and the one the caching change actually regressed. A
     * cached {@code true} that outlives the lift keeps answering "restricted" for
     * up to {@code RESTRICTION_CACHE_TTL} on that node, so a user whose Art. 18
     * restriction an admin has just removed keeps receiving 403 "Processing is
     * restricted for this user (GDPR Art. 18)" on every turn — a false legal
     * statement about someone the admin has already cleared.
     * <p>
     * The store deliberately keeps answering "restricted" below: only the cache
     * publish in {@code unrestrictProcessing} can make the next read come back
     * false, so nothing else can satisfy this assertion.
     */
    @Test
    void unrestrictProcessing_takesEffectImmediatelyDespiteTheCache() throws Exception {
        var flag = new UserMemoryEntry(
                "entry-id", USER_ID, "_gdpr_processing_restricted", "true",
                "gdpr", Property.Visibility.global,
                null, List.of(), null, false, 0,
                Instant.now(), Instant.now());
        when(userMemoryStore.getEntriesByCategory(USER_ID, "gdpr"))
                .thenReturn(List.of(flag));
        assertTrue(service.isProcessingRestricted(USER_ID), "precondition: cached as restricted");

        service.unrestrictProcessing(USER_ID);

        assertFalse(service.isProcessingRestricted(USER_ID),
                "the lift must apply to the very next turn, not after the cache TTL");
    }

    /**
     * A service with {@code eddi.gdpr.restriction-cache-ttl-seconds=0}, the setting
     * a multi-replica deployment without conversation affinity is expected to use.
     */
    private GdprComplianceService newServiceWithoutRestrictionCache() {
        return new GdprComplianceService(
                userMemoryStore, conversationMemoryStore,
                userConversationStore, databaseLogs, auditStore,
                auditLedgerService, attachmentStorageInstance, hitlToolJournalStore,
                conversationDescriptorStore, checkpointStore,
                groupConversationStoreInstance, sharedArtifactStoreInstance, scheduleStore,
                cacheFactory, 0L);
    }

    /**
     * The cache is node-local with no cross-node invalidation, so a cached negative
     * verdict is what lets node B keep processing a user node A has just restricted
     * — for the whole TTL. Setting the TTL to 0 has to remove the cache outright,
     * not merely shorten it: every call reads the store.
     */
    @Test
    void isProcessingRestricted_cachingDisabled_readsTheStoreOnEveryTurn() throws Exception {
        var uncached = newServiceWithoutRestrictionCache();
        when(userMemoryStore.getEntriesByCategory(USER_ID, "gdpr"))
                .thenReturn(List.of());

        assertFalse(uncached.isProcessingRestricted(USER_ID));
        assertFalse(uncached.isProcessingRestricted(USER_ID));
        assertFalse(uncached.isProcessingRestricted(USER_ID));

        verify(userMemoryStore, times(3)).getEntriesByCategory(USER_ID, "gdpr");
    }

    /**
     * The behaviour the previous test protects, stated as the reviewer's scenario:
     * another node applies the Art. 18 restriction — this node never saw the admin
     * call, so nothing invalidates anything here — and the very next turn must be
     * blocked rather than served from a cached {@code false}.
     */
    @Test
    void isProcessingRestricted_cachingDisabled_seesAnotherNodesRestrictionOnTheNextTurn() throws Exception {
        var uncached = newServiceWithoutRestrictionCache();
        var flag = new UserMemoryEntry(
                "entry-id", USER_ID, "_gdpr_processing_restricted", "true",
                "gdpr", Property.Visibility.global,
                null, List.of(), null, false, 0,
                Instant.now(), Instant.now());
        // First turn: not restricted anywhere. Then another node writes the flag.
        when(userMemoryStore.getEntriesByCategory(USER_ID, "gdpr"))
                .thenReturn(List.of())
                .thenReturn(List.of(flag));

        assertFalse(uncached.isProcessingRestricted(USER_ID), "precondition: not restricted yet");

        assertTrue(uncached.isProcessingRestricted(USER_ID),
                "a restriction applied on another node must bite on the next turn, not after a TTL");
    }

    /**
     * A service built the way CDI builds it when nothing sets
     * {@code eddi.gdpr.restriction-cache-ttl-seconds} — i.e. carrying the shipped
     * default of that property, whatever it is.
     */
    private GdprComplianceService newServiceWithDefaultConfiguration() {
        return new GdprComplianceService(
                userMemoryStore, conversationMemoryStore,
                userConversationStore, databaseLogs, auditStore,
                auditLedgerService, attachmentStorageInstance, hitlToolJournalStore,
                conversationDescriptorStore, checkpointStore,
                groupConversationStoreInstance, sharedArtifactStoreInstance, scheduleStore, cacheFactory);
    }

    /**
     * The two tests above only hold for a deployment that has explicitly set the
     * TTL to 0. This one pins the <strong>shipped default</strong>, which is the
     * setting almost every deployment actually runs: out of the box, no restriction
     * verdict may be cached, because the cache is node-local with no cross-node
     * invalidation and a cached {@code false} therefore suspends an Art. 18 legal
     * control on every other replica for the length of the TTL.
     * <p>
     * The scenario is the reviewer's: this node answers one turn while the user is
     * unrestricted, another node applies the restriction (nothing invalidates
     * anything here — this node never saw the admin call), and the very next turn
     * on this node must be blocked. A default TTL above 0 fails this: the second
     * call is served from the cache and returns {@code false}.
     */
    @Test
    void isProcessingRestricted_defaultConfiguration_doesNotServeAStaleUnrestrictedVerdict() throws Exception {
        var shipped = newServiceWithDefaultConfiguration();
        var flag = new UserMemoryEntry(
                "entry-id", USER_ID, "_gdpr_processing_restricted", "true",
                "gdpr", Property.Visibility.global,
                null, List.of(), null, false, 0,
                Instant.now(), Instant.now());
        when(userMemoryStore.getEntriesByCategory(USER_ID, "gdpr"))
                .thenReturn(List.of())
                .thenReturn(List.of(flag));

        assertFalse(shipped.isProcessingRestricted(USER_ID), "precondition: not restricted yet");

        assertTrue(shipped.isProcessingRestricted(USER_ID),
                "with the shipped default, a restriction applied on another replica must bite on the "
                        + "very next turn — the default must not cache a negative verdict");
        verify(userMemoryStore, times(2)).getEntriesByCategory(USER_ID, "gdpr");
    }

    /**
     * The other half of the same finding: while a negative verdict is cached the
     * node keeps processing straight through a store outage, because it never asks
     * the store. With the cache off, an outage always surfaces as the availability
     * failure it is — which is what fail-closed means here.
     */
    @Test
    void isProcessingRestricted_cachingDisabled_failsClosedOnAnOutageAfterASuccessfulRead() throws Exception {
        var uncached = newServiceWithoutRestrictionCache();
        when(userMemoryStore.getEntriesByCategory(USER_ID, "gdpr"))
                .thenReturn(List.of())
                .thenThrow(new RuntimeException("Connection refused"));

        assertFalse(uncached.isProcessingRestricted(USER_ID), "precondition: one good read");

        assertThrows(ProcessingRestrictionUnavailableException.class,
                () -> uncached.isProcessingRestricted(USER_ID),
                "a cached false must not absorb the outage");
    }

    /**
     * Switching the cache off must not break the admin writes, which publish
     * through it on the default setting.
     */
    @Test
    void restrictAndUnrestrict_cachingDisabled_stillWriteTheStore() throws Exception {
        var uncached = newServiceWithoutRestrictionCache();
        var flag = new UserMemoryEntry(
                "entry-id", USER_ID, "_gdpr_processing_restricted", "true",
                "gdpr", Property.Visibility.global,
                null, List.of(), null, false, 0,
                Instant.now(), Instant.now());
        when(userMemoryStore.getAllEntries(USER_ID))
                .thenReturn(List.of(flag));

        assertDoesNotThrow(() -> uncached.restrictProcessing(USER_ID));
        assertDoesNotThrow(() -> uncached.unrestrictProcessing(USER_ID));

        verify(userMemoryStore).upsertReserved(any(UserMemoryEntry.class));
        verify(userMemoryStore).deleteEntry("entry-id");
    }

    @Test
    void isProcessingRestricted_returnsFalseWhenValueIsNotTrue() throws Exception {
        // Given — value is "false" not "true"
        var entry = new UserMemoryEntry(
                "entry-id", USER_ID, "_gdpr_processing_restricted", "false",
                "gdpr", Property.Visibility.global,
                null, List.of(), null, false, 0,
                Instant.now(), Instant.now());
        when(userMemoryStore.getEntriesByCategory(USER_ID, "gdpr"))
                .thenReturn(List.of(entry));

        // When/Then
        assertFalse(service.isProcessingRestricted(USER_ID));
    }

    @Test
    void deleteUserData_continuesWhenConversationDeleteFails() throws Exception {
        // Given
        when(userMemoryStore.countEntries(USER_ID)).thenReturn(0L);
        when(conversationMemoryStore.deleteConversationsByUserId(USER_ID))
                .thenThrow(new RuntimeException("Conversation store unavailable"));
        when(userConversationStore.deleteAllForUser(USER_ID)).thenReturn(0L);
        when(databaseLogs.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);
        when(auditStore.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);

        // When
        GdprDeletionResult result = service.deleteUserData(USER_ID);

        // Then — conversations count is 0, but cascade continued
        assertEquals(0, result.conversationsDeleted());
        verify(userConversationStore).deleteAllForUser(USER_ID);

        // ...and the caller can tell that 0 from "the user had no conversations".
        // Without this an admin files the Art. 17 request as fulfilled while the
        // conversations are still there.
        assertFalse(result.complete());
        assertEquals(List.of("conversations"), result.failedSteps());
    }

    /**
     * The clean run is the other half of the same contract: nothing failed, so
     * nothing may be reported as failed.
     */
    @Test
    void deleteUserData_reportsCompleteWhenNothingFailed() throws Exception {
        when(userMemoryStore.countEntries(USER_ID)).thenReturn(1L);
        when(conversationMemoryStore.deleteConversationsByUserId(USER_ID)).thenReturn(1L);
        when(userConversationStore.deleteAllForUser(USER_ID)).thenReturn(0L);
        when(databaseLogs.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);
        when(auditStore.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);

        GdprDeletionResult result = service.deleteUserData(USER_ID);

        assertTrue(result.complete());
        assertEquals(List.of(), result.failedSteps());
    }

    /**
     * The count was assigned <em>before</em> the delete, so a delete that threw
     * still reported N memories erased when zero were — the response claiming work
     * the store never did.
     */
    @Test
    void deleteUserData_doesNotClaimMemoriesItFailedToDelete() throws Exception {
        when(userMemoryStore.countEntries(USER_ID)).thenReturn(42L);
        doThrow(new RuntimeException("memory store unavailable")).when(userMemoryStore).deleteAllForUser(USER_ID);
        when(conversationMemoryStore.deleteConversationsByUserId(USER_ID)).thenReturn(0L);
        when(userConversationStore.deleteAllForUser(USER_ID)).thenReturn(0L);
        when(databaseLogs.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);
        when(auditStore.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);

        GdprDeletionResult result = service.deleteUserData(USER_ID);

        assertEquals(0, result.memoriesDeleted(), "nothing was deleted, so nothing may be reported as deleted");
        assertFalse(result.complete());
        assertTrue(result.failedSteps().contains("userMemories"));
    }

    /**
     * Finding m1: the per-conversation loops used to sit inside one try, so the
     * first conversation whose delete threw ended the sweep — every remaining
     * conversation kept the PII the cascade exists to remove, and the response
     * still looked plausible.
     */
    @Test
    void deleteUserData_oneFailingConversationDoesNotStopTheCascade() throws Exception {
        when(userMemoryStore.countEntries(USER_ID)).thenReturn(0L);
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID))
                .thenReturn(List.of("conv-1", "conv-2", "conv-3"));
        when(hitlToolJournalStore.deleteByConversationId("conv-1")).thenReturn(1L);
        when(hitlToolJournalStore.deleteByConversationId("conv-2"))
                .thenThrow(new RuntimeException("GridFS chunk missing"));
        when(hitlToolJournalStore.deleteByConversationId("conv-3")).thenReturn(1L);
        when(checkpointStore.deleteByConversationId(anyString())).thenReturn(1L);
        when(conversationMemoryStore.deleteConversationsByUserId(USER_ID)).thenReturn(3L);
        when(userConversationStore.deleteAllForUser(USER_ID)).thenReturn(0L);
        when(databaseLogs.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);
        when(auditStore.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);

        GdprDeletionResult result = service.deleteUserData(USER_ID);

        verify(hitlToolJournalStore).deleteByConversationId("conv-3");
        verify(conversationDescriptorStore).deleteAllDescriptor("conv-3");
        verify(checkpointStore).deleteByConversationId("conv-3");
        assertEquals(2, result.journalEntriesDeleted(), "the conversations either side of the failure must still be erased");
        assertEquals(3, result.checkpointsDeleted());
        assertFalse(result.complete());
        assertTrue(result.failedSteps().contains("hitlToolJournal"));
    }

    /**
     * Finding 11: attachments, journal entries, checkpoints, group transcripts,
     * artifacts and schedules were computed and written to the audit ledger but
     * never returned, so the DPO producing an Art. 17 confirmation had to read the
     * server log to learn whether they had been touched.
     */
    @Test
    void deleteUserData_reportsEveryCounterItComputes() throws Exception {
        when(userMemoryStore.countEntries(USER_ID)).thenReturn(0L);
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID)).thenReturn(List.of("conv-1"));
        when(attachmentStorageInstance.isResolvable()).thenReturn(true);
        when(attachmentStorageInstance.get()).thenReturn(attachmentStore);
        when(attachmentStore.deleteByConversation("conv-1")).thenReturn(4L);
        when(hitlToolJournalStore.deleteByConversationId("conv-1")).thenReturn(3L);
        when(checkpointStore.deleteByConversationId("conv-1")).thenReturn(2L);
        when(groupConversationStore.deleteAllForUser(USER_ID)).thenReturn(6L);
        when(sharedArtifactStore.deleteAllForUser(USER_ID)).thenReturn(7L);
        when(scheduleStore.deleteSchedulesByUserId(USER_ID)).thenReturn(8);
        when(conversationMemoryStore.deleteConversationsByUserId(USER_ID)).thenReturn(1L);
        when(userConversationStore.deleteAllForUser(USER_ID)).thenReturn(0L);
        when(databaseLogs.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);
        when(auditStore.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);

        GdprDeletionResult result = newService(attachmentStorageInstance).deleteUserData(USER_ID);

        assertEquals(4, result.attachmentsDeleted());
        assertEquals(3, result.journalEntriesDeleted());
        assertEquals(2, result.checkpointsDeleted());
        assertEquals(6, result.groupConversationsDeleted());
        assertEquals(7, result.sharedArtifactsDeleted());
        assertEquals(8, result.schedulesDeleted());
    }

    @Test
    void deleteUserData_continuesWhenMappingDeleteFails() throws Exception {
        // Given
        when(userMemoryStore.countEntries(USER_ID)).thenReturn(0L);
        when(conversationMemoryStore.deleteConversationsByUserId(USER_ID)).thenReturn(0L);
        when(userConversationStore.deleteAllForUser(USER_ID))
                .thenThrow(new RuntimeException("Mapping store unavailable"));
        when(databaseLogs.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);
        when(auditStore.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);

        // When
        GdprDeletionResult result = service.deleteUserData(USER_ID);

        // Then
        assertEquals(0, result.conversationMappingsDeleted());
        verify(databaseLogs).pseudonymizeByUserId(eq(USER_ID), anyString());
    }

    @Test
    void deleteUserData_continuesWhenLogPseudonymizeFails() throws Exception {
        // Given
        when(userMemoryStore.countEntries(USER_ID)).thenReturn(0L);
        when(conversationMemoryStore.deleteConversationsByUserId(USER_ID)).thenReturn(0L);
        when(userConversationStore.deleteAllForUser(USER_ID)).thenReturn(0L);
        when(databaseLogs.pseudonymizeByUserId(eq(USER_ID), anyString()))
                .thenThrow(new RuntimeException("Log store unavailable"));
        when(auditStore.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);

        // When
        GdprDeletionResult result = service.deleteUserData(USER_ID);

        // Then
        assertEquals(0, result.logsPseudonymized());
        verify(auditStore).pseudonymizeByUserId(eq(USER_ID), anyString());
    }

    @Test
    void deleteUserData_continuesWhenAuditPseudonymizeFails() throws Exception {
        // Given
        when(userMemoryStore.countEntries(USER_ID)).thenReturn(0L);
        when(conversationMemoryStore.deleteConversationsByUserId(USER_ID)).thenReturn(0L);
        when(userConversationStore.deleteAllForUser(USER_ID)).thenReturn(0L);
        when(databaseLogs.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);
        when(auditStore.pseudonymizeByUserId(eq(USER_ID), anyString()))
                .thenThrow(new RuntimeException("Audit store unavailable"));

        // When
        GdprDeletionResult result = service.deleteUserData(USER_ID);

        // Then
        assertEquals(0, result.auditEntriesPseudonymized());
        assertNotNull(result.completedAt());
    }

    @Test
    void deleteUserData_submitsComplianceAuditEntry() throws Exception {
        // Given
        when(userMemoryStore.countEntries(USER_ID)).thenReturn(0L);
        when(conversationMemoryStore.deleteConversationsByUserId(USER_ID)).thenReturn(0L);
        when(userConversationStore.deleteAllForUser(USER_ID)).thenReturn(0L);
        when(databaseLogs.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);
        when(auditStore.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);

        // When
        service.deleteUserData(USER_ID);

        // Then — audit ledger should get a compliance entry
        verify(auditLedgerService).submit(any());
    }

    @Test
    void exportUserData_submitsComplianceAuditEntry() throws Exception {
        // Given
        when(userMemoryStore.getAllEntries(USER_ID)).thenReturn(List.of());
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID)).thenReturn(List.of());
        when(userConversationStore.getAllForUser(USER_ID)).thenReturn(List.of());
        when(auditStore.getEntriesByUserId(eq(USER_ID), anyInt(), anyInt())).thenReturn(List.of());

        // When
        service.exportUserData(USER_ID);

        // Then
        verify(auditLedgerService).submit(any());
    }

    @Test
    void deleteUserData_handlesAuditLedgerServiceFailure() throws Exception {
        // Given — audit ledger submission throws
        when(userMemoryStore.countEntries(USER_ID)).thenReturn(0L);
        when(conversationMemoryStore.deleteConversationsByUserId(USER_ID)).thenReturn(0L);
        when(userConversationStore.deleteAllForUser(USER_ID)).thenReturn(0L);
        when(databaseLogs.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);
        when(auditStore.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);
        doThrow(new RuntimeException("Audit ledger unavailable")).when(auditLedgerService).submit(any());

        // When — should not throw (audit failure must not break GDPR operation)
        GdprDeletionResult result = service.deleteUserData(USER_ID);

        // Then
        assertNotNull(result);
    }

    @Test
    void exportUserData_handlesConversationListFailure() throws Exception {
        // Given — getConversationIdsByUserId throws
        when(userMemoryStore.getAllEntries(USER_ID)).thenReturn(List.of());
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID))
                .thenThrow(new RuntimeException("Conversation store unavailable"));
        when(userConversationStore.getAllForUser(USER_ID)).thenReturn(List.of());
        when(auditStore.getEntriesByUserId(eq(USER_ID), anyInt(), anyInt())).thenReturn(List.of());

        // When
        UserDataExport export = service.exportUserData(USER_ID);

        // Then — conversations list is empty but export succeeds
        assertTrue(export.conversations().isEmpty());
    }

    // ==================== G14: cache invalidation ====================

    /**
     * Erasure used to delete the mapping rows straight from the store while the
     * REST read path served them out of a Caffeine cache that has no TTL and was
     * never invalidated — so {@code readUserConversation} kept returning the erased
     * mapping for the lifetime of the process.
     * <p>
     * The test drives the REAL cache through the REAL REST store, so it fails if
     * the invalidation is removed.
     */
    @Test
    void deleteUserData_invalidatesCachedConversationMappings() throws Exception {
        var mapping = new UserConversation("support", USER_ID, Deployment.Environment.production, "agent-1", "conv-1");

        // authorization.enabled=false — the ownership check is a no-op here, this
        // test is about cache invalidation, not access control.
        var restStore = new RestUserConversationStore(userConversationStore, cacheFactory,
                mock(SecurityIdentity.class), new OwnershipValidator(false));
        when(userConversationStore.readUserConversation("support", USER_ID)).thenReturn(mapping);
        when(userConversationStore.getAllForUser(USER_ID)).thenReturn(List.of(mapping));

        // Warm the cache the way a real read does.
        assertEquals("conv-1", restStore.readUserConversation("support", USER_ID).getConversationId());

        when(userMemoryStore.countEntries(USER_ID)).thenReturn(0L);
        when(conversationMemoryStore.deleteConversationsByUserId(USER_ID)).thenReturn(0L);
        when(userConversationStore.deleteAllForUser(USER_ID)).thenReturn(1L);
        when(databaseLogs.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);
        when(auditStore.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);

        service.deleteUserData(USER_ID);

        // The store no longer has the row — the only way a value could come back
        // now is the stale cache entry.
        when(userConversationStore.readUserConversation("support", USER_ID)).thenReturn(null);

        assertThrows(IResourceStore.ResourceNotFoundException.class,
                () -> restStore.readUserConversation("support", USER_ID),
                "a post-erasure read must return nothing, not the cached mapping");
    }

    @Test
    void deleteUserData_readsMappingIntentsBeforeDeletingThem() throws Exception {
        var mapping = new UserConversation("support", USER_ID, Deployment.Environment.production, "agent-1", "conv-1");
        when(userConversationStore.getAllForUser(USER_ID)).thenReturn(List.of(mapping));
        when(userMemoryStore.countEntries(USER_ID)).thenReturn(0L);
        when(conversationMemoryStore.deleteConversationsByUserId(USER_ID)).thenReturn(0L);
        when(userConversationStore.deleteAllForUser(USER_ID)).thenReturn(1L);
        when(databaseLogs.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);
        when(auditStore.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);

        service.deleteUserData(USER_ID);

        // Once the rows are gone there is no way left to derive the cache keys.
        var inOrder = inOrder(userConversationStore);
        inOrder.verify(userConversationStore).getAllForUser(USER_ID);
        inOrder.verify(userConversationStore).deleteAllForUser(USER_ID);
    }

    // ==================== G15: the three missed stores ====================

    @Test
    void deleteUserData_deletesCheckpointsGroupTranscriptsAndSchedules() throws Exception {
        when(userMemoryStore.countEntries(USER_ID)).thenReturn(0L);
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID))
                .thenReturn(List.of("conv-1", "conv-2"));
        when(checkpointStore.deleteByConversationId("conv-1")).thenReturn(2L);
        when(checkpointStore.deleteByConversationId("conv-2")).thenReturn(1L);
        when(groupConversationStore.deleteAllForUser(USER_ID)).thenReturn(4L);
        when(scheduleStore.deleteSchedulesByUserId(USER_ID)).thenReturn(3);
        when(conversationMemoryStore.deleteConversationsByUserId(USER_ID)).thenReturn(2L);
        when(userConversationStore.deleteAllForUser(USER_ID)).thenReturn(0L);
        when(databaseLogs.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);
        when(auditStore.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);

        service.deleteUserData(USER_ID);

        // Checkpoints carry a copy of the conversation properties (PII) and must go
        // BEFORE the snapshots they hang off are bulk-deleted.
        var inOrder = inOrder(checkpointStore, conversationMemoryStore);
        inOrder.verify(checkpointStore).deleteByConversationId("conv-1");
        inOrder.verify(checkpointStore).deleteByConversationId("conv-2");
        inOrder.verify(conversationMemoryStore).deleteConversationsByUserId(USER_ID);

        verify(groupConversationStore).deleteAllForUser(USER_ID);
        verify(scheduleStore).deleteSchedulesByUserId(USER_ID);
    }

    @Test
    void deleteUserData_continuesWhenTheNewStoresFail() throws Exception {
        when(userMemoryStore.countEntries(USER_ID)).thenReturn(0L);
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID)).thenReturn(List.of("conv-1"));
        when(checkpointStore.deleteByConversationId("conv-1")).thenThrow(new RuntimeException("checkpoint store down"));
        when(groupConversationStore.deleteAllForUser(USER_ID)).thenThrow(new RuntimeException("group store down"));
        when(sharedArtifactStore.deleteAllForUser(USER_ID)).thenThrow(new RuntimeException("artifact store down"));
        when(scheduleStore.deleteSchedulesByUserId(USER_ID)).thenThrow(new RuntimeException("schedule store down"));
        when(conversationMemoryStore.deleteConversationsByUserId(USER_ID)).thenReturn(1L);
        when(userConversationStore.deleteAllForUser(USER_ID)).thenReturn(0L);
        when(databaseLogs.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);
        when(auditStore.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);

        GdprDeletionResult result = service.deleteUserData(USER_ID);

        // The failed checkpoint delete keeps the snapshots for the retry; every
        // later, independent store is still swept.
        assertEquals(0, result.conversationsDeleted());
        verify(scheduleStore).deleteSchedulesByUserId(USER_ID);
    }

    /**
     * I17: shared artifacts carry ownerUserId, so the cascade sweeps them
     * user-keyed — independent of whether their parent discussions still exist.
     */
    @Test
    void deleteUserData_deletesSharedArtifacts() throws Exception {
        when(userMemoryStore.countEntries(USER_ID)).thenReturn(0L);
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID)).thenReturn(List.of());
        when(sharedArtifactStore.deleteAllForUser(USER_ID)).thenReturn(3L);
        when(conversationMemoryStore.deleteConversationsByUserId(USER_ID)).thenReturn(0L);
        when(userConversationStore.deleteAllForUser(USER_ID)).thenReturn(0L);
        when(databaseLogs.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);
        when(auditStore.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);

        service.deleteUserData(USER_ID);

        verify(sharedArtifactStore).deleteAllForUser(USER_ID);
    }

    @Test
    void deleteUserData_skipsSharedArtifacts_whenStoreNotResolvable() throws Exception {
        when(sharedArtifactStoreInstance.isResolvable()).thenReturn(false);
        when(userMemoryStore.countEntries(USER_ID)).thenReturn(0L);
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID)).thenReturn(List.of());
        when(conversationMemoryStore.deleteConversationsByUserId(USER_ID)).thenReturn(0L);
        when(userConversationStore.deleteAllForUser(USER_ID)).thenReturn(0L);
        when(databaseLogs.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);
        when(auditStore.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);

        assertDoesNotThrow(() -> service.deleteUserData(USER_ID));

        verify(sharedArtifactStore, never()).deleteAllForUser(any());
    }

    /**
     * Finding r4. The cap was reported in the server log only, so a data
     * portability request for a user with 1,200 conversations returned 200 OK and a
     * bundle silently missing 200 of them — an arbitrary 200 on MongoDB, whose
     * natural order is not insertion order. A DPO hands that to the data subject
     * believing it complete, which is the same misreporting the erasure half of
     * this class answers 207 for.
     */
    @Test
    void exportUserData_marksTheBundleTruncatedWhenTheCapBites() throws Exception {
        var manyIds = new ArrayList<String>();
        int total = GdprComplianceService.CONVERSATION_EXPORT_LIMIT + 25;
        for (int i = 0; i < total; i++) {
            manyIds.add("conv-" + i);
        }
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setAgentId("agent-1");
        snapshot.setAgentVersion(1);
        snapshot.setConversationState(ConversationState.READY);

        when(userMemoryStore.getAllEntries(USER_ID)).thenReturn(List.of());
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID)).thenReturn(manyIds);
        when(conversationMemoryStore.loadConversationMemorySnapshot(anyString())).thenReturn(snapshot);
        when(userConversationStore.getAllForUser(USER_ID)).thenReturn(List.of());
        when(auditStore.getEntriesByUserId(eq(USER_ID), anyInt(), anyInt())).thenReturn(List.of());

        UserDataExport export = service.exportUserData(USER_ID);

        assertTrue(export.conversationsTruncated(),
                "an incomplete Art. 15 bundle must say so in the payload, not only in the server log");
        assertEquals(total, export.totalConversations(),
                "the caller has to be able to see how much is missing");
    }

    /** A bundle inside the cap is complete, and says so. */
    @Test
    void exportUserData_isNotMarkedTruncatedWithinTheCap() throws Exception {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setAgentId("agent-1");
        snapshot.setAgentVersion(1);
        snapshot.setConversationState(ConversationState.READY);

        when(userMemoryStore.getAllEntries(USER_ID)).thenReturn(List.of());
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID)).thenReturn(List.of("conv-1", "conv-2"));
        when(conversationMemoryStore.loadConversationMemorySnapshot(anyString())).thenReturn(snapshot);
        when(userConversationStore.getAllForUser(USER_ID)).thenReturn(List.of());
        when(auditStore.getEntriesByUserId(eq(USER_ID), anyInt(), anyInt())).thenReturn(List.of());

        UserDataExport export = service.exportUserData(USER_ID);

        assertFalse(export.conversationsTruncated());
        assertEquals(2, export.totalConversations());
    }

    /**
     * A snapshot that fails to load is a conversation missing from the bundle, and
     * it used to go missing silently: logged at WARN, dropped, and every
     * completeness marker in the payload still saying the bundle was whole. Well
     * inside the cap, so {@code conversationsTruncated} — the only signal there was
     * — stayed false, and the DPO handed the data subject an Art. 15 answer the
     * code knew was short.
     * <p>
     * The cap keeps its own marker: the two are different omissions and a caller
     * chasing 998 of 1,000 needs to know which happened.
     */
    @Test
    void exportUserData_namesTheConversationsItCouldNotLoad() throws Exception {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setAgentId("agent-1");
        snapshot.setAgentVersion(1);
        snapshot.setConversationState(ConversationState.READY);

        when(userMemoryStore.getAllEntries(USER_ID)).thenReturn(List.of());
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID))
                .thenReturn(List.of("conv-1", "conv-2", "conv-3"));
        when(conversationMemoryStore.loadConversationMemorySnapshot("conv-1")).thenReturn(snapshot);
        when(conversationMemoryStore.loadConversationMemorySnapshot("conv-2"))
                .thenThrow(new RuntimeException("GridFS chunk missing"));
        // Absent rather than throwing: the id came from the same store moments ago,
        // so the document was removed between the two reads and the conversation is
        // just as missing from the bundle.
        when(conversationMemoryStore.loadConversationMemorySnapshot("conv-3")).thenReturn(null);
        when(userConversationStore.getAllForUser(USER_ID)).thenReturn(List.of());
        when(auditStore.getEntriesByUserId(eq(USER_ID), anyInt(), anyInt())).thenReturn(List.of());

        UserDataExport export = service.exportUserData(USER_ID);

        assertEquals(1, export.conversations().size(), "the conversations that did load are still exported");
        assertEquals(List.of("conv-2", "conv-3"), export.failedConversationIds(),
                "a bundle that lost conversations has to name them, or nobody can tell it is short");
        assertFalse(export.conversationsTruncated(),
                "the cap did not bite — overloading its marker would make the two omissions indistinguishable");
        assertEquals(3, export.totalConversations());

        // The ledger entry is the evidence this export happened; "1 of 3 exported"
        // with nothing to explain the other two is a discrepancy nobody can account
        // for afterwards.
        ArgumentCaptor<AuditEntry> entryCaptor = ArgumentCaptor.forClass(AuditEntry.class);
        verify(auditLedgerService).submit(entryCaptor.capture());
        assertEquals(2, entryCaptor.getValue().output().get("conversationsFailed"),
                "the compliance record has to say how many conversations the bundle lost");
    }

    /**
     * Finding r7. The read path is not atomic with {@code restrictProcessing}: T1
     * reads "not restricted" from the store, T2 (an admin applying an Art. 18
     * restriction) writes the row and publishes {@code true}, and T1 then
     * overwrites it with the stale {@code false}. The node keeps processing a
     * restricted user for up to RESTRICTION_CACHE_TTL — 30 seconds of processing
     * someone whose processing must be halted, which is a legal control, not a
     * cache-freshness preference.
     * <p>
     * The interleaving is driven deterministically: the store lookup itself applies
     * the restriction, exactly as a concurrent admin call would between the read
     * and the write that follows it.
     */
    @Test
    void isProcessingRestricted_doesNotOverwriteARestrictionAppliedDuringTheRead() throws Exception {
        when(userMemoryStore.getEntriesByCategory(eq(USER_ID), anyString())).thenAnswer(invocation -> {
            // Stands in for the admin call landing between this read and its cache
            // write. restrictProcessing publishes "true" through the same cache.
            service.restrictProcessing(USER_ID);
            return List.of();
        });

        boolean firstAnswer = service.isProcessingRestricted(USER_ID);

        assertTrue(firstAnswer, "the administrative write is newer than a read that started before it");
        // And the published verdict must survive: the second call is a cache hit, so
        // a stale false written here would keep answering for the whole TTL.
        reset(userMemoryStore);
        assertTrue(service.isProcessingRestricted(USER_ID),
                "a restriction masked in the cache is a restriction not enforced");
        verify(userMemoryStore, never()).getEntriesByCategory(anyString(), anyString());
    }

    /**
     * Finding G1/f1-01. {@code isProcessingRestricted} is itself a cache writer, so
     * two turns for the same user can both miss and both publish. T2 misses, reads
     * "not restricted" and publishes {@code false}; T1 misses, reads {@code true}
     * from the store — a DPO applied the Art. 18 restriction on another node, and
     * nothing invalidates this node's cache — and must return its own fresh
     * {@code true}, not the sibling's stale {@code false}.
     * <p>
     * A plain {@code putIfAbsent} is refused here and hands T1 back the
     * {@code false}, so T1 processes a turn its own store read said must be blocked
     * and the node keeps answering {@code false} for the rest of the TTL. That is a
     * fail-open on a legal control.
     * <p>
     * The interleaving is driven deterministically: T1's store lookup runs the
     * whole sibling read inline, exactly where a concurrent one would land.
     */
    @Test
    void isProcessingRestricted_prefersItsOwnFreshRestrictionOverAConcurrentReadersStaleFalse()
            throws Exception {
        var restrictedEntry = new UserMemoryEntry(
                "entry-id", USER_ID, "_gdpr_processing_restricted", "true",
                "gdpr", Property.Visibility.global,
                null, List.of(), null, false, 0,
                Instant.now(), Instant.now());
        var siblingRan = new AtomicBoolean(false);

        when(userMemoryStore.getEntriesByCategory(eq(USER_ID), anyString())).thenAnswer(invocation -> {
            if (siblingRan.compareAndSet(false, true)) {
                // T2: a second in-flight turn for the same user. It misses the same
                // empty cache, reads "not restricted", and its publish lands first.
                assertFalse(service.isProcessingRestricted(USER_ID),
                        "precondition: the sibling really did observe and publish 'not restricted'");
                return List.of(restrictedEntry);
            }
            // The sibling's own store read.
            return List.of();
        });

        assertTrue(service.isProcessingRestricted(USER_ID),
                "a reader must never return a sibling's stale false over the restriction it read itself");

        // And that verdict has to be what the node serves for the rest of the TTL —
        // otherwise every following turn is a cache hit on the stale false.
        reset(userMemoryStore);
        assertTrue(service.isProcessingRestricted(USER_ID),
                "a restriction masked in the cache is a restriction not enforced");
        verify(userMemoryStore, never()).getEntriesByCategory(anyString(), anyString());
    }

    /**
     * Finding r14. {@code recordFailure} is called from inside the per-conversation
     * loops, so with a stack trace on every call a user with 5,000 conversations
     * produced 20,000 ERROR traces for one erasure request and buried the one line
     * that matters. Repeats are still reported, at WARN, without the identical
     * trace.
     */
    @Test
    void recordFailure_logsTheStackTraceOncePerStepAndStillRecordsRepeats() {
        var failedSteps = new ArrayList<String>();
        var boom = new RuntimeException("store down");

        assertTrue(GdprComplianceService.recordFailure(failedSteps, "attachments", boom, "pseudo"),
                "the first failure of a step carries the trace");
        assertFalse(GdprComplianceService.recordFailure(failedSteps, "attachments", boom, "pseudo"),
                "the 4,999 identical traces after it do not");
        assertTrue(GdprComplianceService.recordFailure(failedSteps, "checkpoints", boom, "pseudo"),
                "a different step is a different failure and carries its own trace");

        assertEquals(List.of("attachments", "checkpoints"), failedSteps,
                "each failing step is still named exactly once for the caller");
    }

    /**
     * Finding m1, attachment half. The attachment sweep isolates EACH conversation,
     * so the store refusing one must not cost the others their erasure — and the
     * step still has to be named in {@code failedSteps}, or a DPO files the Art. 17
     * request as fulfilled while one conversation's uploads are still on disk.
     */
    @Test
    void deleteUserData_oneFailingAttachmentDeleteDoesNotStopTheSweep() throws Exception {
        when(userMemoryStore.countEntries(USER_ID)).thenReturn(0L);
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID))
                .thenReturn(List.of("conv-1", "conv-2"));
        when(attachmentStorageInstance.isResolvable()).thenReturn(true);
        when(attachmentStorageInstance.get()).thenReturn(attachmentStore);
        when(attachmentStore.deleteByConversation("conv-1"))
                .thenThrow(new RuntimeException("GridFS bucket unavailable"));
        when(attachmentStore.deleteByConversation("conv-2")).thenReturn(3L);

        GdprDeletionResult result = newService(attachmentStorageInstance).deleteUserData(USER_ID);

        verify(attachmentStore).deleteByConversation("conv-2");
        assertEquals(3, result.attachmentsDeleted(),
                "only the conversation that actually failed may be missing from the count");
        assertFalse(result.complete());
        assertEquals(List.of("attachments", "conversations"), result.failedSteps(),
                "one step name, however many conversations failed inside it — and the snapshots are kept for the retry");
        verify(conversationMemoryStore, never()).deleteConversationsByUserId(USER_ID);
    }

    /**
     * The outer guard of the same step: a CDI {@code Instance} that cannot even be
     * resolved throws before the loop is entered, and that has to be reported as an
     * attachment failure rather than aborting the whole cascade — every later step
     * still has to run.
     */
    @Test
    void deleteUserData_unresolvableAttachmentStoreIsReportedNotFatal() throws Exception {
        when(userMemoryStore.countEntries(USER_ID)).thenReturn(0L);
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID)).thenReturn(List.of("conv-1"));
        when(attachmentStorageInstance.isResolvable())
                .thenThrow(new IllegalStateException("no attachment storage bean"));
        when(conversationMemoryStore.deleteConversationsByUserId(USER_ID)).thenReturn(1L);

        GdprDeletionResult result = newService(attachmentStorageInstance).deleteUserData(USER_ID);

        assertTrue(result.failedSteps().contains("attachments"), result.failedSteps().toString());
        // The cascade carries on past a step that could not start — but keeps the
        // snapshots that name the conversations whose uploads may still be stored.
        assertEquals(0, result.conversationsDeleted());
        assertTrue(result.failedSteps().contains("conversations"), result.failedSteps().toString());
        verify(auditStore).pseudonymizeByUserId(eq(USER_ID), anyString());
    }

    /**
     * Descriptors are what the conversation list in the UI reads, so one that
     * survives erasure keeps the user's conversation titles visible. Isolated per
     * conversation for the same reason as the attachment sweep.
     */
    @Test
    void deleteUserData_oneFailingDescriptorDeleteIsRecordedAndTheRestStillGo() throws Exception {
        when(userMemoryStore.countEntries(USER_ID)).thenReturn(0L);
        when(conversationMemoryStore.getConversationIdsByUserId(USER_ID))
                .thenReturn(List.of("conv-1", "conv-2"));
        doThrow(new RuntimeException("descriptor store unavailable"))
                .when(conversationDescriptorStore).deleteAllDescriptor("conv-1");

        GdprDeletionResult result = service.deleteUserData(USER_ID);

        verify(conversationDescriptorStore).deleteAllDescriptor("conv-2");
        assertFalse(result.complete());
        assertTrue(result.failedSteps().contains("conversationDescriptors"),
                "an undeleted descriptor still shows the user's conversation titles: " + result.failedSteps());
    }

    /**
     * The intents are read before the rows are deleted precisely because the cache
     * is keyed by intent — once the rows are gone there is no way to work out which
     * keys to evict. A failure to read them therefore gets its own step name, and
     * the rows are kept for the retry that can still evict them.
     */
    @Test
    void deleteUserData_reportsAFailureToReadTheMappedIntents() throws Exception {
        when(userMemoryStore.countEntries(USER_ID)).thenReturn(0L);
        when(userConversationStore.getAllForUser(USER_ID))
                .thenThrow(new RuntimeException("mapping store unavailable"));
        when(userConversationStore.deleteAllForUser(USER_ID)).thenReturn(2L);

        GdprDeletionResult result = service.deleteUserData(USER_ID);

        assertEquals(0, result.conversationMappingsDeleted(), "kept: they are the only record of the cache keys to evict");
        assertFalse(result.complete());
        assertTrue(result.failedSteps().contains("conversationMappingIntents"),
                "an unevictable cache keeps serving erased mappings, and the response has to say so: "
                        + result.failedSteps());
    }

    /**
     * And the eviction itself. The cache has no TTL, so a failure here means
     * {@code readUserConversation} serves erased data for as long as the process
     * lives — the one outcome an Art. 17 confirmation must never hide.
     */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void deleteUserData_reportsAFailedCacheEviction() throws Exception {
        ICache<String, UserConversation> cache = mock(ICache.class);
        doThrow(new IllegalStateException("cache closed")).when(cache).remove(anyString());
        var failingCacheFactory = mock(CacheFactory.class);
        when(failingCacheFactory.getCache(anyString())).thenReturn((ICache) cache);
        when(failingCacheFactory.getCache(anyString(), any())).thenReturn(mock(ICache.class));

        var mapping = new UserConversation();
        mapping.setIntent("support");
        when(userMemoryStore.countEntries(USER_ID)).thenReturn(0L);
        when(userConversationStore.getAllForUser(USER_ID)).thenReturn(List.of(mapping));
        when(userConversationStore.deleteAllForUser(USER_ID)).thenReturn(1L);

        var serviceWithFailingCache = new GdprComplianceService(
                userMemoryStore, conversationMemoryStore,
                userConversationStore, databaseLogs, auditStore,
                auditLedgerService, attachmentStorageInstance, hitlToolJournalStore,
                conversationDescriptorStore, checkpointStore,
                groupConversationStoreInstance, sharedArtifactStoreInstance, scheduleStore, failingCacheFactory);

        GdprDeletionResult result = serviceWithFailingCache.deleteUserData(USER_ID);

        assertFalse(result.complete());
        assertTrue(result.failedSteps().contains("conversationMappingCache"), result.failedSteps().toString());
    }

    /**
     * The Art. 18 restriction eviction is its own step, not part of the memory
     * delete.
     * <p>
     * It used to sit inside the memory step's try, between the delete and the
     * assignment that records how many entries it removed. An eviction that threw
     * there therefore reported {@code memoriesDeleted=0} and named
     * {@code userMemories} as the failed step — for a delete that had already
     * succeeded. The DPO re-runs an erasure whose memory half was done and cannot
     * tell from the response that the only thing left undone is a cache.
     */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void deleteUserData_aFailedRestrictionEvictionDoesNotDisownTheMemoriesItDeleted() throws Exception {
        ICache<String, Boolean> restrictionCache = mock(ICache.class);
        doThrow(new IllegalStateException("cache closed")).when(restrictionCache).remove(anyString());
        var failingCacheFactory = mock(CacheFactory.class);
        when(failingCacheFactory.getCache(anyString())).thenReturn(mock(ICache.class));
        when(failingCacheFactory.getCache(anyString(), any())).thenReturn((ICache) restrictionCache);

        when(userMemoryStore.countEntries(USER_ID)).thenReturn(42L);
        when(conversationMemoryStore.deleteConversationsByUserId(USER_ID)).thenReturn(0L);
        when(userConversationStore.deleteAllForUser(USER_ID)).thenReturn(0L);
        when(databaseLogs.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);
        when(auditStore.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);

        var serviceWithFailingCache = new GdprComplianceService(
                userMemoryStore, conversationMemoryStore,
                userConversationStore, databaseLogs, auditStore,
                auditLedgerService, attachmentStorageInstance, hitlToolJournalStore,
                conversationDescriptorStore, checkpointStore,
                groupConversationStoreInstance, sharedArtifactStoreInstance, scheduleStore,
                failingCacheFactory, 30L);

        GdprDeletionResult result = serviceWithFailingCache.deleteUserData(USER_ID);

        verify(userMemoryStore, times(2)).deleteAllForUser(USER_ID); // step 1 + the re-sweep
        assertEquals(42, result.memoriesDeleted(),
                "the delete succeeded, so the response must not report zero memories erased");
        assertFalse(result.failedSteps().contains("userMemories"),
                "the memory store did not fail; naming it sends the DPO to re-run a step that ran: "
                        + result.failedSteps());
        assertTrue(result.failedSteps().contains("restrictionCache"),
                "a stale 'restricted' verdict left in the cache is still a failure, and has to be named as "
                        + "its own: " + result.failedSteps());
    }

    /**
     * Caffeine rejects a null key outright, so the restriction cache must not be
     * asked about one. A null user is "not restricted" — there is nothing to look
     * up and nothing to cache — rather than an exception on the hottest path in the
     * system.
     */
    @Test
    void isProcessingRestricted_nullUserIsNotRestrictedAndIsNeverLookedUp() throws Exception {
        assertFalse(service.isProcessingRestricted(null));

        verify(userMemoryStore, never()).getEntriesByCategory(any(), anyString());
    }

    /**
     * The Art. 18 write refuses a null subject before it touches any store, and
     * says why.
     * <p>
     * Worth pinning because it is what makes {@code forgetRestriction}'s own null
     * guard unreachable: every mutating entry point derives a pseudonym first, and
     * that derivation rejects null. Were this to become lenient, the catch blocks
     * that call {@code forgetRestriction} would start handing Caffeine a null key,
     * and the resulting NPE would replace the failure they exist to report.
     */
    @Test
    void restrictProcessing_rejectsANullSubjectBeforeTouchingAnyStore() throws Exception {
        var thrown = assertThrows(RuntimeException.class, () -> service.restrictProcessing(null));

        assertEquals("userId must not be null when deriving a GDPR pseudonym", thrown.getMessage());
        verify(userMemoryStore, never()).upsert(any());
    }

    /**
     * The two halves of the restriction-cache default must stay equal.
     * <p>
     * A {@code @ConfigProperty} default has to be a compile-time String, and the
     * CDI-free constructor needs the number, so the value exists twice. Changing
     * one and not the other would silently give the annotated constructor a
     * different default from the plain one - the shipped default from Quarkus, and
     * something else everywhere the class is built directly, including these tests.
     */
    @Test
    void theTwoDefaultConstantsAgree() {
        assertEquals(GdprComplianceService.RESTRICTION_CACHE_TTL_DEFAULT,
                Long.toString(GdprComplianceService.RESTRICTION_CACHE_TTL_DEFAULT_SECONDS),
                "the @ConfigProperty default and the constructor default are the same number or the class "
                        + "has two different shipped defaults depending on how it was built");
    }

    @Nested
    @DisplayName("erased-subject record")
    class ErasedSubjectRecord {

        @Test
        @DisplayName("erasure records the user at the start, just before the participants pseudonymise the stored rows, and after them")
        void recordedBeforeParticipants() throws Exception {
            var erasedSubjects = mock(ErasedSubjects.class);
            service.erasedSubjects = erasedSubjects;
            var participant = mock(IGdprParticipant.class);
            when(participant.name()).thenReturn("hitlOversight");
            when(participant.eraseReporting(anyString())).thenCallRealMethod();
            @SuppressWarnings("unchecked")
            Instance<IGdprParticipant> instance = mock(Instance.class);
            doAnswer(invocation -> {
                Consumer<IGdprParticipant> consumer = invocation.getArgument(0);
                consumer.accept(participant);
                return null;
            }).when(instance).forEach(any());
            service.participantInstances = instance;

            GdprDeletionResult result = service.deleteUserData("alice");

            var order = inOrder(erasedSubjects, participant);
            order.verify(erasedSubjects, times(2)).record(eq("alice"), any(Instant.class));
            order.verify(participant).erase("alice");
            // and once more after them, so a decision stamped while they ran is covered
            order.verify(erasedSubjects).record(eq("alice"), any(Instant.class));
            verify(erasedSubjects, times(3)).record(anyString(), any());
            assertTrue(result.complete(), result.failedSteps().toString());
        }

        @Test
        @DisplayName("a record that cannot be written makes the erasure incomplete, reported once")
        void failureIsReported() {
            var erasedSubjects = mock(ErasedSubjects.class);
            doThrow(new IllegalStateException("down")).when(erasedSubjects).record(anyString(), any());
            service.erasedSubjects = erasedSubjects;

            GdprDeletionResult result = service.deleteUserData("alice");

            assertFalse(result.complete());
            assertEquals(1, result.failedSteps().stream().filter("erasedSubjectRecord"::equals).count(), result.failedSteps().toString());
        }
    }

    @Nested
    @DisplayName("registered participants")
    class Participants {

        private IGdprParticipant participant(String name, long erased, Object exported) throws Exception {
            var participant = mock(IGdprParticipant.class);
            when(participant.name()).thenReturn(name);
            when(participant.erase(anyString())).thenReturn(erased);
            when(participant.eraseReporting(anyString())).thenCallRealMethod();
            when(participant.export(anyString())).thenReturn(exported);
            return participant;
        }

        @SuppressWarnings("unchecked")
        private void register(IGdprParticipant... participants) {
            Instance<IGdprParticipant> instance = mock(Instance.class);
            doAnswer(invocation -> {
                Consumer<IGdprParticipant> consumer = invocation.getArgument(0);
                for (IGdprParticipant p : participants) {
                    consumer.accept(p);
                }
                return null;
            }).when(instance).forEach(any());
            service.participantInstances = instance;
        }

        @Test
        @DisplayName("WP-5a.4: the library's two participants report separately, the pending count read after the delete, with a notice")
        void libraryParticipantsThroughTheService() throws Exception {
            IAttachmentStore library = mock(IAttachmentStore.class);
            String ownerKey = LibraryIdentity.ownerKeyOf("alice");
            AtomicBoolean deleted = new AtomicBoolean();
            // Tombstones appear only once the documents' records are deleted: a
            // pending count read before the delete would be 0.
            when(library.deleteByOwner(ownerKey)).thenAnswer(inv -> {
                deleted.set(true);
                return 3L;
            });
            when(library.pendingTombstones(ownerKey)).thenAnswer(inv -> deleted.get() ? 2L : 0L);
            // Registered in the wrong order: order() puts the pending report last.
            register(new LibraryPendingDeletesGdprParticipant(library), new LibraryDocumentsGdprParticipant(library));

            GdprDeletionResult result = service.deleteUserData("alice");

            assertEquals(3L, result.additionalDeleted().get("libraryDocuments"));
            // Pending bytes are not erased data: the step fails and the erasure is not
            // complete, as the conversation cascade's attachments step fails for them.
            assertTrue(result.failedSteps().contains("libraryPendingBlobDeletes"), result.failedSteps().toString());
            assertFalse(result.complete(), "an erasure with library bytes pending is not complete");
            assertFalse(result.additionalDeleted().containsKey("libraryPendingBlobDeletes"));
            assertTrue(result.notices().stream().anyMatch(n -> n.startsWith("libraryPendingBlobDeletes: ") && n.contains("retries")),
                    result.notices().toString());
            verify(library).deleteByOwner(ownerKey);
        }

        @Test
        @DisplayName("WP-5a.4: with nothing of the library pending the erasure is complete")
        void libraryWithNothingPendingIsComplete() throws Exception {
            IAttachmentStore library = mock(IAttachmentStore.class);
            String ownerKey = LibraryIdentity.ownerKeyOf("alice");
            when(library.deleteByOwner(ownerKey)).thenReturn(1L);
            when(library.pendingTombstones(ownerKey)).thenReturn(0L);
            register(new LibraryPendingDeletesGdprParticipant(library), new LibraryDocumentsGdprParticipant(library));

            GdprDeletionResult result = service.deleteUserData("alice");

            assertTrue(result.complete(), result.failedSteps().toString());
            assertEquals(0L, result.additionalDeleted().get("libraryPendingBlobDeletes"));
        }

        @Test
        @DisplayName("erasure reaches every participant and reports what each removed")
        void erasureReachesParticipants() throws Exception {
            var directory = participant("userDirectory", 1, null);
            register(directory);

            GdprDeletionResult result = service.deleteUserData("alice");

            verify(directory).erase("alice");
            assertEquals(1L, result.additionalDeleted().get("userDirectory"));
            assertTrue(result.complete());
        }

        @Test
        @DisplayName("data a participant still owes makes the erasure incomplete and is named, and the rest of the cascade runs")
        void outstandingDataIsNotCompletion() throws Exception {
            var knowledgeBases = participant("personalKnowledgeBases", 1, null);
            doReturn(new IGdprParticipant.Erased(1, List.of("vectors of knowledge base kb-1"))).when(knowledgeBases).eraseReporting("alice");
            var directory = participant("userDirectory", 1, null);
            when(directory.order()).thenReturn(IGdprParticipant.LAST);
            register(knowledgeBases, directory);

            GdprDeletionResult result = service.deleteUserData("alice");

            assertFalse(result.complete());
            assertEquals("personalKnowledgeBases: vectors of knowledge base kb-1", result.outstanding().getFirst());
            assertTrue(result.failedSteps().isEmpty(), result.failedSteps().toString());
        }

        @Test
        @DisplayName("the directory entry stays while a removal is outstanding, the answer says so, and the repeated erasure removes it")
        void directoryEntryStaysWhileSomethingIsOutstanding() throws Exception {
            var knowledgeBases = participant("personalKnowledgeBases", 1, null);
            doReturn(new IGdprParticipant.Erased(1, List.of("vectors of knowledge base kb-1")))
                    .doReturn(new IGdprParticipant.Erased(0, List.of())).when(knowledgeBases).eraseReporting("alice");
            var directory = participant("userDirectory", 1, null);
            when(directory.order()).thenReturn(IGdprParticipant.LAST);
            register(knowledgeBases, directory);

            GdprDeletionResult first = service.deleteUserData("alice");

            verify(directory, never()).erase(anyString());
            assertFalse(first.additionalDeleted().containsKey("userDirectory"));
            assertEquals(2, first.outstanding().size(), first.outstanding().toString());
            assertTrue(first.outstanding().get(1).startsWith("userDirectory: kept") && first.outstanding().get(1).contains("Repeat the erasure"),
                    first.outstanding().toString());

            GdprDeletionResult repeated = service.deleteUserData("alice");

            verify(directory).erase("alice");
            assertTrue(repeated.complete(), repeated.outstanding().toString());
        }

        @Test
        @DisplayName("a participant that fails for one part and owes another is reported for both")
        void partlyErasedIsFailedAndOutstanding() throws Exception {
            var knowledgeBases = participant("personalKnowledgeBases", 1, null);
            doThrow(new IGdprParticipant.PartlyErasedException("kb-2 failed", List.of("vectors of knowledge base kb-1"), null))
                    .when(knowledgeBases).eraseReporting("alice");
            register(knowledgeBases);

            GdprDeletionResult result = service.deleteUserData("alice");

            assertFalse(result.complete());
            assertEquals(List.of("personalKnowledgeBases: vectors of knowledge base kb-1"), result.outstanding());
            assertTrue(result.failedSteps().contains("personalKnowledgeBases"), result.failedSteps().toString());
        }

        @Test
        @DisplayName("a failing participant makes the erasure incomplete instead of being skipped quietly")
        void failingParticipantIsReported() throws Exception {
            var broken = participant("workspaceNotifications", 0, null);
            when(broken.erase(anyString())).thenThrow(new IllegalStateException("down"));
            var directory = participant("userDirectory", 1, null);
            register(broken, directory);

            GdprDeletionResult result = service.deleteUserData("alice");

            assertFalse(result.complete());
            assertTrue(result.failedSteps().contains("workspaceNotifications"));
            verify(directory).erase("alice");
        }

        @Test
        @DisplayName("a LAST participant is kept when an earlier one failed, so a re-run can still read it")
        void lastParticipantIsKeptWhenAnEarlierOneFailed() throws Exception {
            var ledger = participant("emailLedger", 0, null);
            when(ledger.erase(anyString())).thenThrow(new IllegalStateException("ledger down"));
            var directory = participant("userDirectory", 1, null);
            when(directory.order()).thenReturn(IGdprParticipant.LAST);
            register(directory, ledger);

            GdprDeletionResult result = service.deleteUserData("alice");

            verify(directory, never()).erase(anyString());
            assertFalse(result.complete());
            assertTrue(result.failedSteps().contains("emailLedger"), result.failedSteps().toString());
            assertTrue(result.failedSteps().contains("userDirectory"), "the kept step must be retried, not reported as done");
        }

        @Test
        @DisplayName("a LAST participant is kept when an earlier cascade step failed, so a retry resolves ownership as the first run did")
        void lastParticipantIsKeptWhenAnEarlierCascadeStepFailed() throws Exception {
            when(databaseLogs.pseudonymizeByUserId(anyString(), anyString())).thenThrow(new IllegalStateException("db down"));
            var ledger = participant("emailLedger", 0, null);
            var directory = participant("userDirectory", 1, null);
            when(directory.order()).thenReturn(IGdprParticipant.LAST);
            register(directory, ledger);

            GdprDeletionResult result = service.deleteUserData("ann@example.com");

            verify(ledger).erase("ann@example.com");
            verify(directory, never()).erase(anyString());
            assertFalse(result.complete());
            assertTrue(result.failedSteps().contains("databaseLogs"), result.failedSteps().toString());
            assertTrue(result.failedSteps().contains("userDirectory"), "the kept step must be retried, not reported as done");
        }

        @Test
        @DisplayName("a LAST participant is kept when the final erased-subject record fails, so a retry still finds the account")
        void lastParticipantIsKeptWhenTheFinalRecordFails() throws Exception {
            var ledger = participant("emailLedger", 1, null);
            var directory = participant("userDirectory", 1, null);
            when(directory.order()).thenReturn(IGdprParticipant.LAST);
            register(directory, ledger);
            var erasedSubjects = mock(ErasedSubjects.class);
            // the records before the participants succeed; the one after the ledger fails
            doAnswer(invocation -> null).doAnswer(invocation -> null).doThrow(new IllegalStateException("down")).when(erasedSubjects)
                    .record(anyString(), any());
            service.erasedSubjects = erasedSubjects;

            GdprDeletionResult result = service.deleteUserData("ann@example.com");

            verify(ledger).erase("ann@example.com");
            verify(directory, never()).erase(anyString());
            assertFalse(result.complete());
            assertTrue(result.failedSteps().contains("erasedSubjectRecord"), result.failedSteps().toString());
            assertTrue(result.failedSteps().contains("userDirectory"), "the kept step must be retried, not reported as done");
        }

        @Test
        @DisplayName("a LAST participant is kept when the pending-removal check fails, so a retry still finds the account")
        void lastParticipantIsKeptWhenThePendingRemovalCheckFails() throws Exception {
            var directory = participant("userDirectory", 1, null);
            when(directory.order()).thenReturn(IGdprParticipant.LAST);
            register(directory);
            var guard = mock(ErasureGuard.class);
            doThrow(new IllegalStateException("a removal is pending")).when(guard).verifyNoPendingRemovals(anyString());
            service.erasureGuard = guard;

            GdprDeletionResult result = service.deleteUserData("ann@example.com");

            verify(directory, never()).erase(anyString());
            assertFalse(result.complete());
            assertTrue(result.failedSteps().contains("asyncWritePending"), result.failedSteps().toString());
            assertTrue(result.failedSteps().contains("userDirectory"), "the kept step must be retried, not reported as done");
        }

        @Test
        @DisplayName("a LAST participant runs when every earlier one succeeded")
        void lastParticipantRunsAfterSuccessfulOnes() throws Exception {
            var ledger = participant("emailLedger", 2, null);
            var directory = participant("userDirectory", 1, null);
            when(directory.order()).thenReturn(IGdprParticipant.LAST);
            register(directory, ledger);

            GdprDeletionResult result = service.deleteUserData("alice");

            verify(directory).erase("alice");
            assertTrue(result.complete(), result.failedSteps().toString());
        }

        @Test
        @DisplayName("the compliance entries of erasure and export carry each participant's basis, read before it erases")
        void complianceEntriesCarryTheParticipantsBasis() throws Exception {
            var ledger = participant("emailLedger", 1, null);
            Map<String, Object> basis = Map.of("emailAddresses", 0, "unverifiedDirectoryEmailSkipped", true);
            when(ledger.auditBasis("alice")).thenReturn(basis);
            var broken = participant("userDirectory", 0, null);
            when(broken.auditBasis("alice")).thenThrow(new IllegalStateException("down"));
            register(ledger, broken);

            GdprDeletionResult result = service.deleteUserData("alice");
            service.exportUserData("alice");

            var order = inOrder(ledger);
            order.verify(ledger).auditBasis("alice");
            order.verify(ledger).erase("alice");
            assertTrue(result.complete(), "a basis that cannot be read never fails the step: " + result.failedSteps());
            ArgumentCaptor<AuditEntry> entries = ArgumentCaptor.forClass(AuditEntry.class);
            verify(auditLedgerService, atLeast(2)).submit(entries.capture());
            for (String event : List.of("GDPR_ERASURE", "GDPR_EXPORT")) {
                AuditEntry entry = entries.getAllValues().stream().filter(e -> e.input() != null && event.equals(e.input().get("eventType")))
                        .findFirst().orElseThrow(() -> new AssertionError("no " + event + " entry"));
                assertEquals(basis, entry.output().get("emailLedgerBasis"), event);
                assertFalse(entry.output().containsKey("userDirectoryBasis"), event);
            }
        }

        @Test
        @DisplayName("a participant's notice reaches the caller of erasure and export, prefixed with its name, without failing a step")
        void noticesReachTheCaller() throws Exception {
            var ledger = participant("emailLedger", 0, null);
            when(ledger.notices("alice", IGdprParticipant.Operation.ERASURE)).thenReturn(List.of("skipped: not erased"));
            when(ledger.notices("alice", IGdprParticipant.Operation.EXPORT)).thenReturn(List.of("skipped: not exported"));
            var broken = participant("userDirectory", 0, null);
            when(broken.notices(anyString(), any())).thenThrow(new IllegalStateException("down"));
            register(ledger, broken);

            GdprDeletionResult result = service.deleteUserData("alice");
            UserDataExport export = service.exportUserData("alice");

            assertEquals(List.of("emailLedger: skipped: not erased"), result.notices());
            assertTrue(result.complete(), "a notice is not a failed step: " + result.failedSteps());
            assertEquals(List.of("emailLedger: skipped: not exported"), export.notices());
            ArgumentCaptor<AuditEntry> entries = ArgumentCaptor.forClass(AuditEntry.class);
            verify(auditLedgerService, atLeast(2)).submit(entries.capture());
            assertTrue(entries.getAllValues().stream().anyMatch(e -> List.of("emailLedger: skipped: not erased").equals(e.output().get("notices"))));
        }

        @Test
        @DisplayName("WP-5b.3: what a participant kept for review reaches the caller; the ledger gets the number only")
        void reviewItemsReachTheCaller() throws Exception {
            var teams = participant("teamDocumentsRetained", 2, null);
            List<String> kept = List.of("team:eng/a (document kept; contributor pseudonymized)",
                    "team:eng/b (document kept; contributor pseudonymized)");
            when(teams.reviewItems("alice")).thenReturn(kept);
            register(teams, participant("userDirectory", 1, null));

            GdprDeletionResult result = service.deleteUserData("alice");

            assertEquals(kept, result.reviewItems());
            assertTrue(result.complete(), result.failedSteps().toString());
            ArgumentCaptor<AuditEntry> entries = ArgumentCaptor.forClass(AuditEntry.class);
            verify(auditLedgerService, atLeast(1)).submit(entries.capture());
            Map<String, Object> output = entries.getAllValues().stream().map(AuditEntry::output).filter(o -> o.containsKey("reviewItemsCount"))
                    .findFirst().orElseThrow();
            assertEquals(2, output.get("reviewItemsCount"));
            assertEquals(2L, output.get("teamDocumentsRetained"), "not a deletion, so not called one");
            assertEquals(1L, output.get("userDirectoryDeleted"));
            assertFalse(output.toString().contains("team:eng/a"), "a document's name can name the person");
        }

        @Test
        @DisplayName("WP-5b.3: review items that cannot be read fail their own step and lose nothing of the result")
        void unreadableReviewItemsAreReported() throws Exception {
            var teams = participant("teamDocumentsRetained", 2, null);
            when(teams.reviewItems("alice")).thenThrow(new IllegalStateException("down"));
            var failing = participant("userDirectory", 1, null);
            when(failing.erase("alice")).thenThrow(new IllegalStateException("down"));
            register(teams, failing);

            GdprDeletionResult result = service.deleteUserData("alice");

            assertEquals(2L, result.additionalDeleted().get("teamDocumentsRetained"), "the count stands");
            assertEquals(List.of("teamDocumentsRetainedReviewItems", "userDirectory"), result.failedSteps().stream().sorted().toList());
            assertFalse(result.complete());
            assertTrue(result.reviewItems().isEmpty());
            verify(failing, never()).reviewItems(anyString());
        }

        @Test
        @DisplayName("an export whose assembly aborts still leaves a ledger entry, with what was gathered and the outcome")
        void abortedExportStillLeavesALedgerEntry() throws Exception {
            var ledger = participant("emailLedger", 0, null);
            when(ledger.auditBasis("alice")).thenReturn(Map.of("emailAddresses", 1));
            when(ledger.notices("alice", IGdprParticipant.Operation.EXPORT)).thenReturn(List.of("skipped: not exported"));
            var exploding = participant("userDirectory", 0, null);
            // An Error is not caught by the per-participant handler: it aborts the export.
            when(exploding.export("alice")).thenThrow(new AssertionError("boom"));
            register(ledger, exploding);

            assertThrows(AssertionError.class, () -> service.exportUserData("alice"));

            ArgumentCaptor<AuditEntry> entries = ArgumentCaptor.forClass(AuditEntry.class);
            verify(auditLedgerService).submit(entries.capture());
            Map<String, Object> output = entries.getValue().output();
            assertEquals("GDPR_EXPORT", entries.getValue().input().get("eventType"));
            assertEquals("aborted", output.get("outcome"));
            assertEquals(Map.of("emailAddresses", 1), output.get("emailLedgerBasis"), "the bases gathered so far are kept");
            assertEquals(List.of("emailLedger: skipped: not exported"), output.get("notices"), "and so are the notices");
            assertTrue(output.containsKey("memoriesExported"));
        }

        @Test
        @DisplayName("the remote log-erasure marker is no user: erasing or exporting it is refused")
        void remoteErasureMarkerIsRefused() {
            assertTrue(GdprComplianceService.isReservedPrincipal("gdpr-erased"));
            assertThrows(IllegalArgumentException.class, () -> service.deleteUserData("gdpr-erased"));
            assertThrows(IllegalArgumentException.class, () -> service.exportUserData("gdpr-erased"));
        }

        @Test
        @DisplayName("a participant that fails its export is named in the bundle and the ledger entry says completed")
        void failingParticipantExportIsRecorded() throws Exception {
            var broken = participant("userDirectory", 0, null);
            when(broken.export("alice")).thenThrow(new IllegalStateException("down"));
            register(broken);

            UserDataExport export = service.exportUserData("alice");

            assertEquals(UserDataExport.EXPORT_FAILED, export.additionalData().get("userDirectory"));
            ArgumentCaptor<AuditEntry> entries = ArgumentCaptor.forClass(AuditEntry.class);
            verify(auditLedgerService).submit(entries.capture());
            assertEquals("completed", entries.getValue().output().get("outcome"));
        }

        @Test
        @DisplayName("export carries each participant's section, keyed by its name")
        void exportCarriesSections() throws Exception {
            register(participant("userDirectory", 0, Map.of("email", "alice@example.com")), participant("nothingHeld", 0, null));

            UserDataExport export = service.exportUserData("alice");

            assertEquals(Map.of("email", "alice@example.com"), export.additionalData().get("userDirectory"));
            assertFalse(export.additionalData().containsKey("nothingHeld"), "a participant holding nothing adds no empty section");
        }

        @Test
        @DisplayName("a participant whose export fails is named in the bundle, not silently left out")
        void failedExportIsNamed() throws Exception {
            var broken = participant("workspaceNotifications", 0, null);
            when(broken.export(anyString())).thenThrow(new IllegalStateException("down"));
            register(broken);

            UserDataExport export = service.exportUserData("alice");

            assertEquals(UserDataExport.EXPORT_FAILED, export.additionalData().get("workspaceNotifications"),
                    "an absent section reads as nothing held");
            assertFalse(export.complete());
        }
    }

    @Nested
    @DisplayName("audit ledger erasure")
    class AuditLedgerErasure {

        @Test
        @DisplayName("redacted audit entries are reported, and counted as pseudonymised too")
        void redactionIsReported() {
            when(auditLedgerService.eraseUser(USER_ID)).thenReturn(new AuditLedgerService.ErasureResult(6, 6, 0, 6, 0, true));
            when(auditStore.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(0L);

            GdprDeletionResult result = service.deleteUserData(USER_ID);

            assertEquals(6, result.auditEntriesRedacted());
            assertEquals(6, result.auditEntriesPseudonymized());
            assertTrue(result.complete());
        }

        @Test
        @DisplayName("an audit row that could not be redacted makes the erasure incomplete — never complete:true with PII left")
        void unredactedRowsMakeTheErasureIncomplete() {
            when(auditLedgerService.eraseUser(USER_ID)).thenReturn(new AuditLedgerService.ErasureResult(4, 4, 0, 4, 2, true));

            GdprDeletionResult result = service.deleteUserData(USER_ID);

            assertFalse(result.complete());
            assertTrue(result.failedSteps().contains("auditRedaction"), result.failedSteps().toString());
        }

        @Test
        @DisplayName("a redaction that throws is a failed step, and the user id is still pseudonymised")
        void throwingRedactionIsAFailedStep() {
            when(auditLedgerService.eraseUser(USER_ID)).thenThrow(new UnsupportedOperationException("store cannot redact"));
            when(auditStore.pseudonymizeByUserId(eq(USER_ID), anyString())).thenReturn(3L);

            GdprDeletionResult result = service.deleteUserData(USER_ID);

            assertFalse(result.complete());
            assertTrue(result.failedSteps().contains("auditRedaction"));
            assertEquals(3, result.auditEntriesPseudonymized());
        }

        @Test
        @DisplayName("a database-log pseudonymisation that fails is a failed step, not a silent zero")
        void failedLogPseudonymisationIsAFailedStep() {
            when(databaseLogs.pseudonymizeByUserId(eq(USER_ID), anyString())).thenThrow(new IllegalStateException("db down"));

            GdprDeletionResult result = service.deleteUserData(USER_ID);

            assertTrue(result.failedSteps().contains("databaseLogs"));
        }
    }

    @Test
    void auditPseudonymisationUsesTheIdAsTheStoreHoldsIt() throws Exception {
        // PostgreSQL stores a NUL as U+FFFD: the rows hold that form, and the v1-v4
        // HMAC covers the unkeyed pseudonym of it
        String raw = "us" + (char) 0 + "er";
        String stored = "us\uFFFDer";
        when(auditStore.storableText()).thenReturn(text -> text.replace((char) 0, '\uFFFD'));

        service.deleteUserData(raw);

        verify(auditStore).pseudonymizeByUserId(stored, AuditHmac.pseudonymFor(stored));
    }

    @Test
    @SuppressWarnings("unchecked")
    void theClusterStopAlsoNamesTheIdAsTheAuditStoreHoldsIt() throws Exception {
        IClusterRpc rpc = mock(IClusterRpc.class);
        when(rpc.isClustered()).thenReturn(true);
        when(rpc.expectedPeerIds()).thenReturn(Set.of("n2"));
        when(rpc.callAllAwaiting(eq(IClusterRpc.GDPR_STOP), anyMap(), any(Duration.class), anySet())).thenReturn(Map.of("n2", Map.of("stopped", 0)));
        service.clusterRpc = rpc;
        when(auditStore.storableText()).thenReturn(text -> text.replace((char) 0, '\uFFFD'));

        service.deleteUserData("us" + (char) 0 + "er");

        ArgumentCaptor<Map<String, Object>> request = ArgumentCaptor.forClass(Map.class);
        verify(rpc).callAllAwaiting(eq(IClusterRpc.GDPR_STOP), request.capture(), any(Duration.class), anySet());
        assertEquals(KvKeys.sha256("us" + (char) 0 + "er"), request.getValue().get("userIdHash"));
        assertEquals(KvKeys.sha256("us\uFFFDer"), request.getValue().get("storedUserIdHash"),
                "a peer's queued audit entries carry the stored form");
    }

    @Test
    @SuppressWarnings("unchecked")
    void theClusterStopSendsNoStoredFormWhenTheStoreKeepsTheId() throws Exception {
        IClusterRpc rpc = mock(IClusterRpc.class);
        when(rpc.isClustered()).thenReturn(true);
        when(rpc.expectedPeerIds()).thenReturn(Set.of("n2"));
        when(rpc.callAllAwaiting(eq(IClusterRpc.GDPR_STOP), anyMap(), any(Duration.class), anySet())).thenReturn(Map.of("n2", Map.of("stopped", 0)));
        service.clusterRpc = rpc;

        service.deleteUserData(USER_ID);

        ArgumentCaptor<Map<String, Object>> request = ArgumentCaptor.forClass(Map.class);
        verify(rpc).callAllAwaiting(eq(IClusterRpc.GDPR_STOP), request.capture(), any(Duration.class), anySet());
        assertFalse(request.getValue().containsKey("storedUserIdHash"));
    }

    // ==================== Export: failed and shortened sections
    // ====================

    @Test
    void exportUserData_namesEverySectionAStoreErrorLeftEmpty() throws Exception {
        when(userMemoryStore.getAllEntries("user-1")).thenThrow(new RuntimeException("down"));
        when(userConversationStore.getAllForUser("user-1")).thenThrow(new RuntimeException("down"));
        when(auditStore.getEntriesByUserId(eq("user-1"), anyInt(), anyInt())).thenThrow(new RuntimeException("down"));

        var export = service.exportUserData("user-1");

        assertEquals(List.of("memories", "managedConversations", "auditEntries"), export.failedCategories());
        assertFalse(export.complete());
        var recorded = ArgumentCaptor.forClass(AuditEntry.class);
        verify(auditLedgerService).submit(recorded.capture());
        assertEquals(export.failedCategories(), recorded.getValue().output().get("failedCategories"));
    }

    @Test
    void exportUserData_failedConversationLookup_isNotZeroConversations() throws Exception {
        when(conversationMemoryStore.getConversationIdsByUserId("user-1")).thenThrow(new RuntimeException("down"));

        assertEquals(List.of("conversations", "attachments"), service.exportUserData("user-1").failedCategories());
    }

    @Test
    void exportUserData_failedAttachmentListings_areNamedOnce() throws Exception {
        when(attachmentStorageInstance.isResolvable()).thenReturn(true);
        when(attachmentStorageInstance.get()).thenReturn(attachmentStore);
        when(conversationMemoryStore.getConversationIdsByUserId("user-1")).thenReturn(List.of("c1", "c2"));
        when(attachmentStore.listByConversation(anyString())).thenThrow(new RuntimeException("down"));

        assertEquals(List.of("attachments"), service.exportUserData("user-1").failedCategories());
    }

    @Test
    void exportUserData_healthyStores_nameNothing() {
        assertEquals(List.of(), service.exportUserData("user-1").failedCategories());
    }

    @Test
    void exportUserData_moreAuditEntriesThanTheCap_isReportedAsShortened() {
        var entry = mock(AuditEntry.class);
        when(auditStore.getEntriesByUserId(eq("user-1"), anyInt(), anyInt()))
                .thenAnswer(call -> Collections.nCopies(Math.min(10_001, call.<Integer>getArgument(2)), entry));

        var export = service.exportUserData("user-1");

        assertEquals(10_000, export.auditEntries().size());
        assertTrue(export.auditEntriesTruncated());
        assertFalse(export.complete());
    }

    @Test
    void exportUserData_exactlyTheCap_isNotShortened() {
        var entry = mock(AuditEntry.class);
        when(auditStore.getEntriesByUserId(eq("user-1"), anyInt(), anyInt())).thenReturn(Collections.nCopies(10_000, entry));

        assertFalse(service.exportUserData("user-1").auditEntriesTruncated());
    }
}
