/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

import ai.labs.eddi.engine.health.report.HealthMessage;
import ai.labs.eddi.engine.health.report.HealthMessageCode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A hint while it is put together: the English sentence and its translatable
 * parts, kept side by side so the two cannot drift apart.
 *
 * @param text
 *            what {@code Measure.hint} carries
 * @param messages
 *            what {@code Measure.hintMessages} carries, in the order of the
 *            text
 */
record HealthHint(String text, List<HealthMessage> messages) {

    static HealthHint of(HealthMessageCode code, String text) {
        return new HealthHint(text, List.of(HealthMessage.of(code)));
    }

    static HealthHint of(HealthMessageCode code, Map<String, Object> params, String text) {
        return new HealthHint(text, List.of(HealthMessage.of(code, params)));
    }

    /**
     * {@code first} followed by {@code next}; either may be {@code null}.
     *
     * @param separator
     *            what joins the English sentences
     */
    static HealthHint join(HealthHint first, String separator, HealthHint next) {
        if (first == null) {
            return next;
        }
        if (next == null) {
            return first;
        }
        List<HealthMessage> messages = new ArrayList<>(first.messages());
        messages.addAll(next.messages());
        return new HealthHint(first.text() + separator + next.text(), List.copyOf(messages));
    }

    static String textOf(HealthHint hint) {
        return hint == null ? null : hint.text();
    }

    static List<HealthMessage> messagesOf(HealthHint hint) {
        return hint == null ? null : hint.messages();
    }
}
