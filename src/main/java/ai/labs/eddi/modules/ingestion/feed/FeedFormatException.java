/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.feed;

/**
 * The response is not an RSS or Atom feed (an HTML page, JSON, a broken
 * compressed body). Distinct from an empty feed, so that a source that stopped
 * being a feed is not read as one with no items.
 */
public class FeedFormatException extends Exception {

    private static final long serialVersionUID = 1L;

    public FeedFormatException(String message) {
        super(message);
    }
}
