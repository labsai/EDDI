/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets;

import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.secrets.ISecretProvider.GrantConflictException;
import ai.labs.eddi.secrets.ISecretProvider.GrantWrite;
import ai.labs.eddi.secrets.ISecretProvider.SecretNotFoundException;
import ai.labs.eddi.secrets.ISecretProvider.SecretProviderException;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Adds one agent to a secret's grant — the change every NEW agent that uses a
 * restricted secret needs, because a grant lists agent ids and the id did not
 * exist when the grant was written.
 * <p>
 * <b>Why an append, not the replacing {@code PUT …/grant}.</b> A replace is a
 * read-modify-write in the caller: two admins granting two new agents at once
 * each read {@code [a]}, each write {@code [a, theirs]}, and one grant is
 * silently lost. Here the write is the provider's compare-and-set
 * ({@code updateGrant(…, expectedAllowedAgents)}), retried on a conflict, so
 * concurrent appends all land.
 * <p>
 * <b>Never widens to everyone, never touches an open secret.</b> A secret that
 * already grants every agent ({@code ["*"]}, empty or absent) is left exactly
 * as it is: appending an id there would turn "every agent" into "these agents"
 * — a narrowing nobody asked for.
 * <p>
 * <b>Who may call it.</b> Only admin-authorised paths: the {@code eddi-admin}
 * REST endpoint and the setup API's {@code grantReferencedSecrets} flag, which
 * refuses non-admins. No MCP tool reaches it — an agent that can grant itself
 * secrets defeats the gate.
 * <p>
 * Every real change writes an audit-ledger entry, on top of the provider's INFO
 * log line, so "who let this agent use that key, and from where" can be
 * answered afterwards.
 */
@ApplicationScoped
public class VaultGrantService {

    private static final Logger LOGGER = Logger.getLogger(VaultGrantService.class);

    /** Ledger task type and id of a grant append. */
    public static final String AUDIT_TASK_TYPE = "vault";
    public static final String AUDIT_TASK_ID = "vault.grant.append";

    /** Ledger task id of an administrator's confirmation of a stored grant. */
    public static final String CONFIRM_AUDIT_TASK_ID = "vault.grant.confirm";

    /** Ledger task id of an administrator replacing a secret's lists. */
    public static final String UPDATE_AUDIT_TASK_ID = "vault.grant.update";

    /** Ledger task id of removing a permanently deleted agent from a grant. */
    public static final String REVOKE_AUDIT_TASK_ID = "vault.grant.revoke-deleted-agent";

    /**
     * Entries about grants that the audit ledger did not take: of changes and
     * confirmations that are stored, and of attempts whose outcome is unknown.
     */
    static final String METER_AUDIT_LOST = "eddi.vault.grant.audit.lost";

    /** For the answer to a change that is stored and missing from the ledger. */
    public static final String AUDIT_LOST_WARNING = "The change is stored, but the audit ledger did not take its entry. "
            + "The server log holds it, marked [SECURITY].";

    /**
     * Compare-and-set attempts before giving up. Each conflict means another writer
     * landed in between; a handful covers any realistic admin burst.
     */
    static final int MAX_ATTEMPTS = 8;

    /** Same cap the replacing endpoint enforces. */
    public static final int MAX_ALLOWED_AGENTS = 500;

    /** Characters of one list in the log: room for the agents at the cap above. */
    static final int MAX_LOGGED_LIST = 16_384;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ISecretProvider secretProvider;
    private final AuditLedgerService auditLedgerService;

    /**
     * Told about every grant written here: it caches each secret's grant and checks
     * it at every resolution, so an agent just added would otherwise be refused
     * until the entry expired, and one just removed admitted.
     */
    private final SecretResolver secretResolver;

    private final Counter auditLost;

    @Inject
    public VaultGrantService(ISecretProvider secretProvider, AuditLedgerService auditLedgerService, SecretResolver secretResolver,
            MeterRegistry meterRegistry) {
        this.secretProvider = secretProvider;
        this.auditLedgerService = auditLedgerService;
        this.secretResolver = secretResolver;
        this.auditLost = meterRegistry.counter(METER_AUDIT_LOST);
    }

