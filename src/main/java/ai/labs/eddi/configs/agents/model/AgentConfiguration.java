/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.agents.model;
import ai.labs.eddi.configs.agents.crypto.AgentPublicKey;

import ai.labs.eddi.configs.hitl.HitlRejectionAction;
import ai.labs.eddi.configs.hitl.HitlTimeoutPolicy;
import ai.labs.eddi.configs.hitl.model.ApprovalContextBlock;
import ai.labs.eddi.configs.hitl.model.HitlNotifyConfig;
import ai.labs.eddi.configs.hitl.model.HitlReviewConfig;
import ai.labs.eddi.configs.hitl.model.OversightConfig;
import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * @author ginccc
 */

public class AgentConfiguration {
    @JsonAlias("packages")
    private List<URI> workflows = new ArrayList<>();
    /**
     * @deprecated Since 6.1.0. Use standalone
     *             {@code ChannelIntegrationConfiguration} documents instead. Legacy
     *             connectors are auto-migrated at startup by
     *             {@code ChannelConnectorMigration}. This field will be removed in
     *             a future release.
     */
    @Deprecated(since = "6.1.0", forRemoval = true)
    private List<ChannelConnector> channels = new ArrayList<>();

    /**
     * Opt-in flag — when true, this agent is exposed via A2A protocol for
     * inter-agent discovery and communication.
     */
    private boolean a2aEnabled = false;

    /**
     * Skills to advertise in the A2A Agent Card. Each skill describes a capability
     * (e.g., "translation", "code-review"). If empty, a single default skill
     * derived from the agent description is used.
     */
    private List<String> a2aSkills = new ArrayList<>();

    /**
     * Structured capabilities for A2A capability registry. Each capability declares
     * a skill, optional attributes, and a confidence level. Used by
     * {@code CapabilityRegistryService} for runtime agent discovery and by the
     * {@code capabilityMatch} behavior rule condition for soft routing.
     *
     * @since 6.0.0
     */
    private List<Capability> capabilities = new ArrayList<>();

    /** Human-readable description for the A2A Agent Card */
    private String description;

    /**
     * Whether this agent appears in the end-user catalog
     * ({@code GET /catalog/agents}) that Workforce and other end-user apps list for
     * the people allowed to use it.
     * <p>
     * <strong>Opt-in, default {@code false}</strong>: upgrading a deployment lists
     * nothing, so the Platform Operator, test agents and internal helpers are never
     * shown to every signed-in user by accident. Listing only decides what is
     * <em>offered</em> — whether a caller may actually talk to the agent is still
     * the USE check, and an unlisted agent stays reachable by anyone who has its id
     * and may use it. With workspaces enforced, {@code published} and
     * {@code internal} visibility count as listed too.
     * <p>
     * The catalog reads this flag from the <em>deployed</em> version of the agent,
     * not from the latest stored one: listing or unlisting takes effect only once
     * the version carrying the change is deployed.
     *
     * @since 6.7.0
     */
    private Boolean listed = false;

    /**
     * Which versions of this agent a running conversation may move between. Two
     * versions with the same generation are compatible, and a conversation follows
     * the newest deployed version of its generation from its next turn; a different
     * generation is a breaking change, and conversations stay where they are.
     * <p>
     * <strong>Owned by the store.</strong> {@code AgentStore} assigns it on every
     * create and update from the save request's {@code compatible} flag and ignores
     * whatever the submitted body carries, so copying a configuration forward,
     * exporting it or syncing it can never carry a compatibility claim into a
     * version nobody declared compatible. {@code null} on every version stored
     * before the field existed: such a version is compatible only with itself, so
     * its conversations stay pinned exactly as they always were.
     *
     * @since 6.5.0
     */
    private Integer compatibilityGeneration;

    /**
     * {@code true} when whoever wrote this version held one of
     * {@code eddi.caller-identity.author-roles}, {@code false} otherwise.
     * <p>
     * <strong>Owned by the store</strong>, like {@link #compatibilityGeneration}:
     * {@code AgentStore} sets it on every create and update from the identity of
     * the request doing the write and ignores whatever the body carries, so a copy,
     * an export, an import or a sync cannot carry it into a version an author did
     * not write. A version is immutable, so the mark answers "who assembled
     * <em>this</em> version" for good.
     * <p>
     * {@code CallerTokenChainPolicy} reads it before {@code ${caller:token}} is
     * released: the token of the person chatting goes out only from an agent
     * version (and a workflow version) an author assembled.
     * <p>
     * <strong>Absent</strong> only on a version saved before 6.8, because every
     * write since sets {@code true} or {@code false}. Such a version releases no
     * caller token until an author saves it again, unless
     * {@code eddi.caller-identity.grandfather-pre-upgrade-versions} accepts it.
     *
     * @since 6.8.0
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean callerTokenAuthor;

    /**
     * Cryptographic identity for inter-agent trust. Empty until an admin generates
     * a signing key with {@code POST /agentstore/agents/{id}/signing-keys}, which
     * adds the public key here and stores the private key in the Secrets Vault.
     *
     * @since 6.0.0
     */
    private AgentIdentity identity;

    /**
     * Security configuration for cryptographic signing.
     *
     * @since 6.0.0
     */
    private SecurityConfig security;

    /**
     * Memory management policy for this agent. Controls how failed task data is
     * handled in conversation history.
     *
     * @since 6.0.0
     */
    private MemoryPolicy memoryPolicy;

    /**
     * Session management configuration. Controls automatic checkpointing before
     * state-changing tool executions and conversation forking.
     *
     * @since 6.0.0
     */
    private SessionManagement sessionManagement;

    /**
     * @deprecated Since 6.1.0. Replaced by {@code ChannelIntegrationConfiguration}
     *             with multi-target routing support.
     */
    @Deprecated(since = "6.1.0", forRemoval = true)
    public static class ChannelConnector {
        private URI type;
        private Map<String, String> config = new HashMap<>();

        public URI getType() {
            return type;
        }

        public void setType(URI type) {
            this.type = type;
        }

        public Map<String, String> getConfig() {
            return config;
        }

        public void setConfig(Map<String, String> config) {
            this.config = config;
        }
    }

    public List<URI> getWorkflows() {
        return workflows;
    }

    public void setWorkflows(List<URI> workflows) {
        this.workflows = workflows;
    }

    @Deprecated(since = "6.1.0", forRemoval = true)
    public List<ChannelConnector> getChannels() {
        return channels;
    }

    @Deprecated(since = "6.1.0", forRemoval = true)
    public void setChannels(List<ChannelConnector> channels) {
        this.channels = channels;
    }

    public boolean isA2aEnabled() {
        return a2aEnabled;
    }

    public void setA2aEnabled(boolean a2aEnabled) {
        this.a2aEnabled = a2aEnabled;
    }

    public List<String> getA2aSkills() {
        return a2aSkills;
    }

