/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.gdpr;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.MemberType;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.HumanTaskNotes;
import ai.labs.eddi.configs.groups.model.HumanTieBreakNotes;
import ai.labs.eddi.configs.groups.model.HumanTurnSkipReasons;
import ai.labs.eddi.configs.groups.model.GroupConversation.PendingHumanInput;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntry;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntryType;
import ai.labs.eddi.configs.groups.model.GroupConversation.TurnOutcome;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static ai.labs.eddi.engine.gdpr.ThirdPartyIdentifiers.OTHER_PERSON;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/** Masking of other people's identifiers in a data subject's export. */
class ThirdPartyIdentifiersTest {

    /** A discussion created by this version: it carries a human-member record. */
    private static GroupConversation recorded() {
        GroupConversation discussion = new GroupConversation();
        discussion.startHumanMemberRecord();
        return discussion;
    }

    @Test
    @DisplayName("legacy: without a human-member record, agent evidence unmasks nothing")
    void legacyDiscussionTrustsNoAgentEvidence() {
        GroupConversation legacy = new GroupConversation();
        List<TranscriptEntry> transcript = new ArrayList<>();
        // a human turn written as an OPINION, which leaves no evidence of its own
        transcript.add(entry("x", "Xena", TranscriptEntryType.OPINION, "agent-1"));
        transcript.add(entry("agent-1", "Analyst", TranscriptEntryType.CRITIQUE, "x"));
        transcript.add(entry("owner", "Owner", TranscriptEntryType.HUMAN_INPUT, "x"));
        transcript.add(entry(null, "System", TranscriptEntryType.ERROR, null));
        legacy.setTranscript(transcript);
        // a later continuation started a member conversation for x as an agent
        legacy.getMemberConversationIds().put("x", "conv-x");
        legacy.getMemberConversationIds().put("agent-1", "conv-a");
        // recording into a legacy discussion does not turn it into a recorded one
        legacy.recordHumanMember("someone");
        assertNull(legacy.getHumanMemberIds());

        List<TranscriptEntry> masked = ThirdPartyIdentifiers.transcriptFor(legacy, "owner");

        assertEquals(OTHER_PERSON, masked.get(0).speakerAgentId());
        assertEquals(OTHER_PERSON, masked.get(0).speakerDisplayName());
        assertEquals(OTHER_PERSON, masked.get(1).targetAgentId());
        assertEquals(OTHER_PERSON, masked.get(1).speakerAgentId(), "agents read [other person] in a legacy discussion");
        assertEquals("owner", masked.get(2).speakerAgentId(), "the subject's own entries are kept");
        assertEquals(OTHER_PERSON, masked.get(2).targetAgentId());
        assertSame(legacy.getTranscript().get(3), masked.get(3));
    }

    @Test
    @DisplayName("a timed-out human turn's generated reason loses the name with the speaker, keeps the window")
    void timedOutReasonIsMaskedWithTheSpeaker() {
        for (GroupConversation discussion : List.of(recorded(), new GroupConversation())) {
            String reason = HumanTurnSkipReasons.timedOut("Xena Example", "PT4H");
            discussion.setTranscript(List.of(new TranscriptEntry("x", "Xena Example", null, 0, "p", TranscriptEntryType.SKIPPED,
                    Instant.EPOCH, reason, null),
                    new TranscriptEntry("owner", "Owner", null, 0, "p", TranscriptEntryType.SKIPPED, Instant.EPOCH,
                            HumanTurnSkipReasons.timedOut("Owner", null), null)));

            List<TranscriptEntry> masked = ThirdPartyIdentifiers.transcriptFor(discussion, "owner");

            assertEquals("No response from " + OTHER_PERSON + " within PT4H", masked.get(0).errorReason(),
                    "legacy=" + (discussion.getHumanMemberIds() == null));
            assertFalse(masked.get(0).errorReason().contains("Xena"));
            assertEquals("No response from Owner", masked.get(1).errorReason(), "the subject's own reason is kept");
        }
    }

