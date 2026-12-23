/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.rest;

/**
 * Puts a file of one of the caller's own conversations into the caller's
 * personal library ({@code POST /documentlibrary/documents}).
 * <p>
 * Not a configuration body: it is not in a {@code configs.<area>.model}
 * package, so {@code StrictConfigurationBodyInterceptor} does not grade it and
 * an unknown key is ignored, as for every other request body that is not a
 * configuration.
 *
 * @param conversationId
 *            the conversation the file was uploaded to; it must be the caller's
 *            own
 * @param storageRef
 *            the file, as that conversation's attachment listing shows it
 * @param scope
 *            {@code self} (only the conversation's agent sees it; the default)
 *            or {@code global} (all of the caller's agents), within
 *            {@code eddi.documents.library.allowed-scopes}
 * @param title
 *            the title to save it under; blank for the file name. At most 200
 *            characters are kept; control characters are dropped
 * @param team
 *            a team space ({@code team:<path>}) to add the file to that team's
 *            library instead of the personal one: the caller must be a verified
 *            member, and this request is their own confirmation; {@code scope}
 *            is then ignored
 * @since 6.8.0
 */
public record AddLibraryDocumentRequest(String conversationId, String storageRef, String scope, String title, String team) {
}