    /**
     * The outcome of an append.
     *
     * @param before
     *            the grant as read
     * @param after
     *            the grant as written — or, for a dry run, as it would be
     * @param changed
     *            false when the agent was already granted, or the secret is open to
     *            every agent
     * @param recorded
     *            false when the grant was changed and the audit ledger did not take
     *            its entry
     */
    public record AppendResult(SecretMetadata before, SecretMetadata after, boolean changed, boolean recorded) {
        public AppendResult(SecretMetadata before, SecretMetadata after, boolean changed) {
            this(before, after, changed, true);
        }
    }

    /**
     * Adds {@code agentId} to the grant of {@code secret}.
     *
     * @param actor
     *            who asked, for the audit entry
     * @param origin
     *            which path asked ({@code rest}, {@code setup}), for the audit
     *            entry
     * @param dryRun
     *            when true nothing is written and nothing is audited
     * @throws SecretNotFoundException
     *             the secret does not exist
     * @throws GrantConflictException
     *             concurrent edits kept winning for {@link #MAX_ATTEMPTS} attempts
     * @throws IllegalArgumentException
     *             the grant would exceed {@link #MAX_ALLOWED_AGENTS}
     */
    public AppendResult grantAgent(SecretReference secret, String agentId, String actor, String origin, boolean dryRun)
            throws SecretNotFoundException, SecretProviderException {
        GrantConflictException lastConflict = null;
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            SecretMetadata before = secretProvider.getMetadata(secret);
            List<String> current = before.allowedAgents();
            if (SecretMetadata.grantsAllAgents(current) || current.contains(agentId)) {
                return new AppendResult(before, before, false);
            }
            if (current.size() >= MAX_ALLOWED_AGENTS) {
                throw new IllegalArgumentException("The grant of " + secret.toReferenceString() + " already lists " + current.size()
                        + " agents, the most a grant may hold (" + MAX_ALLOWED_AGENTS + "). Remove agents that no longer need it first.");
            }
            List<String> next = new ArrayList<>(current);
            next.add(agentId);
            if (dryRun) {
                return new AppendResult(before, withGrant(before, next), true);
            }
            try {
                GrantWrite write = secretProvider.updateGrant(secret, next, null, current);
                // Every node, not only this one: the event reaches the cluster. The
                // grant only: the value and its clients are unchanged.
                secretResolver.invalidateGrant(secret);
                boolean recorded = audit(AUDIT_TASK_ID, secret, agentId, actor, origin, write);
                return new AppendResult(write.before(), write.after(), true, recorded);
            } catch (GrantConflictException e) {
                // Somebody else changed the grant between the read and the guarded write.
                // Re-read and try again: their change is kept, ours is added to it.
                lastConflict = e;
            }
        }
        throw lastConflict;
    }

    /**
     * Removes a permanently deleted agent's id from every grant that lists it, in
     * every tenant.
     * <p>
     * A grant is a list of agent ids, and nothing else ever takes an id off it: a
     * deleted agent stayed on every grant it had held, so the grant read as wider
     * than it is, and an admin reviewing it could not tell a live grantee from a
     * leftover. Replacing an agent (the operator's upgrade does it on every run)
     * left one stale id per replacement.
     * <p>
     * <b>Never widens.</b> When the deleted agent is the ONLY id on a grant,
     * removing it would leave an empty list — which every layer reads as "every
     * agent". That grant is left as it is and logged: an id that names no agent
     * grants nothing, and a secret that silently opened to everyone would.
     * <p>
     * The same compare-and-set as {@link #grantAgent}, so a concurrent grant edit
     * is kept rather than overwritten. Best-effort per secret: one that cannot be
     * read or written is logged and the sweep goes on — the agent is already gone,
     * and a failure here must not fail its deletion.
     *
     * @param actor
     *            who deleted the agent, for the audit entry
     * @return the references whose grant no longer lists the agent
     */
    public List<String> revokeDeletedAgent(String agentId, String actor) {
        if (agentId == null || agentId.isBlank() || !secretProvider.isAvailable()) {
            return List.of();
        }
        List<String> tenants;
        try {
            tenants = secretProvider.listTenants();
        } catch (SecretProviderException e) {
            LOGGER.warnf("Could not list the vault's tenants to remove deleted agent '%s' from its grants: %s", sanitize(agentId),
                    sanitize(e.getMessage()));
            return List.of();
        }
        List<String> revoked = new ArrayList<>();
        for (String tenant : tenants) {
            List<SecretMetadata> secrets;
            try {
                secrets = secretProvider.listKeys(tenant);
            } catch (SecretProviderException e) {
                LOGGER.warnf("Could not list the secrets of tenant '%s' to remove deleted agent '%s' from their grants: %s",
                        sanitize(tenant), sanitize(agentId), sanitize(e.getMessage()));
                continue;
            }
            for (SecretMetadata metadata : secrets) {
                if (!listsAgent(metadata.allowedAgents(), agentId)) {
                    continue;
                }
                SecretReference secret = new SecretReference(tenant, metadata.keyName());
                try {
                    if (revokeFrom(secret, agentId, actor)) {
                        revoked.add(secret.toReferenceString());
                    }
                } catch (SecretNotFoundException e) {
                    // Deleted meanwhile: nothing left to clean.
                } catch (SecretProviderException | RuntimeException e) {
                    LOGGER.warnf("Could not remove deleted agent '%s' from the grant of %s: %s", sanitize(agentId),
                            sanitize(secret.toReferenceString()), sanitize(e.getMessage()));
                }
            }
        }
        if (!revoked.isEmpty()) {
            LOGGER.infof("Removed deleted agent '%s' from the grant of %d secret(s): %s", sanitize(agentId), revoked.size(),
                    sanitize(String.join(", ", revoked)));
        }
        return revoked;
    }

    /**
     * Whether a grant names {@code agentId} explicitly — a wildcard grant lists
     * nobody.
     */
    private static boolean listsAgent(List<String> allowedAgents, String agentId) {
        return !SecretMetadata.grantsAllAgents(allowedAgents) && allowedAgents.contains(agentId);
    }

    /**
     * One secret's revoke, re-read and retried on a conflict. False when nothing
     * was (or may be) removed.
     */
    private boolean revokeFrom(SecretReference secret, String agentId, String actor) throws SecretNotFoundException, SecretProviderException {
        GrantConflictException lastConflict = null;
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            List<String> current = secretProvider.getMetadata(secret).allowedAgents();
            if (!listsAgent(current, agentId)) {
                return false;
            }
            List<String> next = new ArrayList<>(current);
            next.removeIf(agentId::equals);
            if (next.isEmpty()) {
                LOGGER.infof("Deleted agent '%s' was the only agent granted %s; its id is left on the grant, because an empty grant "
                        + "means every agent. Narrow or delete the secret if nothing should use it.", sanitize(agentId),
                        sanitize(secret.toReferenceString()));
                return false;
            }
            try {
                GrantWrite write = secretProvider.updateGrant(secret, next, null, current);
                // As for an append: every node drops the cached grant, so the agent
                // just removed is refused at its next resolution.
                secretResolver.invalidateGrant(secret);
                audit(REVOKE_AUDIT_TASK_ID, secret, agentId, actor, "agent-delete", write);
                return true;
            } catch (GrantConflictException e) {
                lastConflict = e;
            }
        }
        throw lastConflict;
    }

    /**
     * Records who confirmed a secret's stored grant, in the log and in the audit
     * ledger. Never throws: the confirmation is written already.
     *
     * @param confirmed
     *            the secret with the two lists as they were confirmed
     * @param actor
     *            who confirmed it; null when the caller is not known
     * @param origin
     *            which call it was ({@code grant/accept},
     *            {@code accept-stored-grants}, {@code adopt-master-key})
     * @return false when the ledger did not take the entry
     */
    public boolean recordConfirmation(SecretMetadata confirmed, String actor, String origin) {
        SecretReference secret = new SecretReference(confirmed.tenantId(), confirmed.keyName());
        LOGGER.warnf("[SECURITY] The stored grant of %s was confirmed by '%s' (%s).", sanitize(secret.toReferenceString()),
                sanitize(actor != null ? actor : "unknown"), origin);
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("allowedAgents", SecretMetadata.canonicalGrant(confirmed.allowedAgents()));
        output.put("allowedHosts", confirmed.allowedHosts() == null ? List.of() : List.copyOf(confirmed.allowedHosts()));
        return submit(CONFIRM_AUDIT_TASK_ID, secret, null, actor, origin, output);
    }

    /**
     * Records one committed write of a secret's lists, in the log and in the audit
     * ledger: both lists as that write replaced them and as it stored them. Never
     * throws: the edit is written already.
     *
     * @return false when the ledger did not take the entry
     */
    public boolean recordGrantEdit(GrantWrite write, String actor, String origin) {
        SecretMetadata before = write.before();
        SecretMetadata after = write.after();
        SecretReference secret = new SecretReference(after.tenantId(), after.keyName());
        LOGGER.infof("The grant of %s was edited by '%s' (%s).", sanitize(secret.toReferenceString()),
                sanitize(actor != null ? actor : "unknown"), origin);
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("previousAllowedAgents", recorded(SecretMetadata.canonicalGrant(before.allowedAgents())));
        output.put("allowedAgents", recorded(SecretMetadata.canonicalGrant(after.allowedAgents())));
        output.put("previousAllowedHosts", recorded(before.allowedHosts()));
        output.put("allowedHosts", recorded(after.allowedHosts()));
        if (before.sendAsData() || after.sendAsData()) {
            output.put("previousSendAsData", before.sendAsData());
            output.put("sendAsData", after.sendAsData());
        }
        return submit(UPDATE_AUDIT_TASK_ID, secret, null, actor, origin, output);
    }

    /**
     * Records a write of a secret's lists that failed on the way, so that nobody
     * knows whether it is stored. Only what was asked for is recorded: a list read
     * afterwards may be another editor's. Never throws.
     *
     * @param allowedAgents
     *            the agent list the write carried; null when it carried none
     * @param allowedHosts
     *            the host list the write carried; null when it carried none
     */
    public void recordAttemptedGrantEdit(SecretReference secret, List<String> allowedAgents, List<String> allowedHosts, String actor,
                                         String origin) {
        LOGGER.warnf("An edit of the grant of %s by '%s' (%s) failed while it was written; whether it is stored is not known.",
                sanitize(secret.toReferenceString()), sanitize(actor != null ? actor : "unknown"), origin);
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("result", "attempted, outcome unknown");
        if (allowedAgents != null) {
            output.put("requestedAllowedAgents", recorded(SecretMetadata.canonicalGrant(allowedAgents)));
        }
        if (allowedHosts != null) {
            output.put("requestedAllowedHosts", recorded(allowedHosts));
        }
        submit(UPDATE_AUDIT_TASK_ID, secret, null, actor, origin, output);
    }

    /**
     * As {@link #recordAttemptedGrantEdit}, for a write of the permission to be
     * sent as data.
     */
    public void recordAttemptedSendAsDataEdit(SecretReference secret, boolean sendAsData, String actor, String origin) {
        LOGGER.warnf("An edit of the send-as-data permission of %s by '%s' (%s) failed while it was written; whether it is stored is not known.",
                sanitize(secret.toReferenceString()), sanitize(actor != null ? actor : "unknown"), origin);
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("result", "attempted, outcome unknown");
        output.put("requestedSendAsData", sendAsData);
        submit(UPDATE_AUDIT_TASK_ID, secret, null, actor, origin, output);
    }

    /** A list for the ledger; an entry that is not text is said in words. */
    private static List<String> recorded(List<String> list) {
        return list == null ? List.of() : list.stream().map(entry -> entry == null ? "(not text)" : entry).toList();
    }

    private static SecretMetadata withGrant(SecretMetadata metadata, List<String> grant) {
        return new SecretMetadata(metadata.tenantId(), metadata.keyName(), metadata.createdAt(), metadata.lastAccessedAt(),
                metadata.lastRotatedAt(), metadata.checksum(), metadata.description(), List.copyOf(grant), metadata.allowedHosts(),
                metadata.sendAsData());
    }

    private boolean audit(String taskId, SecretReference secret, String agentId, String actor, String origin, GrantWrite write) {
        Map<String, Object> output = new LinkedHashMap<>();
        output.put(AUDIT_TASK_ID.equals(taskId) ? "grantedAgentId" : "revokedAgentId", agentId);
        output.put("previousAllowedAgents", recorded(write.before().allowedAgents()));
        output.put("allowedAgents", recorded(write.after().allowedAgents()));
        return submit(taskId, secret, agentId, actor, origin, output);
    }

    /**
     * Hands an entry to the ledger. The change it records is stored already, so a
     * ledger that does not take it (its queue is full) changes no outcome: the
     * entry goes to the log instead and is counted.
     *
     * @return false when the ledger did not take it; true also when there is no
     *         ledger to take it
     */
    private boolean submit(String taskId, SecretReference secret, String agentId, String actor, String origin, Map<String, Object> output) {
        if (auditLedgerService == null || !auditLedgerService.isEnabled()) {
            return true;
        }
        String reason = "the ledger refused it";
        output.put("actor", actor != null ? actor : "unknown");
        try {
            Map<String, Object> input = new LinkedHashMap<>();
            input.put("secret", secret.toReferenceString());
            input.put("origin", origin);
            if (auditLedgerService.submit(new AuditEntry(UUID.randomUUID().toString(), null, agentId, null, actor, null, 0, taskId,
                    AUDIT_TASK_TYPE, 0, 0L, input, output, null, null, List.of(taskId), 0.0, Instant.now(), null, null))) {
                return true;
            }
        } catch (Exception e) {
            reason = e.toString();
        }
        auditLost.increment();
        LOGGER.warnf("[SECURITY] The audit ledger holds no %s entry for %s by '%s' (%s): %s. The entry: %s", taskId,
                sanitize(secret.toReferenceString()), sanitize(actor != null ? actor : "unknown"), origin, sanitize(reason),
                sanitize(asJson(output)));
        return false;
    }

    /**
     * The entry for the log, as JSON, so that no text in a list can look like
     * another field. Each list is cut by itself, so a long one hides no other; the
     * field {@code <list>Cut} then says so.
     */
    private static String asJson(Map<String, Object> output) {
        Map<String, Object> shown = new LinkedHashMap<>();
        output.forEach((field, value) -> {
            if (value instanceof List<?> list) {
                List<String> kept = withinLimit(list);
                shown.put(field, kept);
                if (!kept.equals(list)) {
                    shown.put(field + "Cut", "cut after " + MAX_LOGGED_LIST + " characters, " + list.size() + " entries in all");
                }
            } else {
                shown.put(field, value);
            }
        });
        try {
            return MAPPER.writeValueAsString(shown);
        } catch (JsonProcessingException e) {
            return "(cannot be written: " + e.getMessage() + ")"; // Strings and lists of strings: does not happen.
        }
    }

    private static List<String> withinLimit(List<?> list) {
        List<String> kept = new ArrayList<>();
        int room = MAX_LOGGED_LIST;
        for (Object entry : list) {
            String text = String.valueOf(entry);
            if (text.length() > room) {
                kept.add(text.substring(0, room));
                break;
            }
            kept.add(text);
            room -= text.length();
        }
        return kept;
    }
}
