/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.tenancy.model;

import java.util.Set;

/**
 * A deployment's place in its tenant's agent limit while the deployment is
 * being recorded.
 *
 * @param check
 *            whether the reservation could be made; a refusal is always an
 *            accounting outage, because making a reservation checks no limit
 * @param token
 *            what releases it, or {@code null} when nothing was stored (no
 *            agent limit applies, or the store could not answer)
 * @param reservedBefore
 *            the agent ids whose reservations were made before this one and
 *            were still held at that moment
 */
public record AgentSlotReservation(QuotaCheckResult check, String token, Set<String> reservedBefore) {

    /** No agent limit applies: nothing was stored, nothing is to be released. */
    public static final AgentSlotReservation NOT_NEEDED = new AgentSlotReservation(QuotaCheckResult.OK, null, Set.of());

    public AgentSlotReservation {
        reservedBefore = Set.copyOf(reservedBefore);
    }

    public static AgentSlotReservation held(String token, Set<String> reservedBefore) {
        return new AgentSlotReservation(QuotaCheckResult.OK, token, reservedBefore);
    }

    public static AgentSlotReservation unavailable(QuotaCheckResult check) {
        return new AgentSlotReservation(check, null, Set.of());
    }

    public boolean isHeld() {
        return token != null;
    }
}
