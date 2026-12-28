/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels.model;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Standalone configuration for a channel integration. Decouples channel routing
 * and credentials from {@code AgentConfiguration}, supporting multi-target
 * channels and cross-platform extensibility (Slack, Teams, Discord).
 * <p>
 * One {@code ChannelIntegrationConfiguration} represents one platform channel
 * (e.g., a single Slack channel) with one or more {@link ChannelTarget}s that
 * map trigger keywords to agents or groups.
 *
 * @since 6.1.0
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ChannelIntegrationConfiguration {

    private String name;
    private String channelType;
    private Map<String, String> platformConfig;
    private EmailControl emailControl;
    private WatchSettings watch;
    private List<ChannelTarget> targets;
    private String defaultTargetName;
    private ChannelKeyProof keyProof;

    public ChannelIntegrationConfiguration() {
        this.platformConfig = new HashMap<>();
        this.targets = new ArrayList<>();
    }

    /**
     * Human-readable name for this integration (e.g., "Engineering AI Hub").
     */
    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    /**
     * Platform type. Validated server-side against the registered
     * {@code ChannelTypeDescriptor} beans. Built in: {@code "slack"},
     * {@code "webhook"}, {@code "email"}, {@code "watch"}.
     * <p>
     * Deliberately a String (not an enum) so downstream forks can register custom
     * adapters by adding a descriptor bean.
     */
    public String getChannelType() {
        return channelType;
    }

    public void setChannelType(String channelType) {
        this.channelType = channelType;
    }

    /**
     * Platform-specific credentials and identifiers. Keys depend on
     * {@link #channelType}:
     * <ul>
     * <li><b>slack:</b> {@code channelId}, {@code botToken},
     * {@code signingSecret}</li>
     * <li><b>Connection-backed types</b> (new adapters, e.g. a future {@code teams}
     * or {@code discord}): ids and options only, exactly the keys the type's
     * {@code ChannelTypeDescriptor} declares. That declaration must include
     * {@code connection}, the EDDI connection that holds the credential, next to
     * the adapter's own keys; the registry refuses a descriptor that omits it. Any
     * other key is refused at save time, a plaintext token as much as a
     * {@code ${vault:...}} reference.</li>
     * <li><b>webhook:</b> {@code signingSecret} (required, a vault reference),
     * {@code signatureScheme}, {@code signatureHeader}, {@code signatureEncoding},
     * {@code signaturePrefix}, {@code eventTypeHeader}, {@code eventTypePath},
     * {@code eventIdHeader}, {@code inputTemplate}, {@code conversationStrategy},
     * {@code correlationKeyPath}, {@code maxDeliveriesPerWindow} — see
     * {@link WebhookChannelSettings}. No {@code channelId}: a webhook integration
     * is addressed by its resource id.</li>
     * <li><b>email:</b> {@code mode}, {@code connection}, {@code host},
     * {@code address}, ... — see {@link EmailChannelSettings}. No secrets: the
     * credentials come from the named connection.</li>
     * </ul>
     * Slack and webhook secret values should use vault references:
     * {@code ${vault:key-name}}.
     * <p>
     * <b>Optional HITL (human-in-the-loop) keys — slack only:</b>
     * <ul>
     * <li>{@code hitlApprovalChannel} — the Slack channel id where HITL approval
     * notifications are posted when a conversation in this integration pauses
     * ({@code AWAITING_HUMAN}). If unset, no approval notification is sent (the
     * pause notice still appears in the originating thread).</li>
     * <li>{@code hitlApproverUserIds} — comma-separated Slack user ids permitted to
     * approve/reject via the interactive buttons. <b>Fail-closed:</b> if this is
     * unset, the approval notification is posted <i>without</i> buttons
     * (notification-only) — nobody can decide from Slack. A Slack user not in this
     * list who clicks a button is rejected. The interactivity endpoint is
     * {@code POST /integrations/slack/interactive}.</li>
     * </ul>
     */
    public Map<String, String> getPlatformConfig() {
        return new HashMap<>(platformConfig);
    }

    public void setPlatformConfig(Map<String, String> platformConfig) {
        this.platformConfig = platformConfig == null ? new HashMap<>() : new HashMap<>(platformConfig);
    }

    /**
     * The typed settings of an email integration that the flat
     * {@link #getPlatformConfig() platformConfig} cannot hold (S/MIME signing, and
     * the sender, review and approval policies of later phases) — see
     * {@link EmailControl}. Email integrations only: any other channel type
     * carrying it is refused. Null when unset; every field then reads as its
     * default.
     *
     * @since 6.7.0
     */
    public EmailControl getEmailControl() {
        return emailControl;
    }

    public void setEmailControl(EmailControl emailControl) {
        this.emailControl = emailControl;
    }

    /**
     * The settings of a {@code watch} integration: the feeds it polls and how it
     * delivers. Watch integrations only: any other channel type carrying it is
     * refused.
     *
     * @since 6.8.0
     */
    public WatchSettings getWatch() {
        return watch;
    }

    public void setWatch(WatchSettings watch) {
        this.watch = watch;
    }

    /**
     * What the last save proved about the application this integration declares
     * (see {@link ChannelKeyProof}); server-written, null when no save has proved
     * one, as for a restored or directly written document.
     */
    public ChannelKeyProof getKeyProof() {
        return keyProof;
    }

    public void setKeyProof(ChannelKeyProof keyProof) {
        this.keyProof = keyProof;
    }

    /**
     * Available targets in this channel. Each target maps trigger keywords to an
     * agent or group. At least one target is required.
     */
    public List<ChannelTarget> getTargets() {
        return new ArrayList<>(targets);
    }

    public void setTargets(List<ChannelTarget> targets) {
        this.targets = targets == null ? new ArrayList<>() : new ArrayList<>(targets);
    }

    /**
     * Name of the target to use when no trigger keyword matches. Must reference an
     * existing target in {@link #targets}. Required.
     */
    public String getDefaultTargetName() {
        return defaultTargetName;
    }

    public void setDefaultTargetName(String defaultTargetName) {
        this.defaultTargetName = defaultTargetName;
    }
}
