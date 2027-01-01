/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.connections;

/**
 * The stored ingestion source a background run reads for. Names it only:
 * {@link ConnectionResolver#resolveForIngestion} looks the source up again, so
 * a caller cannot say whose account to use.
 */
public record IngestionSourceRef(String knowledgeBaseId, String sourceId) {
}
