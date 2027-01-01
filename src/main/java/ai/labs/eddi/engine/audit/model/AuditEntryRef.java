/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.model;

import java.time.Instant;

/**
 * The fields of a stored audit entry that identify it and prove its integrity,
 * without its content: what an audit checkpoint is computed from. Reading these
 * alone keeps a scan over a period of the ledger from loading every prompt and
 * response in it.
 *
 * @param id
 *            the entry's id
 * @param conversationId
 *            its conversation, or null
 * @param sequence
 *            its chain position, or {@link AuditEntry#UNSEQUENCED}
 * @param timestamp
 *            when the recorded event happened
 * @param hmac
 *            its HMAC, or null for an unsigned entry
 * @param agentSignature
 *            its agent signature, or null
 * @since 6.8.0
 */
public record AuditEntryRef(String id, String conversationId, long sequence, Instant timestamp, String hmac, String agentSignature) {

    public static AuditEntryRef of(AuditEntry entry) {
        return new AuditEntryRef(entry.id(), entry.conversationId(), entry.sequence(), entry.timestamp(), entry.hmac(), entry.agentSignature());
    }
}
