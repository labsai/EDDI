/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.gdpr;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.MemberType;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntry;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntryType;
import ai.labs.eddi.configs.groups.model.HumanTaskNotes;
import ai.labs.eddi.configs.groups.model.HumanTieBreakNotes;
import ai.labs.eddi.configs.groups.model.HumanTurnSkipReasons;
import ai.labs.eddi.engine.mail.AddressNormalizer;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Masks the identifiers of <em>other</em> people in a data subject's export
 * (GDPR Art. 15(4): the right of access must not adversely affect the rights of
 * others).
 * <p>
 * Records reached by the subject's id can name someone else as well: the
 * approver of a pause in the subject's conversation, the owner of a
 * conversation the subject approved in, the reviewer of a sample, another human
 * member of a group discussion the subject started. The subject is entitled to
 * the fact that such a person was involved, not to who it was, so their
 * identifier becomes {@value #OTHER_PERSON}. The subject's own id is kept, and
 * so are values that name no person — {@code system:*} principals and the
 * {@code unknown} / {@code anonymous} placeholders.
 */
public final class ThirdPartyIdentifiers {

    /** What another person's identifier is replaced with. */
    public static final String OTHER_PERSON = "[other person]";

    private ThirdPartyIdentifiers() {
    }

    /**
     * {@code value} when it is the subject's own id, empty or names no person;
     * {@link #OTHER_PERSON} otherwise.
     */
    public static String keepOwn(String value, String subjectId) {
        if (value == null || value.isBlank() || value.equals(subjectId) || namesNoPerson(value)) {
            return value;
        }
        return OTHER_PERSON;
    }

    private static boolean namesNoPerson(String value) {
        return value.startsWith("system:") || "unknown".equals(value) || "anonymous".equals(value);
    }

    /**
     * The speaker ids the group engine writes its own entries under: {@code system}
     * (notes, errors, plans) and {@code user} (the question and follow-ups of the
     * discussion's starter, who is the data subject). They are labels, not anyone's
     * id, so they stay in a transcript — unless the discussion recorded a human
     * member under the same id.
     */
    private static final Set<String> ENGINE_SPEAKERS = Set.of("system", "user");

    /** The display names the engine gives its own speakers. */
    private static final Set<String> ENGINE_LABELS = Set.of("System", "User");

    /**
     * The transcript of {@code discussion} with nobody but the subject and the
     * group's agents left recognisable, without a group configuration — see
     * {@link #transcriptFor(GroupConversation, String, Set)}.
     */
    public static List<TranscriptEntry> transcriptFor(GroupConversation discussion, String subjectId) {
        return transcriptFor(discussion, subjectId, Set.of());
    }

    /**
     * The transcript of {@code discussion} with nobody but the subject and the
     * group's agents left recognisable. Fails closed: an id is kept only when it is
     * absent (a system entry names no speaker), the subject's own, names no person
     * ({@code system:*}, {@code unknown}, {@code anonymous}) or is <em>positively
     * known</em> to be an agent. The engine's own speakers ({@code system} and
     * {@code user}, see {@link #ENGINE_SPEAKERS}) are kept too, unless a human
     * member was recorded under the same id, and so is a reviewer's edit
     * ({@code hitl:<reviewer>}) when the reviewer is the subject. Every other
     * speaker id and target id, and the display name of a masked speaker, becomes
     * {@value #OTHER_PERSON}. The content of the entries is not changed, except
     * where the engine generated it with a member's name in it: a timed-out human
     * turn's skip reason, an unanswered tie-break's reason and the prefix of an
     * answered one's note ({@link HumanTieBreakNotes}), a human task's not-reworked
     * note ({@link HumanTaskNotes}), and the display name of an engine entry about
     * a masked member.
     * <p>
     * A transcript entry does not record whether its speaker was human — a human
     * member's turn can carry any entry type, and a human id need not look like an
     * address — so a person cannot be ruled out from the transcript alone. An id is
     * a known agent only on evidence the stored discussion itself recorded at the
     * time: a member conversation was started for it (only agents get one), it was
     * recruited or created during the discussion, or it is a dynamically added
     * member persisted with a non-{@code HUMAN} type. The group's <em>current</em>
     * configuration is never evidence that an id is an agent — it may have changed
     * since, and an id that was a HUMAN member then may be listed as an AGENT now —
     * so it can only add masks.
     * <p>
     * Human evidence wins over agent evidence, in every entry of the transcript: an
     * id is masked throughout if the configuration lists it as {@code HUMAN}
     * ({@code configuredHumans}), the discussion recorded a human turn for it
     * ({@code humanMemberIds}, kept since this field exists), a pending human turn
     * waits on it, it is a dynamic member persisted as {@code HUMAN}, or any of its
     * entries is a {@code HUMAN_INPUT} or a human-turn {@code SKIPPED}. A
     * continuation, run under the configuration of its own day, may have started a
     * member conversation for an id that was a person earlier; that does not unmask
     * the earlier entries. A discussion stored before {@code humanMemberIds}
     * existed has no such record ({@code null}), and there a human turn written
     * with another entry type left no evidence at all — so for it agent evidence
     * counts for nothing, and every id but the subject's own and the no-person
     * markers is masked, agents included.
     * <p>
     * An agent that never got a member conversation (one that was only ever
     * skipped, say) is therefore masked as well: the bundle shows
     * {@value #OTHER_PERSON} for it, which costs the data subject an agent's name,
     * never another person's identity.
     */
    public static List<TranscriptEntry> transcriptFor(GroupConversation discussion, String subjectId, Set<String> configuredHumans) {
        List<TranscriptEntry> stored = discussion.getTranscript();
        if (stored == null || stored.isEmpty()) {
            return stored;
        }
        List<TranscriptEntry> transcript;
        synchronized (stored) {
            // The model's list is a synchronized list; iterating it needs the lock.
            transcript = new ArrayList<>(stored);
        }
        Set<String> agents = new HashSet<>();
        Set<String> humans = new HashSet<>();
        if (configuredHumans != null) {
            humans.addAll(configuredHumans);
        }
        if (discussion.getDynamicMembers() != null) {
            for (GroupMember member : discussion.getDynamicMembers()) {
                if (member != null && member.agentId() != null) {
                    (member.memberType() == MemberType.HUMAN ? humans : agents).add(member.agentId());
                }
            }
        }
        if (discussion.getMemberConversationIds() != null) {
            agents.addAll(discussion.getMemberConversationIds().keySet());
        }
        if (discussion.getRecruitedAgentIds() != null) {
            agents.addAll(discussion.getRecruitedAgentIds());
        }
        if (discussion.getCreatedAgentIds() != null) {
            agents.addAll(discussion.getCreatedAgentIds());
        }
        // Human evidence wins over agent evidence, in every entry: a continuation runs
        // under the configuration of its own day, so an id that was a person earlier
        // in the transcript can have a member conversation by now.
        if (discussion.getHumanMemberIds() != null) {
            humans.addAll(discussion.getHumanMemberIds());
        }
        if (discussion.getPendingHumanInput() != null && discussion.getPendingHumanInput().memberId() != null) {
            humans.add(discussion.getPendingHumanInput().memberId());
        }
        for (TranscriptEntry entry : transcript) {
            if (entry != null && entry.speakerAgentId() != null && isHumanEntry(entry)) {
                humans.add(entry.speakerAgentId());
            }
        }
        agents.removeAll(humans);
        if (discussion.getHumanMemberIds() == null) {
            // No human-member record: a discussion stored before the record existed,
            // in which a human turn written as an OPINION or VOTE left no evidence. Agent
            // evidence cannot rule a person out there, so it unmasks nothing.
            agents.clear();
        }
        List<TranscriptEntry> masked = new ArrayList<>(transcript.size());
        for (TranscriptEntry entry : transcript) {
            if (entry == null) {
                masked.add(null);
                continue;
            }
            boolean speakerMasked = !recognisable(entry.speakerAgentId(), subjectId, agents, humans);
            boolean targetMasked = !recognisable(entry.targetAgentId(), subjectId, agents, humans);
            boolean engineEntry = !speakerMasked && (entry.speakerAgentId() == null || ENGINE_SPEAKERS.contains(entry.speakerAgentId()));
            // The engine names a member it writes about in the display name (a failed
            // task's note) or in its own text (a human task left un-reworked); masked
            // with that member. Nothing a person or an agent wrote is touched.
            boolean nameMasked = speakerMasked
                    || engineEntry && targetMasked && entry.speakerDisplayName() != null && !ENGINE_LABELS.contains(entry.speakerDisplayName());
            // Gated on the engine's id and the entry type, not on engineEntry: a HUMAN
            // member recorded under the id "system" masks the speaker, and the
            // assignee's name must not survive in the generated note because of it.
            // Such a member's own VERIFICATION text changes only if it starts like the
            // note, and then loses the text after the separator (fails closed).
            String content = "system".equals(entry.speakerAgentId()) && entry.type() == TranscriptEntryType.VERIFICATION
                    ? HumanTaskNotes.maskAssignee(entry.content(), OTHER_PERSON)
                    : entry.content();
            if (speakerMasked && entry.type() == TranscriptEntryType.HUMAN_INPUT) {
                // An answered tie-break's note is generated around the decider's choice,
                // and its generated prefix names them. The choice and the rationale are
                // what the person wrote, and stay.
                content = HumanTieBreakNotes.maskDecider(content, entry.speakerDisplayName(), OTHER_PERSON);
            }
            if (!speakerMasked && !targetMasked && !nameMasked && Objects.equals(content, entry.content())) {
                masked.add(entry);
                continue;
            }
            masked.add(new TranscriptEntry(speakerMasked ? OTHER_PERSON : entry.speakerAgentId(),
                    nameMasked ? OTHER_PERSON : entry.speakerDisplayName(), content, entry.phaseIndex(), entry.phaseName(),
                    entry.type(), entry.timestamp(),
                    // A timed-out human turn's reason, and an unanswered tie-break's, is
                    // generated with the member's display name in it; masked with the
                    // speaker. Nothing a person wrote is touched.
                    speakerMasked && entry.type() == TranscriptEntryType.SKIPPED
                            ? HumanTieBreakNotes.maskNoDecisionName(HumanTurnSkipReasons.maskTimedOutName(entry.errorReason(), OTHER_PERSON),
                                    OTHER_PERSON)
                            : entry.errorReason(),
                    targetMasked ? OTHER_PERSON : entry.targetAgentId(),
                    entry.signature(), entry.signatureNonce(), entry.signatureTimestampMs(), entry.signatureKeyVersion(),
                    // The entry's own outcome: left out, it would be derived from the
                    // type, and a FAILED or TIMED_OUT opinion would read as answered.
                    entry.signatureRound(), entry.outcome()));
        }
        return masked;
    }

    /**
     * Whether the entry itself shows a human speaker: a {@code HUMAN_INPUT} entry,
     * or a {@code SKIPPED} one with a human-turn reason
     * ({@link HumanTurnSkipReasons}, the same constants the writers use). Other
     * entry types say nothing — a human turn can be written as an OPINION or a
     * VOTE.
     */
    private static boolean isHumanEntry(TranscriptEntry entry) {
        return entry.type() == TranscriptEntryType.HUMAN_INPUT
                || entry.type() == TranscriptEntryType.SKIPPED && HumanTurnSkipReasons.isHumanSkipReason(entry.errorReason());
    }

    /**
     * Whether {@code id} may stay in the subject's bundle: absent, the subject's
     * own, a known agent, or no person — unless the discussion recorded a human
     * under it: a HUMAN member whose id happens to be {@code unknown},
     * {@code anonymous} or {@code system:*} is still a person, and keeping the id
     * would keep their display name too.
     */
    private static boolean recognisable(String id, String subjectId, Set<String> agents, Set<String> humans) {
        if (id == null || id.isBlank() || id.equals(subjectId) || agents.contains(id)) {
            return true;
        }
        if (!humans.contains(id) && (namesNoPerson(id) || ENGINE_SPEAKERS.contains(id))) {
            return true;
        }
        if (!humans.contains(id) && id.startsWith(GroupConversation.REVIEWER_SPEAKER_PREFIX)) {
            // A reviewer's synthesis edit is written under hitl:<reviewer>: the
            // subject's own when the reviewer is the subject, another person's
            // otherwise. Judged whole, the subject's own edit read as someone else's.
            String reviewer = id.substring(GroupConversation.REVIEWER_SPEAKER_PREFIX.length());
            return reviewer.equals(subjectId) || namesNoPerson(reviewer) || sameAddress(reviewer, subjectId);
        }
        return sameAddress(id, subjectId);
    }

    /** Whether {@code id} is the subject's own address, spelled differently. */
    private static boolean sameAddress(String id, String subjectId) {
        Optional<String> address = AddressNormalizer.tryNormalize(id);
        // The subject's own address, spelled differently (case, IDN form).
        return address.isPresent() && subjectId != null && address.equals(AddressNormalizer.tryNormalize(subjectId));
    }
}