    @Test
    @DisplayName("masking a timed-out reason drops a window it cannot tell from the name")
    void maskTimedOutNameFailsClosed() {
        assertEquals("No response from [x]", HumanTurnSkipReasons.maskTimedOutName("No response from Ann", "[x]"));
        assertEquals("No response from [x] within PT1H",
                HumanTurnSkipReasons.maskTimedOutName("No response from Ann within Reach within PT1H", "[x]"));
        assertEquals("No response from [x]", HumanTurnSkipReasons.maskTimedOutName("No response from Ann within the team", "[x]"));
        // written without a window: the name's own single-token suffix is not one
        assertEquals("No response from [x]",
                HumanTurnSkipReasons.maskTimedOutName(HumanTurnSkipReasons.timedOut("Ann within Smith", null), "[x]"));
        assertEquals("Agent not deployed", HumanTurnSkipReasons.maskTimedOutName("Agent not deployed", "[x]"));
    }

    @Test
    @DisplayName("a recorded human under a no-person marker id is masked, name included; a genuine system entry is kept")
    void humanEvidenceOverridesTheNoPersonMarker() {
        GroupConversation discussion = recorded();
        discussion.setTranscript(List.of(entry("anonymous", "Bob Person", TranscriptEntryType.HUMAN_INPUT, null),
                entry("system:scheduler", "Scheduler", TranscriptEntryType.OPINION, null)));

        List<TranscriptEntry> masked = ThirdPartyIdentifiers.transcriptFor(discussion, "owner");

        assertEquals(OTHER_PERSON, masked.get(0).speakerAgentId());
        assertEquals(OTHER_PERSON, masked.get(0).speakerDisplayName(), "the person's name does not survive under the marker");
        assertSame(discussion.getTranscript().get(1), masked.get(1));
    }

    @Test
    @DisplayName("a masked entry keeps how the turn ended: a failed or timed-out opinion is not exported as answered")
    void maskedEntryKeepsItsOutcome() {
        GroupConversation discussion = recorded();
        discussion.recordHumanMember("x");
        discussion.setTranscript(List.of(
                TranscriptEntry.notAnswered("x", "Xena", 0, "phase", TranscriptEntryType.OPINION, TurnOutcome.FAILED, "failed", null),
                TranscriptEntry.notAnswered("agent-1", "Analyst", 0, "phase", TranscriptEntryType.CRITIQUE, TurnOutcome.TIMED_OUT,
                        "timed out", "x")));

        List<TranscriptEntry> masked = ThirdPartyIdentifiers.transcriptFor(discussion, "owner");

        assertEquals(OTHER_PERSON, masked.get(0).speakerAgentId());
        assertEquals(TurnOutcome.FAILED, masked.get(0).outcome());
        assertEquals(OTHER_PERSON, masked.get(1).targetAgentId());
        assertEquals(TurnOutcome.TIMED_OUT, masked.get(1).outcome());
    }

    @Test
    @DisplayName("the engine's own speakers are kept, in a legacy discussion too, unless a human was recorded under the id")
    void engineSpeakersAreKept() {
        for (GroupConversation discussion : List.of(recorded(), new GroupConversation())) {
            discussion.setTranscript(List.of(entry("user", "User", TranscriptEntryType.QUESTION, null),
                    entry("system", "System", TranscriptEntryType.PLAN, null)));

            List<TranscriptEntry> masked = ThirdPartyIdentifiers.transcriptFor(discussion, "owner");

            assertSame(discussion.getTranscript().get(0), masked.get(0), "the starter's question reads as the user's");
            assertSame(discussion.getTranscript().get(1), masked.get(1), "an engine note reads as the system's");
        }
        GroupConversation discussion = recorded();
        discussion.setTranscript(List.of(entry("system", "Sys Admin", TranscriptEntryType.HUMAN_INPUT, null)));

        List<TranscriptEntry> masked = ThirdPartyIdentifiers.transcriptFor(discussion, "owner");

        assertEquals(OTHER_PERSON, masked.getFirst().speakerAgentId(), "a human member under the id is still a person");
        assertEquals(OTHER_PERSON, masked.getFirst().speakerDisplayName());
    }

