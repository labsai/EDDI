/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The same sequences through both real stores. */
@DisplayName("Knowledge base approvals: MongoDB and PostgreSQL agree")
class KnowledgeBaseApprovalStoreParityTest extends MongoTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final Instant AT = Instant.parse("2026-12-26T10:00:00.123456789Z");

    static Stream<Arguments> stores() {
        Supplier<IKnowledgeBaseApprovalStore> mongo = () -> new MongoKnowledgeBaseApprovalStore(getDatabase());
        Supplier<IKnowledgeBaseApprovalStore> postgres = () -> new PostgresKnowledgeBaseApprovalStore(PostgresTestBase.createDataSourceInstance());
        return Stream.of(Arguments.of("mongo", mongo), Arguments.of("postgres", postgres));
    }

    private static String fresh(String prefix) {
        return prefix + "-" + SEQ.incrementAndGet();
    }

    private static KnowledgeBaseApproval approval(String kb, String owner, String agent, int version, String digest) {
        return new KnowledgeBaseApproval(kb, owner, agent, version, digest, "PROMPT=a", AT.plusSeconds(version));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    void anApprovalCountsForItsOwnKnowledgeBaseOwnerAgentAndDigest(String name, Supplier<IKnowledgeBaseApprovalStore> factory) {
        IKnowledgeBaseApprovalStore store = factory.get();
        String kb = fresh("kb");
        String owner = fresh("owner");
        store.approve(approval(kb, owner, "agent", 1, "d1"));

        assertTrue(store.isApproved(kb, owner, "agent", "d1"));
        assertFalse(store.isApproved(kb, owner, "agent", "d2"));
        assertFalse(store.isApproved(kb, owner, "agent", null));
        assertFalse(store.isApproved(kb, owner, "other", "d1"));
        assertFalse(store.isApproved(kb, "somebody", "agent", "d1"));
        assertFalse(store.isApproved("other", owner, "agent", "d1"));
        assertEquals(List.of(new KnowledgeBaseApproval(kb, owner, "agent", 1, "d1", "PROMPT=a", Instant.parse("2026-12-26T10:00:01.123Z"))),
                store.findByAgent(kb, owner, "agent", 10));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    void anAgentHasAnApprovalWhoeverGaveIt(String name, Supplier<IKnowledgeBaseApprovalStore> factory) {
        IKnowledgeBaseApprovalStore store = factory.get();
        String agent = fresh("agent");
        String kb = fresh("kb");
        assertFalse(store.hasApproval(agent));
        store.approve(approval(kb, fresh("owner"), agent, 3, "d"));

        assertTrue(store.hasApproval(agent));
        assertFalse(store.hasApproval(agent + "0"));
        store.deleteByKnowledgeBase(kb);
        assertFalse(store.hasApproval(agent));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    void approvingAVersionAgainReplacesItsApproval(String name, Supplier<IKnowledgeBaseApprovalStore> factory) {
        IKnowledgeBaseApprovalStore store = factory.get();
        String kb = fresh("kb");
        store.approve(approval(kb, "o", "agent", 1, "before"));
        store.approve(approval(kb, "o", "agent", 1, "after"));

        assertFalse(store.isApproved(kb, "o", "agent", "before"));
        assertTrue(store.isApproved(kb, "o", "agent", "after"));
        assertEquals(1, store.findByKnowledgeBase(kb, "o", 10).size());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    void idsThatLookAlikeAreNotTheSame(String name, Supplier<IKnowledgeBaseApprovalStore> factory) {
        IKnowledgeBaseApprovalStore store = factory.get();
        String kb = fresh("kb");
        store.approve(approval(kb, "o|a", "gent", 1, "d"));
        for (String[] other : new String[][]{{"o", "a|gent"}, {"O|a", "gent"}, {"o|a", "Gent"}, {"o|a ", "gent"}, {"o|a", "gent "}}) {
            assertFalse(store.isApproved(kb, other[0], other[1], "d"), String.join(",", other));
        }
        assertFalse(store.isApproved(kb, "o|a", "gent", "D"));
        assertTrue(store.isApproved(kb, "o|a", "gent", "d"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    void aStoredApprovalTellsWhichOfTwoValuesChanged(String name, Supplier<IKnowledgeBaseApprovalStore> factory) {
        IKnowledgeBaseApprovalStore store = factory.get();
        String kb = fresh("kb");
        ChainFixture chain = new ChainFixture();
        chain.put(ChainFixture.LLM, 1, ChainFixture.llmWith("systemMessage", "{vars['other/tone']} ${vars:other/tone}"));
        chain.variables.put("other/tone", "one");
        AgentChainDigest digest = chain.read(1).digest();
        store.approve(new KnowledgeBaseApproval(kb, "o", "agent", 1, digest.total(), digest.encodedParts(), AT));

        chain.variables.put("other/tone", "two");
        AgentChainDigest changed = chain.read(1).digest();
        assertFalse(store.isApproved(kb, "o", "agent", changed.total()));
        KnowledgeBaseApproval stored = store.findByAgent(kb, "o", "agent", 1).getFirst();
        assertEquals(List.of("vars['other/tone']"), changed.changedValuesSince(stored));
        assertEquals(List.of(ChainPart.SNIPPETS_AND_VARIABLES), changed.changesSince(stored));
        assertEquals(digest.content(), AgentChainDigest.contentOf(stored));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    void listingsAreNewestFirstAndBounded(String name, Supplier<IKnowledgeBaseApprovalStore> factory) {
        IKnowledgeBaseApprovalStore store = factory.get();
        String kb = fresh("kb");
        String other = fresh("kb");
        String owner = fresh("owner");
        for (int version = 1; version <= 3; version++) {
            store.approve(approval(kb, owner, "agent", version, "d" + version));
        }
        store.approve(approval(other, owner, "agent", 9, "d9"));

        assertEquals(List.of(3, 2), store.findByKnowledgeBase(kb, owner, 2).stream().map(KnowledgeBaseApproval::agentVersion).toList());
        assertEquals(List.of(9, 3, 2, 1), store.findByOwner(owner, 10).stream().map(KnowledgeBaseApproval::agentVersion).toList());
        assertEquals(List.of(), store.findByAgent(kb, owner, "other", 10));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    void revokingAVersionTakesEveryApprovalWithItsDigest(String name, Supplier<IKnowledgeBaseApprovalStore> factory) {
        IKnowledgeBaseApprovalStore store = factory.get();
        String kb = fresh("kb");
        store.approve(approval(kb, "o", "agent", 1, "same"));
        store.approve(approval(kb, "o", "agent", 2, "same"));
        store.approve(approval(kb, "o", "agent", 3, "different"));
        store.approve(approval(kb, "o", "other", 1, "same"));

        // Version 4 was never approved itself; its content is version 1's and 2's.
        assertEquals(2, store.revoke(kb, "o", "agent", 4, "same"));

        assertFalse(store.isApproved(kb, "o", "agent", "same"));
        assertTrue(store.isApproved(kb, "o", "agent", "different"));
        assertTrue(store.isApproved(kb, "o", "other", "same"));
        assertEquals(1, store.revoke(kb, "o", "agent", 3, null));
        assertEquals(0, store.revoke(kb, "o", "agent", 3, null));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    void approvalsGoWithTheAgentTheKnowledgeBaseAndTheOwner(String name, Supplier<IKnowledgeBaseApprovalStore> factory) {
        IKnowledgeBaseApprovalStore store = factory.get();
        String kb = fresh("kb");
        String second = fresh("kb");
        String owner = fresh("owner");
        store.approve(approval(kb, owner, "a", 1, "d"));
        store.approve(approval(kb, owner, "a", 2, "e"));
        store.approve(approval(kb, owner, "b", 1, "d"));
        store.approve(approval(second, owner, "a", 1, "d"));
        store.approve(approval(second, "somebody", "a", 1, "d"));

        assertEquals(2, store.revokeAgent(kb, owner, "a"));
        assertEquals(1, store.deleteByKnowledgeBase(kb));
        assertEquals(1, store.deleteByOwner(owner));
        assertEquals(List.of(), store.findByOwner(owner, 10));
        assertTrue(store.isApproved(second, "somebody", "a", "d"));
    }
}
