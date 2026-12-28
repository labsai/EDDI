/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.feed;

/**
 * Whether a source reserves its text-and-data-mining rights, as declared under
 * the W3C TDM Reservation Protocol (TDMRep). The value is recorded and shown;
 * it does not by itself block anything.
 */
public enum TdmReservation {
    /** {@code tdm-reservation: 1}. */
    RESERVED,
    /** {@code tdm-reservation: 0}. */
    NOT_RESERVED,
    /** Nothing declared, or the declaration could not be read. */
    UNKNOWN
}
