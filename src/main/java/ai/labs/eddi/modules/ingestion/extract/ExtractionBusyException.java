/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

/**
 * A file was not read, for a reason that says nothing about the file: no
 * extraction thread came free in time, or nobody waits for the result any more.
 * It may be tried again.
 */
public class ExtractionBusyException extends RuntimeException {

    public ExtractionBusyException(String message) {
        super(message);
    }
}