    @Test
    @DisplayName("an engine entry names a masked member nowhere: not in its display name, not in its generated text")
    void engineTextLosesTheNamesOfMaskedMembers() {
        GroupConversation discussion = recorded();
        discussion.recordHumanMember("x");
        discussion.getMemberConversationIds().put("agent-1", "conv-a");
        discussion.setTranscript(List.of(
                // a human's task left as it failed
                new TranscriptEntry("system", "System", HumanTaskNotes.notReworked("Draft the summary", "Xena Example"), 0, "p",
                        TranscriptEntryType.VERIFICATION, Instant.EPOCH, null, null),
                // a failed task's note, shown under the member's name and aimed at them
                new TranscriptEntry("system", "Xena Example", "[ERROR] Task 'Draft' failed: timeout", 0, "p", TranscriptEntryType.TASK_RESULT,
                        Instant.EPOCH, null, "x"),
                new TranscriptEntry("system", "Analyst", "[ERROR] Task 'Plan' failed: timeout", 0, "p", TranscriptEntryType.TASK_RESULT,
                        Instant.EPOCH, null, "agent-1"),
                // the same wording from an agent is the agent's own text
                new TranscriptEntry("agent-1", "Analyst", HumanTaskNotes.notReworked("Draft", "Xena Example"), 0, "p",
                        TranscriptEntryType.OPINION, Instant.EPOCH, null, null)));

        List<TranscriptEntry> masked = ThirdPartyIdentifiers.transcriptFor(discussion, "owner");

        assertEquals(HumanTaskNotes.notReworked("Draft the summary", OTHER_PERSON), masked.get(0).content());
        assertEquals("system", masked.get(0).speakerAgentId());
        assertEquals("System", masked.get(0).speakerDisplayName());
        assertEquals("system", masked.get(1).speakerAgentId());
        assertEquals(OTHER_PERSON, masked.get(1).speakerDisplayName(), "the member's name goes with the member");
        assertEquals(OTHER_PERSON, masked.get(1).targetAgentId());
        assertSame(discussion.getTranscript().get(2), masked.get(2), "a note about an agent is kept as written");
        assertSame(discussion.getTranscript().get(3), masked.get(3));
    }

    @Test
    @DisplayName("masking a not-reworked note fails closed on a subject or a name that contains the separator")
    void maskAssigneeFailsClosed() {
        assertEquals(HumanTaskNotes.notReworked("Draft", "[x]"), HumanTaskNotes.maskAssignee(HumanTaskNotes.notReworked("Draft", "Ann"), "[x]"));
        assertEquals(HumanTaskNotes.notReworked("Draft", "[x]"),
                HumanTaskNotes.maskAssignee(HumanTaskNotes.notReworked("Draft", "Ann is assigned to a human (Bob"), "[x]"));
        assertEquals(HumanTaskNotes.notReworked("A", "[x]"),
                HumanTaskNotes.maskAssignee(HumanTaskNotes.notReworked("A is assigned to a human (B) x", "Ann"), "[x]"));
        assertEquals("Not reworked: Draft is assigned to a human ([x])",
                HumanTaskNotes.maskAssignee("Not reworked: Draft is assigned to a human (Ann) — changed wording", "[x]"));
        assertEquals("Rework stopped", HumanTaskNotes.maskAssignee("Rework stopped", "[x]"));
        assertNull(HumanTaskNotes.maskAssignee(null, "[x]"));
    }

    private static TranscriptEntry entry(String speaker, String name, TranscriptEntryType type, String target) {
        return new TranscriptEntry(speaker, name, "text", 0, "phase", type, Instant.EPOCH, null, target);
    }

