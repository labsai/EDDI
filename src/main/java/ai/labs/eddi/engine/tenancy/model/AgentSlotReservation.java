/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.tenancy.model;

import java.util.Map;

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
 *            the reservations made before this one and still held at that
 *            moment, token to agent id
 */
public record AgentSlotReservation(QuotaCheckResult check, String token, Map<String, String> reservedBefore) {

    /** No agent limit applies: nothing was stored, nothing is to be released. */
    public static final AgentSlotReservation NOT_NEEDED = new AgentSlotReservation(QuotaCheckResult.OK, null, Map.of());

    public AgentSlotReservation {
        reservedBefore = Map.copyOf(reservedBefore);
    }

    public static AgentSlotReservation held(String token, Map<String, String> reservedBefore) {
        return new AgentSlotReservation(QuotaCheckResult.OK, token, reservedBefore);
    }

    public static AgentSlotReservation unavailable(QuotaCheckResult check) {
        return new AgentSlotReservation(check, null, Map.of());
    }

    public boolean isHeld() {
        return token != null;
    }
}
