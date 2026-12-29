/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.reply;

import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.modules.output.model.OutputItem;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Reads what a reply is made of from a conversation's outputs — the same
 * outputs whether they come from a turn's completion callback or from the
 * stored conversation, so a reply rebuilt after a crash is the reply that would
 * have been sent (email plan §12).
 * <p>
 * A mail's step is the output whose {@code context.mail.messageId} is the
 * mail's Message-ID (or, for a mail the ledger keys otherwise, the output whose
 * {@code context.mail.ledgerKey} is that key): the inbound processor puts the
 * mail map into the turn's context, so the step carries, in conversation
 * memory, the facts the reply needs — subject, threading ids, the
 * authentication verdict — and the ledger never stores any of them.
 */
public final class EmailReplyThread {

    /** The context key the inbound processor writes the mail map under. */
    static final String MAIL_KEY = "mail";

    /**
     * In the mail map of a mail whose ledger row is not keyed on its Message-ID:
     * the row's key.
     */
    public static final String LEDGER_KEY = "ledgerKey";

    private EmailReplyThread() {
    }

    /**
     * Whether {@code mail}, a step's mail map, is the mail of the ledger row keyed
     * {@code key} ({@code LedgerEntry#messageId}).
     */
    public static boolean isMail(Map<String, Object> mail, String key) {
        Object ledgerKey = mail == null ? null : mail.get(LEDGER_KEY);
        return mail != null && key != null && key.equals(ledgerKey != null ? ledgerKey : mail.get("messageId"));
    }

    /**
     * The index of the last output that carries the mail of the ledger row keyed
     * {@code messageId}, or -1.
     */
    public static int mailStep(List<? extends Map<String, Object>> outputs, String messageId) {
        if (outputs == null || messageId == null) {
            return -1;
        }
        for (int i = outputs.size() - 1; i >= 0; i--) {
            Map<String, Object> mail = mailOf(outputs.get(i));
            if (isMail(mail, messageId)) {
                return i;
            }
        }
        return -1;
    }

    /** The mail map of one output's context, or null. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> mailOf(Map<String, Object> output) {
        if (output == null || !(output.get("context") instanceof Map<?, ?> context)) {
            return null;
        }
        Object mail = context.get(MAIL_KEY);
        return mail instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
    }

    /**
     * The reply to the mail of step {@code step}: the text of every output after
     * the previous mail's step up to and including this one. For the first mail of
     * a conversation that includes what the {@code CONVERSATION_START} turn said;
     * for later mail it is the mail's own turn.
     */
    public static String replyText(List<? extends Map<String, Object>> outputs, int step) {
        if (outputs == null || step < 0 || step >= outputs.size()) {
            return "";
        }
        int from = replyStart(outputs, step);
        List<String> parts = new ArrayList<>();
        for (int i = from; i <= step; i++) {
            String text = textOf(outputs.get(i));
            if (!text.isBlank()) {
                parts.add(text.strip());
            }
        }
        return String.join("\n\n", parts);
    }

    /**
     * The first output {@link #replyText} joins for the mail of step {@code step}:
     * the one after the previous mail's step, or 0. The outputs from there up to
     * {@code step} are what the reply to that mail is made of.
     */
    public static int replyStart(List<? extends Map<String, Object>> outputs, int step) {
        for (int i = Math.min(step, outputs.size()) - 1; i >= 0; i--) {
            if (mailOf(outputs.get(i)) != null) {
                return i + 1;
            }
        }
        return 0;
    }

    /**
     * The text of one output: its {@code output} items (strings, text items, or
     * their stored map form), else its {@code output:text:*} keys; empty when it
     * has none. The same two shapes the Slack channel reads. What the model said
     * ahead of a gated tool call ({@link MemoryKeys#HITL_NARRATION_OUTPUT_KEY}) is
     * left out: it can name the tool and its arguments.
     */
    public static String textOf(Map<String, Object> output) {
        if (output == null) {
            return "";
        }
        List<String> texts = new ArrayList<>();
        if (output.get("output") instanceof List<?> items) {
            List<?> narration = output.get(MemoryKeys.HITL_NARRATION_OUTPUT_KEY) instanceof List<?> positions ? positions : List.of();
            for (int i = 0; i < items.size(); i++) {
                Object item = items.get(i);
                int position = i;
                if (item instanceof String s) {
                    // Numbers may come back from the store as another type than Integer.
                    if (narration.stream().noneMatch(n -> n instanceof Number number && number.intValue() == position)) {
                        texts.add(s);
                    }
                } else if (item instanceof OutputItem outputItem && outputItem.toString() != null) {
                    texts.add(outputItem.toString());
                } else if (item instanceof Map<?, ?> map && map.get("text") instanceof String s) {
                    texts.add(s);
                }
            }
        }
        if (texts.isEmpty()) {
            for (Map.Entry<String, Object> entry : output.entrySet()) {
                if (entry.getKey() != null && entry.getKey().startsWith("output:text:")) {
                    if (entry.getValue() instanceof String s) {
                        texts.add(s);
                    } else if (entry.getValue() instanceof List<?> list) {
                        for (Object item : list) {
                            if (item instanceof String s) {
                                texts.add(s);
                            } else if (item instanceof Map<?, ?> map && map.get("text") instanceof String s) {
                                texts.add(s);
                            }
                        }
                    }
                }
            }
        }
        texts.removeIf(text -> text == null || text.isBlank());
        return String.join("\n", texts);
    }

    /** The text of the last output, or empty. */
    public static String lastText(List<? extends Map<String, Object>> outputs) {
        return outputs == null || outputs.isEmpty() ? "" : textOf(outputs.get(outputs.size() - 1));
    }
}