    @Test
    @DisplayName("a human decider's name leaves neither an unanswered tie-break's reason nor an answered one's note")
    void tieBreakNamesAreMasked() {
        for (GroupConversation discussion : List.of(recorded(), new GroupConversation())) {
            discussion.setTranscript(List.of(
                    // as GroupTieBreakPauses.onTimeout writes it
                    new TranscriptEntry("bob", "Bob Meyer", null, 1, "Vote", TranscriptEntryType.SKIPPED, Instant.EPOCH,
                            HumanTieBreakNotes.noDecision("Bob Meyer", "PT24H", false), null),
                    new TranscriptEntry("bob", "Bob Meyer", null, 1, "Vote", TranscriptEntryType.SKIPPED, Instant.EPOCH,
                            HumanTieBreakNotes.noDecision("Bob Meyer", null, true), null),
                    // as GroupTieBreakPauses writes an answered tie-break
                    new TranscriptEntry("bob", "Bob Meyer", HumanTieBreakNotes.brokenBy("Bob Meyer", "Option A", " it is cheaper "), 1, "Vote",
                            TranscriptEntryType.HUMAN_INPUT, Instant.EPOCH, null, null),
                    // the subject's own tie-break stays as it is
                    new TranscriptEntry("owner", "Owner", HumanTieBreakNotes.brokenBy("Owner", "Option B", null), 2, "Vote",
                            TranscriptEntryType.HUMAN_INPUT, Instant.EPOCH, null, null)));

            List<TranscriptEntry> masked = ThirdPartyIdentifiers.transcriptFor(discussion, "owner");

            assertEquals(OTHER_PERSON, masked.get(0).speakerAgentId());
            assertEquals("No decision from " + OTHER_PERSON + " within PT24H — the vote stays undecided", masked.get(0).errorReason());
            assertEquals("No decision from " + OTHER_PERSON + " — the moderator decides", masked.get(1).errorReason());
            // Only the generated prefix: the choice and the rationale are what the person
            // wrote.
            assertEquals("Tie broken by " + OTHER_PERSON + ": \"Option A\" — it is cheaper", masked.get(2).content());
            assertEquals(OTHER_PERSON, masked.get(2).speakerDisplayName());
            assertSame(discussion.getTranscript().get(3), masked.get(3));
            for (TranscriptEntry entry : masked.subList(0, 3)) {
                assertFalse(String.valueOf(entry).contains("Bob"), String.valueOf(entry));
            }
        }
    }

    @Test
    @DisplayName("an unanswered tie-break is evidence of a human speaker, and a name the texts cannot be parsed for is dropped whole")
    void tieBreakTextsFailClosed() {
        GroupConversation discussion = recorded();
        // agent evidence for the id: without the reason it would stay recognisable
        discussion.getMemberConversationIds().put("bob", "conv-bob");
        discussion.setTranscript(List.of(new TranscriptEntry("bob", "Bob Meyer", null, 1, "Vote", TranscriptEntryType.SKIPPED,
                Instant.EPOCH, HumanTieBreakNotes.noDecision("Bob Meyer", "PT1H", true), null)));

        assertEquals(OTHER_PERSON, ThirdPartyIdentifiers.transcriptFor(discussion, "owner").get(0).speakerAgentId());

        // a name that itself contains the window separator, written without a window
        assertEquals("No decision from " + OTHER_PERSON + " — the vote stays undecided",
                HumanTieBreakNotes.maskNoDecisionName(HumanTieBreakNotes.noDecision("Ann within Smith", null, false), OTHER_PERSON));
        // an ending the writer does not produce: nothing after the name survives
        assertEquals("No decision from " + OTHER_PERSON, HumanTieBreakNotes.maskNoDecisionName("No decision from Bob Meyer, sadly", OTHER_PERSON));
        // a note whose name is not the entry's display name: cut at the last separator
        assertEquals("Tie broken by " + OTHER_PERSON + ": \"B\"",
                HumanTieBreakNotes.maskDecider("Tie broken by Bob: \"Meyer: \"B\"", "Robert", OTHER_PERSON));
        assertEquals("Tie broken by " + OTHER_PERSON, HumanTieBreakNotes.maskDecider("Tie broken by Bob Meyer", "Robert", OTHER_PERSON));
        assertEquals("some other text", HumanTieBreakNotes.maskDecider("some other text", "Bob", OTHER_PERSON));
    }

