/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

/**
 * Telling a document's hidden text from its visible text took too much work, so
 * the document is refused rather than passed on with hidden text in it. The
 * message never quotes the document.
 */
public class HiddenContentUndecidedException extends RuntimeException {

    public HiddenContentUndecidedException(String message) {
        super(message);
    }
}
