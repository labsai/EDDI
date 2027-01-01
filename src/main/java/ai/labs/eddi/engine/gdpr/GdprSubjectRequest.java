/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.gdpr;

/**
 * The request body of the body-addressed GDPR routes
 * ({@link IRestGdprSubjectAdmin}): the data subject's user id, exactly as it is
 * stored.
 *
 * @param userId
 *            the user id, any characters
 */
public record GdprSubjectRequest(String userId) {
}
