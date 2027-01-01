/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.AttachmentConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionStyle;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.mongo.AgentGroupStore;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import ai.labs.eddi.engine.documents.DocumentBounds;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("attachmentConfig — save-time validation and run-time cap (WP 3.4)")
class AttachmentConfigValidatorTest {

    private static final DocumentBounds BOUND_20 = DocumentBounds.of(Map.of(DocumentBounds.MAX_SHARED_PER_DISCUSSION_PATH, 20));

    @Test
    @DisplayName("the design's sample block, an empty block and null are valid")
    void validBlocks() {
        assertTrue(AttachmentConfigValidator.problems(new AttachmentConfig(false, 20), BOUND_20).isEmpty());
        assertTrue(AttachmentConfigValidator.problems(new AttachmentConfig(true, null), BOUND_20).isEmpty());
        assertTrue(AttachmentConfigValidator.problems(null, BOUND_20).isEmpty());
    }

    @Test
    @DisplayName("a cap below 1 is refused, naming the field")
    void belowOne() {
        assertEquals(List.of("attachmentConfig.maxSharedPerDiscussion must be at least 1"),
                AttachmentConfigValidator.problems(new AttachmentConfig(true, 0), BOUND_20));
    }

    @Test
    @DisplayName("a cap above the operator bound is refused, naming the bound and its property")
    void aboveBound() {
        var problems = AttachmentConfigValidator.problems(new AttachmentConfig(true, 21), BOUND_20);
        assertEquals(1, problems.size());
        assertTrue(problems.getFirst().contains("above the operator bound 20 (eddi.documents.sharing.max-shared-per-discussion)"),
                problems.getFirst());
    }

    @Test
    @DisplayName("the store refuses on create and update")
    void storeRefuses() {
        var group = new AgentGroupConfiguration();
        group.setName("Readers");
        group.setStyle(DiscussionStyle.TASK_FORCE);
        group.setModeratorAgentId("mod");
        group.setMembers(List.of(new GroupMember("mod", "Moderator", 0, null), new GroupMember("a", "A", 1, null)));
        group.setAttachmentConfig(new AttachmentConfig(true, 0));
        var e = assertThrows(IllegalArgumentException.class, () -> store().create(group));
        assertTrue(e.getMessage().contains("attachmentConfig.maxSharedPerDiscussion must be at least 1"), e.getMessage());
        var u = assertThrows(IllegalArgumentException.class, () -> store().update("6740a1b2c3d4e5f6a7b8c9d0", 1, group));
        assertTrue(u.getMessage().contains("attachmentConfig.maxSharedPerDiscussion"), u.getMessage());
        group.setAttachmentConfig(new AttachmentConfig(false, 20));
        assertDoesNotThrow(() -> AttachmentConfigValidator.validate(group));
    }

    @Test
    @DisplayName("run time: default 20, clamped to a lowered bound, never above it; below 1 shares nothing")
    void effective() {
        var bound5 = DocumentBounds.of(Map.of(DocumentBounds.MAX_SHARED_PER_DISCUSSION_PATH, 5));
        assertEquals(20, AttachmentConfigValidator.effectiveMaxShared(new AttachmentConfig(true, null), BOUND_20, "g"));
        assertEquals(7, AttachmentConfigValidator.effectiveMaxShared(new AttachmentConfig(true, 7), BOUND_20, "g"));
        assertEquals(5, AttachmentConfigValidator.effectiveMaxShared(new AttachmentConfig(true, 7), bound5, "g"));
        assertEquals(5, AttachmentConfigValidator.effectiveMaxShared(new AttachmentConfig(true, null), bound5, "g"));
        assertEquals(0, AttachmentConfigValidator.effectiveMaxShared(new AttachmentConfig(true, -3), BOUND_20, "g"));
    }

    @Test
    @DisplayName("JSON: a group without the block serializes without it; allowMemberSharing other than true is off")
    void json() throws Exception {
        var mapper = new ObjectMapper();
        assertFalse(mapper.writeValueAsString(new AgentGroupConfiguration()).contains("attachmentConfig"));
        var read = mapper.readValue("{\"attachmentConfig\":{\"allowMemberSharing\":true}}", AgentGroupConfiguration.class);
        assertTrue(read.getAttachmentConfig().sharingAllowed());
        assertEquals("{\"allowMemberSharing\":true}", mapper.writeValueAsString(read.getAttachmentConfig()));
        assertFalse(new AttachmentConfig(null, 3).sharingAllowed());
        assertFalse(new AttachmentConfig(false, 3).sharingAllowed());
    }

    @SuppressWarnings("unchecked")
    private static AgentGroupStore store() {
        IResourceStorageFactory storageFactory = mock(IResourceStorageFactory.class);
        when(storageFactory.create(eq("groups"), any(), eq(AgentGroupConfiguration.class))).thenReturn(mock(IResourceStorage.class));
        return new AgentGroupStore(storageFactory, mock(IDocumentBuilder.class));
    }
}