    @Test
    @DisplayName("a reviewer's edit (hitl:<reviewer>) is the subject's own when the reviewer is the subject, another person's otherwise")
    void reviewerEditsFollowTheReviewer() {
        GroupConversation discussion = recorded();
        discussion.setTranscript(List.of(
                // as GroupReviewEditor writes a reviewer's synthesis edit
                new TranscriptEntry("hitl:owner", "Reviewer", "edited synthesis", 0, "p", TranscriptEntryType.SYNTHESIS, Instant.EPOCH,
                        "reviewer-edit", null),
                new TranscriptEntry("hitl:bob", "Reviewer", "edited synthesis", 0, "p", TranscriptEntryType.SYNTHESIS, Instant.EPOCH,
                        "reviewer-edit", null),
                new TranscriptEntry("hitl:unknown", "Reviewer", "edited synthesis", 0, "p", TranscriptEntryType.SYNTHESIS, Instant.EPOCH,
                        "reviewer-edit", null)));

        List<TranscriptEntry> masked = ThirdPartyIdentifiers.transcriptFor(discussion, "owner");

        assertSame(discussion.getTranscript().get(0), masked.get(0), "the subject's own edit is theirs");
        assertEquals(OTHER_PERSON, masked.get(1).speakerAgentId(), "another reviewer's edit is another person's");
        assertSame(discussion.getTranscript().get(2), masked.get(2), "no reviewer recorded: names no person");
    }

    @Test
    @DisplayName("keepOwn keeps the subject, empty values and system principals, and masks everyone else")
    void keepOwn() {
        assertEquals("alice", ThirdPartyIdentifiers.keepOwn("alice", "alice"));
        assertNull(ThirdPartyIdentifiers.keepOwn(null, "alice"));
        assertEquals("system:timeout", ThirdPartyIdentifiers.keepOwn("system:timeout", "alice"));
        assertEquals("unknown", ThirdPartyIdentifiers.keepOwn("unknown", "alice"));
        assertEquals(OTHER_PERSON, ThirdPartyIdentifiers.keepOwn("bob", "alice"));
        assertEquals(OTHER_PERSON, ThirdPartyIdentifiers.keepOwn("unverified:bob", "alice"));
    }

    @Test
    @DisplayName("a discussion's other human members are masked in the transcript; agents and the subject are kept")
    void transcriptMasksOtherHumans() {
        GroupConversation discussion = recorded();
        discussion.setUserId("owner@example.com");
        List<TranscriptEntry> transcript = new ArrayList<>();
        transcript.add(entry("agent-1", "Analyst", TranscriptEntryType.OPINION, null));
        // a human member whose id is not an address, known from their HUMAN_INPUT
        transcript.add(entry("gregor", "Gregor", TranscriptEntryType.HUMAN_INPUT, null));
        transcript.add(entry("agent-1", "Analyst", TranscriptEntryType.CRITIQUE, "gregor"));
        // a human member who never spoke, recognisable by the address id
        transcript.add(entry("dana@example.com", "Dana", TranscriptEntryType.SKIPPED, null));
        // the subject, spelled with different case
        transcript.add(entry("Owner@Example.com", "Owner", TranscriptEntryType.HUMAN_INPUT, null));
        transcript.add(entry(null, "System", TranscriptEntryType.ERROR, null));
        // the member a pending turn waits on, skipped once before
        transcript.add(entry("erin", "Erin", TranscriptEntryType.SKIPPED, null));
        discussion.setTranscript(transcript);
        discussion.setPendingHumanInput(new PendingHumanInput("erin", "Erin", 0, 0, 0, "HUMAN_INPUT", null, null, Instant.EPOCH));
        // agent-1 got a member conversation, which only agents do
        discussion.getMemberConversationIds().put("agent-1", "conv-a");
        transcript = discussion.getTranscript();

        List<TranscriptEntry> masked = ThirdPartyIdentifiers.transcriptFor(discussion, "owner@example.com");

        assertSame(transcript.get(0), masked.get(0), "an agent's entry is passed through untouched");
        assertEquals(OTHER_PERSON, masked.get(1).speakerAgentId());
        assertEquals(OTHER_PERSON, masked.get(1).speakerDisplayName());
        assertEquals("text", masked.get(1).content());
        assertEquals("agent-1", masked.get(2).speakerAgentId());
        assertEquals(OTHER_PERSON, masked.get(2).targetAgentId());
        assertEquals(OTHER_PERSON, masked.get(3).speakerAgentId());
        assertEquals("Owner@Example.com", masked.get(4).speakerAgentId(), "the subject's own entries are kept");
        assertSame(transcript.get(5), masked.get(5));
        assertEquals(OTHER_PERSON, masked.get(6).speakerAgentId(), "the member a pending turn waits on is a human");
        assertEquals("gregor", transcript.get(1).speakerAgentId(), "the stored transcript is not changed");
    }

