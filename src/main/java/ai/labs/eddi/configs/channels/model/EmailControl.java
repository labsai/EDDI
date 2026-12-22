/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
 * <p>
 * <b>Sender roles</b> (phase C5): {@link #getSenderRoles()} says who a sender
 * is, {@link #getRolePolicies()} what a role may reach. A role can only
 * <em>narrow</em> what the integration and its targets already allow; see
 * {@link EmailSenderRoles}.
 * <p>
 * <b>Send-out</b> (phase C6): {@link #getSendOut()} and
 * {@link #getInternalDomains()}; see {@link EmailSendOut}.
 *
 * @since 6.7.0
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class EmailControl {

    private Smime smime;
    private ReplyReview replyReview;
    private List<String> internalDomains;
    private OnRefused onRefused;
    private Review review;
    private List<SenderRole> senderRoles;
    private Map<String, RolePolicy> rolePolicies;
    private SendOut sendOut;

    public EmailControl() {
    }

    public EmailControl(Smime smime) {
        this.smime = smime;
    }

    public EmailControl(Smime smime, ReplyReview replyReview, List<String> internalDomains) {
        this.smime = smime;
        this.replyReview = replyReview;
        this.internalDomains = internalDomains;
    }

    public EmailControl(Smime smime, OnRefused onRefused, Review review) {
        this(smime, onRefused, review, null, null, null, null);
    }

    public EmailControl(Smime smime, OnRefused onRefused, Review review, List<SenderRole> senderRoles, Map<String, RolePolicy> rolePolicies) {
        this(smime, onRefused, review, null, null, senderRoles, rolePolicies);
    }

    public EmailControl(Smime smime, OnRefused onRefused, Review review, ReplyReview replyReview, List<String> internalDomains) {
        this(smime, onRefused, review, replyReview, internalDomains, null, null);
    }

    public EmailControl(Smime smime, OnRefused onRefused, Review review, ReplyReview replyReview, List<String> internalDomains,
            List<SenderRole> senderRoles, Map<String, RolePolicy> rolePolicies) {
        this.smime = smime;
        this.onRefused = onRefused;
        this.review = review;
        this.replyReview = replyReview;
        this.internalDomains = internalDomains;
        this.senderRoles = senderRoles;
        this.rolePolicies = rolePolicies;
    }

    public EmailControl(List<SenderRole> senderRoles, Map<String, RolePolicy> rolePolicies, SendOut sendOut, List<String> internalDomains) {
        this.senderRoles = senderRoles;
        this.rolePolicies = rolePolicies;
        this.sendOut = sendOut;
        this.internalDomains = internalDomains;
    }

    /**
     * A copy of this control with the roles and policies of {@code roles} (which
     * may be {@code null}: none), every other setting kept — so an edit of the
     * roles never drops the send-out settings, nor the other way round.
     */
    public EmailControl withRolesOf(EmailControl roles) {
        EmailControl copy = copy();
        copy.senderRoles = roles == null ? null : roles.copy().senderRoles;
        copy.rolePolicies = roles == null ? null : roles.copy().rolePolicies;
        return copy;
    }

    /**
     * A copy of this control with the send-out settings and the internal domains
     * given (either may be {@code null}), every other setting kept.
     */
    public EmailControl withSendOut(SendOut sendOut, List<String> internalDomains) {
        EmailControl copy = copy();
        copy.sendOut = copyOf(sendOut);
        copy.internalDomains = internalDomains == null ? null : new ArrayList<>(internalDomains);
        return copy;
    }

    /**
     * Send-out to third parties (email plan v3 §10): which addresses a send-out
     * agent may mail, and how each send is approved. {@code null}: off.
     */
    public SendOut getSendOut() {
        return sendOut;
    }

    public void setSendOut(SendOut sendOut) {
        this.sendOut = sendOut;
    }

    /** Whether nothing is set at all. */
    @JsonIgnore
    public boolean isEmpty() {
        return !isActive() && sendOut == null && smime == null && onRefused == null && review == null && replyReview == null
                && (internalDomains == null || internalDomains.isEmpty());
    }

    /**
     * {@code emailControl.replyReview} (plan §8.2, conversation mode): which
     * replies wait for a person to approve, reject or edit them before they are
     * sent. Absent reads as {@link ReplyReview#NEVER}.
     */
    public ReplyReview getReplyReview() {
        return replyReview;
    }

    public void setReplyReview(ReplyReview replyReview) {
        this.replyReview = replyReview;
    }

    /**
     * {@code emailControl.internalDomains}: domain patterns ({@code example.com},
     * {@code *.example.com}) whose addresses count as internal, for
     * {@code replyReview: external} (plan §8.2).
     */
    public List<String> getInternalDomains() {
        return internalDomains;
    }

    public void setInternalDomains(List<String> internalDomains) {
        this.internalDomains = internalDomains;
    }

    /** S/MIME signing of the mail the integration sends (plan §6.2). */
    public Smime getSmime() {
        return smime;
    }

    public void setSmime(Smime smime) {
        this.smime = smime;
    }

    /**
     * What happens to mail EDDI would refuse for a reviewable reason (plan §7.1):
     * dropped, or held for a reviewer.
     */
    public OnRefused getOnRefused() {
        return onRefused;
    }

    public void setOnRefused(OnRefused onRefused) {
        this.onRefused = onRefused;
    }

    /** How held mail is reviewed: expiry, caps and who decides (plan §7.1). */
    public Review getReview() {
        return review;
    }

    public void setReview(Review review) {
        this.review = review;
    }

    /** A deep copy: changing the copy never changes this object. */
    public EmailControl copy() {
        EmailControl copy = new EmailControl(smime == null ? null : new Smime(smime.getSign(), smime.getConnection(), smime.getMinimumKey()),
                onRefused == null ? null : new OnRefused(onRefused.getNotAllowlisted(), onRefused.getUnauthenticated(), onRefused.getNotAddressed()),
                review == null
                        ? null
                        : new Review(review.getExpiry(), review.getMaxHeldPerDay(), review.getMaxHeldPerSenderDomainPerDay(),
                                review.getReviewers() == null ? null : new ArrayList<>(review.getReviewers())),
                replyReview, internalDomains == null ? null : new ArrayList<>(internalDomains),
                copyRoles(senderRoles), copyPolicies(rolePolicies));
        copy.sendOut = copyOf(sendOut);
        return copy;
    }

    private static SendOut copyOf(SendOut sendOut) {
        return sendOut == null
                ? null
                : new SendOut(sendOut.enabled(), sendOut.outboundRecipients() == null ? null : new ArrayList<>(sendOut.outboundRecipients()),
                        sendOut.approveExternal(), sendOut.approveInternal(), sendOut.maxPerDay(), sendOut.copyRequester(),
                        sendOut.allowReplies(), sendOut.replyWindow());
    }

    private static List<SenderRole> copyRoles(List<SenderRole> roles) {
        if (roles == null) {
            return null;
        }
        List<SenderRole> copy = new ArrayList<>(roles.size());
        for (SenderRole role : roles) {
            copy.add(role == null ? null : new SenderRole(role.role(), role.senders() == null ? null : new ArrayList<>(role.senders())));
        }
        return copy;
    }

    private static Map<String, RolePolicy> copyPolicies(Map<String, RolePolicy> policies) {
        if (policies == null) {
            return null;
        }
        Map<String, RolePolicy> copy = new LinkedHashMap<>();
        policies.forEach((name, policy) -> copy.put(name,
                policy == null
                        ? null
                        : new RolePolicy(policy.targets() == null ? null : new ArrayList<>(policy.targets()),
                                policy.tools() == null ? null : new ArrayList<>(policy.tools()), policy.approvalPolicy(), policy.sendOut(),
                                policy.maxTurnsPerSenderPerDay())));
        return copy;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof EmailControl other && Objects.equals(smime, other.smime) && Objects.equals(onRefused, other.onRefused)
                && Objects.equals(review, other.review) && replyReview == other.replyReview && Objects.equals(internalDomains, other.internalDomains)
                && Objects.equals(senderRoles, other.senderRoles) && Objects.equals(rolePolicies, other.rolePolicies)
                && Objects.equals(sendOut, other.sendOut);
    }

    @Override
    public int hashCode() {
        return Objects.hash(smime, onRefused, review, replyReview, internalDomains, senderRoles, rolePolicies, sendOut);
    }

    /**
     * {@code emailControl.replyReview}: which replies of a conversation-mode
     * integration wait for review before they are sent (plan §8.2).
     * <p>
     * <b>Strict on write, lenient on read</b>, like {@link SignMode}, except that a
     * stored value EDDI does not know reads as {@link #ALWAYS}: a setting that
     * cannot be read must not let a reply out unreviewed.
     */
    @JsonDeserialize(using = ReplyReviewDeserializer.class)
    public enum ReplyReview {
        /** No reply waits. The default. */
        NEVER("never"),
        /** Every reply waits. */
        ALWAYS("always"),
        /**
         * The reply to a sender's first mail to the target waits (no earlier answered
         * mail from that address; an unauthenticated sender is always new).
         */
        FIRST_CONTACT("firstContact"),
        /**
         * A reply whose recipient is outside {@code internalDomains} waits; with no
         * internal domains, every reply. Under {@code replyAudience: thread} a reply
         * also waits when the mail names an address outside {@code internalDomains} in
         * To or Cc (other than the mailbox itself), since it can be copied to it.
         */
        EXTERNAL("external");

        private final String json;

        ReplyReview(String json) {
            this.json = json;
        }

        /** The JSON value. */
        @JsonValue
        public String json() {
            return json;
        }

        /**
         * The mode named {@code value} (case-insensitive).
         *
         * <p>
         * Also the delegating creator, which is how Jackson 3 (the REST layer's binder)
         * reads the value, as {@link SignMode#fromJson} does; Jackson 2 keeps its
         * {@code @JsonDeserialize} deserializer.
         *
         * @throws IllegalArgumentException
         *             for anything else, naming the accepted values
         */
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        public static ReplyReview fromJson(Object value) {
            if (value instanceof String text) {
                for (ReplyReview mode : values()) {
                    if (mode.json.equalsIgnoreCase(text.trim())) {
                        return mode;
                    }
                }
            }
            throw new IllegalArgumentException("emailControl.replyReview must be never, always, firstContact or external.");
        }
    }

    /**
     * Reads {@link ReplyReview}: an unknown value fails on the strict write mapper
     * (a 400) and reads as {@link ReplyReview#ALWAYS}, logged, on every other.
     */
    static final class ReplyReviewDeserializer extends StdDeserializer<ReplyReview> {

        private static final Logger LOGGER = Logger.getLogger(ReplyReviewDeserializer.class);

        ReplyReviewDeserializer() {
            super(ReplyReview.class);
        }

        @Override
        public ReplyReview deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            JsonToken token = parser.currentToken();
            Object value = parser.getText();
            if (token != JsonToken.VALUE_STRING) {
                parser.skipChildren();
            }
            try {
                return ReplyReview.fromJson(value);
            } catch (IllegalArgumentException e) {
                if (context.isEnabled(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)) {
                    throw InvalidFormatException.from(parser, e.getMessage(), value, ReplyReview.class);
                }
                LOGGER.warnf("emailControl.replyReview holds an unknown value; reading it as always (every reply waits for review). "
                        + "Save the integration again to correct it.");
                return ReplyReview.ALWAYS;
            }
        }
    }

    /**
     * {@code emailControl.onRefused}: per reviewable refusal, {@code "drop"} (the
     * default) or {@code "review"}. Strings, not an enum, so a stored value EDDI
     * does not know reads as {@code drop} instead of making the document
     * unloadable; a write with one is refused by
     * {@link EmailChannelSettings#validate}.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class OnRefused {

        /** Drop the mail (today's behaviour, the default). */
        public static final String DROP = "drop";
        /** Hold it for a reviewer. */
        public static final String REVIEW = "review";

        private String notAllowlisted;
        private String unauthenticated;
        private String notAddressed;

        public OnRefused() {
        }

        public OnRefused(String notAllowlisted, String unauthenticated, String notAddressed) {
            this.notAllowlisted = notAllowlisted;
            this.unauthenticated = unauthenticated;
            this.notAddressed = notAddressed;
        }

        /** For {@code blocked:not_allowlisted}. */
        public String getNotAllowlisted() {
            return notAllowlisted;
        }

        public void setNotAllowlisted(String notAllowlisted) {
            this.notAllowlisted = notAllowlisted;
        }

        /** For {@code unauthenticated:*}. */
        public String getUnauthenticated() {
            return unauthenticated;
        }

        public void setUnauthenticated(String unauthenticated) {
            this.unauthenticated = unauthenticated;
        }

        /**
         * For mail refused {@code not_addressed} ({@code actWhen: addressed}).
         * Reserved: only {@code drop} is accepted — holding such mail for review is not
         * implemented.
         */
        public String getNotAddressed() {
            return notAddressed;
        }

        public void setNotAddressed(String notAddressed) {
            this.notAddressed = notAddressed;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof OnRefused other && Objects.equals(notAllowlisted, other.notAllowlisted)
                    && Objects.equals(unauthenticated, other.unauthenticated) && Objects.equals(notAddressed, other.notAddressed);
        }

        @Override
        public int hashCode() {
            return Objects.hash(notAllowlisted, unauthenticated, notAddressed);
        }
    }

    /** {@code emailControl.review}: how held mail is reviewed. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Review {

        private String expiry;
        private Integer maxHeldPerDay;
        private Integer maxHeldPerSenderDomainPerDay;
        private List<String> reviewers;

        public Review() {
        }

        public Review(String expiry, Integer maxHeldPerDay, Integer maxHeldPerSenderDomainPerDay, List<String> reviewers) {
            this.expiry = expiry;
            this.maxHeldPerDay = maxHeldPerDay;
            this.maxHeldPerSenderDomainPerDay = maxHeldPerSenderDomainPerDay;
            this.reviewers = reviewers;
        }

        /**
         * ISO-8601 duration ({@code P7D} by default) after which undecided held mail is
         * dropped.
         */
        public String getExpiry() {
            return expiry;
        }

        public void setExpiry(String expiry) {
            this.expiry = expiry;
        }

        /** Held mail per integration and UTC day (default 50). */
        public Integer getMaxHeldPerDay() {
            return maxHeldPerDay;
        }

        public void setMaxHeldPerDay(Integer maxHeldPerDay) {
            this.maxHeldPerDay = maxHeldPerDay;
        }

        /** Held mail per sender domain and UTC day (default 5). */
        public Integer getMaxHeldPerSenderDomainPerDay() {
            return maxHeldPerSenderDomainPerDay;
        }

        public void setMaxHeldPerSenderDomainPerDay(Integer maxHeldPerSenderDomainPerDay) {
            this.maxHeldPerSenderDomainPerDay = maxHeldPerSenderDomainPerDay;
        }

        /**
         * Who may decide: EDDI user ids, or {@code role:<name>}. Empty: EDIT holders of
         * the integration and {@code eddi-approver}.
         */
        public List<String> getReviewers() {
            return reviewers;
        }

        public void setReviewers(List<String> reviewers) {
            this.reviewers = reviewers;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Review other && Objects.equals(expiry, other.expiry) && Objects.equals(maxHeldPerDay, other.maxHeldPerDay)
                    && Objects.equals(maxHeldPerSenderDomainPerDay, other.maxHeldPerSenderDomainPerDay) && Objects.equals(reviewers, other.reviewers);
        }

        @Override
        public int hashCode() {
            return Objects.hash(expiry, maxHeldPerDay, maxHeldPerSenderDomainPerDay, reviewers);
        }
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
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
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
     * {@link SignMode#REQUIRED}, logged, on every other: the persistence mappers.
     * Channel integrations are not part of a ZIP export or an agent sync, so a
     * stored document reaches this only from the database (a later version's value
     * after a rollback, or a hand edit).
     * <p>
     * {@code REQUIRED} fails closed: a value this version cannot read must not
     * become {@code TRUE}, the one mode that may send unsigned. With a signing
     * connection named, outgoing mail is signed or held and the owners are told;
     * with none, the configuration no longer validates and the mailbox is not
     * polled until the integration is saved again with a valid value. The cost is
     * held mail after a rollback.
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
                LOGGER.warnf("emailControl.smime.sign holds an unknown value; reading it as \"required\" (never send unsigned: "
                        + "mail that cannot be signed is held). Save the integration again with true, false or \"required\" to correct it.");
                return SignMode.REQUIRED;
            }
        }
    }

    public EmailControl(List<SenderRole> senderRoles, Map<String, RolePolicy> rolePolicies) {
        this(null, null, null, senderRoles, rolePolicies);
    }

    public EmailControl(Smime smime, List<SenderRole> senderRoles, Map<String, RolePolicy> rolePolicies) {
        this(smime, null, null, senderRoles, rolePolicies);
    }

    /**
     * Who is who, in order: the first entry whose {@code senders} match an
     * authenticated sender gives the role. A sender matching none is role
     * {@value EmailSenderRoles#ROLE_DEFAULT}; an unauthenticated one is always
     * {@value EmailSenderRoles#ROLE_ANONYMOUS}.
     */
    public List<SenderRole> getSenderRoles() {
        return senderRoles != null ? new ArrayList<>(senderRoles) : null;
    }

    public void setSenderRoles(List<SenderRole> senderRoles) {
        this.senderRoles = senderRoles;
    }

    /**
     * What each role may do, by role name. Every role in {@link #getSenderRoles()}
     * needs one; {@value EmailSenderRoles#ROLE_DEFAULT} and
     * {@value EmailSenderRoles#ROLE_ANONYMOUS} may have one.
     */
    public Map<String, RolePolicy> getRolePolicies() {
        return rolePolicies != null ? new LinkedHashMap<>(rolePolicies) : null;
    }

    public void setRolePolicies(Map<String, RolePolicy> rolePolicies) {
        this.rolePolicies = rolePolicies;
    }

    /** Whether any sender role is listed in {@link #getSenderRoles()}. */
    public boolean hasRoles() {
        return senderRoles != null && !senderRoles.isEmpty();
    }

    /**
     * Whether roles apply at all: any sender role, or any policy — a policy for
     * {@code default} or {@code anonymous} alone is a restriction too, and must
     * never be accepted and then ignored.
     */
    @JsonIgnore
    public boolean isActive() {
        return hasRoles() || (rolePolicies != null && !rolePolicies.isEmpty());
    }

    /**
     * One role and the senders it is given to.
     *
     * @param role
     *            the role's name, {@code [a-z0-9][a-z0-9_-]{0,39}}
     * @param senders
     *            sender patterns ({@code user@domain}, {@code *@domain},
     *            {@code *@*.domain}), matched against the authenticated
     *            {@code From} only
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SenderRole(String role, List<String> senders) {
    }

    /**
     * What a role may do. Every field narrows; an absent one inherits.
     *
     * @param targets
     *            names of the integration's targets the role may reach;
     *            {@code ["*"]} or absent for all of them. A mail routed elsewhere
     *            is refused, never rerouted
     * @param tools
     *            the only tool names a turn of this role may call (LLM tools of
     *            every source, {@code mcpcalls} and rule-driven {@code httpcalls}),
     *            intersected with what the agent has; absent for no restriction
     * @param approvalPolicy
     *            not settable per role: the approval gate is configured per target
     *            ({@code ChannelTarget#approvalPolicy}); only {@code none} is
     *            accepted here
     * @param sendOut
     *            whether a mail of this role may have a send-out target mail a
     *            third party (phase C6); absent or {@code false}: never
     * @param maxTurnsPerSenderPerDay
     *            at most the integration's {@code maxTurnsPerSenderPerDay}; absent
     *            or {@code 0} inherits it
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RolePolicy(List<String> targets, List<String> tools, String approvalPolicy, Boolean sendOut,
            Integer maxTurnsPerSenderPerDay) {
    }

    /**
     * Send-out to third parties (email plan v3 §10.2). Every field but
     * {@code outboundRecipients} has a default; see {@link EmailSendOut}.
     *
     * @param enabled
     *            assemble {@code sendMail} for send-out targets, for senders whose
     *            role allows it; absent: {@code false}
     * @param outboundRecipients
     *            the only addresses a send may go to: {@code user@domain},
     *            {@code *@domain}, {@code *@*.domain}; required when enabled
     * @param approveExternal
     *            fixed at {@code every}: each send outside {@code internalDomains}
     *            is approved
     * @param approveInternal
     *            {@code every}, {@code new} (the default: the first send to an
     *            address) or {@code never}
     * @param maxPerDay
     *            sends per integration and UTC day; absent: 20
     * @param copyRequester
     *            the engine copies the requester (Cc); absent: {@code true}
     * @param allowReplies
     *            the recipient's answer opens a separate conversation; absent:
     *            {@code true}
     * @param replyWindow
     *            ISO-8601 duration answers are accepted for; absent: {@code P14D}
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SendOut(Boolean enabled, List<String> outboundRecipients, String approveExternal, String approveInternal, Integer maxPerDay,
            Boolean copyRequester, Boolean allowReplies, String replyWindow) {
    }
}
