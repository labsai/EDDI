/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels.rest;

import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.configs.channels.IChannelIntegrationStore;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.channels.model.ObserveConfig;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IDescriptorStore;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.ServiceUnavailableException;
import jakarta.ws.rs.core.Response;
import com.fasterxml.jackson.core.JsonParseException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Field;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link RestChannelIntegrationStore} — CRUD operations,
 * descriptor sync, channel ID uniqueness, and ObserveConfig validation.
 * <p>
 * Validation-only tests live in the companion
 * {@code RestChannelIntegrationStoreValidationTest}.
 */
class RestChannelIntegrationStoreCrudTest {

    private static final String CHANNEL_ID = "aabbccddee1122334455";

    private IChannelIntegrationStore channelStore;
    private IDocumentDescriptorStore documentDescriptorStore;
    private RestChannelIntegrationStore sut;

    @BeforeEach
    void setUp() {
        channelStore = mock(IChannelIntegrationStore.class);
        documentDescriptorStore = mock(IDocumentDescriptorStore.class);
        sut = new RestChannelIntegrationStore(channelStore, documentDescriptorStore, mock(ResourceAccessGuard.class));
    }

    private static ChannelIntegrationConfiguration validConfig() {
        var cfg = new ChannelIntegrationConfiguration();
        cfg.setName("My Slack Hub");
        cfg.setChannelType("slack");
        cfg.setDefaultTargetName("support");

        var target = new ChannelTarget();
        target.setName("support");
        target.setTargetId("agent-abc");
        target.setType(ChannelTarget.TargetType.AGENT);
        target.setTriggers(List.of("support"));

        cfg.setTargets(List.of(target));
        return cfg;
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

    // ─── readChannelDescriptors ────────────────────────────────────────────────

    @Nested
    @DisplayName("readChannelDescriptors")
    class ReadDescriptors {

        @Test
        @DisplayName("should delegate to documentDescriptorStore")
        void delegatesToStore() throws Exception {
            var descriptors = List.of(new DocumentDescriptor());
            when(documentDescriptorStore.readDescriptors(eq("ai.labs.channel"), eq("filter"), eq(0), eq(10), eq(false), any()))
                    .thenReturn(descriptors);

            List<DocumentDescriptor> result = sut.readChannelDescriptors("filter", 0, 10);

            assertEquals(1, result.size());
        }
    }

    // ─── readChannel ───────────────────────────────────────────────────────────

    @Nested
    @DisplayName("readChannel")
    class ReadChannel {

        @Test
        @DisplayName("should delegate to channelStore via restVersionInfo")
        void delegatesToStore() throws Exception {
            var config = validConfig();
            when(channelStore.read(CHANNEL_ID, 1)).thenReturn(config);

            ChannelIntegrationConfiguration result = sut.readChannel(CHANNEL_ID, 1);

            assertNotNull(result);
            assertEquals("My Slack Hub", result.getName());
        }
    }

    // ─── createChannel ─────────────────────────────────────────────────────────

    @Nested
    @DisplayName("createChannel")
    class CreateChannel {

        @Test
        @DisplayName("should create channel and return 201")
        void createSuccess() throws Exception {
            var config = validConfig();
            when(channelStore.create(any())).thenReturn(dummyResourceId(CHANNEL_ID, 1));
            // No existing channels for uniqueness check
            lenient().when(documentDescriptorStore.readDescriptors(eq("ai.labs.channel"), eq(""), eq(0), eq(IDescriptorStore.NO_LIMIT), eq(false)))
                    .thenReturn(List.of());

            Response response = sut.createChannel(config);

            assertEquals(201, response.getStatus());
            verify(channelStore).create(any());
        }

        @Test
        @DisplayName("should reject invalid config on create")
        void rejectInvalid() {
            var config = new ChannelIntegrationConfiguration(); // missing required fields

            assertThrows(BadRequestException.class, () -> sut.createChannel(config));
        }
    }

    // ─── updateChannel ─────────────────────────────────────────────────────────

    @Nested
    @DisplayName("updateChannel")
    class UpdateChannel {

        @Test
        @DisplayName("should update channel and return OK")
        void updateSuccess() throws Exception {
            var config = validConfig();
            when(channelStore.update(eq(CHANNEL_ID), eq(1), any())).thenReturn(2);
            when(channelStore.getCurrentResourceId(CHANNEL_ID)).thenReturn(dummyResourceId(CHANNEL_ID, 2));
            when(documentDescriptorStore.readDescriptor(CHANNEL_ID, 2)).thenReturn(new DocumentDescriptor());
            lenient().when(documentDescriptorStore.readDescriptors(eq("ai.labs.channel"), eq(""), eq(0), eq(IDescriptorStore.NO_LIMIT), eq(false)))
                    .thenReturn(List.of());

            Response response = sut.updateChannel(CHANNEL_ID, 1, config);

            assertEquals(200, response.getStatus());
        }

        /**
         * On update the descriptor still lives at the previous version until
         * DocumentDescriptorFilter promotes it after the call. Reading only the new
         * version failed, was swallowed, and channel descriptors kept an empty name.
         */
        @Test
        @DisplayName("syncs name and description onto the descriptor still at version-1")
        void updateSyncsOntoPreviousVersionDescriptor() throws Exception {
            var config = validConfig();
            when(channelStore.update(eq(CHANNEL_ID), eq(1), any())).thenReturn(2);
            when(channelStore.getCurrentResourceId(CHANNEL_ID)).thenReturn(dummyResourceId(CHANNEL_ID, 2));
            when(documentDescriptorStore.readDescriptor(CHANNEL_ID, 2)).thenThrow(new IResourceStore.ResourceNotFoundException("not yet"));
            when(documentDescriptorStore.readDescriptor(CHANNEL_ID, 1)).thenReturn(new DocumentDescriptor());
            lenient().when(documentDescriptorStore.readDescriptors(eq("ai.labs.channel"), eq(""), eq(0), eq(IDescriptorStore.NO_LIMIT), eq(false)))
                    .thenReturn(List.of());

            sut.updateChannel(CHANNEL_ID, 1, config);

            verify(documentDescriptorStore).setDescriptor(eq(CHANNEL_ID), eq(1),
                    argThat(d -> "My Slack Hub".equals(d.getName()) && "slack integration".equals(d.getDescription())), any());
        }

        @Test
        @DisplayName("should reject invalid config on update")
        void rejectInvalidOnUpdate() {
            var config = new ChannelIntegrationConfiguration(); // missing name

            assertThrows(BadRequestException.class,
                    () -> sut.updateChannel(CHANNEL_ID, 1, config));
        }
    }

    // ─── deleteChannel ─────────────────────────────────────────────────────────

    @Nested
    @DisplayName("deleteChannel")
    class DeleteChannel {

        @Test
        @DisplayName("should soft-delete channel")
        void softDelete() throws Exception {
            when(channelStore.getCurrentResourceId(CHANNEL_ID)).thenReturn(dummyResourceId(CHANNEL_ID, 1));

            Response response = sut.deleteChannel(CHANNEL_ID, 1, false);

            assertEquals(200, response.getStatus());
            verify(channelStore).delete(CHANNEL_ID, 1);
        }

        @Test
        @DisplayName("should permanent-delete channel")
        void permanentDelete() throws Exception {
            when(channelStore.getCurrentResourceId(CHANNEL_ID)).thenReturn(dummyResourceId(CHANNEL_ID, 1));

            Response response = sut.deleteChannel(CHANNEL_ID, 1, true);

            assertEquals(200, response.getStatus());
            verify(channelStore).deleteAllPermanently(CHANNEL_ID);
        }
    }

    // ─── duplicateChannel ──────────────────────────────────────────────────────

    @Nested
    @DisplayName("duplicateChannel")
    class DuplicateChannel {

        @Test
        @DisplayName("should duplicate and clear channelId from platformConfig")
        void duplicateRemovesChannelId() throws Exception {
            var config = validConfig();
            config.setPlatformConfig(new HashMap<>(Map.of("channelId", "C12345", "botToken", "xoxb-xxx")));

            when(channelStore.read(CHANNEL_ID, 1)).thenReturn(config);
            when(channelStore.getCurrentResourceId(CHANNEL_ID)).thenReturn(dummyResourceId(CHANNEL_ID, 1));
            when(channelStore.create(any())).thenReturn(dummyResourceId("ddeeff00112233445566aabb", 1));
            lenient().when(documentDescriptorStore.readDescriptors(eq("ai.labs.channel"), eq(""), eq(0), eq(IDescriptorStore.NO_LIMIT), eq(false)))
                    .thenReturn(List.of());

            Response response = sut.duplicateChannel(CHANNEL_ID, 1);

            assertEquals(201, response.getStatus());
            verify(channelStore).create(any());
        }

        @Test
        @DisplayName("should work when platformConfig is null")
        void duplicateNullPlatformConfig() throws Exception {
            var config = validConfig();
            config.setPlatformConfig(null);

            when(channelStore.read(CHANNEL_ID, 1)).thenReturn(config);
            when(channelStore.getCurrentResourceId(CHANNEL_ID)).thenReturn(dummyResourceId(CHANNEL_ID, 1));
            when(channelStore.create(any())).thenReturn(dummyResourceId("ddeeff00112233445566aabb", 1));
            lenient().when(documentDescriptorStore.readDescriptors(eq("ai.labs.channel"), eq(""), eq(0), eq(IDescriptorStore.NO_LIMIT), eq(false)))
                    .thenReturn(List.of());

            assertDoesNotThrow(() -> sut.duplicateChannel(CHANNEL_ID, 1));
        }

        @Test
        @DisplayName("a name-uniqueness scan that cannot run refuses the save instead of skipping the check")
        void uniquenessScanFailureRefusesSave() throws Exception {
            when(documentDescriptorStore.readDescriptors(eq("ai.labs.channel"), eq(""), eq(0), eq(IDescriptorStore.NO_LIMIT), eq(false)))
                    .thenThrow(new RuntimeException("store down"));

            assertThrows(ServiceUnavailableException.class, () -> sut.validateUniqueName(validConfig(), null));
        }

        private void oneExistingIntegration() throws Exception {
            var entry = new DocumentDescriptor();
            entry.setResource(URI.create("eddi://ai.labs.channel/channelstore/channels/aabbccddeeff112233445509?version=1"));
            when(documentDescriptorStore.readDescriptors(eq("ai.labs.channel"), eq(""), eq(0), eq(IDescriptorStore.NO_LIMIT), eq(false)))
                    .thenReturn(List.of(entry));
        }

        @Test
        @DisplayName("a transient failure reading an existing integration refuses the save — it may hold the same name")
        void transientEntryReadFailureRefusesSave() throws Exception {
            oneExistingIntegration();
            when(channelStore.read("aabbccddeeff112233445509", 1))
                    .thenThrow(new IResourceStore.ResourceStoreException("connection reset"));

            assertThrows(ServiceUnavailableException.class, () -> sut.validateUniqueName(validConfig(), null));
        }

        @Test
        @DisplayName("an existing integration whose document no longer deserialises is skipped, not a blocker")
        void corruptEntryIsSkipped() throws Exception {
            oneExistingIntegration();
            when(channelStore.read("aabbccddeeff112233445509", 1)).thenThrow(new IResourceStore.ResourceStoreException(
                    "unreadable", new JsonParseException(null, "unexpected token")));

            assertDoesNotThrow(() -> sut.validateUniqueName(validConfig(), null));
        }

        @Test
        @DisplayName("a descriptor whose integration no longer exists is skipped")
        void missingEntryIsSkipped() throws Exception {
            oneExistingIntegration();
            when(channelStore.read("aabbccddeeff112233445509", 1))
                    .thenThrow(new IResourceStore.ResourceNotFoundException("gone"));

            assertDoesNotThrow(() -> sut.validateUniqueName(validConfig(), null));
        }

        @Test
        @DisplayName("picks the first free copy name, reading the existing names in one scan")
        void duplicatePicksFirstFreeCopyName() throws Exception {
            when(channelStore.read(CHANNEL_ID, 1)).thenReturn(validConfig());
            when(channelStore.getCurrentResourceId(CHANNEL_ID)).thenReturn(dummyResourceId(CHANNEL_ID, 1));
            when(channelStore.create(any())).thenReturn(dummyResourceId("ddeeff00112233445566aabb", 1));

            var copy1 = new DocumentDescriptor();
            copy1.setResource(URI.create("eddi://ai.labs.channel/channelstore/channels/aabbccddeeff112233445501?version=1"));
            var copy2 = new DocumentDescriptor();
            copy2.setResource(URI.create("eddi://ai.labs.channel/channelstore/channels/aabbccddeeff112233445502?version=1"));
            when(documentDescriptorStore.readDescriptors(eq("ai.labs.channel"), eq(""), eq(0), eq(IDescriptorStore.NO_LIMIT), eq(false)))
                    .thenReturn(List.of(copy1, copy2));
            var existing1 = validConfig();
            existing1.setName("my slack hub (COPY)");
            var existing2 = validConfig();
            existing2.setName("My Slack Hub (copy 2)");
            when(channelStore.read("aabbccddeeff112233445501", 1)).thenReturn(existing1);
            when(channelStore.read("aabbccddeeff112233445502", 1)).thenReturn(existing2);

            sut.duplicateChannel(CHANNEL_ID, 1);

            var created = ArgumentCaptor.forClass(ChannelIntegrationConfiguration.class);
            verify(channelStore).create(created.capture());
            assertEquals("My Slack Hub (copy 3)", created.getValue().getName());
            // One scan to derive the name, one for the authoritative uniqueness check —
            // not one scan per candidate.
            verify(documentDescriptorStore, atMost(2)).readDescriptors(eq("ai.labs.channel"), eq(""), eq(0),
                    eq(IDescriptorStore.NO_LIMIT), eq(false));
        }
    }

    // ─── getResourceURI / getCurrentResourceId ─────────────────────────────────

    @Nested
    @DisplayName("Utility methods")
    class UtilityMethods {

        @Test
        @DisplayName("getResourceURI should return the resource URI")
        void getResourceURI() {
            String uri = sut.getResourceURI();

            assertNotNull(uri);
            assertTrue(uri.contains("channel"));
        }

        @Test
        @DisplayName("getCurrentResourceId should delegate to channelStore")
        void getCurrentResourceId() throws Exception {
            when(channelStore.getCurrentResourceId(CHANNEL_ID)).thenReturn(dummyResourceId(CHANNEL_ID, 3));

            IResourceStore.IResourceId result = sut.getCurrentResourceId(CHANNEL_ID);

            assertEquals(CHANNEL_ID, result.getId());
            assertEquals(3, result.getVersion());
        }
    }

    // ─── ObserveConfig validation (edge cases beyond what validation test covers)
    // ──

    @Nested
    @DisplayName("ObserveConfig validation bounds")
    class ObserveConfigBounds {

        @Test
        @DisplayName("should reject negative cooldownSeconds")
        void negativeCooldown() {
            var config = validConfig();
            var target = new ChannelTarget();
            target.setName("support");
            target.setTargetId("agent-abc");
            target.setTriggers(List.of("support"));
            var oc = new ObserveConfig();
            oc.setCooldownSeconds(-1);
            target.setObserveConfig(oc);
            config.setTargets(List.of(target));

            assertThrows(BadRequestException.class,
                    () -> sut.validateConfiguration(config));
        }

        @Test
        @DisplayName("should reject negative maxDailyResponses")
        void negativeMaxDailyResponses() {
            var config = validConfig();
            var target = new ChannelTarget();
            target.setName("support");
            target.setTargetId("agent-abc");
            target.setTriggers(List.of("support"));
            var oc = new ObserveConfig();
            oc.setMaxDailyResponses(-5);
            target.setObserveConfig(oc);
            config.setTargets(List.of(target));

            assertThrows(BadRequestException.class,
                    () -> sut.validateConfiguration(config));
        }

        @Test
        @DisplayName("should reject negative maxCostPerDay")
        void negativeMaxCostPerDay() {
            var config = validConfig();
            var target = new ChannelTarget();
            target.setName("support");
            target.setTargetId("agent-abc");
            target.setTriggers(List.of("support"));
            var oc = new ObserveConfig();
            oc.setMaxCostPerDay(-1.0);
            target.setObserveConfig(oc);
            config.setTargets(List.of(target));

            assertThrows(BadRequestException.class,
                    () -> sut.validateConfiguration(config));
        }
    }

    // ─── Channel ID uniqueness ─────────────────────────────────────────────────

    @Nested
    @DisplayName("Channel ID uniqueness validation")
    class ChannelIdUniqueness {

        @Test
        @DisplayName("should reject duplicate channelId across configs")
        void duplicateChannelId() throws Exception {
            var config = validConfig();
            config.setPlatformConfig(new HashMap<>(Map.of("channelId", "C12345")));

            // Existing config with the same channelId
            var descriptor = new DocumentDescriptor();
            descriptor.setResource(URI.create("eddi://ai.labs.channel/channelstore/channels/aabbccddeeff112233445566?version=1"));
            when(documentDescriptorStore.readDescriptors(eq("ai.labs.channel"), eq(""), eq(0), eq(IDescriptorStore.NO_LIMIT), eq(false)))
                    .thenReturn(List.of(descriptor));

            var existing = validConfig();
            existing.setPlatformConfig(Map.of("channelId", "C12345"));
            existing.setName("Other Config");
            when(channelStore.read("aabbccddeeff112233445566", 1)).thenReturn(existing);

            assertThrows(BadRequestException.class,
                    () -> sut.createChannel(config));
        }

        @Test
        @DisplayName("should allow channelId when config is the same document being updated")
        void sameDocumentOnUpdate() throws Exception {
            var config = validConfig();
            config.setPlatformConfig(new HashMap<>(Map.of("channelId", "C12345")));

            var descriptor = new DocumentDescriptor();
            descriptor.setResource(URI.create("eddi://ai.labs.channel/channelstore/channels/" + CHANNEL_ID + "?version=1"));
            when(documentDescriptorStore.readDescriptors(eq("ai.labs.channel"), eq(""), eq(0), eq(IDescriptorStore.NO_LIMIT), eq(false)))
                    .thenReturn(List.of(descriptor));

            var existing = validConfig();
            existing.setPlatformConfig(Map.of("channelId", "C12345"));
            when(channelStore.read(CHANNEL_ID, 1)).thenReturn(existing);
            when(channelStore.update(eq(CHANNEL_ID), eq(1), any())).thenReturn(2);
            when(channelStore.getCurrentResourceId(CHANNEL_ID)).thenReturn(dummyResourceId(CHANNEL_ID, 2));
            when(documentDescriptorStore.readDescriptor(CHANNEL_ID, 2)).thenReturn(new DocumentDescriptor());

            // Should not throw — updating the same config
            assertDoesNotThrow(() -> sut.updateChannel(CHANNEL_ID, 1, config));
        }

        @Test
        @DisplayName("should skip uniqueness check when no channelId in platformConfig")
        void noChannelId() throws Exception {
            var config = validConfig();
            config.setPlatformConfig(new HashMap<>()); // no channelId

            when(channelStore.create(any())).thenReturn(dummyResourceId("ccddee00112233445566aabb", 1));

            assertDoesNotThrow(() -> sut.createChannel(config));
        }

        @Test
        @DisplayName("should skip uniqueness check when platformConfig is null")
        void nullPlatformConfig() throws Exception {
            var config = validConfig();
            config.setPlatformConfig(null);

            when(channelStore.create(any())).thenReturn(dummyResourceId("ccddee00112233445566aabb", 1));

            assertDoesNotThrow(() -> sut.createChannel(config));
        }

        private static final String STORED_ID = "aabbccddeeff112233445577";

        private ChannelIntegrationConfiguration bindingC12345() {
            var config = validConfig();
            config.setPlatformConfig(new HashMap<>(Map.of("channelId", "C12345")));
            return config;
        }

        /** One stored integration, named differently, that already binds C12345. */
        private ChannelIntegrationConfiguration storedBindingC12345() throws Exception {
            var descriptor = new DocumentDescriptor();
            descriptor.setResource(URI.create("eddi://ai.labs.channel/channelstore/channels/" + STORED_ID + "?version=1"));
            when(documentDescriptorStore.readDescriptors(eq("ai.labs.channel"), eq(""), eq(0), eq(IDescriptorStore.NO_LIMIT), eq(false)))
                    .thenReturn(List.of(descriptor));
            var stored = validConfig();
            stored.setName("Other Config");
            stored.setPlatformConfig(Map.of("channelId", "C12345"));
            return stored;
        }

        @Test
        @DisplayName("a channelId scan that cannot run refuses the save instead of allowing it")
        void scanFailureRefusesSave() throws Exception {
            // The hiccup hits the channelId scan only; the name scan right after it reads
            // fine.
            when(documentDescriptorStore.readDescriptors(eq("ai.labs.channel"), eq(""), eq(0), eq(IDescriptorStore.NO_LIMIT), eq(false)))
                    .thenThrow(new IResourceStore.ResourceStoreException("store down"))
                    .thenReturn(List.of());
            lenient().when(channelStore.create(any())).thenReturn(dummyResourceId("ccddee00112233445566aabb", 1));

            assertThrows(ServiceUnavailableException.class, () -> sut.createChannel(bindingC12345()));
            verify(channelStore, never()).create(any());
        }

        @Test
        @DisplayName("a transient failure reading the integration that holds the channelId refuses the save")
        void transientEntryReadFailureRefusesSave() throws Exception {
            var stored = storedBindingC12345();
            // Unreadable during the channelId scan, readable again for the name scan: the
            // save would otherwise store a second integration bound to C12345.
            when(channelStore.read(STORED_ID, 1))
                    .thenThrow(new IResourceStore.ResourceStoreException("connection reset"))
                    .thenReturn(stored);
            lenient().when(channelStore.create(any())).thenReturn(dummyResourceId("ccddee00112233445566aabb", 1));

            assertThrows(ServiceUnavailableException.class, () -> sut.createChannel(bindingC12345()));
            verify(channelStore, never()).create(any());
        }

        @Test
        @DisplayName("a stored integration whose document no longer deserialises is skipped, not a blocker")
        void corruptEntryIsSkipped() throws Exception {
            storedBindingC12345();
            when(channelStore.read(STORED_ID, 1)).thenThrow(new IResourceStore.ResourceStoreException(
                    "unreadable", new JsonParseException(null, "unexpected token")));
            when(channelStore.create(any())).thenReturn(dummyResourceId("ccddee00112233445566aabb", 1));

            assertDoesNotThrow(() -> sut.createChannel(bindingC12345()));
            verify(channelStore).create(any());
        }

        @Test
        @DisplayName("a descriptor whose integration no longer exists is skipped")
        void missingEntryIsSkipped() throws Exception {
            storedBindingC12345();
            when(channelStore.read(STORED_ID, 1)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
            when(channelStore.create(any())).thenReturn(dummyResourceId("ccddee00112233445566aabb", 1));

            assertDoesNotThrow(() -> sut.createChannel(bindingC12345()));
            verify(channelStore).create(any());
        }
    }

    // ─── sanitizeForLog ────────────────────────────────────────────────────────

    @Nested
    @DisplayName("sanitizeForLog edge cases")
    class SanitizeForLog {

        /**
         * The uniqueness checks enumerate descriptors, so a new integration is
         * invisible to them until its descriptor exists. Written after the lock was
         * released, a second save could slip in between and store the same channelId or
         * name.
         */
        @Test
        @DisplayName("a new integration's descriptor is written while the uniqueness lock is still held")
        void descriptorWrittenInsideUniquenessLock() throws Exception {
            var config = validConfig();
            when(channelStore.create(any())).thenReturn(dummyResourceId(CHANNEL_ID, 1));
            lenient().when(documentDescriptorStore.readDescriptors(eq("ai.labs.channel"), eq(""), eq(0), eq(IDescriptorStore.NO_LIMIT), eq(false)))
                    .thenReturn(List.of());
            Field lockField = RestChannelIntegrationStore.class.getDeclaredField("uniquenessLock");
            lockField.setAccessible(true);
            Object lock = lockField.get(sut);
            boolean[] heldWhileWriting = {false};
            doAnswer(invocation -> {
                heldWhileWriting[0] = Thread.holdsLock(lock);
                return null;
            }).when(documentDescriptorStore).createDescriptor(eq(CHANNEL_ID), eq(1), any(), any());

            sut.createChannel(config);

            verify(documentDescriptorStore).createDescriptor(eq(CHANNEL_ID), eq(1), any(), any());
            assertTrue(heldWhileWriting[0], "the descriptor must exist before the next save can run its uniqueness checks");
        }

        @Test
        @DisplayName("a new integration whose descriptor cannot be written is removed and the save fails")
        void descriptorWriteFailureFailsTheCreate() throws Exception {
            var config = validConfig();
            when(channelStore.create(any())).thenReturn(dummyResourceId(CHANNEL_ID, 1));
            lenient().when(documentDescriptorStore.readDescriptors(eq("ai.labs.channel"), eq(""), eq(0), eq(IDescriptorStore.NO_LIMIT), eq(false)))
                    .thenReturn(List.of());
            doThrow(new IResourceStore.ResourceStoreException("descriptor store down"))
                    .when(documentDescriptorStore).createDescriptor(eq(CHANNEL_ID), eq(1), any(), any());
            doThrow(new IResourceStore.ResourceStoreException("descriptor store down"))
                    .when(documentDescriptorStore).setDescriptor(eq(CHANNEL_ID), eq(1), any(), any());

            assertThrows(InternalServerErrorException.class, () -> sut.createChannel(config));
            verify(channelStore).deleteAllPermanently(CHANNEL_ID);
        }
    }

    // ==================== O2: plaintext secrets warn, never reject
    // ====================

    /**
     * A plaintext {@code botToken} produces a WARN pointing at the vault — it must
     * never become a rejection. Every existing integration stores its credentials
     * this way; a well-meaning "hardening" that turns the warning into a 400 would
     * brick them all on their next update, which is why the non-throwing half of
     * this behaviour is pinned and not just the log line.
     */
    @Nested
    @DisplayName("plaintext platformConfig secrets")
    class PlaintextSecretWarning {

        @Test
        @DisplayName("a plaintext botToken passes validation — warn, don't reject")
        void plaintextTokenIsNotRejected() {
            var config = validConfig();
            config.setPlatformConfig(Map.of("botToken", "xoxb-plaintext-not-a-vault-ref"));

            assertDoesNotThrow(() -> sut.validateConfiguration(config));
        }

        @Test
        @DisplayName("a vault reference passes validation too")
        void vaultReferencePasses() {
            var config = validConfig();
            config.setPlatformConfig(Map.of("botToken", "${vault:slack-bot-token}"));

            assertDoesNotThrow(() -> sut.validateConfiguration(config));
        }
    }
}
