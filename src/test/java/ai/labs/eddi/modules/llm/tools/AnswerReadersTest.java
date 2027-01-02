/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools;

import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.ConversationListing;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment.CallingDiscussion;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryTurn.GroupFacts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

@DisplayName("who reads an answer where it goes back to")
class AnswerReadersTest {

    private static final String CALLING = "gc-calling";
    private static final String SOURCE = "conv-1";
    private static final String FILE = "6560a1b2c3d4e5f6a7b8c9d0";
    private static final GroupFacts WITH_BEN = new GroupFacts("alice", null, List.of("alice", "ben"), false);

    private final TeamLibraryEnvironment environment = mock(TeamLibraryEnvironment.class);
    private InMemoryAttachmentStore store;

    @BeforeEach
    void setUp() throws Exception {
        store = new InMemoryAttachmentStore().put(FILE, "salary.pdf", "application/pdf", 1_000, SOURCE);
        owned(OwnerScope.USER);
        store.grantAccess(FILE, CALLING);
    }

    private void owned(OwnerScope scope) {
        store.owner(FILE, new OwnerRef(scope, "space-1", "alice"));
    }

    private String refusal(IAttachmentStore from, GroupFacts facts, Set<AttachmentSelector> held, AttachmentSelector asked) {
        when(environment.callingDiscussion(CALLING)).thenReturn(Optional.of(new CallingDiscussion(facts, held)));
        return AnswerReaders.of(environment, CALLING).refusal(from,
                new ConversationListing.Entry("salary.pdf", asked, "application/pdf", 1_000, false, FILE), SOURCE);
    }

    private static AttachmentSelector part(String pages, String unit) {
        return pages == null && unit == null ? AttachmentSelector.wholeFile(FILE) : new AttachmentSelector(FILE, pages, unit, null);
    }

    @ParameterizedTest(name = "holds {0} {1}, asked {2} {3}: {4}")
    @CsvSource({",,,,true", ",,4-4,,true", ",,,u3,true", "4-4,,,,false", "4-4,,4-4,,true", "4-9,u3,4-9,,true", "4-9,u3,5-6,,true", "4-9,,4-10,,false",
            "4-9,,3-9,,false", "4-9,u3,,u3,false", "x,,4-4,,false"})
    void aFileIsHeldOnlyAsFarAsItsPagesGo(String heldPages, String heldUnit, String pages, String unit, boolean held) {
        String refusal = refusal(store, WITH_BEN, Set.of(part(heldPages, heldUnit)), part(pages, unit));
        assertEquals(held, refusal == null, refusal);
    }

    @ParameterizedTest(name = "holds {0} and {1}, asked {2}: {3}")
    @CsvSource({"1-4,5-9,1-9,true", "5-9,1-4,3-6,true", "1-6,4-9,1-9,true", "1-9,2-3,1-9,true", "1-4,6-9,1-9,false", "1-4,6-9,4-6,false",
            "1-4,5-9,1-10,false", "2-4,5-9,1-9,false", "x,1-9,2-3,true"})
    void severalPartsAddUp(String one, String other, String pages, boolean held) {
        String refusal = refusal(store, WITH_BEN, Set.of(part(one, null), part(other, "u2")), part(pages, null));
        assertEquals(held, refusal == null, refusal);
    }

    @Test
    void partsOfAnotherFile_orWithoutTheFilesGrant_doNotAddUp() {
        assertTrue(refusal(store, WITH_BEN, Set.of(part("1-4", null), new AttachmentSelector("other", "5-9", null, null)),
                part("1-9", null)) != null);
        var revoked = new InMemoryAttachmentStore().put(FILE, "salary.pdf", "application/pdf", 1_000, SOURCE)
                .owner(FILE, new OwnerRef(OwnerScope.USER, "space-1", "alice"));
        assertTrue(refusal(revoked, WITH_BEN, Set.of(part("1-4", null), part("5-9", null)), part("1-9", null)) != null,
                "the grant is the file's, so both parts go with it");
    }

    @Test
    void anotherFileOfTheDiscussion_orOneWithoutAGrant_isNotHeld() {
        assertTrue(refusal(store, WITH_BEN, Set.of(new AttachmentSelector("other", "1-9", null, null)), part("4-4", null)) != null);
        assertTrue(refusal(store, WITH_BEN, Set.of(AttachmentSelector.wholeFile("other")), part(null, null)) != null);
        var revoked = new InMemoryAttachmentStore().put(FILE, "salary.pdf", "application/pdf", 1_000, SOURCE)
                .owner(FILE, new OwnerRef(OwnerScope.USER, "space-1", "alice"));
        assertTrue(refusal(revoked, WITH_BEN, Set.of(part(null, null)), part(null, null)) != null);
    }

    @Test
    void theTextSaysWhereThePeopleAre_andNamesNobody() throws Exception {
        String outsider = refusal(store, WITH_BEN, Set.of(), part(null, null));
        assertEquals("the answer goes back to the calling discussion, which includes or may ask a person who is not this file's owner", outsider);
        assertFalse(outsider.contains("ben"));
        assertEquals("the answer goes back to the calling discussion, and the people there cannot be determined just now",
                refusal(store, GroupFacts.unreadable(), Set.of(), part(null, null)));
        owned(OwnerScope.TEAM);
        assertTrue(refusal(store, WITH_BEN, Set.of(), part(null, null)).startsWith("this is a team file, and the answer goes back to the calling"));

        var down = spy(store);
        doThrow(new AttachmentStoreException("down")).when(down).ownerOf(any(), any());
        assertTrue(refusal(down, WITH_BEN, Set.of(), part(null, null)).startsWith("the owner of this file cannot be determined, and the answer"),
                "an owner nobody can tell is not taken for the conversation");
    }

    @Test
    void theStarterAlone_orAFileTheConversationOwns_isNotRefused() {
        assertNull(refusal(store, new GroupFacts("alice", null, List.of("alice"), false), Set.of(), part(null, null)));
        owned(OwnerScope.CONVERSATION);
        assertNull(refusal(store, GroupFacts.unreadable(), Set.of(), part(null, null)));
    }

    @Test
    void withoutADiscussionThereIsNobody_withoutAnEnvironmentNobodyKnows() {
        assertNull(AnswerReaders.of(environment, null));
        assertNull(AnswerReaders.of(environment, " "));
        var entry = new ConversationListing.Entry("salary.pdf", part(null, null), "application/pdf", 1_000, false, FILE);
        assertTrue(AnswerReaders.of(null, CALLING).refusal(store, entry, SOURCE).contains("cannot be determined"));
    }
}
