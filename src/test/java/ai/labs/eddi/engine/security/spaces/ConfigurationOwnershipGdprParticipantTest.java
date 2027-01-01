/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security.spaces;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ConfigurationOwnershipGdprParticipantTest {

    private final IDocumentDescriptorStore store = mock(IDocumentDescriptorStore.class);
    private final GdprPseudonymizer pseudonymizer = mock(GdprPseudonymizer.class);
    private final ConfigurationOwnershipGdprParticipant participant = new ConfigurationOwnershipGdprParticipant(store, pseudonymizer);

    @Test
    @SuppressWarnings("unchecked")
    void erasureLooksTheOwnerSpaceAndGrantsUpWithTheChangeLogsPseudonym() throws Exception {
        when(pseudonymizer.pseudonymFor("alice")).thenReturn("gdpr-erased:k1:aa");
        when(store.rewriteMatching(any(), any())).thenReturn(3L);

        assertEquals(3L, participant.erase("alice"));

        ArgumentCaptor<Map<String, List<String>>> fields = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<UnaryOperator<DocumentDescriptor>> rewrite = ArgumentCaptor.forClass(UnaryOperator.class);
        verify(store).rewriteMatching(fields.capture(), rewrite.capture());
        assertEquals(Map.of("ownerId", List.of("alice"), "spaceId", List.of("user:alice"), "grants.subject", List.of("user:alice"),
                "grants.grantedBy", List.of("alice")), fields.getValue());

        var owned = new DocumentDescriptor();
        owned.setOwnerId("alice");
        owned.setSpaceId("user:alice");
        DocumentDescriptor rewritten = rewrite.getValue().apply(owned);
        assertSame(owned, rewritten);
        assertEquals("gdpr-erased:k1:aa", rewritten.getOwnerId());
        assertEquals(Subjects.user("gdpr-erased:k1:aa"), rewritten.getSpaceId());
        assertEquals(DescriptorAccess.buildIndex(rewritten), rewritten.getAccessIndex());
    }

    @Test
    void aDescriptorThatDoesNotNameThePersonIsLeftAlone() {
        var other = new DocumentDescriptor();
        other.setOwnerId("alice2");
        other.setSpaceId("user:alice2");
        assertNull(ConfigurationOwnershipGdprParticipant.pseudonymize(other, "alice", "p"));
    }

    @Test
    void systemAndAnonymousNameNoPerson() throws Exception {
        assertEquals(0, participant.erase("system"));
        assertEquals(0, participant.erase("anonymous"));
        assertEquals(0, participant.erase(" "));
        verifyNoInteractions(store);
    }
}
