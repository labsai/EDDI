/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import com.fasterxml.jackson.databind.exc.InvalidFormatException;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.util.Locale;
import java.util.Objects;

/**
 * The typed settings of an email integration that do not fit the flat
 * {@code platformConfig} string map (email channel v3 plan §4): nested objects,
 * lists and maps. One object, {@code emailControl}, next to
 * {@code platformConfig} on {@link ChannelIntegrationConfiguration}.
 * <p>
 * <b>Growing it.</b> Every section is an optional nested object and every field
 * in it is optional, with its default applied by the reader
 * ({@link EmailChannelSettings}), never by the stored document. A later phase
 * adds a section or a field here and nothing else: a document stored before it
 * simply has no value, which reads as the default, so no migration is ever
 * needed. Stored documents are read leniently (an unknown field is ignored); a
 * REST or MCP write is strict, so a typo is a 400 rather than a setting that
 * silently does nothing.
 * <p>
 * <b>No secrets here</b>, as in {@code platformConfig}: a credential such as
 * the S/MIME signing certificate lives on a connection, and this object only
 * names it.
 * <p>
 * Valid on {@code channelType: "email"} only; any other integration that
 * carries it is refused with a 400. Validated by
 * {@link EmailChannelSettings#validate(ChannelIntegrationConfiguration)}.
 *
 * @since 6.7.0
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class EmailControl {

    private Smime smime;

    public EmailControl() {
    }

    public EmailControl(Smime smime) {
        this.smime = smime;
    }

    /** S/MIME signing of the mail the integration sends (plan §6.2). */
    public Smime getSmime() {
        return smime;
    }

    public void setSmime(Smime smime) {
        this.smime = smime;
    }

    /** A deep copy: changing the copy never changes this object. */
    public EmailControl copy() {
        return new EmailControl(smime == null ? null : new Smime(smime.getSign(), smime.getConnection(), smime.getMinimumKey()));
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof EmailControl other && Objects.equals(smime, other.smime);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(smime);
    }

    /**
     * {@code emailControl.smime}: whether mail the integration sends through its
     * own SMTP is S/MIME-signed, and with which certificate.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Smime {

        private SignMode sign;
        private String connection;
        private MinimumKey minimumKey;

        public Smime() {
        }

        public Smime(SignMode sign, String connection) {
            this(sign, connection, null);
        }

        public Smime(SignMode sign, String connection, MinimumKey minimumKey) {
            this.sign = sign;
            this.connection = connection;
            this.minimumKey = minimumKey;
        }

        /**
         * {@code true} (the default when absent), {@code "required"} or {@code false} —
         * see {@link SignMode}.
         */
        public SignMode getSign() {
            return sign;
        }

        public void setSign(SignMode sign) {
            this.sign = sign;
        }

        /**
         * The name of a connection of auth type {@code SMIME_SIGNING} that holds the
         * certificate and its key.
         */
        public String getConnection() {
            return connection;
        }

        public void setConnection(String connection) {
            this.connection = connection;
        }

        /**
         * The weakest signing key accepted: {@code "any"} (the default when absent:
         * every key accepted before this field existed) or {@code "strong"} (RSA of at
         * least 3072 bits, or an elliptic curve of at least 384 bits — P-384, P-521). A
         * certificate below it counts as unusable, like an expired one: under
         * {@code sign: true} the mail goes out unsigned, under {@code required} it is
         * held. See {@link MinimumKey}.
         */
        public MinimumKey getMinimumKey() {
            return minimumKey;
        }

        public void setMinimumKey(MinimumKey minimumKey) {
            this.minimumKey = minimumKey;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Smime other && sign == other.sign && Objects.equals(connection, other.connection)
                    && minimumKey == other.minimumKey;
        }

        @Override
        public int hashCode() {
            return Objects.hash(sign, connection, minimumKey);
        }
    }

    /**
     * {@code emailControl.smime.minimumKey}: the weakest key the signing
     * certificate may have. On the wire {@code "any"} or {@code "strong"}
     * (case-insensitive).
     * <p>
     * <b>Strict on write, lenient on read</b>, like {@link SignMode}: a REST or MCP
     * write with any other value is a 400, while a stored document holding one
     * still loads and reads it as {@link #STRONG}, with a warning. A floor that
     * cannot be read is kept, not dropped: the worst case is mail that goes out
     * unsigned (or is held under {@code sign: required}) until the integration is
     * saved again, never a signature the owner asked to refuse.
     */
    @JsonDeserialize(using = MinimumKeyDeserializer.class)
    public enum MinimumKey {
        /**
         * Every RSA or EC key accepted before this setting existed. The default. P-256
         * and RSA below 3072 bits still raise the save warning
         * {@code email.smime-weak-key}.
         */
        ANY,
        /**
         * RSA of at least 3072 bits, or an elliptic curve of at least 384 bits (P-384,
         * P-521). A weaker certificate cannot sign.
         */
        STRONG;

        /** The JSON value: {@code "any"} or {@code "strong"}. */
        @JsonValue
        public String jsonValue() {
            return name().toLowerCase(Locale.ROOT);
        }

        /**
         * Reads {@code "any"} or {@code "strong"} (case-insensitive).
         *
         * @throws IllegalArgumentException
         *             for anything else, naming the accepted values
         */
        public static MinimumKey fromJson(Object value) {
            if (value instanceof String text) {
                switch (text.trim().toLowerCase(Locale.ROOT)) {
                    case "any" :
                        return ANY;
                    case "strong" :
                        return STRONG;
                    default :
                        break;
                }
            }
            throw new IllegalArgumentException("emailControl.smime.minimumKey must be \"any\" or \"strong\".");
        }
    }

    /**
     * {@code emailControl.smime.sign}. On the wire a JSON {@code true},
     * {@code false} or the string {@code "required"}; the strings {@code "true"}
     * and {@code "false"} are read too, and written back as booleans.
     * <p>
     * <b>Strict on write, lenient on read</b>, like the rest of this object: a REST
     * or MCP write with any other value is a 400 (the strict configuration mapper),
     * while a stored document that holds one — written by a later version, or by
     * hand — still loads, reading it as {@link #TRUE} with a warning, so one bad
     * value never makes the whole integration unloadable.
     */
    @JsonDeserialize(using = SignModeDeserializer.class)
    public enum SignMode {
        /**
         * Sign when a signing connection is configured; without one the mail goes out
         * unsigned (the save warns). The default.
         */
        TRUE,
        /**
         * Never send unsigned: a missing, expired or mismatched certificate holds the
         * mail and tells the owners.
         */
        REQUIRED,
        /** Never sign. */
        FALSE;

        /** The JSON value: {@code true}, {@code false} or {@code "required"}. */
        @JsonValue
        public Object jsonValue() {
            return switch (this) {
                case TRUE -> Boolean.TRUE;
                case FALSE -> Boolean.FALSE;
                case REQUIRED -> "required";
            };
        }

        /**
         * Reads {@code true}, {@code false}, {@code "true"}, {@code "false"} or
         * {@code "required"} (case-insensitive).
         *
         * <p>
         * Also the delegating creator, which is how Jackson 3 reads the value: since
         * Quarkus 4 the REST layer binds bodies with Jackson 3, which ignores the
         * Jackson 2 {@code @JsonDeserialize} above. Jackson 2 still uses that
         * deserializer, which takes precedence over a creator, so the lenient read of
         * stored documents is unchanged. Over REST an unknown value never gets this
         * far: the strict Jackson 2 pre-parse answers 400 first.
         *
         * @throws IllegalArgumentException
         *             for anything else, naming the accepted values
         */
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        public static SignMode fromJson(Object value) {
            if (value instanceof Boolean flag) {
                return flag ? TRUE : FALSE;
            }
            if (value instanceof String text) {
                switch (text.trim().toLowerCase(Locale.ROOT)) {
                    case "true" :
                        return TRUE;
                    case "false" :
                        return FALSE;
                    case "required" :
                        return REQUIRED;
                    default :
                        break;
                }
            }
            throw new IllegalArgumentException("emailControl.smime.sign must be true, false or \"required\".");
        }
    }

    /**
     * Reads {@link MinimumKey}: an unknown value fails on the strict mapper (400)
     * and reads as {@link MinimumKey#STRONG}, logged, on every other.
     */
    static final class MinimumKeyDeserializer extends StdDeserializer<MinimumKey> {

        private static final Logger LOGGER = Logger.getLogger(MinimumKeyDeserializer.class);

        MinimumKeyDeserializer() {
            super(MinimumKey.class);
        }

        @Override
        public MinimumKey deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            boolean string = parser.currentToken() == JsonToken.VALUE_STRING;
            String value = parser.getText();
            if (!string) {
                parser.skipChildren();
            }
            try {
                return MinimumKey.fromJson(string ? value : null);
            } catch (IllegalArgumentException e) {
                if (context.isEnabled(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)) {
                    throw InvalidFormatException.from(parser, e.getMessage(), value, MinimumKey.class);
                }
                LOGGER.warnf("emailControl.smime.minimumKey holds an unknown value; reading it as \"strong\". "
                        + "Save the integration again to correct it.");
                return MinimumKey.STRONG;
            }
        }
    }

    /**
     * Reads {@link SignMode}. An unknown value fails on a mapper that fails on
     * unknown properties — the strict mapper of REST and MCP writes
     * ({@code StrictConfigurationParser}), which answers 400 — and reads as
     * {@link SignMode#TRUE}, logged, on every other: the persistence mappers, ZIP
     * import and sync.
     */
    static final class SignModeDeserializer extends StdDeserializer<SignMode> {

        private static final Logger LOGGER = Logger.getLogger(SignModeDeserializer.class);

        SignModeDeserializer() {
            super(SignMode.class);
        }

        @Override
        public SignMode deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            JsonToken token = parser.currentToken();
            Object value;
            if (token == JsonToken.VALUE_TRUE || token == JsonToken.VALUE_FALSE) {
                value = parser.getBooleanValue();
            } else if (token == JsonToken.VALUE_STRING) {
                value = parser.getText();
            } else {
                value = parser.getText();
                parser.skipChildren();
            }
            try {
                return SignMode.fromJson(value);
            } catch (IllegalArgumentException e) {
                if (context.isEnabled(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)) {
                    throw InvalidFormatException.from(parser, e.getMessage(), value, SignMode.class);
                }
                LOGGER.warnf("emailControl.smime.sign holds an unknown value; reading it as true (sign when a certificate is configured). "
                        + "Save the integration again to correct it.");
                return SignMode.TRUE;
            }
        }
    }
}
