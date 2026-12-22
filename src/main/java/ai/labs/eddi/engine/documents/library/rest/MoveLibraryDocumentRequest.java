/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.rest;

/**
 * Where a team document moves: {@code PUT
 * /documentlibrary/documents/{ref}/space}.
 *
 * @param team
 *            the team it moves to, {@code team:<path>} or the bare group path;
 *            the caller must be a member of it, or an administrator
 * @since 6.8.0
 */
public record MoveLibraryDocumentRequest(String team) {
}