    public void setA2aSkills(List<String> a2aSkills) {
        this.a2aSkills = a2aSkills;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public Boolean getListed() {
        return listed;
    }

    public void setListed(Boolean listed) {
        this.listed = listed;
    }

    public Integer getCompatibilityGeneration() {
        return compatibilityGeneration;
    }

    public void setCompatibilityGeneration(Integer compatibilityGeneration) {
        this.compatibilityGeneration = compatibilityGeneration;
    }

    public Boolean getCallerTokenAuthor() {
        return callerTokenAuthor;
    }

    public void setCallerTokenAuthor(Boolean callerTokenAuthor) {
        this.callerTokenAuthor = callerTokenAuthor;
    }

    /**
     * Who wrote this version, as a keyed one-way token of their user id (never the
     * id itself); absent when nobody was signed in, on a version the agent cascade
     * wrote over somebody else's, and on a version saved before the field existed.
     * Owned by the store like {@code callerTokenAuthor}: set on every create and
     * update, whatever the body says. Read by {@code CallerTokenChainPolicy}, which
     * lets a person use their own linked account in a version they wrote themselves
     * before anyone has approved it.
     *
     * @since 6.8.0
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String savedBy;

    public String getSavedBy() {
        return savedBy;
    }

    public void setSavedBy(String savedBy) {
        this.savedBy = savedBy;
    }

    public List<Capability> getCapabilities() {
        return capabilities;
    }

    public void setCapabilities(List<Capability> capabilities) {
        this.capabilities = capabilities;
    }

    /**
     * Structured capability declaration for A2A discovery and soft routing.
     * <p>
     * Example JSON:
     *
     * <pre>
     * {
     *   "skill": "language-translation",
     *   "attributes": { "languages": "en,de,fr", "domain": "legal" },
     *   "confidence": "high"
     * }
     * </pre>
     *
     * @since 6.0.0
     */
    public static class Capability {
        private String skill;
        private Map<String, String> attributes = new HashMap<>();
        private String confidence = "medium";

        public Capability() {
        }

        public Capability(String skill, Map<String, String> attributes, String confidence) {
            this.skill = skill;
            this.attributes = attributes != null ? attributes : new HashMap<>();
            this.confidence = confidence != null ? confidence : "medium";
        }

        public String getSkill() {
            return skill;
        }

        public void setSkill(String skill) {
            this.skill = skill;
        }

        public Map<String, String> getAttributes() {
            return attributes;
        }

        public void setAttributes(Map<String, String> attributes) {
            this.attributes = attributes;
        }

        public String getConfidence() {
            return confidence;
        }

        public void setConfidence(String confidence) {
            this.confidence = confidence;
        }
    }

    public AgentIdentity getIdentity() {
        return identity;
    }

    public void setIdentity(AgentIdentity identity) {
        this.identity = identity;
    }

    public SecurityConfig getSecurity() {
        return security;
    }

    public void setSecurity(SecurityConfig security) {
        this.security = security;
    }

    public MemoryPolicy getMemoryPolicy() {
        return memoryPolicy;
    }

    public void setMemoryPolicy(MemoryPolicy memoryPolicy) {
        this.memoryPolicy = memoryPolicy;
    }

    public SessionManagement getSessionManagement() {
        return sessionManagement;
    }

    public void setSessionManagement(SessionManagement sessionManagement) {
        this.sessionManagement = sessionManagement;
    }

    /**
     * Set only on an agent that {@code create_sub_agent} provisioned: who created
     * it, from where. {@code null} on every agent a person created.
     * <p>
     * {@code teardown_agent} can undeploy and <em>permanently delete</em> an agent,
     * and it used to decide "may I?" from a list of created ids alone — a list that
     * could be seeded from client-supplied context. It now also requires this
     * marker to name the calling conversation (or the discussion it belongs to), so
     * an agent a person built can never qualify, whatever a list says.
     * <p>
     * Written by {@code AgentSetupService} on the agent's first version and by
     * nothing else. {@code RestAgentStore.updateAgent} keeps the stored value
     * whatever the request body says, so an edit (a PUT, a merge import, an
     * upgrade) can neither erase nor forge it; {@code duplicateAgent} and a ZIP
     * import that creates a new agent drop it, since the copy is a new agent a
     * person made, not one {@code create_sub_agent} provisioned here.
     */
    private DynamicOrigin dynamicOrigin;

    public DynamicOrigin getDynamicOrigin() {
        return dynamicOrigin;
    }

    public void setDynamicOrigin(DynamicOrigin dynamicOrigin) {
        this.dynamicOrigin = dynamicOrigin;
    }

    /**
     * Provenance of a dynamically created sub-agent — see
     * {@link AgentConfiguration#getDynamicOrigin()}.
     */
    public static class DynamicOrigin {
        /** The agent whose {@code create_sub_agent} call created this one. */
        private String createdByAgentId;
        /** The conversation that call ran in. */
        private String createdInConversationId;
        /** The group discussion that conversation belonged to, if any. */
        private String createdInGroupConversationId;
        /** The user that conversation belonged to. */
        private String createdForUserId;

        public DynamicOrigin() {
        }

        public DynamicOrigin(String createdByAgentId, String createdInConversationId, String createdInGroupConversationId,
                String createdForUserId) {
            this.createdByAgentId = createdByAgentId;
            this.createdInConversationId = createdInConversationId;
            this.createdInGroupConversationId = createdInGroupConversationId;
            this.createdForUserId = createdForUserId;
        }

        public String getCreatedByAgentId() {
            return createdByAgentId;
        }

        public void setCreatedByAgentId(String createdByAgentId) {
            this.createdByAgentId = createdByAgentId;
        }

        public String getCreatedInConversationId() {
            return createdInConversationId;
        }

        public void setCreatedInConversationId(String createdInConversationId) {
            this.createdInConversationId = createdInConversationId;
        }

        public String getCreatedInGroupConversationId() {
            return createdInGroupConversationId;
        }

        public void setCreatedInGroupConversationId(String createdInGroupConversationId) {
            this.createdInGroupConversationId = createdInGroupConversationId;
        }

        public String getCreatedForUserId() {
            return createdForUserId;
        }

        public void setCreatedForUserId(String createdForUserId) {
            this.createdForUserId = createdForUserId;
        }

        /**
         * Whether {@code create_sub_agent} was asked to retain the agent when it
         * created it. Stored with the agent, so an end that cleans up by origin keeps
         * it even when the turn that created it was never stored (where the
         * conversation's own retain flags live). Tri-state: {@code null} for an agent
         * created before this field existed, whose retention is then read from the
         * conversation's memory as before.
         */
        private Boolean retained;

        // @JsonProperty on both accessors: isRetained() below names the same bean
        // property, and its @JsonIgnore would otherwise drop "retained" from every
        // stored and exported agent.
        @JsonProperty("retained")
        public Boolean getRetained() {
            return retained;
        }

        @JsonProperty("retained")
        public void setRetained(Boolean retained) {
            this.retained = retained;
        }

        /** Whether the flag says retained; {@code false} when it is absent. */
        @JsonIgnore
        public boolean isRetained() {
            return Boolean.TRUE.equals(retained);
        }

        /**
         * Whether this origin names {@code conversationId} as the creating
         * conversation, or {@code groupConversationId} as the discussion it ran in. A
         * {@code null} argument never matches.
         */
        public boolean namesConversationOrDiscussion(String conversationId, String groupConversationId) {
            return (conversationId != null && conversationId.equals(createdInConversationId))
                    || (groupConversationId != null && groupConversationId.equals(createdInGroupConversationId));
        }
    }

    /**
     * Human-in-the-loop (HITL) configuration. Controls approval timeouts and
     * timeout policies for paused conversations.
     *
     * @since 6.0.0
     */
    private HitlConfig hitlConfig;

    public HitlConfig getHitlConfig() {
        return hitlConfig;
    }

    public void setHitlConfig(HitlConfig hitlConfig) {
        this.hitlConfig = hitlConfig;
    }

    /**
     * Whether the people who maintain this agent may read the conversations others
     * have with it. Absent or disabled — the default — keeps every conversation
     * private to the person who had it, as it has always been.
     *
     * @since 6.5.0
     */
    private ConversationReview conversationReview;

    public ConversationReview getConversationReview() {
        return conversationReview;
    }

    public void setConversationReview(ConversationReview conversationReview) {
        this.conversationReview = conversationReview;
    }

    /**
     * Opt-in review of this agent's conversations by its maintainers — everyone who
     * holds {@code EDIT} on the agent (its owner, people it was shared with at edit
     * level, and the members of the team space it is filed in).
     *
     * <h3>Why an opt-in, and why it is announced</h3> A conversation is personal
     * data of the person who had it. Letting whoever maintains an agent read it is
     * useful — it is how an agent gets better — but it is a decision about other
     * people's data, so it is off unless the agent's designer turns it on. When it
     * is on, the Chat UI and the Manager's chat show the person chatting a notice
     * before they type ({@code GET /agents/{id}/profile} carries it). Channels EDDI
     * does not render — Slack, Teams, the {@code /v1} API, MCP clients — cannot
     * show it, so an agent reachable there should say so itself, in its greeting.
     * Decided turn by turn: only turns that ran on a version with review enabled
     * are readable, so switching it on later does not expose what was said before
     * anybody was told — also not in a conversation that then moves to the new
     * version, and not the message it moved on, which was written before. A turn
     * that does not record its version is not readable.
     * <p>
     * <b>The limit:</b> the server cannot know when a client shows the notice. The
     * turns after the one a conversation moved on are readable, although a chat
     * window left open since before shows the notice only once it reads the profile
     * again, and the channels above never do.
     * <p>
     * Every review read is logged with who read what. Reviewers can read; they
     * cannot continue, delete or otherwise act on somebody else's conversation.
     */
    public static class ConversationReview {
        private boolean enabled = false;
        private String notice;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        /**
         * What the person chatting is told. Absent uses a standard wording; a designer
         * may replace it to name who reviews and why.
         */
        public String getNotice() {
            return notice;
        }

        public void setNotice(String notice) {
            this.notice = notice;
        }
    }

    /**
     * Whether the people chatting with this agent may rate the conversation and,
     * optionally, single agent replies — see {@link RatingConfig}. Absent — the
     * default — means the feature is off: no rating controls are shown, and the
     * rating endpoints refuse every rating for conversations on this version.
     *
     * @since 6.5.0
     */
    private RatingConfig ratingConfig;

    public RatingConfig getRatingConfig() {
        return ratingConfig;
    }

    public void setRatingConfig(RatingConfig ratingConfig) {
        this.ratingConfig = ratingConfig;
    }

    /**
     * How the agent presents itself in a chat window — display name, avatar, accent
     * colour, conversation starters. Absent: the client's defaults.
     *
     * @since 6.7.0
     */
    private AgentAppearance appearance;

    public AgentAppearance getAppearance() {
        return appearance;
    }

    public void setAppearance(AgentAppearance appearance) {
        this.appearance = appearance;
    }

    /**
     * Which controls a chat window offers — undo, redo, attachments, rating, quick
     * replies, streaming, and whether HTML in replies is rendered. Absent keeps
     * every control as before, except that HTML is shown as text unless
     * {@code rawHtml} is {@code true}.
     *
     * @since 6.7.0
     */
    private ConversationControls conversationControls;

    public ConversationControls getConversationControls() {
        return conversationControls;
    }

    public void setConversationControls(ConversationControls conversationControls) {
        this.conversationControls = conversationControls;
    }

    /**
     * Model-written conversation titles; absent or disabled — the default — titles
     * a conversation with its first non-secret user message, truncated.
     *
     * @since 6.7.0
     */
    private TitleGeneration titleGeneration;

    public TitleGeneration getTitleGeneration() {
        return titleGeneration;
    }

    public void setTitleGeneration(TitleGeneration titleGeneration) {
        this.titleGeneration = titleGeneration;
    }

    /**
     * Conversation ratings: how (and whether) the people chatting with this agent
     * are asked for feedback.
     *
     * <h3>Off unless switched on, twice</h3> A {@code null} {@code ratingConfig}
     * means off, and so does one whose {@link #isEnabled() enabled} flag is not set
     * — the same shape as {@link ConversationReview}. Ratings are checked against
     * the agent <em>version the conversation runs on</em>, so switching them on in
     * a new version does not open old conversations to ratings.
     *
     * <h3>What the server enforces</h3> The score must fit the scale, every tag
     * must be one of {@link #getReasonTags()}, a comment is accepted only when
     * {@link CommentSettings#isEnabled()} and up to its {@code maxLength}, and a
     * rating arrives within {@link #getRatingWindowHours()} of the conversation's
     * last activity. Everything else (when the card is shown, the prompt text, when
     * the comment box opens) is presentation, read by the chat clients from
     * {@code GET /agents/{agentId}/profile}.
     */
    public static class RatingConfig {

        /** The scale a conversation rating uses. Reply ratings are always thumbs. */
        public enum Scale {
            /** Up (1) or down (0). */
            THUMBS,
            /** One to five stars. */
            FIVE_STAR
        }

        /** Default for {@link #getRatingWindowHours()}: one week. */
        public static final int DEFAULT_RATING_WINDOW_HOURS = 168;

        private boolean enabled = false;
        private Scale scale = Scale.THUMBS;
        private ConversationRatingSettings conversationRating;
        private MessageRatingSettings messageRating;
        private CommentSettings comment;
        private List<String> reasonTags = new ArrayList<>();
        private int ratingWindowHours = DEFAULT_RATING_WINDOW_HOURS;

        /**
         * Whether ratings are on for this version. Defaults to {@code false}, so a
         * {@code ratingConfig} written without it stays off.
         */
        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        /** {@link Scale#THUMBS} unless set. */
        public Scale getScale() {
            return scale;
        }

        public void setScale(Scale scale) {
            // "scale": null must not wipe the default
            this.scale = scale == null ? Scale.THUMBS : scale;
        }

        /**
         * The rating of the conversation as a whole. Absent means on, with the defaults
         * of {@link ConversationRatingSettings}.
         */
        public ConversationRatingSettings getConversationRating() {
            return conversationRating;
        }

        public void setConversationRating(ConversationRatingSettings conversationRating) {
            this.conversationRating = conversationRating;
        }

        /** Thumbs under single agent replies. Absent means off. */
        public MessageRatingSettings getMessageRating() {
            return messageRating;
        }

        public void setMessageRating(MessageRatingSettings messageRating) {
            this.messageRating = messageRating;
        }

        /** The free-text comment. Absent means no comment is accepted. */
        public CommentSettings getComment() {
            return comment;
        }

        public void setComment(CommentSettings comment) {
            this.comment = comment;
        }

        /**
         * The closed list of reasons a person may pick ("Wrong answer", "Too slow", …).
         * A tag not in this list is refused. Empty — the default — means no tags.
         */
        public List<String> getReasonTags() {
            return reasonTags;
        }

        public void setReasonTags(List<String> reasonTags) {
            this.reasonTags = reasonTags == null ? new ArrayList<>() : reasonTags;
        }

        /**
         * How long after the conversation's last activity a rating is still accepted,
         * in hours. {@code 0} means no limit; the default is one week.
         */
        public int getRatingWindowHours() {
            return ratingWindowHours;
        }

        public void setRatingWindowHours(int ratingWindowHours) {
            this.ratingWindowHours = ratingWindowHours;
        }

        /** Whether the conversation as a whole may be rated. */
        @JsonIgnore
        public boolean isConversationRatingEnabled() {
            return enabled && (conversationRating == null || conversationRating.isEnabled());
        }

        /** Whether single agent replies may be rated. */
        @JsonIgnore
        public boolean isMessageRatingEnabled() {
            return enabled && messageRating != null && messageRating.isEnabled();
        }

        /** Whether a comment is accepted at all. */
        @JsonIgnore
        public boolean isCommentEnabled() {
            return comment != null && comment.isEnabled();
        }
    }

    /** The conversation-level rating of {@link RatingConfig}. */
    public static class ConversationRatingSettings {
        private boolean enabled = true;
        private String promptText;
        private boolean askOnEnd = true;
        private int askAfterTurns = 0;

        /** On unless switched off. */
        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        /** The question on the rating card; absent uses the client's own wording. */
        public String getPromptText() {
            return promptText;
        }

        public void setPromptText(String promptText) {
            this.promptText = promptText;
        }

        /** Whether the chat client asks when the conversation ends. Default true. */
        public boolean isAskOnEnd() {
            return askOnEnd;
        }

        public void setAskOnEnd(boolean askOnEnd) {
            this.askOnEnd = askOnEnd;
        }

        /**
         * Also offer the card after this many agent replies, for conversations that
         * never end. {@code 0} — the default — never does.
         */
        public int getAskAfterTurns() {
            return askAfterTurns;
        }

        public void setAskAfterTurns(int askAfterTurns) {
            this.askAfterTurns = askAfterTurns;
        }
    }

    /** Thumbs under single agent replies, part of {@link RatingConfig}. */
    public static class MessageRatingSettings {
        private boolean enabled = false;

        /** Off unless switched on. Always thumbs, whatever the scale. */
        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
    }

    /** The free-text comment of {@link RatingConfig}. */
    public static class CommentSettings {
        /** Default for {@link #getMaxLength()}. */
        public static final int DEFAULT_MAX_LENGTH = 1000;

        private boolean enabled = false;
        private int maxLength = DEFAULT_MAX_LENGTH;
        private double askBelowScore = 0;

        /** Off unless switched on. */
        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        /** The longest comment accepted, in characters. At most 4000. */
        public int getMaxLength() {
            return maxLength;
        }

        public void setMaxLength(int maxLength) {
            this.maxLength = maxLength;
        }

        /**
         * Open the comment box only for ratings whose normalized score (0..1) is below
         * this value. {@code 0} — the default — always offers it. Presentation only;
         * the server accepts a comment at any score.
         */
        public double getAskBelowScore() {
            return askBelowScore;
        }

        public void setAskBelowScore(double askBelowScore) {
            this.askBelowScore = askBelowScore;
        }
    }

    /**
     * Cryptographic identity for an agent. The public key is stored in the agent
     * configuration; the private key is in SecretsVault.
     *
     * @since 6.0.0
     */
    public static class AgentIdentity {
        private String agentDid;
        private String publicKey;
        /**
         * Versioned key list for rotation. If empty, falls back to {@code publicKey}.
         */
        private List<AgentPublicKey> keys = new ArrayList<>();
        /**
         * When an admin superseded the legacy {@code publicKey} (key version 0), in
         * epoch milliseconds on the server's clock; {@code null} while it is not
         * superseded. The legacy key is one string with no entry in {@link #keys} to
         * carry the state, and it is the key the oldest agents migrate away from.
         */
        private Long publicKeySupersededAtMs;

        public AgentIdentity() {
        }

        public AgentIdentity(String agentDid, String publicKey) {
            this.agentDid = agentDid;
            this.publicKey = publicKey;
        }

        public String getAgentDid() {
            return agentDid;
        }

        public void setAgentDid(String agentDid) {
            this.agentDid = agentDid;
        }

        public String getPublicKey() {
            return publicKey;
        }

        public void setPublicKey(String publicKey) {
            this.publicKey = publicKey;
        }

        public List<AgentPublicKey> getKeys() {
            return keys;
        }

        public void setKeys(List<AgentPublicKey> keys) {
            this.keys = keys != null ? keys : new ArrayList<>();
        }

        public Long getPublicKeySupersededAtMs() {
            return publicKeySupersededAtMs;
        }

        public void setPublicKeySupersededAtMs(Long publicKeySupersededAtMs) {
            this.publicKeySupersededAtMs = publicKeySupersededAtMs;
        }

        /**
         * When key {@code version} was superseded, in epoch milliseconds, or
         * {@code null} when this identity does not say it was: the earliest time of the
         * {@link #keys} entries of that version, or for version 0 the time the legacy
         * {@code publicKey} was superseded at. Ask the agent's <em>newest</em> version:
         * older versions are stored documents that still declare the key as current.
         * Not a getter, so it stays out of the stored JSON.
         */
        public Long supersededAtMs(int version) {
            Long earliest = version == 0 ? publicKeySupersededAtMs : null;
            if (keys != null) {
                for (AgentPublicKey key : keys) {
                    if (key.version() == version && key.supersededAtMs() != null
                            && (earliest == null || key.supersededAtMs() < earliest)) {
                        earliest = key.supersededAtMs();
                    }
                }
            }
            return earliest;
        }

        /**
         * Whether any {@link #keys} entry of {@code version} is revoked. Not a getter,
         * so it stays out of the stored JSON.
         */
        public boolean revoked(int version) {
            return keys != null && keys.stream().anyMatch(key -> key.version() == version && key.revoked());
        }

        /**
         * The key version this agent signs with: the highest one in {@link #keys}
         * between 1 and {@link AgentPublicKey#MAX_VERSION}, revoked or not, or 0 — the
         * legacy {@code publicKey} — when there is none. A revoked newest key is not
         * skipped: the agent then cannot sign until a new key is generated, rather than
         * falling back to an older one. The next generated key takes this plus one. Not
         * a getter, so it stays out of the stored JSON.
         */
        public int signingKeyVersion() {
            if (keys == null || keys.isEmpty()) {
                return 0;
            }
            return keys.stream().mapToInt(AgentPublicKey::version).filter(v -> v >= 1 && v <= AgentPublicKey.MAX_VERSION).max().orElse(0);
        }

        /**
         * The entry of {@link #signingKeyVersion()}, or {@code null} when the agent
         * would sign with the legacy {@code publicKey}. When that version is declared
         * more than once and any of its entries is revoked, the revoked one is
         * returned, whatever the order: the version is revoked, as
         * {@code GroupSigningGuard} treats it when it refuses to sign. Not a getter, so
         * it stays out of the stored JSON.
         */
        public AgentPublicKey signingKey() {
            int version = signingKeyVersion();
            if (version == 0) {
                return null;
            }
            AgentPublicKey first = null;
            for (AgentPublicKey key : keys) {
                if (key.version() != version) {
                    continue;
                }
                if (key.revoked()) {
                    return key;
                }
                if (first == null) {
                    first = key;
                }
            }
            return first;
        }

        /**
         * Get the key for a specific version. Version {@code 0} ("signed before key
         * versioning existed") falls back to {@code publicKey} when no versioned key
         * matches; any other version without a matching key yields {@code null}.
         *
         * @param version
         *            the key version to find
         * @return the public key string, or null if not found
         */
        public String getKeyForVersion(int version) {
            if (keys == null || keys.isEmpty()) {
                return version == 0 ? publicKey : null;
            }
            String versioned = keys.stream()
                    .filter(k -> k.version() == version)
                    .map(AgentPublicKey::publicKeyB64)
                    .findFirst()
                    .orElse(null);
            // Version 0 means "signed before key versioning existed", so the legacy
            // single publicKey field IS its key — even once a versioned list has been
            // added. Without this, onboarding a keys list starting at v1 (the normal
            // rotation path) made every pre-rotation entry resolve to null, and peer
            // verification reported authentic entries as unverifiable. The old
            // getKeyValidAt lookup ended `.orElse(publicKey)` and so never had the
            // problem; the version-exact lookup that replaced it dropped the fallback
            // along with the rotation-window bug it was fixing.
            return versioned != null || version != 0 ? versioned : publicKey;
        }

        /**
         * Get the key that is valid at a given epoch millisecond. Returns the
         * highest-version valid key.
         *
         * @param epochMs
         *            the point in time
         * @return the public key string, or falls back to {@code publicKey}
         */
        public String getKeyValidAt(long epochMs) {
            if (keys == null || keys.isEmpty()) {
                return publicKey;
            }
            return keys.stream()
                    .filter(k -> k.isValidAt(epochMs))
                    .reduce((a, b) -> a.version() > b.version() ? a : b)
                    .map(AgentPublicKey::publicKeyB64)
                    .orElse(publicKey);
        }
    }

    /**
     * Security configuration for cryptographic signing. All defaults are
     * {@code false} for backwards compatibility.
     *
     * @since 6.0.0
     */
    public static class SecurityConfig {
        private boolean signInterAgentMessages = false;
        private boolean requirePeerVerification = false;
        /**
         * The weakest signature algorithm accepted from this agent, as a
         * {@code SignatureAlgorithm} id ({@code Ed25519}, {@code ML-DSA-65},
         * {@code ML-DSA-87}); {@code null} (the default) sets no floor of the agent's
         * own. The floor in force is the stricter of this and the deployment's
         * {@code eddi.agents.signing.minimum-algorithm}, and it is always read from the
         * agent's <em>newest</em> version, never from the version a signature names. A
         * save can raise it and never lowers it; lowering is the admin-only {@code POST
         * /agentstore/agents/{id}/minimum-signature-algorithm/{algorithm}}.
         */
        private String minimumSignatureAlgorithm;

        public String getMinimumSignatureAlgorithm() {
            return minimumSignatureAlgorithm;
        }

        public void setMinimumSignatureAlgorithm(String minimumSignatureAlgorithm) {
            this.minimumSignatureAlgorithm = minimumSignatureAlgorithm;
        }

        public boolean isSignInterAgentMessages() {
            return signInterAgentMessages;
        }

        public void setSignInterAgentMessages(boolean signInterAgentMessages) {
            this.signInterAgentMessages = signInterAgentMessages;
        }

        public boolean isRequirePeerVerification() {
            return requirePeerVerification;
        }

        public void setRequirePeerVerification(boolean requirePeerVerification) {
            this.requirePeerVerification = requirePeerVerification;
        }
    }

    // === Turn deadline ===

    /**
     * Wall-clock budget of one conversation turn, in milliseconds. Unset (the
     * default) means no deadline: every layer applies only its own timeouts, as
     * before. When set, model retries, cascade steps and HTTP calls spend from this
     * one budget and stop early enough to leave {@link #turnDeadlineReserveMs} for
     * the fallback answer. A caller can only shorten it, per request, with the
     * {@code X-EDDI-Turn-Deadline-Ms} header.
     */
    private Long turnDeadlineMs;

    /**
     * Milliseconds kept back from {@link #turnDeadlineMs} for producing a fallback
     * answer and persisting the turn. Defaults to 1500 when unset.
     */
    private Long turnDeadlineReserveMs;

    // === Streaming: client disconnect ===

    /** {@link #streamingClientDisconnect} value: cancel the turn and discard it. */
    public static final String STREAMING_DISCONNECT_CANCEL = "cancel";

    /**
     * {@link #streamingClientDisconnect} value: let the turn finish and persist.
     */
    public static final String STREAMING_DISCONNECT_FINISH = "finish";

    /**
     * What a client that leaves {@code POST /agents/{conversationId}/stream} before
     * its turn ended does to that turn: {@value #STREAMING_DISCONNECT_CANCEL} stops
     * the model call and discards the turn (the user's input with it; the
     * conversation settles on {@code EXECUTION_INTERRUPTED}),
     * {@value #STREAMING_DISCONNECT_FINISH} lets the turn run to the end and
     * persist, so the client finds the answer when it reloads. Unset (the default)
     * follows {@code eddi.streaming.cancel-on-client-disconnect}. The resume stream
     * keeps its own switch
     * ({@code eddi.streaming.resume-cancel-on-client-disconnect}).
     *
     * @since 6.7.0
     */
    private String streamingClientDisconnect;

    // === Per-conversation LLM cost ceiling ===

    /**
     * Ceiling, in USD, on the priced spend of one conversation — the sum of every
     * step's {@code audit:cost} (LLM tokens at the configured
     * {@code inputPricePer1M}/{@code outputPricePer1M} or cascade prices, plus
     * tracked tool cost). Before each LLM task's model call, and between the rounds
     * of a tool loop, the conversation's spend so far is compared against it; once
     * it is reached the model is not called again and the task serves its fallback
     * answer.
     * <p>
     * Unset (the default) means unlimited — existing agents behave exactly as
     * before. A negative value is treated as unlimited. Unpriced models add $0 to
     * the spend, so a positive ceiling never stops them by itself — but {@code 0}
     * refuses every model call, priced or not, since the spend so far ($0) already
     * equals the ceiling.
     * <p>
     * Unrelated to the task-level {@code maxBudgetPerConversation}, which bounds
     * tool cost only (see {@code enforceBudget}).
     */
    private Double maxCostPerConversationUsd;

    // === Self-continuation ===

    /**
     * How many turns one conversation may run on its own, without user input, by
     * emitting the reserved {@code CONTINUE_CONVERSATION} action — counted over the
     * whole conversation. Unset or {@code 0} (the default) switches the action off:
     * it is ignored with a warning and the step records why. Each continuation is
     * an ordinary turn under the agent's {@link #turnDeadlineMs}, and
     * {@link #maxCostPerConversationUsd} bounds all of them together. Accepted
     * range {@code 0}..{@code 10000}.
     */
    private Integer maxContinuations;

    /**
     * The user input of every continuation turn: a literal string written by the
     * agent designer, never a template (runtime data never becomes template
     * source). Unset means an empty input. At most 4096 characters. A turn can tell
     * it is a continuation from {@code {context.selfContinuation.number}}.
     */
    private String continuationInput;

    public Integer getMaxContinuations() {
        return maxContinuations;
    }

    public void setMaxContinuations(Integer maxContinuations) {
        this.maxContinuations = maxContinuations;
    }

    public String getContinuationInput() {
        return continuationInput;
    }

    public void setContinuationInput(String continuationInput) {
        this.continuationInput = continuationInput;
    }

    public Double getMaxCostPerConversationUsd() {
        return maxCostPerConversationUsd;
    }

    public void setMaxCostPerConversationUsd(Double maxCostPerConversationUsd) {
        this.maxCostPerConversationUsd = maxCostPerConversationUsd;
    }

    public Long getTurnDeadlineMs() {
        return turnDeadlineMs;
    }

    public void setTurnDeadlineMs(Long turnDeadlineMs) {
        this.turnDeadlineMs = turnDeadlineMs;
    }

    public Long getTurnDeadlineReserveMs() {
        return turnDeadlineReserveMs;
    }

    public void setTurnDeadlineReserveMs(Long turnDeadlineReserveMs) {
        this.turnDeadlineReserveMs = turnDeadlineReserveMs;
    }

    public String getStreamingClientDisconnect() {
        return streamingClientDisconnect;
    }

    public void setStreamingClientDisconnect(String streamingClientDisconnect) {
        this.streamingClientDisconnect = streamingClientDisconnect;
    }

    // === Persistent User Memory (Phase 11a) ===

    /**
     * Enables advanced memory features: LLM UserMemoryTool
     * (remember/recall/forget), Dream consolidation, write guardrails, and custom
     * recall settings. Basic longTerm property persistence always works regardless
     * of this flag.
     */
    private boolean enableMemoryTools = false;

    /**
     * Memory configuration (recall order and size, default visibility). Applies
     * whenever declared; {@code enableMemoryTools} only gates the LLM memory tool.
     */
    private UserMemoryConfig userMemoryConfig;

    public boolean isEnableMemoryTools() {
        return enableMemoryTools;
    }

    public void setEnableMemoryTools(boolean enableMemoryTools) {
        this.enableMemoryTools = enableMemoryTools;
    }

    public UserMemoryConfig getUserMemoryConfig() {
        return userMemoryConfig;
    }

    public void setUserMemoryConfig(UserMemoryConfig userMemoryConfig) {
        this.userMemoryConfig = userMemoryConfig;
    }

    /**
     * Configuration for persistent user memory. Controls visibility defaults,
     * recall behavior, write guardrails, and background Dream consolidation.
     *
     * @since 6.0.0
     */
    public static class UserMemoryConfig {
        private String defaultVisibility = "self";
        private int maxRecallEntries = 50;
        private int maxEntriesPerUser = 500;
        private String onCapReached = "evict_oldest";
        private String recallOrder = "most_recent";
        /**
         * <b>Reserved — not applied.</b> Every visible entry is recalled at
         * conversation start, whatever this lists.
         * <p>
         * It cannot be switched on retroactively: the store serializes the whole block,
         * so this default is written into every stored agent that has a
         * {@code userMemoryConfig}, and a stored {@code ["preference", "fact"]} is
         * indistinguishable from an explicit one. Enforcing it would silently stop
         * recalling {@code context}, {@code legacy} (migrated v5) and {@code property}
         * entries for every such agent.
         */
        private List<String> autoRecallCategories = List.of("preference", "fact");
        private Guardrails guardrails = new Guardrails();
        private DreamConfig dream = new DreamConfig();

        public String getDefaultVisibility() {
            return defaultVisibility;
        }

        public void setDefaultVisibility(String defaultVisibility) {
            this.defaultVisibility = defaultVisibility;
        }

        public int getMaxRecallEntries() {
            return maxRecallEntries;
        }

        public void setMaxRecallEntries(int maxRecallEntries) {
            this.maxRecallEntries = maxRecallEntries;
        }

        public int getMaxEntriesPerUser() {
            return maxEntriesPerUser;
        }

        public void setMaxEntriesPerUser(int maxEntriesPerUser) {
            this.maxEntriesPerUser = maxEntriesPerUser;
        }

        public String getOnCapReached() {
            return onCapReached;
        }

        public void setOnCapReached(String onCapReached) {
            this.onCapReached = onCapReached;
        }

        public String getRecallOrder() {
            return recallOrder;
        }

        public void setRecallOrder(String recallOrder) {
            this.recallOrder = recallOrder;
        }

        public List<String> getAutoRecallCategories() {
            return autoRecallCategories;
        }

        public void setAutoRecallCategories(List<String> autoRecallCategories) {
            this.autoRecallCategories = autoRecallCategories;
        }

        public Guardrails getGuardrails() {
            return guardrails;
        }

        public void setGuardrails(Guardrails guardrails) {
            this.guardrails = guardrails;
        }

        public DreamConfig getDream() {
            return dream;
        }

        public void setDream(DreamConfig dream) {
            this.dream = dream;
        }
    }

    /**
     * Write guardrails for memory operations (LLM tools, REST, MCP).
     */
    public static class Guardrails {
        private int maxKeyLength = 100;
        private int maxValueLength = 1000;
        private int maxWritesPerTurn = 10;
        private List<String> allowedCategories = List.of("preference", "fact", "context");
        /**
         * Which memory visibilities the LLM {@code rememberFact} tool may write.
         * Defaults to {@code self} only: an agent must be explicitly configured before
         * the model can persist {@code group}- or {@code global}-visible memories, so a
         * prompt-injected model cannot broadcast a fact to every other agent by
         * default. The configured {@code defaultVisibility} is always permitted, so
         * setting it is never self-blocking.
         */
        private List<String> allowedVisibilities = List.of("self");
        /**
         * Whether the {@code rememberFact} tool may overwrite the value of a
         * {@code global} memory whose key is already owned by a <em>different</em>
         * agent. Defaults to {@code false}: the store preserves the original owner on a
         * cross-agent global write but still lets the value be overwritten, so this
         * refuses that overwrite unless an operator opts in.
         */
        private boolean allowGlobalKeyOverwrite = false;

        public int getMaxKeyLength() {
            return maxKeyLength;
        }

        public void setMaxKeyLength(int maxKeyLength) {
            this.maxKeyLength = maxKeyLength;
        }

        public int getMaxValueLength() {
            return maxValueLength;
        }

        public void setMaxValueLength(int maxValueLength) {
            this.maxValueLength = maxValueLength;
        }

        public int getMaxWritesPerTurn() {
            return maxWritesPerTurn;
        }

        public void setMaxWritesPerTurn(int maxWritesPerTurn) {
            this.maxWritesPerTurn = maxWritesPerTurn;
        }

        public List<String> getAllowedCategories() {
            return allowedCategories;
        }

        public void setAllowedCategories(List<String> allowedCategories) {
            this.allowedCategories = allowedCategories;
        }

        public List<String> getAllowedVisibilities() {
            return allowedVisibilities;
        }

        public void setAllowedVisibilities(List<String> allowedVisibilities) {
            this.allowedVisibilities = allowedVisibilities;
        }

        public boolean isAllowGlobalKeyOverwrite() {
            return allowGlobalKeyOverwrite;
        }

        public void setAllowGlobalKeyOverwrite(boolean allowGlobalKeyOverwrite) {
            this.allowGlobalKeyOverwrite = allowGlobalKeyOverwrite;
        }
    }

    /**
     * Background Dream consolidation configuration.
     * <p>
     * Dream runs through the regular cluster-aware schedule machinery: a
     * {@code ScheduleConfiguration} carrying the metadata marker
     * {@code {"dreamType": "dream_consolidation"}} plus the target {@code agentId}
     * and {@code userId} is dispatched by {@code ScheduleFireExecutor} to
     * {@code DreamService}, which resolves this block off the agent and runs the
     * cycle. {@link #getSchedule()} is the cron expression such a schedule should
     * use.
     * <p>
     * {@code batchSize} and {@code maxUsersPerRun} are ignored on input: they
     * described a sweep over all users that was never built — a fire consolidates
     * the one user its schedule names. Stored and imported configs that still carry
     * them keep loading; they are not written back.
     */
    @JsonIgnoreProperties({"batchSize", "maxUsersPerRun"})
    public static class DreamConfig {
        private boolean enabled = false;
        private String schedule = "0 3 * * *";
        private boolean detectContradictions = true;
        /**
         * What a dream cycle does with a contradiction (one key, different values),
         * when {@link #detectContradictions} is on. No strategy deletes an entry:
         * <ul>
         * <li>{@code keep_newest} (default) — count and log only, change nothing; the
         * loader's own precedence (most specific scope, then newest) decides what an
         * agent sees. Today's behaviour.</li>
         * <li>{@code mark_contested} — flag every entry of the disputed key
         * {@code CONTESTED} and keep them all; agents see a
         * {@code properties.contestedMemories} marker.</li>
         * <li>{@code supersede_older} — retire each older disagreeing entry as
         * {@code SUPERSEDED} (pointing at the newest) where the newest reaches all of
         * its readers; whatever still disagrees is marked {@code CONTESTED}.</li>
         * </ul>
         * Writes stay inside the agent-scoped set (see {@link #crossAgentMaintenance}).
         * An unknown value is logged as a warning and treated as {@code keep_newest}.
         */
        private String contradictionResolution = "keep_newest";

        /**
         * When true, a consolidation numbers the group's entries, asks every
         * consolidated entry to cite the ones it came from ({@code "sources"}) and
         * checks each answer without a model before anything is written: every cited
         * ref must exist and every number of the value must appear verbatim in the
         * cited entries. A written entry records the cited originals' ids in
         * {@code UserMemoryEntry.sourceEntryIds}. Off by default; while off the
         * request, parsing and writes are unchanged.
         */
        private boolean citeSources = false;

        /**
         * What a consolidation group that fails the {@link #citeSources} check does:
         * {@code fallback_to_previous} (the default — nothing is written, the originals
         * stay), {@code retry_once} (one more call with the problems listed, bounded by
         * the same cost ceilings; falls back if that fails too) or {@code keep} (write
         * it anyway). The default is the safe one because a consolidation deletes its
         * originals. Unknown values log a WARN and act as the default. Ignored while
         * {@code citeSources} is false.
         */
        private String onValidationFailure = "fallback_to_previous";
        private int pruneStaleAfterDays = 90;
        private boolean summarizeInteractions = false;
        private String llmProvider = "anthropic";
        private String llmModel = "claude-sonnet-4-6";
        private double maxCostPerRun = 0.50;

        /**
         * USD price per 1M input tokens of {@link #llmModel}, for the
         * {@link #maxCostPerRun} budget. Null (the default): Dream assumes the
         * documented upper-bound rate instead, which overestimates every current
         * model's spend — so the budget stops early rather than late. Set both prices
         * to make the budget accurate.
         */
        private Double inputPricePer1M;

        /** USD price per 1M output tokens of {@link #llmModel}; see above. */
        private Double outputPricePer1M;

        /** Minimum entries in a group before summarization triggers. */
        private int summarizeMinEntries = 5;

        /** Target number of entries per group after consolidation. */
        private int summarizeTargetEntries = 2;

        /**
         * Grouping strategy: "category" (group by fact/preference/context) or "all"
         * (single group).
         */
        private String summarizeGroupBy = "category";

        /**
         * Whether to sub-group by sourceAgentId before consolidating. true = entries
         * from different agents stay separate (preserves provenance). false = entries
         * from all agents consolidated together (better compression).
         * <p>
         * <b>Note:</b> this switch never applies to {@code self}-scoped memories. Those
         * are always sub-grouped by {@code sourceAgentId}, because merging them across
         * agents would produce a single entry readable by agents that never had access
         * to the originals.
         */
        private boolean preserveAgentProvenance = false;

        /**
         * Whether this agent's dream cycle may act on memories written by
         * <em>other</em> agents.
         * <p>
         * Every knob in this block — {@link #getPruneStaleAfterDays()}, the grouping
         * strategy, the consolidation model and its endpoint — comes from exactly one
         * agent. Letting that agent's cycle delete or rewrite another agent's memories
         * means a retention value their owner never configured decides when their data
         * disappears, and (with {@link #isSummarizeInteractions()} on) their text is
         * sent to this agent's provider. So the default is {@code false}: the cycle
         * only touches entries whose {@code sourceAgentId} is the firing agent, the
         * same ownership rule {@code UserMemoryTool} applies before evicting.
         * <p>
         * Set to {@code true} for a dedicated housekeeping agent that is meant to
         * maintain the user's whole memory set across agents — the cross-agent
         * consolidation {@link #isPreserveAgentProvenance()}{@code =false} describes.
         * Entries without a {@code sourceAgentId} (legacy/migrated rows) are only in
         * scope in this mode, since no agent owns them. An entry merged from several
         * agents' entries is this agent's own model text and is written as this
         * agent's, so another agent that requires peer verification does not read it as
         * its own or the user's.
         *
         * @since 6.1.0
         */
        private boolean crossAgentMaintenance = false;

        /**
         * Model parameters for the consolidation LLM — {@code apiKey}, {@code baseUrl},
         * {@code temperature}, … — passed through to {@code ChatModelRegistry} exactly
         * like an LLM task's {@code parameters} block, so {@code ${vault:...}} and
         * {@code ${vars:...}} references resolve the same way.
         * <p>
         * Dream is a background job with no parent LLM task, so unlike the rolling
         * conversation summary it has nothing to inherit credentials from — they must
         * be configured here. Example:
         *
         * <pre>
         * "parameters": { "apiKey": "${vault:anthropic-api-key}" }
         * </pre>
         */
        private Map<String, String> parameters = new HashMap<>();

        /**
         * @deprecated Since 6.1.0. Superseded by {@link #getMaxCostPerRun()}, which is
         *             the real budget: a call count says nothing about spend, because
         *             different consolidations cost vastly different amounts. It is
         *             <em>still enforced as a secondary backstop</em> whenever a stored
         *             configuration actually carries the field
         *             ({@link #isMaxSummarizationCallsSet()}) — silently discarding a
         *             ceiling an operator wrote would let a config that says "at most 3
         *             calls" make hundreds. Configurations that never set it are
         *             bounded by the dollar budget alone, so this field's default value
         *             never caps anything on its own.
         */
        @Deprecated(since = "6.1.0", forRemoval = true)
        private int maxSummarizationCalls = 10;

        /**
         * Whether {@link #maxSummarizationCalls} was explicitly configured, as opposed
         * to sitting at its default. Set by the setter, which Jackson calls only when
         * the property is present in the stored/imported JSON — that is what lets the
         * deprecated ceiling stay honoured for the configs that declare it without
         * imposing it on the ones that do not.
         */
        private boolean maxSummarizationCallsSet = false;

        /**
         * LLM instructions for memory consolidation. Customizable by the agent
         * designer. Entries are appended as JSON after this prompt.
         */
        private String summarizationPrompt = DEFAULT_SUMMARIZATION_PROMPT;

        /**
         * The built-in consolidation prompt — the field's default, and what Dream uses
         * when a stored config sets {@code summarizationPrompt} to null or blank.
         */
        public static final String DEFAULT_SUMMARIZATION_PROMPT = "You are a memory consolidation assistant. Given a list of remembered facts "
                + "about a user, distill them into fewer, non-redundant entries. Preserve all "
                + "important details. Remove duplicates and merge related facts. Each entry "
                + "should be a single, clear statement.\n\n"
                + "Respond ONLY with a JSON array: [{\"key\": \"...\", \"value\": \"...\"}]\n"
                + "Do not add any text outside the JSON array.";

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getSchedule() {
            return schedule;
        }

        public void setSchedule(String schedule) {
            this.schedule = schedule;
        }

        public boolean isDetectContradictions() {
            return detectContradictions;
        }

        public void setDetectContradictions(boolean detectContradictions) {
            this.detectContradictions = detectContradictions;
        }

        public String getContradictionResolution() {
            return contradictionResolution;
        }

        public void setContradictionResolution(String contradictionResolution) {
            this.contradictionResolution = contradictionResolution;
        }

        public boolean isCiteSources() {
            return citeSources;
        }

        public void setCiteSources(boolean citeSources) {
            this.citeSources = citeSources;
        }

        public String getOnValidationFailure() {
            return onValidationFailure;
        }

        public void setOnValidationFailure(String onValidationFailure) {
            this.onValidationFailure = onValidationFailure;
        }

        public int getPruneStaleAfterDays() {
            return pruneStaleAfterDays;
        }

        public void setPruneStaleAfterDays(int pruneStaleAfterDays) {
            this.pruneStaleAfterDays = pruneStaleAfterDays;
        }

        public boolean isSummarizeInteractions() {
            return summarizeInteractions;
        }

        public void setSummarizeInteractions(boolean summarizeInteractions) {
            this.summarizeInteractions = summarizeInteractions;
        }

        public String getLlmProvider() {
            return llmProvider;
        }

        public void setLlmProvider(String llmProvider) {
            this.llmProvider = llmProvider;
        }

        public String getLlmModel() {
            return llmModel;
        }

        public void setLlmModel(String llmModel) {
            this.llmModel = llmModel;
        }

        public double getMaxCostPerRun() {
            return maxCostPerRun;
        }

        public void setMaxCostPerRun(double maxCostPerRun) {
            this.maxCostPerRun = maxCostPerRun;
        }

        public Double getInputPricePer1M() {
            return inputPricePer1M;
        }

        public void setInputPricePer1M(Double inputPricePer1M) {
            this.inputPricePer1M = inputPricePer1M;
        }

        public Double getOutputPricePer1M() {
            return outputPricePer1M;
        }

        public void setOutputPricePer1M(Double outputPricePer1M) {
            this.outputPricePer1M = outputPricePer1M;
        }

        public int getSummarizeMinEntries() {
            return summarizeMinEntries;
        }

        public void setSummarizeMinEntries(int summarizeMinEntries) {
            this.summarizeMinEntries = summarizeMinEntries;
        }

        public int getSummarizeTargetEntries() {
            return summarizeTargetEntries;
        }

        /**
         * Plain assignment — the {@code >= 1} rule is enforced on the WRITE path, by
         * {@code AgentStore.create}/{@code update}, not here.
         * <p>
         * Jackson calls this setter on every MongoDB read, ZIP import and instance
         * sync, so throwing from it made any agent already stored with
         * {@code summarizeTargetEntries: 0} — legal when it was written — permanently
         * unreadable: not deployable, not exportable, and not even repairable by PUT,
         * because the read happens first. See {@code AbstractResourceStore.validate}:
         * "a document already in the database must keep loading even if the rules
         * tightened".
         */
        public void setSummarizeTargetEntries(int summarizeTargetEntries) {
            this.summarizeTargetEntries = summarizeTargetEntries;
        }

        public String getSummarizeGroupBy() {
            return summarizeGroupBy;
        }

        public void setSummarizeGroupBy(String summarizeGroupBy) {
            this.summarizeGroupBy = summarizeGroupBy;
        }

        public boolean isPreserveAgentProvenance() {
            return preserveAgentProvenance;
        }

        public void setPreserveAgentProvenance(boolean preserveAgentProvenance) {
            this.preserveAgentProvenance = preserveAgentProvenance;
        }

        public boolean isCrossAgentMaintenance() {
            return crossAgentMaintenance;
        }

        public void setCrossAgentMaintenance(boolean crossAgentMaintenance) {
            this.crossAgentMaintenance = crossAgentMaintenance;
        }

        public Map<String, String> getParameters() {
            return parameters;
        }

        public void setParameters(Map<String, String> parameters) {
            this.parameters = parameters != null ? parameters : new HashMap<>();
        }

        /**
         * @deprecated Since 6.1.0. Secondary backstop only, and only when
         *             {@link #isMaxSummarizationCallsSet()} — see
         *             {@link #getMaxCostPerRun()} for the real budget.
         */
        @JsonIgnore
        @Deprecated(since = "6.1.0", forRemoval = true)
        public int getMaxSummarizationCalls() {
            return maxSummarizationCalls;
        }

        /**
         * The serialized form of {@link #getMaxSummarizationCalls()}: present only when
         * the ceiling was explicitly configured. The plain getter serialized the
         * default {@code 10} into every stored agent, and reading that document back
         * called the setter — so after one save/load round trip every config counted as
         * having "set" the deprecated ceiling, the opposite of what
         * {@link #isMaxSummarizationCallsSet()} exists to distinguish.
         */
        @JsonProperty("maxSummarizationCalls")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Deprecated(since = "6.1.0", forRemoval = true)
        Integer getMaxSummarizationCallsIfSet() {
            return maxSummarizationCallsSet ? maxSummarizationCalls : null;
        }

        /**
         * @deprecated Since 6.1.0. Prefer {@link #setMaxCostPerRun(double)}. Calling
         *             this marks the ceiling as explicitly configured, which keeps it
         *             enforced as a backstop until the field is removed.
         */
        @JsonProperty("maxSummarizationCalls")
        @Deprecated(since = "6.1.0", forRemoval = true)
        public void setMaxSummarizationCalls(int maxSummarizationCalls) {
            this.maxSummarizationCalls = maxSummarizationCalls;
            this.maxSummarizationCallsSet = true;
        }

        /**
         * True when {@link #getMaxSummarizationCalls()} was explicitly configured
         * (present in the stored/imported JSON, or set programmatically) rather than
         * left at its default. Never serialized — it is derived from the presence of
         * {@code maxSummarizationCalls}, so it survives an export/import round trip
         * without adding a field to stored agent configurations.
         *
         * @deprecated Since 6.1.0, together with the ceiling it guards.
         */
        @JsonIgnore
        @Deprecated(since = "6.1.0", forRemoval = true)
        public boolean isMaxSummarizationCallsSet() {
            return maxSummarizationCallsSet;
        }

        public String getSummarizationPrompt() {
            return summarizationPrompt;
        }

        public void setSummarizationPrompt(String summarizationPrompt) {
            this.summarizationPrompt = summarizationPrompt;
        }
    }

    /**
     * Memory management policy. Currently contains strict write discipline
     * settings; will be extended in future phases with context selection,
     * auto-compaction, and consolidation.
     *
     * @since 6.0.0
     */
    public static class MemoryPolicy {
        private StrictWriteDiscipline strictWriteDiscipline = new StrictWriteDiscipline();

        public StrictWriteDiscipline getStrictWriteDiscipline() {
            return strictWriteDiscipline;
        }

        public void setStrictWriteDiscipline(StrictWriteDiscipline strictWriteDiscipline) {
            this.strictWriteDiscipline = strictWriteDiscipline;
        }

        /**
         * Returns true if strict write discipline is enabled and its mode is not
         * "keep_all" (which preserves backwards-compatible behavior).
         * <p>
         * {@code @JsonIgnore} because it is derived from {@code strictWriteDiscipline}
         * rather than stored alongside it. Jackson wrote an {@code effectivelyEnabled}
         * key that nothing could read back, which turned into a 400 on every agent
         * configuration EDDI itself serializes once
         * {@code StrictConfigurationBodyInterceptor} began rejecting unknown keys.
         */
        @JsonIgnore
        public boolean isEffectivelyEnabled() {
            return strictWriteDiscipline != null && strictWriteDiscipline.isEnabled()
                    && !"keep_all".equals(strictWriteDiscipline.getOnFailure());
        }
    }

    /**
     * Strict write discipline: on task failure, raw data is marked uncommitted and
     * an error digest is injected into the conversation output.
     * <p>
     * Modes:
     * <ul>
     * <li>{@code digest} (default) — raw data hidden, concise error summary visible
     * to LLM as a special output type</li>
     * <li>{@code exclude_all} — raw data hidden, no error info visible</li>
     * <li>{@code keep_all} — everything visible (backwards-compatible)</li>
     * </ul>
     *
     * @since 6.0.0
     */
    public static class StrictWriteDiscipline {
        private boolean enabled = false;
        private String onFailure = "digest";
        /**
         * Keep running the remaining workflow tasks after a task failed (its output
         * already rolled back and replaced by the digest / {@code task_failed_*}
         * action). Off by default — the turn then ends in {@code ERROR}, as it always
         * has. On, a later task can answer in the SAME turn: an output set keyed on
         * {@code task_failed_<taskId>} renders a fallback, an LLM task placed after a
         * failed HTTP call sees the digest. Without it a failing task returned an empty
         * reply and a fallback rule could only react on the following turn.
         */
        private boolean continueOnFailure = false;

        public boolean isContinueOnFailure() {
            return continueOnFailure;
        }

        public void setContinueOnFailure(boolean continueOnFailure) {
            this.continueOnFailure = continueOnFailure;
        }

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getOnFailure() {
            return onFailure;
        }

        public void setOnFailure(String onFailure) {
            this.onFailure = onFailure;
        }
    }

    /**
     * Session management configuration. Controls automatic checkpointing.
     * <p>
     * <strong>Note:</strong> Conversation forking (session branching) is planned
     * for a future release. When implemented, forking config fields will be added
     * here alongside the implementation.
     * <p>
     * <strong>Current wiring status — read before relying on these fields.</strong>
     * A checkpoint captures the conversation PROPERTIES only; rolling one back does
     * not restore steps, outputs or external side-effects (see
     * {@code MemorySnapshotService#rollbackToCheckpoint}). Checkpointing itself is
     * performed unconditionally by the tool loop ({@code ToolLoopRunner}) before
     * every tool call — {@link AutoSnapshot#isEnabled()} and
     * {@link AutoSnapshot#getTriggerOn()} are NOT consulted yet, and
     * {@link #getMaxCheckpointsPerConversation()} is honoured only where a caller
     * passes it to {@code MemorySnapshotService#createCheckpoint(..., int)}. No
     * production caller does: {@code ToolLoopRunner} uses the 3-arg overload
     * because {@code SessionManagement} has no slot on {@code IConversationMemory}
     * (unlike {@link UserMemoryConfig} and {@link MemoryPolicy}), so
     * auto-checkpointing always prunes to the service default of 10.
     *
     * @since 6.0.0
     */
    public static class SessionManagement {
        private AutoSnapshot autoSnapshot;
        private int maxCheckpointsPerConversation = 10;

        public AutoSnapshot getAutoSnapshot() {
            return autoSnapshot;
        }

        public void setAutoSnapshot(AutoSnapshot autoSnapshot) {
            this.autoSnapshot = autoSnapshot;
        }

        public int getMaxCheckpointsPerConversation() {
            return maxCheckpointsPerConversation;
        }

        public void setMaxCheckpointsPerConversation(int maxCheckpointsPerConversation) {
            this.maxCheckpointsPerConversation = maxCheckpointsPerConversation;
        }

        /**
         * Auto-snapshot configuration. Intended to create checkpoints only before
         * state-changing tool executions when enabled.
         * <p>
         * <strong>Reserved — not yet honoured by the engine.</strong>
         * Auto-checkpointing currently runs before every tool call regardless of these
         * values; see the wiring note on {@link SessionManagement}.
         */
        public static class AutoSnapshot {
            private boolean enabled = false;
            /** Events that trigger auto-snapshots: "before_tool", "before_action" */
            private List<String> triggerOn = new ArrayList<>();

            public boolean isEnabled() {
                return enabled;
            }

            public void setEnabled(boolean enabled) {
                this.enabled = enabled;
            }

            public List<String> getTriggerOn() {
                return triggerOn;
            }

            public void setTriggerOn(List<String> triggerOn) {
                this.triggerOn = triggerOn;
            }
        }
    }

    /**
     * HITL approval timeout configuration. Controls what happens when a
     * human-in-the-loop approval is not provided within the configured duration.
     *
     * @since 6.0.0
     */
    public static class HitlConfig {
        /** ISO-8601 duration (e.g., "PT30S"), null = indefinite. */
        private String approvalTimeout;
        private HitlTimeoutPolicy timeoutPolicy = HitlTimeoutPolicy.WAIT_INDEFINITELY;
        /**
         * Designer-supplied reason shown to approvers in pending-approval listings and
         * approval-status (e.g. "Deletion requires manager sign-off"). Answers "what am
         * I approving?" — falls back to a generic reason when absent.
         */
        private String pauseReason;

        public String getApprovalTimeout() {
            return approvalTimeout;
        }

        public void setApprovalTimeout(String approvalTimeout) {
            this.approvalTimeout = approvalTimeout;
        }

        public HitlTimeoutPolicy getTimeoutPolicy() {
            return timeoutPolicy;
        }

        public void setTimeoutPolicy(HitlTimeoutPolicy timeoutPolicy) {
            // JSON "timeoutPolicy": null must not wipe the default (mirrors the
            // group-level HitlConfig setters)
            if (timeoutPolicy != null) {
                this.timeoutPolicy = timeoutPolicy;
            }
        }

        public String getPauseReason() {
            return pauseReason;
        }

        public void setPauseReason(String pauseReason) {
            this.pauseReason = pauseReason;
        }

        /**
         * Agent-level default tool-approval gating (tool-level HITL). Applies to every
         * LLM task in the agent unless a task overrides it with its own
         * {@code toolApprovals}. Absent = no tool gating.
         *
         * @since 6.0.0
         */
        private ToolApprovalsConfig toolApprovals;

        public ToolApprovalsConfig getToolApprovals() {
            return toolApprovals;
        }

        public void setToolApprovals(ToolApprovalsConfig toolApprovals) {
            this.toolApprovals = toolApprovals;
        }

        /**
         * Sampled audit of ungated tool calls and the earned-autonomy policy — see
         * {@link OversightConfig}. Absent = nothing sampled, nothing recommended or
         * suspended.
         *
         * @since 6.7.0
         */
        private OversightConfig oversight;

        public OversightConfig getOversight() {
            return oversight;
        }

        public void setOversight(OversightConfig oversight) {
            this.oversight = oversight;
        }

        /** Default for {@link #maxRevisionsPerTurn} when the field is absent. */
        public static final int DEFAULT_MAX_REVISIONS_PER_TURN = 3;

        /**
         * What a {@code REJECTED} decision on a behavior-rule pause does. {@code SKIP}
         * (default) is the behaviour before 6.6: the remaining tasks are skipped and
         * the note is shown. {@code REVISE}: a rejection carrying a note makes the
         * model revise the answer it gave before the pause (see
         * {@link HitlRejectionAction}). Tool-call pauses are unaffected.
         *
         * @since 6.6.0
         */
        private HitlRejectionAction onRejection = HitlRejectionAction.SKIP;

        /**
         * How many times one turn may be revised under {@code onRejection: REVISE}
         * before a further rejection skips, {@code 1}..{@code 10}. Absent = 3.
         *
         * @since 6.6.0
         */
        private Integer maxRevisionsPerTurn;

        public HitlRejectionAction getOnRejection() {
            return onRejection;
        }

        public void setOnRejection(HitlRejectionAction onRejection) {
            // "onRejection": null keeps the default, like timeoutPolicy
            if (onRejection != null) {
                this.onRejection = onRejection;
            }
        }

        public Integer getMaxRevisionsPerTurn() {
            return maxRevisionsPerTurn;
        }

        public void setMaxRevisionsPerTurn(Integer maxRevisionsPerTurn) {
            this.maxRevisionsPerTurn = maxRevisionsPerTurn;
        }

        /** {@link #maxRevisionsPerTurn}, or its default when absent. */
        @JsonIgnore
        public int effectiveMaxRevisionsPerTurn() {
            return maxRevisionsPerTurn != null ? maxRevisionsPerTurn : DEFAULT_MAX_REVISIONS_PER_TURN;
        }

        /**
         * Edit-on-approve and the audit taxonomy (approval category, reason codes) —
         * see {@link HitlReviewConfig}. Absent = approve/reject only, derived category,
         * built-in reason codes.
         *
         * @since 6.7.0
         */
        private HitlReviewConfig review;

        public HitlReviewConfig getReview() {
            return review;
        }

        public void setReview(HitlReviewConfig review) {
            this.review = review;
        }

        /**
         * Context rendered for the approver when this agent pauses a conversation: the
         * draft, its sources, the claims it makes (see {@link ApprovalContextBlock}).
         * Rendered once when the pause is committed. Absent = no context, the card is
         * unchanged.
         *
         * @since 6.7.0
         */
        private List<ApprovalContextBlock> approvalContext;

        public List<ApprovalContextBlock> getApprovalContext() {
            return approvalContext;
        }

        public void setApprovalContext(List<ApprovalContextBlock> approvalContext) {
            this.approvalContext = approvalContext;
        }

        /**
         * Strict plan binding: a human decision on this agent's pauses must carry the
         * pause's {@code planHash} (from approval-status), or it is refused with a 400
         * and the pause stays. Absent or {@code false} = a decision without the hash is
         * accepted and logged, as clients that predate plan hashing send it. The
         * deployment property {@code eddi.hitl.plan-hash.strict} turns it on for every
         * agent. Automated decisions (timeouts) are never refused for it.
         *
         * @since 6.8.0
         */
        private Boolean requirePlanHash;

        public Boolean getRequirePlanHash() {
            return requirePlanHash;
        }

        public void setRequirePlanHash(Boolean requirePlanHash) {
            this.requirePlanHash = requirePlanHash;
        }

        /**
         * Who is told when this agent pauses a conversation for approval —
         * {@code notify.email.recipients} (a mail that links to the Manager's approvals
         * page, carries no conversation content and confers no right to decide) and
         * {@code notify.slack.integration} (the named Slack integration's approval
         * card, whose buttons its {@code hitlApproverUserIds} may press). Absent =
         * nobody is mailed, and a card is posted only through the deployment default
         * {@code eddi.slack.hitl.notify.default-integration}.
         *
         * @since 6.6.0
         */
        private HitlNotifyConfig notify;

        public HitlNotifyConfig getNotify() {
            return notify;
        }

        public void setNotify(HitlNotifyConfig notify) {
            this.notify = notify;
        }
    }

    /**
     * How Agent Health judges this version's conversations — outcome mappings, the
     * silence assumption, inactivity windows, the self-report tool (see
     * {@link HealthConfig}). Absent applies every default.
     *
     * @since 6.7.0
     */
    private HealthConfig healthConfig;

    public HealthConfig getHealthConfig() {
        return healthConfig;
    }

    public void setHealthConfig(HealthConfig healthConfig) {
        this.healthConfig = healthConfig;
    }
}