    @Test
    @DisplayName("fail closed: with no configuration a skipped-only, non-address human is masked as speaker, name and target")
    void unknownIdsAreMaskedWithoutAConfiguration() {
        GroupConversation discussion = recorded();
        discussion.setUserId("owner");
        List<TranscriptEntry> transcript = new ArrayList<>();
        // never spoke, not pending, no address for an id, no configuration
        transcript.add(entry("gregor", "Gregor", TranscriptEntryType.SKIPPED, null));
        transcript.add(entry("agent-1", "Analyst", TranscriptEntryType.CRITIQUE, "gregor"));
        transcript.add(entry("owner", "Owner", TranscriptEntryType.HUMAN_INPUT, "agent-1"));
        discussion.setTranscript(transcript);
        discussion.getMemberConversationIds().put("agent-1", "conv-a");

        List<TranscriptEntry> masked = ThirdPartyIdentifiers.transcriptFor(discussion, "owner");

        assertEquals(OTHER_PERSON, masked.get(0).speakerAgentId());
        assertEquals(OTHER_PERSON, masked.get(0).speakerDisplayName());
        assertEquals("agent-1", masked.get(1).speakerAgentId(), "an agent the discussion recorded still reads correctly");
        assertEquals("Analyst", masked.get(1).speakerDisplayName());
        assertEquals("text", masked.get(1).content());
        assertEquals(OTHER_PERSON, masked.get(1).targetAgentId());
        assertSame(discussion.getTranscript().get(2), masked.get(2), "the subject's own entry is kept, its agent target too");
    }

    @Test
    @DisplayName("human evidence wins: a human skip, then a continuation that starts a member conversation for the same id")
    void humanEvidenceWinsOverALaterMemberConversation() {
        GroupConversation discussion = recorded();
        List<TranscriptEntry> transcript = new ArrayList<>();
        // round 1: x was a human member and timed out
        transcript.add(new TranscriptEntry("x", "Xena", null, 0, "p", TranscriptEntryType.SKIPPED, Instant.EPOCH,
                "No response from Xena within PT4H", null));
        transcript.add(entry("agent-1", "Analyst", TranscriptEntryType.CRITIQUE, "x"));
        // continuation under a configuration that now lists x as an agent
        transcript.add(entry("x", "Xena", TranscriptEntryType.OPINION, "agent-1"));
        discussion.setTranscript(transcript);
        discussion.getMemberConversationIds().put("agent-1", "conv-a");
        discussion.getMemberConversationIds().put("x", "conv-x");

        List<TranscriptEntry> masked = ThirdPartyIdentifiers.transcriptFor(discussion, "owner");

        assertEquals(OTHER_PERSON, masked.get(0).speakerAgentId());
        assertEquals(OTHER_PERSON, masked.get(0).speakerDisplayName());
        assertEquals("agent-1", masked.get(1).speakerAgentId());
        assertEquals(OTHER_PERSON, masked.get(1).targetAgentId());
        assertEquals(OTHER_PERSON, masked.get(2).speakerAgentId(), "masked in every entry, the later 'agent' ones too");
        assertEquals(OTHER_PERSON, masked.get(2).speakerDisplayName());
        assertEquals("agent-1", masked.get(2).targetAgentId());
    }

