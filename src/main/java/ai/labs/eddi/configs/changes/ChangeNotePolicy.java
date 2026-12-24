/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes;

import ai.labs.eddi.secrets.sanitize.SecretScrubber;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.util.Locale;
import java.util.Map;

/**
 * The deployment's rules for change notes:
 * {@code eddi.config-changes.note.mode} ({@code off}, {@code optional} or
 * {@code required}) and {@code eddi.config-changes.note.max-length}.
 * <p>
 * A note is the author's own words, so it is cleaned of control characters,
 * refused rather than truncated when too long, and refused when it looks like a
 * credential. It is never templated.
 */
@ApplicationScoped
public class ChangeNotePolicy {

    public enum Mode {
        OFF, OPTIONAL, REQUIRED
    }

    /** Why a note was refused; the message is shown to the caller. */
    public static class NoteRejectedException extends Exception {
        public NoteRejectedException(String message) {
            super(message);
        }
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Mode mode;
    private final int maxLength;
    private final SecretScrubber secretScrubber;

    @Inject
    public ChangeNotePolicy(@ConfigProperty(name = "eddi.config-changes.note.mode", defaultValue = "optional") String mode,
            @ConfigProperty(name = "eddi.config-changes.note.max-length", defaultValue = "280") int maxLength, SecretScrubber secretScrubber) {
        this.mode = parseMode(mode);
        this.maxLength = maxLength > 0 ? maxLength : 280;
        this.secretScrubber = secretScrubber;
    }

    static Mode parseMode(String value) {
        if (value == null || value.isBlank()) {
            return Mode.OPTIONAL;
        }
        try {
            return Mode.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("eddi.config-changes.note.mode must be off, optional or required, not '" + value + "'", e);
        }
    }

    public Mode mode() {
        return mode;
    }

    public int maxLength() {
        return maxLength;
    }

    /**
     * The note to record.
     *
     * @param raw
     *            the note as given, already decoded; may be {@code null}
     * @param noteRequired
     *            whether this write must carry one in {@code required} mode
     * @return the cleaned note, or {@code null} when there is none or notes are
     *         {@code off}
     * @throws NoteRejectedException
     *             when the note is missing in {@code required} mode, too long, or
     *             looks like a credential
     */
    public String accept(String raw, boolean noteRequired) throws NoteRejectedException {
        String note = clean(raw);
        if (mode == Mode.OFF) {
            return null;
        }
        if (note == null) {
            if (mode == Mode.REQUIRED && noteRequired) {
                // The UIs recognise this refusal by its start, up to the bracket
                // (isMissingChangeNote in ui/packages/app-kit/src/lib/api-client.ts), ask for a
                // reason and send the request again. The refusal of a forwarded context in
                // ConfigChangeRequestFilter must keep a different wording after "header".
                throw new NoteRejectedException("This deployment requires a change note: send the X-EDDI-Change-Note header "
                        + "(percent-encoded UTF-8, at most " + maxLength + " characters)");
            }
            return null;
        }
        if (note.codePointCount(0, note.length()) > maxLength) {
            throw new NoteRejectedException("The change note is longer than " + maxLength + " characters");
        }
        if (looksLikeCredential(note)) {
            throw new NoteRejectedException("Change notes must not contain credentials");
        }
        return note;
    }

    /**
     * Control characters removed and whitespace trimmed; {@code null} when nothing
     * is left.
     */
    static String clean(String raw) {
        if (raw == null) {
            return null;
        }
        StringBuilder cleaned = new StringBuilder(raw.length());
        raw.codePoints().forEach(cp -> {
            if (Character.isISOControl(cp)) {
                cleaned.append(' ');
            } else if (!isInvisible(cp)) {
                cleaned.appendCodePoint(cp);
            }
        });
        String result = cleaned.toString().trim();
        return result.isEmpty() ? null : result;
    }

    /**
     * Zero-width and bidirectional formatting characters, and the Unicode line and
     * paragraph separators: invisible in the Manager, and able to make a note read
     * differently from what it holds.
     */
    private static boolean isInvisible(int codePoint) {
        int type = Character.getType(codePoint);
        return type == Character.FORMAT || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR;
    }

    private boolean looksLikeCredential(String note) {
        try {
            return secretScrubber.containsCredential(MAPPER.writeValueAsString(Map.of("note", note)));
        } catch (Exception e) {
            // containsCredential fails closed; so does this.
            return true;
        }
    }
}
