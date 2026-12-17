/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.rest;

import java.util.List;

/**
 * One page of the caller's library.
 *
 * @param items
 *            the documents of this page, most recently opened first
 * @param offset
 *            the offset this page starts at, as applied (a negative one reads
 *            as 0)
 * @param limit
 *            the page size, as applied (clamped to
 *            {@code eddi.rest.listing.max-limit})
 * @param total
 *            how many documents match in all
 * @since 6.8.0
 */
public record LibraryDocumentPage(List<LibraryDocumentView> items, int offset, int limit, long total) {

    public LibraryDocumentPage {
        items = items == null ? List.of() : List.copyOf(items);
    }
}
