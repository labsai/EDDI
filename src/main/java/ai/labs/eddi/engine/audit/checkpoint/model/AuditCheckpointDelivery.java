/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint.model;

/**
 * One checkpoint handed to one publication sink.
 * <p>
 * <strong>A delivery queue entry, never evidence.</strong> It records what this
 * deployment sent, so the next pass knows where to continue. It is not part of
 * any signed statement, it proves nothing about the checkpoint, and it never
 * counts as coverage: whoever can write to the checkpoint store can write here
 * too. What a receiver holds is the evidence.
 *
 * @param sink
 *            name of the sink ({@code log}, {@code webhook})
 * @param number
 *            the checkpoint's number
 * @param hash
 *            SHA-256 of the checkpoint's statement as it was delivered, as hex.
 *            A stored checkpoint of this number with another hash was not
 *            delivered
 * @param deliveredAt
 *            when the sink accepted it, epoch milliseconds
 * @since 6.8.0
 */
public record AuditCheckpointDelivery(String sink, long number, String hash, long deliveredAt) {
}