    @Test
    @DisplayName("a HUMAN member recorded under the id system does not unmask the assignee in an engine note")
    void engineNoteIsMaskedWhenAHumanSharesTheEngineId() {
        GroupConversation discussion = recorded();
        discussion.recordHumanMember("system");
        discussion.recordHumanMember("x");
        discussion.getMemberConversationIds().put("agent-1", "conv-a");
        discussion.setTranscript(List.of(
                new TranscriptEntry("system", "System", HumanTaskNotes.notReworked("Draft the summary", "Xena Example"), 0, "p",
                        TranscriptEntryType.VERIFICATION, Instant.EPOCH, null, null),
                new TranscriptEntry("agent-1", "Analyst", HumanTaskNotes.notReworked("Draft", "Xena Example"), 0, "p",
                        TranscriptEntryType.OPINION, Instant.EPOCH, null, null)));

        List<TranscriptEntry> masked = ThirdPartyIdentifiers.transcriptFor(discussion, "owner");

        assertEquals(OTHER_PERSON, masked.get(0).speakerAgentId(), "a person under the id is masked");
        assertEquals(HumanTaskNotes.notReworked("Draft the summary", OTHER_PERSON), masked.get(0).content());
        assertFalse(masked.get(0).content().contains("Xena"));
        assertSame(discussion.getTranscript().get(1), masked.get(1), "another speaker's text is kept as written");
    }

    @Test
    @DisplayName("a human turn written with any entry type is masked once the discussion recorded the human member")
    void recordedHumanMemberIsMaskedWhateverTheEntryType() {
        GroupConversation discussion = recorded();
        discussion.setTranscript(List.of(entry("y", "Yuri", TranscriptEntryType.VOTE, null)));
        // the pause for y's turn records y; the marker is cleared once the turn is
        // answered
        discussion.setPendingHumanInput(new PendingHumanInput("y", "Yuri", 0, 0, 0, "VOTE", null, null, Instant.EPOCH));
        discussion.setPendingHumanInput(null);
        // a later continuation started a member conversation for y
        discussion.getMemberConversationIds().put("y", "conv-y");

        List<TranscriptEntry> masked = ThirdPartyIdentifiers.transcriptFor(discussion, "owner");

        assertEquals(List.of("y"), discussion.getHumanMemberIds());
        assertEquals(OTHER_PERSON, masked.getFirst().speakerAgentId());
        assertEquals(OTHER_PERSON, masked.getFirst().speakerDisplayName());
    }

    @Test
    @DisplayName("only the discussion's own record makes an agent; a configured or persisted HUMAN is masked regardless")
    void onlyTheStoredRecordPlacesAgents() {
        GroupConversation discussion = recorded();
        List<TranscriptEntry> transcript = new ArrayList<>();
        transcript.add(entry("agent-2", "Recruit", TranscriptEntryType.OPINION, null));
        transcript.add(entry("dyn-human", "Dee", TranscriptEntryType.OPINION, null));
        transcript.add(entry("stranger", "Stranger", TranscriptEntryType.OPINION, null));
        transcript.add(entry("hank", "Hank", TranscriptEntryType.OPINION, null));
        discussion.setTranscript(transcript);
        discussion.addDynamicMember(new GroupMember("agent-2", "Recruit", 3, null, MemberType.AGENT));
        discussion.addDynamicMember(new GroupMember("dyn-human", "Dee", 4, null, MemberType.HUMAN));
        discussion.getMemberConversationIds().put("dyn-human", "conv-d");
        discussion.getMemberConversationIds().put("hank", "conv-h");

        List<TranscriptEntry> masked = ThirdPartyIdentifiers.transcriptFor(discussion, "owner", Set.of("hank"));

        assertEquals("agent-2", masked.get(0).speakerAgentId(), "a dynamic member persisted as AGENT is an agent");
        assertEquals(OTHER_PERSON, masked.get(1).speakerAgentId(), "a dynamic member persisted as HUMAN is masked");
        assertEquals(OTHER_PERSON, masked.get(2).speakerAgentId());
        assertEquals(OTHER_PERSON, masked.get(3).speakerAgentId(), "a configured HUMAN is masked even with a member conversation");
    }
}
