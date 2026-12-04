/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.attachments;

/**
 * Test-only access to {@link EgressGate.ClearedFile}'s package-private
 * constructor, for wire-format tests of the senders. Production code gets
 * cleared files from {@link EgressGate#clear} only.
 */
public final class ClearedFiles {

    private ClearedFiles() {
    }

    public static EgressGate.ClearedFile of(String displayName, String mimeType, byte[] bytes) {
        return new EgressGate.ClearedFile(displayName, mimeType, bytes, null);
    }
}
