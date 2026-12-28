/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.configs.rag.model.KnowledgeBaseAudience;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.connections.MailboxGrants;
import ai.labs.eddi.engine.audit.AuditHmac;
import ai.labs.eddi.engine.runtime.BoundedLogStore;
import ai.labs.eddi.integrations.discord.DiscordUserIdentity;
import ai.labs.eddi.integrations.email.EmailUserIdentity;
import ai.labs.eddi.integrations.openai.OpenAiUserIdentity;
import ai.labs.eddi.integrations.slack.SlackUserIdentity;
import ai.labs.eddi.integrations.teams.TeamsUserIdentity;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The principal names EDDI makes up for itself, which no signed-in user may
 * carry.
 * <p>
 * Ownership is a string comparison: a conversation, a memory entry or a HITL
 * decision belongs to whoever's principal equals its {@code userId}. EDDI
 * writes synthetic principals into those fields for callers that have no token
 * of their own — a Slack user ({@code slack:<team>:<user>}), an Open WebUI user
 * named in a header ({@code openwebui:…}), a group's shared memory
 * ({@code group:<id>}), an A2A peer, the scheduler and other engine work
 * ({@code system:…}). An identity provider that lets {@code :} into a username
 * would let a person sign in as {@code slack:T1:U2} and own that Slack user's
 * conversations, or as {@code group:<id>} and read a team's RETRO memory.
 * {@code NamelessPrincipalAugmentor} refuses such a token at authentication.
 * <p>
 * This is the one list. {@code ReservedPrincipalsTest} scans {@code src/main}
 * for string prefixes that look like a principal namespace, and fails until a
 * new one is either added here or recorded there as not being a principal.
 */
public final class ReservedPrincipals {

    /**
     * What a resume's {@code decidedBy} is prefixed with when it is the caller's
     * own claim and nobody is authenticated: a claim, not an identity.
     */
    public static final String UNVERIFIED_APPROVER_PREFIX = "unverified:";

    /**
     * Prefixes of synthetic principals. Compared case-insensitively, so a
     * {@code Slack:} spelling is refused too.
     */
    public static final List<String> PREFIXES = List.of(
            // Open WebUI users named by the trusted X-OpenWebUI-User-Id header (/v1)
            OpenAiUserIdentity.PREFIX,
            // Slack users of a channel integration: slack:<team>:<user>
            SlackUserIdentity.PREFIX,
            // Discord users of a channel integration: discord:<userId>
            DiscordUserIdentity.PREFIX,
            // Microsoft Teams users of a channel integration: teams:<tenant>:<aadObjectId>
            TeamsUserIdentity.PREFIX,
            // Signed inbound webhook channel events (PR #1059): webhook:<integrationId>
            "webhook:",
            // Turns a source watch starts: watch:<integrationId>
            "watch:",
            // Email channel senders: email:<integrationId>[:<address>]
            EmailUserIdentity.PREFIX,
            // Unauthenticated email senders, one-off and memory-less: email-anon:<random>
            EmailUserIdentity.ANONYMOUS_PREFIX,
            // Agents an email turn consults, one-off and memory-less:
            // email-consult:<integrationId>:<random>
            EmailUserIdentity.CONSULT_PREFIX,
            // Conversations of an email integration whose replies copy the thread,
            // memory-less: email-thread:<integrationId>:<digest>
            EmailUserIdentity.THREAD_PREFIX,
            // A send-out recipient's answer, memory-less:
            // email-sendout:<integrationId>:<hash>
            EmailUserIdentity.SENDOUT_PREFIX,
            // Agent test-harness conversations (PR #1065), which switch tool mocking on
            "agent-test:",
            // Dedicated-mailbox grants of MAILBOX connections: mailbox:<address>
            MailboxGrants.PRINCIPAL_PREFIX,
            // A group's shared (team) memory owner: group:<groupId>
            IUserMemoryStore.TEAM_OWNER_PREFIX,
            // Engine actors: system:scheduler, system:timeout, system:retention, …
            "system:",
            // A2A peers: a2a:<principal>
            "a2a:",
            // HITL decisions taken over MCP: mcp:<name>
            "mcp:",
            // An approver named only by the caller's own claim (no one authenticated):
            // unverified:<claim>. Recorded as decidedBy, so a token may not look like one.
            UNVERIFIED_APPROVER_PREFIX,
            // Owner stamped on a conversation started without any identity
            "anonymous-",
            // The owner of a knowledge base whose erasure has not finished
            KnowledgeBaseAudience.BEING_ERASED_PREFIX,
            // The pseudonym an erased user's records are rewritten to
            AuditHmac.GDPR_PSEUDONYM_PREFIX);

    /**
     * Whole names that are synthetic too: the owner recorded for work done while
     * authorization was off, and the marker a node that hears of an erasure only by
     * hash writes into its in-memory log store ({@code gdpr-erased}) — an account
     * of that name would own, and on its own erasure re-pseudonymise, the log
     * entries of every user erased that way.
     */
    public static final Set<String> NAMES = Set.of("anonymous", BoundedLogStore.REMOTE_ERASURE_MARKER,
            // Shipped default owner of every anonymous /v1 conversation
            // (eddi.openai-compat.default-user); OpenAiAuthFilter also refuses a
            // configured non-default value.
            "openai-anonymous");

    private ReservedPrincipals() {
    }

    /**
     * The reserved prefix (or name) {@code principal} carries, or {@code null} when
     * it carries none.
     */
    public static String reservedPartOf(String principal) {
        if (principal == null) {
            return null;
        }
        String lowered = principal.strip().toLowerCase(Locale.ROOT);
        if (NAMES.contains(lowered)) {
            return lowered;
        }
        for (String prefix : PREFIXES) {
            if (lowered.startsWith(prefix)) {
                return prefix;
            }
        }
        return null;
    }

    /**
     * Whether conversations of {@code userId} must neither read nor write long-term
     * user memory:
     * <ul>
     * <li>the one-off identity of an unauthenticated email sender. Its {@code From}
     * is a claim anyone can make, so whatever such a turn remembered would be
     * readable by the next forger — and nothing it could recall belongs to it;</li>
     * <li>the identity of an email conversation whose replies copy the thread
     * ({@code email-thread:}): colleagues read the answer, so one person's memory
     * must not be in it (email v2 plan §9.2).</li>
     * <li>the identity of a send-out recipient's answer ({@code email-sendout:}): a
     * third party, so nothing the requester's side remembered is theirs to read and
     * nothing they write may become anyone's memory (email plan v3 §10.4);</li>
     * <li>an agent an email turn consults ({@code email-consult:…}): it must not
     * read the sender's memory, nor write anything about the sender.</li>
     * </ul>
     */
    public static boolean hasNoPersistentMemory(String userId) {
        return userId != null && (userId.startsWith(EmailUserIdentity.ANONYMOUS_PREFIX) || userId.startsWith(EmailUserIdentity.THREAD_PREFIX)
                || userId.startsWith(EmailUserIdentity.SENDOUT_PREFIX)
                || userId.startsWith(EmailUserIdentity.CONSULT_PREFIX));
    }

    /** Whether {@code principal} is in a namespace EDDI reserves for itself. */
    public static boolean isReserved(String principal) {
        return reservedPartOf(principal) != null;
    }
}
