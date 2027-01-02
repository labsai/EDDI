/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels.rest;

import ai.labs.eddi.integrations.slack.SlackConfig;
import ai.labs.eddi.integrations.slack.SlackWorkspaceVerifier;
import ai.labs.eddi.secrets.VaultHostAllowlist;
import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.configs.channels.IChannelIntegrationStore;
import ai.labs.eddi.configs.channels.IRestChannelIntegrationStore;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.configs.channels.model.EmailLogView;
import ai.labs.eddi.configs.channels.model.EmailControl;
import ai.labs.eddi.configs.channels.model.EmailHeldMailView;
import ai.labs.eddi.configs.channels.model.EmailPolicySummary;
import ai.labs.eddi.configs.channels.model.EmailSelfTestResult;
import ai.labs.eddi.configs.channels.model.EmailSenderLists;
import ai.labs.eddi.configs.channels.model.EmailSendOut;
import ai.labs.eddi.configs.channels.model.EmailSenderRoles;
import ai.labs.eddi.configs.channels.model.EmailSuppressionView;
import ai.labs.eddi.configs.channels.model.ObserveConfig;
import ai.labs.eddi.configs.channels.model.WebhookChannelSettings;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.engine.hitl.tools.ToolApprovalPatterns;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.SpaceReferenceGuard;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.rest.RedactionMarkerGuard;
import ai.labs.eddi.configs.rest.RestVersionInfo;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IDescriptorStore;
import ai.labs.eddi.engine.mail.AddressNormalizer;
import ai.labs.eddi.engine.mail.MentionExtractor;
import ai.labs.eddi.integrations.channels.ChannelConnectionCredentials;
import ai.labs.eddi.integrations.channels.ChannelTypeDescriptor;
import ai.labs.eddi.integrations.channels.ChannelTypeRegistry;
import ai.labs.eddi.integrations.channels.hitl.ChannelApproverAuthority;
import ai.labs.eddi.integrations.email.EmailChannelSupport;
import ai.labs.eddi.integrations.email.SenderPatterns;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger;
import ai.labs.eddi.integrations.email.EmailSelfTest;
import ai.labs.eddi.utils.RestUtilities;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor;
import ai.labs.eddi.secrets.sanitize.SecretRedactionFilter;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.integrations.email.EmailHeldMailReview;
import ai.labs.eddi.integrations.email.EmailIntegrationDirectory;
import ai.labs.eddi.integrations.email.ledger.EmailReviewState;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.LedgerEntry;
import ai.labs.eddi.integrations.email.ledger.IEmailSuppressionStore;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.ServiceUnavailableException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.net.URI;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * REST implementation for channel integration configuration CRUD. Includes
 * validation for trigger uniqueness, default target, and channel type.
 *
 * @since 6.1.0
 */
@ApplicationScoped
@OrgBound
public class RestChannelIntegrationStore implements IRestChannelIntegrationStore {
    private static final Logger LOG = Logger.getLogger(RestChannelIntegrationStore.class);

    /**
     * Response header carrying save-time warnings: comma-separated stable codes
     * (see {@link EmailChannelSettings#WARNING_OPEN_TRIGGER}), absent when there
     * are none. A warning never refuses a save.
     */
    public static final String WARNINGS_HEADER = "X-Eddi-Warnings";

    /**
     * Trigger keywords that are reserved by the router and must not be configured.
     */
    private static final Set<String> RESERVED_TRIGGERS = Set.of("help");

    private final IChannelIntegrationStore channelStore;
    private final IDocumentDescriptorStore documentDescriptorStore;
    private final ResourceAccessGuard resourceAccessGuard;
    private final RestVersionInfo<ChannelIntegrationConfiguration> restVersionInfo;
    private final Instance<EmailChannelSupport> emailSupport;
    private final SecretResolver secretResolver;

    /** The save-time length check of a webhook signing secret. */
    private static final SecretAccess CHANNEL_SECRET_ACCESS = SecretAccess.outsideAgentGrants("channel integration (signing secret check)");
    private final ChannelTargetRouter channelTargetRouter;

    /**
     * The registered channel types ({@link ChannelTypeDescriptor} beans), which
     * replace the hard-coded set of type names this class used to validate against.
     * {@code webhook} is validated by {@link WebhookChannelSettings#validate};
     * {@code email} by {@link EmailChannelSettings#validate} and, against the
     * deployment, by {@link EmailChannelSupport}.
     */
    private final ChannelTypeRegistry channelTypes;

    /**
     * Checks the connection a connection-backed type names; {@code null} (the
     * shorter constructors, used by tests) skips only that deployment check.
     */
    private final ChannelConnectionCredentials channelCredentials;

    public RestChannelIntegrationStore(IChannelIntegrationStore channelStore,
            IDocumentDescriptorStore documentDescriptorStore,
            ResourceAccessGuard resourceAccessGuard) {
        this(channelStore, documentDescriptorStore, resourceAccessGuard, (Instance<EmailChannelSupport>) null, (SecretResolver) null, null);
    }

    public RestChannelIntegrationStore(IChannelIntegrationStore channelStore,
            IDocumentDescriptorStore documentDescriptorStore,
            ResourceAccessGuard resourceAccessGuard,
            Instance<EmailChannelSupport> emailSupport) {
        this(channelStore, documentDescriptorStore, resourceAccessGuard, emailSupport, null, null);
    }

    public RestChannelIntegrationStore(IChannelIntegrationStore channelStore,
            IDocumentDescriptorStore documentDescriptorStore,
            ResourceAccessGuard resourceAccessGuard,
            SecretResolver secretResolver) {
        this(channelStore, documentDescriptorStore, resourceAccessGuard, null, secretResolver, null);
    }

    public RestChannelIntegrationStore(IChannelIntegrationStore channelStore,
            IDocumentDescriptorStore documentDescriptorStore,
            ResourceAccessGuard resourceAccessGuard,
            Instance<EmailChannelSupport> emailSupport,
            SecretResolver secretResolver) {
        this(channelStore, documentDescriptorStore, resourceAccessGuard, emailSupport, secretResolver, null);
    }

    public RestChannelIntegrationStore(IChannelIntegrationStore channelStore,
            IDocumentDescriptorStore documentDescriptorStore,
            ResourceAccessGuard resourceAccessGuard,
            SecretResolver secretResolver,
            ChannelTargetRouter channelTargetRouter) {
        this(channelStore, documentDescriptorStore, resourceAccessGuard, null, secretResolver, channelTargetRouter);
    }

    /**
     * @param channelTargetRouter
     *            consulted for legacy connectors serving a channel; {@code null}
     *            (the shorter constructors, used by tests) skips only that check
     */
    public RestChannelIntegrationStore(IChannelIntegrationStore channelStore,
            IDocumentDescriptorStore documentDescriptorStore,
            ResourceAccessGuard resourceAccessGuard,
            Instance<EmailChannelSupport> emailSupport,
            SecretResolver secretResolver,
            ChannelTargetRouter channelTargetRouter) {
        this(channelStore, documentDescriptorStore, resourceAccessGuard, emailSupport, secretResolver, channelTargetRouter,
                ChannelTypeRegistry.builtIns(), null);
    }

    @Inject
    public RestChannelIntegrationStore(IChannelIntegrationStore channelStore,
            IDocumentDescriptorStore documentDescriptorStore,
            ResourceAccessGuard resourceAccessGuard,
            Instance<EmailChannelSupport> emailSupport,
            SecretResolver secretResolver,
            ChannelTargetRouter channelTargetRouter,
            ChannelTypeRegistry channelTypes,
            ChannelConnectionCredentials channelCredentials) {
        this.channelTypes = channelTypes != null ? channelTypes : ChannelTypeRegistry.builtIns();
        this.channelCredentials = channelCredentials;
        this.secretResolver = secretResolver;
        this.channelTargetRouter = channelTargetRouter;
        restVersionInfo = new RestVersionInfo<>(resourceURI, channelStore, documentDescriptorStore, resourceAccessGuard);
        this.channelStore = channelStore;
        this.documentDescriptorStore = documentDescriptorStore;
        this.resourceAccessGuard = resourceAccessGuard;
        this.emailSupport = emailSupport;
    }

    private static boolean isEmail(ChannelIntegrationConfiguration configuration) {
        return configuration != null && EmailChannelSettings.CHANNEL_TYPE.equalsIgnoreCase(configuration.getChannelType());
    }

    /**
     * Held mail (v3 phase C3); field-injected so the constructors stay as they are.
     */
    @Inject
    Instance<EmailHeldMailReview> heldMail;

    /** The caller's roles, for the held-mail reviewer check. */
    @Inject
    Instance<SecurityIdentity> securityIdentity;

    private EmailHeldMailReview heldMail() {
        if (heldMail == null || !heldMail.isResolvable()) {
            throw new ServiceUnavailableException("Held mail is not available on this node.");
        }
        return heldMail.get();
    }

    // --- Held mail (email channel v3 plan §7) ----------------------------------

    /** The email integrations, for the cross-integration held-mail read. */
    @Inject
    Instance<EmailIntegrationDirectory> emailDirectory;

    @Override
    public List<EmailHeldMailView.Queue> readAllHeldEmail(Integer limit) {
        refuseTaintedRead();
        if (emailDirectory == null || !emailDirectory.isResolvable()) {
            throw new ServiceUnavailableException("Held mail is not available on this node.");
        }
        List<EmailHeldMailView.Queue> queues = new ArrayList<>();
        for (EmailIntegrationDirectory.EmailIntegration integration : emailDirectory.get().scan()) {
            boolean editor = callerEdits(integration.id());
            if (!editor && !mayReview(integration.settings().reviewers())) {
                continue;
            }
            EmailHeldMailView.Queue queue = forCaller(heldMail().queue(integration.id(), integration.configuration(), limit == null ? 50 : limit),
                    editor);
            if (!queue.items().isEmpty()) {
                queues.add(queue);
            }
        }
        return queues;
    }

    @Override
    public EmailHeldMailView.Queue readHeldEmail(String id, Integer limit) {
        refuseTaintedRead();
        ChannelIntegrationConfiguration current = requireReviewer(id);
        return forCaller(heldMail().queue(id, current, limit == null ? 50 : limit), callerEdits(id));
    }

    @Override
    public EmailHeldMailView.Preview readHeldEmailPreview(String id, String rowId) {
        refuseTaintedRead();
        ChannelIntegrationConfiguration current = requireReviewer(id);
        LedgerEntry row = heldMail().heldRow(id, rowId).orElseThrow(() -> new NotFoundException("No held mail " + rowId + " on " + id + "."));
        try {
            EmailHeldMailView.Preview preview = heldMail().preview(id, current, row);
            return new EmailHeldMailView.Preview(forCaller(preview.item(), callerEdits(id)), preview.fromName(), preview.subject(), preview.text(),
                    preview.textTruncated(), preview.attachments());
        } catch (EmailHeldMailReview.PreviewUnavailable e) {
            if (e.getCause() != null) {
                throw new ServiceUnavailableException(e.getMessage());
            }
            throw new WebApplicationException(e.getMessage(),
                    Response.status(Response.Status.CONFLICT).type(MediaType.TEXT_PLAIN).entity(e.getMessage()).build());
        }
    }

    /**
     * A reviewer's decision (v3 plan §7.3). The order is the security model:
     * <ol>
     * <li>never from a conversation an email started ({@code origin=email}, §5.3) —
     * checked here as well as by {@code TaintedRequestFilter} and the MCP
     * guard;</li>
     * <li>the caller may review (EDIT, or a reviewer);</li>
     * <li>{@code runAndAllow} additionally needs EDIT and the stored aligned pass:
     * a forged From fails the allowlist before authentication is looked at, so the
     * reason alone cannot tell. The address added is the row's, never the
     * request's;</li>
     * <li>for {@code runAndAllow} the allowlist is written first, through the same
     * path as {@code update_email_senders}; only then is the mail released. A
     * failed write releases nothing; a release lost to another decision after the
     * write is a 409 that says the sender was allowed.</li>
     * </ol>
     */
    @Override
    public Response decideHeldEmail(String id, String rowId, EmailHeldMailView.DecisionRequest request) {
        if (TurnOrigin.currentIsEmail()) {
            throw new ForbiddenException("A conversation an email started cannot decide held mail.");
        }
        String decision = request == null || request.decision() == null ? null : request.decision().trim();
        if (decision == null || !EmailReviewState.DECISIONS.contains(decision)) {
            throw new BadRequestException("The body must be {\"decision\": \"discard\" | \"runOnce\" | \"runAndAllow\", \"note\": \"...\"}.");
        }
        // The one version this decision reads the allowlist at and, for runAndAllow,
        // judges and writes it at: a save landing in between is a 409, never
        // overwritten or passed over unseen. Resolved inside the reviewer check, so a
        // caller who may not review gets the same 403 whether or not the integration
        // exists.
        Reviewed reviewed = requireReviewerAt(id);
        ChannelIntegrationConfiguration current = reviewed.configuration();
        int readVersion = reviewed.version();
        LedgerEntry row = heldMail().heldRow(id, rowId).orElseThrow(() -> new NotFoundException("No held mail " + rowId + " on " + id + "."));
        String note = EmailHeldMailReview.cleanNote(request.note());
        Instant now = Instant.now();
        Integer allowlistVersion = null;
        List<String> warnings = new ArrayList<>();
        switch (decision) {
            case EmailReviewState.DISCARD -> {
                if (!heldMail().discard(row, note, now)) {
                    throw decidedMeanwhile(null);
                }
                return Response
                        .ok(new EmailHeldMailView.DecisionResult(row.id(), decision, IEmailMessageLedger.State.REFUSED.name(), null, List.of()))
                        .build();
            }
            case EmailReviewState.RUN_AND_ALLOW -> {
                // Changing the allowlist needs an authoring role (eddi-admin, eddi-editor)
                // as well as edit access. The write below is a call within this class,
                // which the endpoint's role gate does not cover, and edit access alone
                // admits every caller while workspaces are not enforced: so the role is
                // checked here.
                if (!hasEditorRole()) {
                    throw new ForbiddenException("runAndAllow changes the sender allowlist, which needs the eddi-admin or eddi-editor "
                            + "role and edit access to the integration. Use runOnce.");
                }
                restVersionInfo.requireEditAccess(id);
                if (!EmailReviewState.alignedPass(row.authVerdict())) {
                    throw new BadRequestException("runAndAllow needs a sender whose DKIM and DMARC alignment passed; this mail's verdict is '"
                            + row.authVerdict() + "', so its From may be forged. Use runOnce.");
                }
                if (row.recipient() == null || row.recipient().isBlank()) {
                    throw new BadRequestException("This held mail names no sender to allow. Use runOnce.");
                }
                // The allowlist as it is now, not as it was when the mail was held. An
                // empty one admits every sender: adding this address would turn an
                // integration that was opened on purpose into "only this sender". One
                // that already matches needs no entry either. The mail is then just
                // released.
                List<String> allowlistNow = EmailChannelSettings.from(current).senderAllowlist();
                if (allowlistNow.isEmpty() || SenderPatterns.matchesAny(row.recipient(), allowlistNow)) {
                    // Nothing to write, but the judgement holds only for the version it was
                    // made on: a save since (one that closes the allowlist, say) is the same
                    // 409 the write would have met. Checked and released under the lock the
                    // saves take, so none on this node lands in between; another node's can,
                    // and then only this mail is released, as runOnce would release it.
                    synchronized (uniquenessLock) {
                        if (currentVersion(id) != readVersion) {
                            throw integrationChangedWhileDeciding();
                        }
                        if (!heldMail().release(row, decision, note, now)) {
                            throw decidedMeanwhile(null);
                        }
                    }
                    warnings.add(allowlistNow.isEmpty() ? HELD_ALLOWLIST_OPEN : HELD_SENDER_ALREADY_ALLOWED);
                } else {
                    Response saved = updateEmailSenders(id, new EmailSenderLists.UpdateRequest(readVersion,
                            new EmailSenderLists.Entries(List.of(row.recipient()), List.of()), new EmailSenderLists.Entries(List.of(), List.of()),
                            note == null ? "held mail released and its sender allowed" : note, false));
                    if (saved.getStatus() == Response.Status.CONFLICT.getStatusCode()) {
                        throw integrationChangedWhileDeciding();
                    }
                    if (saved.getEntity() instanceof EmailSenderLists.UpdateResult result) {
                        allowlistVersion = result.version();
                        warnings.addAll(result.warnings());
                    }
                    if (!heldMail().release(row, decision, note, now)) {
                        throw decidedMeanwhile(allowlistVersion != null
                                ? "The sender was added to the allowlist (version " + allowlistVersion
                                        + "), but the mail had been decided (or had expired) meanwhile and was not released."
                                : null);
                    }
                }
            }
            default -> {
                if (!heldMail().release(row, decision, note, now)) {
                    throw decidedMeanwhile(null);
                }
            }
        }
        return Response.ok(new EmailHeldMailView.DecisionResult(row.id(), decision, IEmailMessageLedger.State.RECEIVED.name(), allowlistVersion,
                warnings)).build();
    }

    private static WebApplicationException integrationChangedWhileDeciding() {
        String message = "The integration changed while deciding; nothing was released and the allowlist was not changed. Try again.";
        return new WebApplicationException(message, Response.status(Response.Status.CONFLICT).type(MediaType.TEXT_PLAIN).entity(message).build());
    }

    private static WebApplicationException decidedMeanwhile(String detail) {
        String message = detail != null ? detail : "This held mail was decided (or expired) meanwhile; nothing was changed.";
        return new WebApplicationException(message, Response.status(Response.Status.CONFLICT).type(MediaType.TEXT_PLAIN).entity(message).build());
    }

    /**
     * Whoever may decide held mail of {@code id}: EDIT on the integration, or —
     * with {@code emailControl.review.reviewers} empty — the {@code eddi-approver}
     * role, or else one of the listed user ids or {@code role:<name>} entries.
     *
     * @return the integration's current version
     */
    ChannelIntegrationConfiguration requireReviewer(String id) {
        return requireReviewerAt(id).configuration();
    }

    /**
     * An integration the caller may review held mail of, and the version it was
     * read at.
     */
    private record Reviewed(ChannelIntegrationConfiguration configuration, int version) {
    }

    /**
     * {@link #requireReviewer(String)}, also answering the version read. The
     * version is resolved inside the check, so its lookup cannot answer differently
     * for an integration that does not exist.
     */
    private Reviewed requireReviewerAt(String id) {
        if (callerEdits(id)) {
            // An editor may know that the integration exists: a 404 is no leak.
            int version = currentVersion(id);
            return new Reviewed(readEmailIntegration(id, version), version);
        }
        // Anyone else gets the same 403 for an integration that does not exist, is
        // not an email integration, or that they do not review: no existence oracle.
        int version;
        ChannelIntegrationConfiguration current;
        try {
            version = currentVersion(id);
            current = readEmailIntegration(id, version);
        } catch (NotFoundException e) {
            throw notAReviewer();
        }
        if (mayReview(EmailChannelSettings.from(current).reviewers())) {
            return new Reviewed(current, version);
        }
        throw notAReviewer();
    }

    private static ForbiddenException notAReviewer() {
        return new ForbiddenException("Only the integration's editors and its reviewers (emailControl.review.reviewers) may review held mail.");
    }

    /**
     * Whether the caller is an editor of the integration: an authoring role
     * <em>and</em> EDIT on it (no guard, or authorization off: yes). The role is
     * asked as well as the guard because the guard answers EDIT for every caller
     * unless workspaces are enforced ({@code eddi.workspaces.enabled}, off by
     * default), and the held-mail endpoints also admit {@code eddi-approver}:
     * without the role an approver would count as an editor, could run-and-allow
     * and would never be held to {@code emailControl.review.reviewers}.
     */
    private boolean callerEdits(String id) {
        return resourceAccessGuard == null || (hasEditorRole() && resourceAccessGuard.hasAccess(id, AccessLevel.EDIT));
    }

    /**
     * With workspaces disabled the resource guard grants EDIT to every caller, so
     * an {@code eddi-approver} who is no listed reviewer would pass it: EDIT counts
     * only together with an editor or admin role. An unauthenticated caller
     * (authorization off) is unchanged.
     */
    private boolean hasEditorRole() {
        SecurityIdentity identity = securityIdentity == null || !securityIdentity.isResolvable() ? null : securityIdentity.get();
        if (identity == null || identity.isAnonymous()) {
            return true;
        }
        return identity.hasRole(ADMIN_ROLE) || identity.hasRole(EDITOR_ROLE);
    }

    /**
     * A conversation an email started never reads held mail: it is other senders'
     * untrusted text, which the turn could echo or act on (v3 plan §5.3).
     */
    private static void refuseTaintedRead() {
        if (TurnOrigin.currentIsEmail()) {
            throw new ForbiddenException("A conversation an email started cannot read held mail.");
        }
    }

    /** The queue as this caller sees it: run-and-allow only for an editor. */
    private static EmailHeldMailView.Queue forCaller(EmailHeldMailView.Queue queue, boolean editor) {
        if (editor) {
            return queue;
        }
        return new EmailHeldMailView.Queue(queue.integrationId(), queue.integrationName(),
                queue.items().stream().map(item -> forCaller(item, false)).toList(), queue.truncated());
    }

    private static EmailHeldMailView.Item forCaller(EmailHeldMailView.Item item, boolean editor) {
        if (editor || !item.runAndAllowOffered()) {
            return item;
        }
        return new EmailHeldMailView.Item(item.rowId(), item.integrationId(), item.sender(), item.authVerdict(), item.heldFor(), item.heldAt(),
                item.expiresAt(), false, item.runsAnonymously());
    }

    /** Whether the caller is a reviewer by role or id. */
    boolean mayReview(List<String> reviewers) {
        SecurityIdentity identity = securityIdentity == null || !securityIdentity.isResolvable() ? null : securityIdentity.get();
        if (identity == null || identity.isAnonymous()) {
            return false;
        }
        if (reviewers.isEmpty()) {
            return identity.hasRole(APPROVER_ROLE);
        }
        String principal = identity.getPrincipal() == null ? null : identity.getPrincipal().getName();
        for (String reviewer : reviewers) {
            if (reviewer.startsWith(EmailChannelSettings.REVIEWER_ROLE_PREFIX)) {
                if (identity.hasRole(reviewer.substring(EmailChannelSettings.REVIEWER_ROLE_PREFIX.length()).trim())) {
                    return true;
                }
            } else if (reviewer.equals(principal)) {
                return true;
            }
        }
        return false;
    }

    /** The approver role (#1396). */
    static final String APPROVER_ROLE = "eddi-approver";

    /** The roles that may write an integration (the class-level gate). */
    static final String ADMIN_ROLE = "eddi-admin";
    static final String EDITOR_ROLE = "eddi-editor";

    /**
     * {@code runAndAllow} released the mail without touching the allowlist: it is
     * empty now, so every sender is admitted already.
     */
    static final String HELD_ALLOWLIST_OPEN = "email.held-allowlist-open";

    /**
     * {@code runAndAllow} released the mail without touching the allowlist: it
     * already admits this sender.
     */
    static final String HELD_SENDER_ALREADY_ALLOWED = "email.held-sender-already-allowed";

    /**
     * Warning code of a Slack integration whose workspace Slack does not confirm.
     */
    public static final String WARNING_SLACK_WORKSPACE_UNCONFIRMED = "slack-workspace-unconfirmed";

    /**
     * The sentence of {@link #WARNING_SLACK_WORKSPACE_UNCONFIRMED}. One text for
     * every reason: whether a named secret exists, can be read, or is a token Slack
     * refused is for administrators, not for everybody who may save.
     */
    static final String SLACK_WORKSPACE_UNCONFIRMED = "Saved, but the workspace of this Slack integration could not be determined, so it "
            + "may not receive messages yet: it declares no workspace (platformConfig.teamId), and none was confirmed for its "
            + "platformConfig.botToken. Enter the workspace id as teamId, or ask an administrator to check the bot token; messages are "
            + "accepted once Slack confirms the workspace for that token.";

    /**
     * Warning code of a Slack integration without {@code teamId} that somebody
     * other than an administrator saved: a hint, given without looking at the
     * token.
     */
    public static final String WARNING_SLACK_WORKSPACE_FROM_TOKEN = "slack-workspace-from-token";

    /** The sentence of {@link #WARNING_SLACK_WORKSPACE_FROM_TOKEN}. */
    static final String SLACK_WORKSPACE_FROM_TOKEN = "Saved. This Slack integration names no workspace (platformConfig.teamId), so the "
            + "workspace is taken from its bot token: messages are accepted once Slack confirms the workspace for that token. You can "
            + "enter the workspace id as teamId as well (it starts with T); the bot token has to be valid either way.";

    /**
     * A saved Slack integration that declares no workspace takes the workspace of
     * its users from its bot token. When none is confirmed for that token the
     * integration is stored — it may be completed later, and an import must not
     * fail on it — but it may receive no events, so the answer says so now: the
     * code in the warnings header, the sentence in the body, both the same whatever
     * the reason is.
     * <p>
     * Slack is asked only when an administrator saves, as in
     * {@link #requireUsableWebhookSecret}: the vault is theirs to read. Everybody
     * else gets the same hint whatever the token is.
     */
    private Response withSlackWorkspaceWarning(ChannelIntegrationConfiguration configuration, Response response) {
        if (response == null || response.getStatus() >= 300 || slackWorkspaceVerifier == null || configuration.getPlatformConfig() == null
                || !"slack".equalsIgnoreCase(configuration.getChannelType())
                || blankToNull(configuration.getPlatformConfig().get("teamId")) != null) {
            return response;
        }
        if (resourceAccessGuard != null && !resourceAccessGuard.isAdmin()) {
            return withSlackWarning(response, WARNING_SLACK_WORKSPACE_FROM_TOKEN, SLACK_WORKSPACE_FROM_TOKEN);
        }
        try {
            if (effectiveSlackWorkspace(configuration, CHANNEL_SECRET_ACCESS).outcome() == SlackWorkspaceVerifier.Outcome.VERIFIED) {
                return response;
            }
        } catch (RuntimeException e) {
            LOG.debugf("Slack workspace lookup failed: %s", sanitize(e.getMessage()));
        }
        LOG.warnf("Slack integration '%s': %s", sanitize(configuration.getName()), SLACK_WORKSPACE_UNCONFIRMED);
        return withSlackWarning(response, WARNING_SLACK_WORKSPACE_UNCONFIRMED, SLACK_WORKSPACE_UNCONFIRMED);
    }

    private static Response withSlackWarning(Response response, String code, String sentence) {
        Response.ResponseBuilder answered = Response.fromResponse(response).header(WARNINGS_HEADER, code);
        if (!response.hasEntity()) {
            answered.type(MediaType.APPLICATION_JSON_TYPE).entity(Map.of("warnings", List.of(sentence)));
        }
        return answered.build();
    }

    private EmailChannelSupport emailSupport() {
        if (emailSupport == null || !emailSupport.isResolvable()) {
            throw new ServiceUnavailableException("Email channel support is not available on this node.");
        }
        return emailSupport.get();
    }

    /**
     * The deployment checks and, after the write, the poll schedule and the
     * warnings header of an email integration.
     */
    private Response withEmailFollowUp(String id, ChannelIntegrationConfiguration configuration, Response response) {
        if (!isEmail(configuration)) {
            return withSlackWorkspaceWarning(configuration, response);
        }
        if (id == null || response.getStatus() >= 300) {
            return response;
        }
        EmailChannelSupport support = emailSupport();
        support.afterSave(id, configuration);
        List<String> warnings;
        try {
            warnings = support.warnings(configuration);
        } catch (RuntimeException e) {
            LOG.debugf("Email warnings skipped: %s", e.getMessage());
            warnings = List.of();
        }
        if (ownerCannotUseConsulted(id, configuration)) {
            warnings = new ArrayList<>(warnings);
            warnings.add(EmailChannelSettings.WARNING_CONSULT_OWNER_CANNOT_USE);
        }
        if (warnings.isEmpty()) {
            return response;
        }
        return Response.fromResponse(response).header(WARNINGS_HEADER, String.join(",", warnings)).build();
    }

    /**
     * Whether a consultation this integration allows would be refused at run time
     * because the integration's owner may not use the consulted agent (email v2
     * plan §10.3). Asked exactly as the delegation tool asks: the owner's own
     * grants and published agents — no administrator bypass and no team shares,
     * since an email turn carries neither. Best effort: anything unreadable says
     * nothing.
     */
    boolean ownerCannotUseConsulted(String id, ChannelIntegrationConfiguration configuration) {
        if (resourceAccessGuard == null || configuration.getTargets() == null) {
            return false;
        }
        try {
            String owner = resourceAccessGuard.ownerOf(id);
            for (ChannelTarget target : configuration.getTargets()) {
                if (target == null || target.getConsultable() == null) {
                    continue;
                }
                for (String name : target.getConsultable()) {
                    for (ChannelTarget consulted : configuration.getTargets()) {
                        if (consulted != null && name.equalsIgnoreCase(consulted.getName()) && consulted.getTargetId() != null
                                && (owner == null || !resourceAccessGuard.principalMayUse(consulted.getTargetId(), owner))) {
                            return true;
                        }
                    }
                }
            }
        } catch (RuntimeException e) {
            LOG.debugf("Consult owner check skipped: %s", e.getMessage());
        }
        return false;
    }

    /**
     * Whether the caller belongs to the spaces whose secrets and variables an
     * integration's credentials name. Field-injected so the constructors keep their
     * shape; null when built outside the container, where the check is skipped.
     */
    @Inject
    SpaceReferenceGuard spaceReferenceGuard;

    /**
     * Saving a channel integration is using the secrets it names: the router
     * resolves its credentials later, outside any agent grant and with no caller to
     * ask. So whoever saves it must belong to every space whose secret or variable
     * {@code platformConfig} names — the rule a deployment applies to an agent.
     * <p>
     * The document is judged as it was sent. {@code platformConfig.connection} is
     * left out: a shared connection is governed by USE on the connection, and
     * following it would hold the caller to its owner's space. The agent grant of a
     * secret is a rule of its own, {@link #refuseRestrictedSecrets}.
     */
    private void requireMemberOfReferencedSpaces(ChannelIntegrationConfiguration configuration) {
        if (spaceReferenceGuard == null || configuration == null || configuration.getPlatformConfig() == null) {
            return;
        }
        Map<String, String> credentials = new LinkedHashMap<>(configuration.getPlatformConfig());
        credentials.remove(ChannelTypeDescriptor.KEY_CONNECTION);
        spaceReferenceGuard.requireSpaceMember(credentials, "channel integration");
    }

    /**
     * Refuses a webhook whose vault secret already exists but is shorter than
     * {@link WebhookChannelSettings#MIN_SECRET_LENGTH}: the endpoint would answer
     * 401 to every request. A secret that is not in the vault yet (or cannot be
     * read) cannot be judged here - the vault reference alone is checked by
     * {@link WebhookChannelSettings#validate}, and the router re-checks the
     * resolved value on every refresh. Only an administrator's save is judged: the
     * vault is theirs to read.
     */
    private void requireUsableWebhookSecret(Map<String, String> platformConfig) {
        String reference = platformConfig == null ? null : platformConfig.get(WebhookChannelSettings.KEY_SIGNING_SECRET);
        if (secretResolver == null || reference == null) {
            return;
        }
        // Measured only for someone who manages the vault. For anyone else the answer
        // would say something about a secret they cannot read: that it exists, and
        // that it is short. The router checks the resolved value on every refresh and
        // logs a secret that is too short, whoever saved the integration.
        if (!resourceAccessGuard.isAdmin()) {
            return;
        }
        try {
            // Only the default tenant's vault is read at save time: resolving another
            // tenant's reference for any editor would tell them whether that secret
            // exists and whether it is short. Such references are left to the router's
            // runtime check.
            if (!SecretReference.DEFAULT_TENANT.equals(SecretReference.parse(reference.trim()).tenantId())) {
                return;
            }
        } catch (IllegalArgumentException e) {
            return;
        }
        String resolved;
        try {
            // A channel integration is not an agent and the agent grant has never
            // governed its credentials (see SecretAccess); the value is only measured.
            resolved = secretResolver.resolveValue(reference.trim(), CHANNEL_SECRET_ACCESS);
        } catch (RuntimeException e) {
            return;
        }
        if (resolved != null && !resolved.equals(reference.trim()) && resolved.length() < WebhookChannelSettings.MIN_SECRET_LENGTH) {
            throw new BadRequestException("The vault secret behind platformConfig.signingSecret is shorter than "
                    + WebhookChannelSettings.MIN_SECRET_LENGTH + " characters - use 32 random bytes.");
        }
    }

    /**
     * Asserts the author may converse with everything this channel points at.
     * <p>
     * <h3>Why the channel's own permissions are not enough</h3> A channel target is
     * a standing invitation: once configured, every inbound Slack message reaches
     * {@code targetId} as a system-initiated conversation, which is deliberately
     * below the USE gate. Without this check an editor could aim a channel they
     * control at a colleague's private agent and relay its replies into a room of
     * their choosing, having never held access to it. Mirrors the checks on
     * triggers, schedules and group membership, which are the same shape of
     * standing reference.
     */
    private void requireUseOnTargets(ChannelIntegrationConfiguration configuration) {
        if (configuration == null || configuration.getTargets() == null) {
            return;
        }
        for (var target : configuration.getTargets()) {
            if (target != null && target.healthOutcomes() && target.getAgentIds() != null) {
                // Feeding an agent's outcomes is a change to how the agent is judged:
                // the author must maintain every agent the target binds.
                for (String agentId : target.getAgentIds()) {
                    if (agentId != null && !agentId.isBlank()) {
                        resourceAccessGuard.requireAccess(agentId, AccessLevel.EDIT, "agent");
                    }
                }
                continue;
            }
            if (target == null || target.getTargetId() == null || target.getTargetId().isBlank()) {
                continue;
            }
            if (target.getType() == ChannelTarget.TargetType.GROUP) {
                resourceAccessGuard.requireUseAccess(target.getTargetId(), "group");
            } else {
                resourceAccessGuard.requireAgentUseAccess(target.getTargetId());
            }
        }
    }

    @Override
    public List<DocumentDescriptor> readChannelDescriptors(String filter, Integer index, Integer limit) {
        return restVersionInfo.readDescriptors(filter, index, limit);
    }

    @Override
    public ChannelIntegrationConfiguration readChannel(String id, Integer version) {
        return asCallerReads(restVersionInfo.read(id, version));
    }

    private ChannelIntegrationConfiguration asCallerReads(ChannelIntegrationConfiguration stored) {
        // An administrator sees the document as stored, so a plaintext credential can
        // be found and moved into the vault; everyone else admitted here reads a copy
        // with literals redacted (M1 of the 2026-10-17 review) - see
        // ConfigSecretRedactor. ?version= reads go through the same path.
        // A Slack signingSecret matters most here: its holder can forge
        // /integrations/slack/* events.
        return resourceAccessGuard != null && resourceAccessGuard.isAdmin()
                ? stored
                : ConfigSecretRedactor.redact(stored, ChannelIntegrationConfiguration.class);
    }

    /**
     * Cluster mode aside, makes each uniqueness check and the write it guards one
     * step. The checks scan the stored integrations and the write follows, so two
     * concurrent saves claiming the same {@code channelType:channelId} (or name)
     * both passed the scan and both landed, leaving a duplicate routing key the
     * router resolved by iteration order. Channel writes are rare; serialising them
     * on this node costs nothing measurable.
     */
    private final Object uniquenessLock = new Object();

    @Override
    public Response updateChannel(String id, Integer version, Boolean confirmOpen,
                                  ChannelIntegrationConfiguration channelConfiguration) {
        return saveChannel(id, version, channelConfiguration, confirmOpen, null, null, false);
    }

    /**
     * Every save of an existing integration — a full {@code PUT}, the MCP
     * {@code update_channel_integration}, the Manager's page Save and the targeted
     * sender-list edit alike (email plan v3 §5.1). For an email integration the
     * sender lists of the stored version are compared with the saved ones: emptying
     * a non-empty allowlist (which opens the integration to every sender) is
     * refused unless {@code confirmOpen}, and is then warned about; every change is
     * one {@code EMAIL_SENDERS_CHANGED} ledger entry.
     *
     * @param reason
     *            why the lists changed, recorded with the audit entry; {@code null}
     *            for a whole-document save
     * @param before
     *            the lists the save starts from, when the caller already read them;
     *            {@code null} reads them from the stored version
     * @param rolesEdit
     *            the save is the targeted sender-role edit, which may remove every
     *            role on purpose; a whole-document save that leaves
     *            {@code emailControl} out while the stored version has roles is
     *            refused, since it would put every sender back on role
     *            {@code default} without anyone deciding so (email plan v3 §9)
     */
    private Response saveChannel(String id, Integer version, ChannelIntegrationConfiguration channelConfiguration, Boolean confirmOpen,
                                 String reason, EmailSenderLists.View before, boolean rolesEdit) {
        validateConfiguration(channelConfiguration);
        requireUseOnTargets(channelConfiguration);
        requireMemberOfReferencedSpaces(channelConfiguration);
        synchronized (uniquenessLock) {
            // The one version this save is judged against, compared at, audited at and
            // written to: ?version=0 names the current one, and resolving it again for
            // the write could land on a version a concurrent save (another node, which
            // this lock does not serialise) created after the comparison. Writing the
            // resolved version instead makes such a stale save the update's 409.
            Integer baseVersion = id == null || version == null ? version : restVersionInfo.validateParameters(id, version);
            validateUniqueRoutingKeys(channelConfiguration, id);
            ChannelIntegrationConfiguration stored = storedConfiguration(id, baseVersion);
            refuseBorrowedSlackIdentity(channelConfiguration, id, stored);
            refuseBorrowedLegacySlackIdentity(channelConfiguration, stored);
            refuseLegacyConnectorTakeover(channelConfiguration, storedChannelId(stored));
            validateUniqueName(channelConfiguration, id);
            refuseRestrictedSecrets(channelConfiguration, stored);
            refuseReservedName(channelConfiguration, stored);
            requireOwnerForApprovers(id, channelConfiguration, stored);
            refuseBorrowedApproval(id, channelConfiguration, stored);
            EmailSenderLists.Change senders = null;
            List<String> roleChanges = List.of();
            List<String> sendOutChanges = List.of();
            if (isEmail(channelConfiguration)) {
                // Targets the stored version already had are not inspected for guarded
                // tools again: an edit that changes no target stays possible. Only when
                // that version was an email integration too: a Slack or webhook one
                // turned into email routes mail to its targets for the first time.
                emailSupport().validateAgainstDeployment(channelConfiguration, id, isEmail(stored) ? stored : null);
                if (before != null) {
                    senders = EmailSenderLists.diff(before, EmailSenderLists.read(null, channelConfiguration.getPlatformConfig()));
                } else {
                    senders = senderListChange(id, baseVersion, channelConfiguration);
                }
                if (senders != null && senders.allowlistEmptied() && !Boolean.TRUE.equals(confirmOpen)) {
                    throw new BadRequestException(EmailSenderLists.CONFIRM_OPEN_REQUIRED);
                }
                EmailControl storedControl = storedEmailControl(id, baseVersion);
                // emailControl also holds S/MIME settings: a body that carries those but no
                // roles drops the stored roles just the same, so what counts is whether the
                // saved control still has any.
                EmailControl savedControl = channelConfiguration.getEmailControl();
                // Assignments are judged on their own, not with the policies: a save that
                // keeps a 'default' policy but drops every assignment is still active, yet
                // puts each former role's senders on that wider fallback.
                boolean controlDropped = storedControl != null && storedControl.isActive() && (savedControl == null || !savedControl.isActive());
                boolean assignmentsDropped = storedControl != null && storedControl.hasRoles() && (savedControl == null || !savedControl.hasRoles());
                if (!rolesEdit && (controlDropped || assignmentsDropped)) {
                    throw new BadRequestException(ROLES_DROPPED);
                }
                roleChanges = EmailSenderRoles.diff(storedControl, channelConfiguration.getEmailControl());
                sendOutChanges = EmailSendOut.diff(storedControl, channelConfiguration.getEmailControl());
            }
            Response response = restVersionInfo.update(id, baseVersion, channelConfiguration);
            syncDescriptor(id, channelConfiguration);
            Response answered = withEmailFollowUp(id, channelConfiguration, response);
            if (!roleChanges.isEmpty() && answered.getStatus() < 300) {
                var saved = answered.getLocation() == null ? null : RestUtilities.extractResourceId(answered.getLocation());
                emailSupport().auditSenderRolesChange(id, baseVersion, saved == null ? null : saved.getVersion(), roleChanges, reason);
            }
            if (!sendOutChanges.isEmpty() && answered.getStatus() < 300) {
                var saved = answered.getLocation() == null ? null : RestUtilities.extractResourceId(answered.getLocation());
                emailSupport().auditSendOutChange(id, baseVersion, saved == null ? null : saved.getVersion(), sendOutChanges, reason);
            }
            if (senders == null || !senders.changed() || answered.getStatus() >= 300) {
                return answered;
            }
            var location = answered.getLocation() == null ? null : RestUtilities.extractResourceId(answered.getLocation());
            emailSupport().auditSenderListChange(id, baseVersion, location == null ? null : location.getVersion(), senders.added(),
                    senders.removed(), reason, senders.allowlistEmptied());
            if (!senders.allowlistEmptied()) {
                return answered;
            }
            LOG.warnf("Email integration '%s' no longer has a sender allowlist: every sender can now make its agent run",
                    sanitize(id));
            return withWarning(answered, EmailSenderLists.WARNING_ALLOWLIST_EMPTIED);
        }
    }

    /**
     * How the sender lists of the stored version {@code version} (already resolved:
     * never {@code 0}) differ from the ones in {@code saved}, or {@code null} when
     * that version does not exist — the update then fails on its own, with the 404
     * or 409 it owes.
     * <p>
     * Any other failure to read it refuses the save: without the stored lists there
     * is no telling whether the save empties the allowlist, and a save that skipped
     * the check would open the integration to every sender unconfirmed and
     * unaudited.
     */
    private EmailSenderLists.Change senderListChange(String id, Integer version, ChannelIntegrationConfiguration saved) {
        if (id == null || version == null) {
            return null;
        }
        ChannelIntegrationConfiguration stored;
        try {
            stored = channelStore.read(id, version);
        } catch (IResourceStore.ResourceNotFoundException e) {
            return null;
        } catch (Exception e) {
            LOG.errorf("Could not read version %d of email integration '%s' to compare its sender lists; refusing the save", version,
                    sanitize(id));
            throw new InternalServerErrorException("The stored sender lists could not be read; the email integration was not saved.");
        }
        if (stored == null) {
            throw new InternalServerErrorException("The stored sender lists could not be read; the email integration was not saved.");
        }
        return EmailSenderLists.diff(EmailSenderLists.read(version, isEmail(stored) ? stored.getPlatformConfig() : null),
                EmailSenderLists.read(null, saved.getPlatformConfig()));
    }

    /** {@code response} with {@code code} added to its {@link #WARNINGS_HEADER}. */
    private static Response withWarning(Response response, String code) {
        String header = response.getHeaderString(WARNINGS_HEADER);
        List<String> codes = new ArrayList<>();
        codes.add(code);
        if (header != null) {
            for (String existing : header.split(",")) {
                if (!existing.isBlank() && !codes.contains(existing.trim())) {
                    codes.add(existing.trim());
                }
            }
        }
        return Response.fromResponse(response).header(WARNINGS_HEADER, null).header(WARNINGS_HEADER, String.join(",", codes)).build();
    }

    @Override
    public Response createChannel(ChannelIntegrationConfiguration channelConfiguration) {
        validateConfiguration(channelConfiguration);
        requireUseOnTargets(channelConfiguration);
        requireMemberOfReferencedSpaces(channelConfiguration);
        synchronized (uniquenessLock) {
            validateUniqueRoutingKeys(channelConfiguration, null);
            refuseBorrowedSlackIdentity(channelConfiguration, null, null);
            refuseBorrowedLegacySlackIdentity(channelConfiguration, null);
            refuseLegacyConnectorTakeover(channelConfiguration, null);
            validateUniqueName(channelConfiguration, null);
            refuseRestrictedSecrets(channelConfiguration, null);
            refuseReservedName(channelConfiguration, null);
            if (isEmail(channelConfiguration)) {
                emailSupport().validateAgainstDeployment(channelConfiguration, null);
            }
            Response response = restVersionInfo.create(channelConfiguration);
            publishNewIntegration(response, channelConfiguration);
            return withEmailFollowUp(createdId(response), channelConfiguration, response);
        }
    }

    @Override
    public Response duplicateChannel(String id, Integer version) {
        restVersionInfo.validateParameters(id, version);
        ChannelIntegrationConfiguration config = restVersionInfo.read(id, version);
        // Clear channelId so the duplicate doesn't collide in the router's
        // integrationMap (each channelType:channelId must be unique)
        if (config.getPlatformConfig() != null) {
            var platformConfig = config.getPlatformConfig();
            platformConfig.remove("channelId");
            config.setPlatformConfig(platformConfig);
        }
        // Names are globally unique per channel type, so a copy cannot reuse the
        // source name. Suffix it and let validateUniqueName below confirm the result.
        if (config.getName() != null && !config.getName().isBlank()) {
            config.setName(deriveUniqueDuplicateName(config.getName(), config.getChannelType()));
        }
        refuseApplicationTakeoverByDuplicate(id, config);
        validateConfiguration(config);
        // The copy carries the original's credential references, and whoever makes it
        // is the one who saves them.
        requireMemberOfReferencedSpaces(config);
        // A copy is a new standing route, so its targets need the same USE check a
        // create runs: duplicating an old version used to restore a route to an
        // agent the caller may not use.
        requireUseOnTargets(config);
        synchronized (uniquenessLock) {
            // channelId was cleared above, but a type routed by another key (an
            // application id) would otherwise duplicate straight into a collision.
            validateUniqueRoutingKeys(config, null);
            refuseBorrowedSlackIdentity(config, null, null);
            refuseBorrowedLegacySlackIdentity(config, null);
            validateUniqueName(config, null);
            refuseRestrictedSecrets(config, null);
            refuseReservedName(config, null);
            if (isEmail(config)) {
                // Refused for an email integration: the copy would poll the same mailbox.
                emailSupport().validateAgainstDeployment(config, null);
            }
            Response response = restVersionInfo.create(config);
            publishNewIntegration(response, config);
            return withEmailFollowUp(createdId(response), config, response);
        }
    }

    /**
     * A copy of a connection-backed integration acts with the source's connection,
     * so it needs edit access to the source, not the view access a duplicate of a
     * legacy integration has always needed. And a copy that has lost its
     * {@code channelId} but keeps its application id would be indexed under the
     * application's key and silently start answering that application's direct
     * messages; that is refused: a channel-less integration is created on purpose,
     * not by copying a channel-bound one.
     */
    private void refuseApplicationTakeoverByDuplicate(String sourceId, ChannelIntegrationConfiguration copy) {
        var descriptor = channelTypes.find(copy.getChannelType()).filter(ChannelTypeDescriptor::connectionBacked);
        if (descriptor.isEmpty()) {
            return;
        }
        restVersionInfo.requireEditAccess(sourceId);
        boolean claimsApplication = descriptor.get().routingKeys(null, copy.getPlatformConfig()).stream()
                .anyMatch(key -> key != null && key.startsWith(ChannelTypeDescriptor.APPLICATION_KEY_PREFIX));
        if (claimsApplication) {
            channelTypes.recordRejected(descriptor.get().id(), "duplicate_claims_application");
            // A copy never keeps its source's channel (two integrations cannot share one),
            // so a copy of an integration with an application id is always channel-less.
            throw new BadRequestException("A " + descriptor.get().id() + " integration with an application id cannot be duplicated: "
                    + "the copy would have no channel and would answer the application's direct messages. Create the new "
                    + "integration directly instead.");
        }
    }

    /**
     * The id of the integration a create answered, as
     * {@link #publishNewIntegration} validated it.
     */
    private static String createdId(Response response) {
        return RestUtilities.extractResourceId(response.getLocation()).getId();
    }

    /**
     * Makes a just-created integration visible to the next uniqueness check before
     * {@link #uniquenessLock} is released.
     *
     * <p>
     * Both uniqueness checks enumerate the channel DESCRIPTORS, and a new
     * integration has none until one is written. The descriptor used to be written
     * after the lock was released, so a second save could take the lock, scan, miss
     * the first integration and store the same {@code channelId} or name — the
     * duplicate the lock exists to prevent. Written here, inside the lock, at the
     * version the create answered, and strictly: an integration whose descriptor
     * could not be written is invisible to every later check, so it is removed
     * again and the save fails instead of leaving it behind.
     * </p>
     */
    private void publishNewIntegration(Response response, ChannelIntegrationConfiguration config) {
        URI location = response.getLocation();
        var resourceId = location == null ? null : RestUtilities.extractResourceId(location);
        if (resourceId == null || resourceId.getId() == null || resourceId.getVersion() == null) {
            throw new InternalServerErrorException("The channel integration was stored without a usable location.");
        }
        try {
            writeDescriptor(resourceId.getId(), resourceId.getVersion(), config);
        } catch (Exception e) {
            LOG.errorf(e, "Could not write the descriptor of new channel integration id=%s; removing it",
                    sanitizeForLog(resourceId.getId()));
            try {
                channelStore.deleteAllPermanently(resourceId.getId());
            } catch (RuntimeException cleanup) {
                LOG.errorf(cleanup, "Could not remove channel integration id=%s after its descriptor failed",
                        sanitizeForLog(resourceId.getId()));
            }
            throw new InternalServerErrorException("The channel integration could not be registered. Please retry.");
        }
    }

    @Override
    public Response deleteChannel(String id, Integer version, Boolean permanent) {
        boolean email = false;
        try {
            email = isEmail(channelStore.read(id, version));
        } catch (Exception e) {
            LOG.debugf("Channel %s could not be read before deletion: %s", sanitize(id), e.getMessage());
        }
        Response response = restVersionInfo.delete(id, version, permanent);
        if (email && response.getStatus() < 300 && emailSupport != null && emailSupport.isResolvable()) {
            emailSupport.get().afterDelete(id);
        }
        return response;
    }

    @Override
    public List<EmailSuppressionView> readEmailSuppressions(String id, Integer limit) {
        requireEmailIntegrationForEdit(id);
        return emailSupport().suppressions(id, limit == null ? 100 : limit).stream()
                .map(s -> new EmailSuppressionView(s.addressHash(), s.domain(), s.reason(), s.createdAt() == null ? null : s.createdAt().toString()))
                .toList();
    }

    @Override
    public EmailSuppressionView suppressEmailAddress(String id, EmailSuppressionView.SuppressRequest request) {
        requireEmailIntegrationForEdit(id);
        String address = emailSupport().suppress(id, request == null ? null : request.logRowId(), request == null ? null : request.address())
                .orElseThrow(() -> new NotFoundException("No unproven delivery report about that address waits for a decision on that mail log row. "
                        + "Nothing was stopped. Reload the mail log: somebody may have decided it already."));
        String hash = IEmailSuppressionStore.hash(address);
        return new EmailSuppressionView(hash, IEmailSuppressionStore.domainOf(address), "suppressed", null);
    }

    @Override
    public Response clearEmailSuppression(String id, EmailSuppressionView.ClearRequest request) {
        requireEmailIntegrationForEdit(id);
        if (request == null || request.address() == null || request.address().isBlank()) {
            throw new BadRequestException("The body must name the address to clear: {\"address\": \"...\"}.");
        }
        return emailSupport().clearSuppression(id, request.address())
                ? Response.noContent().build()
                : Response.status(Response.Status.NOT_FOUND).build();
    }

    @Override
    public EmailLogView.Page readEmailLog(String id, String direction, String kind, String state, String reason, String since, String until,
                                          String limit, String after) {
        requireEmailIntegrationForEdit(id);
        var query = new IEmailMessageLedger.LedgerQuery(enumParam("direction", direction, IEmailMessageLedger.Direction.class),
                kindParam(kind), enumParam("state", state, IEmailMessageLedger.State.class),
                reasonParam(reason), instantParam("since", since), instantParam("until", until), limitParam(limit),
                cursorParam(after), false);
        var page = emailSupport().mailLog(id, query);
        return new EmailLogView.Page(logViews(page.rows()), page.nextCursor());
    }

    @Override
    public List<EmailLogView> lookupEmailLog(String id, EmailLogView.LookupRequest request) {
        requireEmailIntegrationForEdit(id);
        List<EmailLogView> rows = logViews(emailSupport().lookup(id, request == null ? null : request.messageId()));
        if (rows.isEmpty()) {
            throw new NotFoundException("The mail log has no message with that Message-ID (rows are kept for the ledger's retention).");
        }
        return rows;
    }

    private List<EmailLogView> logViews(List<IEmailMessageLedger.LedgerEntry> rows) {
        var pending = emailSupport().pendingBounces(rows);
        return rows.stream().map(row -> logView(row, pending.getOrDefault(row.id(), List.of()))).toList();
    }

    /**
     * One ledger row as the mail log shows it. The reason goes through
     * {@link SecretRedactionFilter}: a send failure stores the provider's exception
     * text, which can quote a credential (a token or key in a relay's answer), and
     * this view widens its audience from the logs to every editor of the channel.
     * The category is read from the stored text, whose prefix the redaction never
     * touches.
     */
    static EmailLogView logView(IEmailMessageLedger.LedgerEntry row, List<IEmailMessageLedger.ReplyRecipient> pendingBounces) {
        return new EmailLogView(row.id(), row.kind().name(), row.direction().name(), row.wireMessageId(), row.state().name(),
                SecretRedactionFilter.redact(row.lastError()), IEmailMessageLedger.reasonCategory(row.lastError()), row.conversationId(),
                row.recipient(), row.attempts(),
                row.createdAt().toString(), row.updatedAt() == null ? null : row.updatedAt().toString(), row.notice(),
                pendingBounces.stream().map(r -> new EmailLogView.Undelivered(r.address(), r.pendingBounce())).toList());
    }

    /**
     * A reason category such as {@code blocked}, the part of a reason before its
     * first {@code :}: letters, digits and {@code _}, at most 64. Anything else is
     * a 400 (a NUL included, which PostgreSQL would refuse as a 500). The filter
     * selects on the stored text while the rows show it redacted
     * ({@link #logView}), so it must not accept a prefix of that text: a caller
     * could otherwise find out, a character at a time, what the redaction hides (a
     * credential quoted in a relay's error). A whole category reveals nothing,
     * since every row shows its {@code reasonCategory} unredacted.
     */
    static String reasonParam(String reason) {
        if (reason == null || reason.isBlank()) {
            return null;
        }
        String category = reason.trim();
        if (!REASON_CATEGORY.matcher(category).matches()) {
            throw new BadRequestException("'reason' must be a reason category such as 'blocked' or 'loop' (letters, digits and '_', "
                    + "no ':'); a row's category is its reasonCategory.");
        }
        return category;
    }

    private static final Pattern REASON_CATEGORY = Pattern.compile("[A-Za-z0-9_]{1,64}");

    /** UNKNOWN stands for kinds this version cannot name, so no row matches it. */
    private static IEmailMessageLedger.Kind kindParam(String value) {
        IEmailMessageLedger.Kind kind = enumParam("kind", value, IEmailMessageLedger.Kind.class);
        if (kind == IEmailMessageLedger.Kind.UNKNOWN) {
            throw new BadRequestException("Unknown kind '" + sanitize(value) + "'.");
        }
        return kind;
    }

    /** Blank and absent are the same (Quarkus hands {@code ?x=} over as null). */
    private static <E extends Enum<E>> E enumParam(String name, String value, Class<E> type) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Enum.valueOf(type, value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new BadRequestException("Unknown " + name + " '" + sanitize(value) + "'.");
        }
    }

    /**
     * A String, not an Integer: JAX-RS turns a failed {@code @QueryParam}
     * conversion into a 404, which reads as "no such integration".
     */
    private static int limitParam(String value) {
        if (value == null || value.isBlank()) {
            return 50;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new BadRequestException("'limit' must be a whole number (1-200).");
        }
    }

    private static Instant instantParam(String name, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        Instant instant;
        try {
            instant = Instant.parse(value.trim());
        } catch (DateTimeParseException e) {
            throw new BadRequestException("'" + name + "' must be an ISO-8601 instant such as 2026-11-18T00:00:00Z.");
        }
        // ISO-8601 reaches far past what a BSON date or a SQL timestamp holds; such a
        // bound would fail in the store (a 500), not filter.
        if (instant.isBefore(Instant.EPOCH) || instant.isAfter(LATEST_BOUND)) {
            throw new BadRequestException("'" + name + "' must lie between 1970-01-01T00:00:00Z and 9999-12-31T23:59:59Z.");
        }
        return instant;
    }

    private static final Instant LATEST_BOUND = Instant.parse("9999-12-31T23:59:59Z");

    private static IEmailMessageLedger.Cursor cursorParam(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        IEmailMessageLedger.Cursor cursor;
        try {
            cursor = IEmailMessageLedger.Cursor.decode(value.trim());
        } catch (IllegalArgumentException e) {
            throw new BadRequestException("'after' is not a cursor this mail log issued.");
        }
        // Same range as since/until: a forged cursor far outside it would fail in
        // the store (a 500), not page.
        if (cursor.createdAt().isBefore(Instant.EPOCH) || cursor.createdAt().isAfter(LATEST_BOUND)
                || cursor.id().chars().anyMatch(c -> c < 0x20 || c == 0x7f)) {
            throw new BadRequestException("'after' is not a cursor this mail log issued.");
        }
        return cursor;
    }

    @Override
    public EmailSenderLists.View readEmailSenders(String id) {
        restVersionInfo.requireViewAccess(id);
        int version = currentVersion(id);
        ChannelIntegrationConfiguration current = readEmailIntegration(id, version);
        return EmailSenderLists.read(version, current.getPlatformConfig());
    }

    /**
     * A targeted edit of the sender lists (email plan v3 §5.1). The read, the
     * version check and the write are one step under {@link #uniquenessLock}, and
     * the write is {@link #updateChannel} itself: the same validation, deployment
     * checks, warnings and poll re-registration as a save of the whole document.
     * The document is read from the store, not through {@link #readChannel}, whose
     * redacted copy the redaction-marker guard would refuse to store.
     */
    @Override
    public Response updateEmailSenders(String id, EmailSenderLists.UpdateRequest request) {
        if (request == null || request.expectedVersion() == null) {
            throw new BadRequestException("The body must name the version it was read from: {\"expectedVersion\": <n>, ...}.");
        }
        restVersionInfo.requireEditAccess(id);
        synchronized (uniquenessLock) {
            int version = currentVersion(id);
            ChannelIntegrationConfiguration current = readEmailIntegration(id, version);
            EmailSenderLists.View before = EmailSenderLists.read(version, current.getPlatformConfig());
            if (request.expectedVersion() != version) {
                return Response.status(Response.Status.CONFLICT).type(MediaType.APPLICATION_JSON).entity(before).build();
            }
            EmailSenderLists.Change change;
            try {
                change = EmailSenderLists.apply(before.allow(), before.block(), request);
            } catch (EmailSenderLists.InvalidChange e) {
                throw new BadRequestException(e.getMessage());
            }
            if (!change.changed()) {
                return Response.ok(new EmailSenderLists.UpdateResult(version, version, false, before.allow(), before.block(), List.of(),
                        List.of(), change.unchanged(), List.of())).build();
            }
            current.setPlatformConfig(EmailSenderLists.withLists(current.getPlatformConfig(), change.allow(), change.block()));
            Response saved;
            try {
                // The whole-document save makes the confirmOpen check, the warning and the
                // audit entry, as it does for every save — this edit adds its reason.
                saved = saveChannel(id, version, current, request.confirmOpen(), EmailSenderLists.cleanReason(request.reason()), before,
                        false);
            } catch (Exception e) {
                // The store refuses a version another writer replaced after the check above
                // (it arrives sneaky-thrown): answer like that check, with the current lists.
                if (!(e instanceof IResourceStore.ResourceModifiedException)) {
                    throw e;
                }
                int latest = currentVersion(id);
                return Response.status(Response.Status.CONFLICT).type(MediaType.APPLICATION_JSON)
                        .entity(EmailSenderLists.read(latest, readEmailIntegration(id, latest).getPlatformConfig())).build();
            }
            var location = saved.getLocation() == null ? null : RestUtilities.extractResourceId(saved.getLocation());
            Integer newVersion = location == null ? null : location.getVersion();
            // This is a POST answering 200, which DocumentDescriptorFilter does not treat
            // as an update: the descriptor is moved, and the update recorded, here.
            advanceDescriptor(id, saved.getLocation());
            List<String> warnings = new ArrayList<>();
            String header = saved.getHeaderString(WARNINGS_HEADER);
            if (header != null && !header.isBlank()) {
                for (String code : header.split(",")) {
                    if (!code.isBlank() && !warnings.contains(code.trim())) {
                        warnings.add(code.trim());
                    }
                }
            }
            var result = new EmailSenderLists.UpdateResult(version, newVersion, true, change.allow(), change.block(), change.added(),
                    change.removed(), change.unchanged(), warnings);
            Response.ResponseBuilder answer = Response.ok(result).type(MediaType.APPLICATION_JSON);
            if (saved.getLocation() != null) {
                answer.location(saved.getLocation());
            }
            if (!warnings.isEmpty()) {
                answer.header(WARNINGS_HEADER, String.join(",", warnings));
            }
            return answer.build();
        }
    }

    /** The refusal of a whole-document save that would silently drop the roles. */
    static final String ROLES_DROPPED = "This save leaves the sender roles of emailControl out, and the stored version has some: saving it would "
            + "put every sender back on role 'default'. Send emailControl with the integration (read it first), or change the roles "
            + "with PUT .../email-roles.";

    /**
     * The {@code emailControl} of the stored version {@code version}, or
     * {@code null} when it has none or does not exist. Any other failure refuses
     * the save, as for the sender lists: unread, a save could drop the roles
     * unseen.
     */
    private EmailControl storedEmailControl(String id, Integer version) {
        if (id == null || version == null) {
            return null;
        }
        try {
            ChannelIntegrationConfiguration stored = channelStore.read(id, version);
            return stored == null ? null : stored.getEmailControl();
        } catch (IResourceStore.ResourceNotFoundException e) {
            return null;
        } catch (Exception e) {
            LOG.errorf("Could not read version %d of email integration '%s' to compare its sender roles; refusing the save", version,
                    sanitize(id));
            throw new InternalServerErrorException("The stored sender roles could not be read; the email integration was not saved.");
        }
    }

    @Override
    public EmailSenderRoles.View readEmailRoles(String id) {
        restVersionInfo.requireViewAccess(id);
        int version = currentVersion(id);
        ChannelIntegrationConfiguration current = readEmailIntegration(id, version);
        return viewOf(version, current.getEmailControl());
    }

    private static EmailSenderRoles.View viewOf(Integer version, EmailControl control) {
        return new EmailSenderRoles.View(version, control == null || control.getSenderRoles() == null ? List.of() : control.getSenderRoles(),
                control == null || control.getRolePolicies() == null ? Map.of() : control.getRolePolicies());
    }

    /**
     * Replaces the sender roles (email plan v3 §9). As for the sender lists, the
     * read, the version check and the write are one step under
     * {@link #uniquenessLock}, and the write is the ordinary save with its
     * validation, warnings and audit entry.
     */
    @Override
    public Response updateEmailRoles(String id, EmailSenderRoles.UpdateRequest request) {
        if (request == null || request.expectedVersion() == null) {
            throw new BadRequestException("The body must name the version it was read from: {\"expectedVersion\": <n>, ...}.");
        }
        restVersionInfo.requireEditAccess(id);
        synchronized (uniquenessLock) {
            int version = currentVersion(id);
            ChannelIntegrationConfiguration current = readEmailIntegration(id, version);
            EmailControl before = current.getEmailControl();
            if (request.expectedVersion() != version) {
                return Response.status(Response.Status.CONFLICT).type(MediaType.APPLICATION_JSON).entity(viewOf(version, before)).build();
            }
            // The send-out settings are kept as stored: this edit is the roles only.
            EmailControl requested = (before == null ? new EmailControl() : before)
                    .withRolesOf(new EmailControl(request.senderRoles(), request.rolePolicies()));
            EmailControl normalised = validateEmailControl(requested, current.getTargets(), current.getPlatformConfig());
            List<String> changes = EmailSenderRoles.diff(before, normalised);
            if (changes.isEmpty()) {
                return Response.ok(new EmailSenderRoles.UpdateResult(version, version, false, viewOf(version, before).senderRoles(),
                        viewOf(version, before).rolePolicies(), List.of(), List.of())).type(MediaType.APPLICATION_JSON).build();
            }
            current.setEmailControl(normalised);
            Response saved;
            try {
                saved = saveChannel(id, version, current, null, EmailSenderLists.cleanReason(request.reason()), null, true);
            } catch (Exception e) {
                // The store refuses a version another writer replaced after the check above
                // (it arrives sneaky-thrown): answer like that check, with the current roles.
                if (!(e instanceof IResourceStore.ResourceModifiedException)) {
                    throw e;
                }
                int latest = currentVersion(id);
                return Response.status(Response.Status.CONFLICT).type(MediaType.APPLICATION_JSON)
                        .entity(viewOf(latest, readEmailIntegration(id, latest).getEmailControl())).build();
            }
            var location = saved.getLocation() == null ? null : RestUtilities.extractResourceId(saved.getLocation());
            Integer newVersion = location == null ? null : location.getVersion();
            List<String> warnings = new ArrayList<>();
            String header = saved.getHeaderString(WARNINGS_HEADER);
            if (header != null && !header.isBlank()) {
                for (String code : header.split(",")) {
                    if (!code.isBlank() && !warnings.contains(code.trim())) {
                        warnings.add(code.trim());
                    }
                }
            }
            EmailSenderRoles.View after = viewOf(newVersion, normalised);
            var result = new EmailSenderRoles.UpdateResult(version, newVersion, true, after.senderRoles(), after.rolePolicies(), changes,
                    warnings);
            Response.ResponseBuilder answer = Response.ok(result).type(MediaType.APPLICATION_JSON);
            if (saved.getLocation() != null) {
                answer.location(saved.getLocation());
            }
            if (!warnings.isEmpty()) {
                answer.header(WARNINGS_HEADER, String.join(",", warnings));
            }
            return answer.build();
        }
    }

    /**
     * The policy in plain words (email plan v3 §11): derived from the current
     * version, as the roles and send-out reads are, never stored.
     */
    @Override
    public EmailPolicySummary.View readEmailPolicy(String id) {
        restVersionInfo.requireViewAccess(id);
        int version = currentVersion(id);
        // Built from the copy the caller may read, so a name or pattern that carries a
        // credential is redacted in the summary as in the document itself.
        return EmailPolicySummary.of(version, asCallerReads(readEmailIntegration(id, version)));
    }

    @Override
    public EmailSendOut.View readEmailSendOut(String id) {
        restVersionInfo.requireViewAccess(id);
        int version = currentVersion(id);
        ChannelIntegrationConfiguration current = readEmailIntegration(id, version);
        return sendOutViewOf(version, current.getEmailControl());
    }

    private static EmailSendOut.View sendOutViewOf(Integer version, EmailControl control) {
        return new EmailSendOut.View(version, control == null ? null : control.getSendOut(),
                control == null || control.getInternalDomains() == null ? List.of() : control.getInternalDomains());
    }

    /**
     * Replaces the send-out settings and the internal domains (email plan v3
     * §10.2), keeping the sender roles. As for the roles, the read, the version
     * check and the write are one step under {@link #uniquenessLock}, and the write
     * is the ordinary save with its validation and audit entry.
     */
    @Override
    public Response updateEmailSendOut(String id, EmailSendOut.UpdateRequest request) {
        if (request == null || request.expectedVersion() == null) {
            throw new BadRequestException("The body must name the version it was read from: {\"expectedVersion\": <n>, ...}.");
        }
        restVersionInfo.requireEditAccess(id);
        synchronized (uniquenessLock) {
            int version = currentVersion(id);
            ChannelIntegrationConfiguration current = readEmailIntegration(id, version);
            EmailControl before = current.getEmailControl();
            if (request.expectedVersion() != version) {
                return Response.status(Response.Status.CONFLICT).type(MediaType.APPLICATION_JSON).entity(sendOutViewOf(version, before))
                        .build();
            }
            // Merge-patch: a field the request leaves out keeps its stored value, so a
            // partial update never falls back to a looser default; an explicit [] clears
            // a list.
            List<String> domains = request.internalDomains() != null
                    ? request.internalDomains()
                    : before == null ? null : before.getInternalDomains();
            EmailControl requested = (before == null ? new EmailControl() : before)
                    .withSendOut(EmailSendOut.merge(before == null ? null : before.getSendOut(), request.sendOut()), domains);
            EmailControl normalised = validateEmailControl(requested, current.getTargets(), current.getPlatformConfig());
            List<String> changes = EmailSendOut.diff(before, normalised);
            if (changes.isEmpty()) {
                EmailSendOut.View unchanged = sendOutViewOf(version, before);
                return Response.ok(new EmailSendOut.UpdateResult(version, version, false, unchanged.sendOut(), unchanged.internalDomains(),
                        List.of(), List.of())).type(MediaType.APPLICATION_JSON).build();
            }
            current.setEmailControl(normalised);
            Response saved;
            try {
                saved = saveChannel(id, version, current, null, EmailSenderLists.cleanReason(request.reason()), null, false);
            } catch (Exception e) {
                // The store refuses a version another writer replaced after the check above
                // (it arrives sneaky-thrown): answer like that check, with the current
                // settings.
                if (!(e instanceof IResourceStore.ResourceModifiedException)) {
                    throw e;
                }
                int latest = currentVersion(id);
                return Response.status(Response.Status.CONFLICT).type(MediaType.APPLICATION_JSON)
                        .entity(sendOutViewOf(latest, readEmailIntegration(id, latest).getEmailControl())).build();
            }
            var location = saved.getLocation() == null ? null : RestUtilities.extractResourceId(saved.getLocation());
            Integer newVersion = location == null ? null : location.getVersion();
            List<String> warnings = new ArrayList<>();
            String header = saved.getHeaderString(WARNINGS_HEADER);
            if (header != null && !header.isBlank()) {
                for (String code : header.split(",")) {
                    if (!code.isBlank() && !warnings.contains(code.trim())) {
                        warnings.add(code.trim());
                    }
                }
            }
            EmailSendOut.View after = sendOutViewOf(newVersion, normalised);
            var result = new EmailSendOut.UpdateResult(version, newVersion, true, after.sendOut(), after.internalDomains(), changes, warnings);
            Response.ResponseBuilder answer = Response.ok(result).type(MediaType.APPLICATION_JSON);
            if (saved.getLocation() != null) {
                answer.location(saved.getLocation());
            }
            if (!warnings.isEmpty()) {
                answer.header(WARNINGS_HEADER, String.join(",", warnings));
            }
            return answer.build();
        }
    }

    private int currentVersion(String id) {
        try {
            IResourceStore.IResourceId currentId = channelStore.getCurrentResourceId(id);
            if (currentId == null || currentId.getVersion() == null) {
                throw new NotFoundException("No channel integration " + id + ".");
            }
            return currentId.getVersion();
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw new NotFoundException("No channel integration " + id + ".");
        }
    }

    private ChannelIntegrationConfiguration readEmailIntegration(String id, int version) {
        ChannelIntegrationConfiguration current;
        try {
            current = channelStore.read(id, version);
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw new NotFoundException("No channel integration " + id + ".");
        } catch (IResourceStore.ResourceStoreException e) {
            throw new InternalServerErrorException("The channel store could not be read.");
        }
        if (!isEmail(current)) {
            throw new NotFoundException("Channel integration " + id + " is not an email integration.");
        }
        return current;
    }

    @Override
    public EmailSelfTestResult startEmailSelfTest(String id) {
        ChannelIntegrationConfiguration current = requireEmailIntegrationForEdit(id);
        try {
            return emailSupport().startSelfTest(id, current);
        } catch (EmailSelfTest.Refused e) {
            if (e.rateLimited()) {
                throw new WebApplicationException(e.getMessage(),
                        Response.status(TOO_MANY_REQUESTS).header("Retry-After", "3600").entity(e.getMessage()).build());
            }
            throw new BadRequestException(e.getMessage());
        }
    }

    @Override
    public EmailSelfTestResult readEmailSelfTest(String id, String token) {
        requireEmailIntegrationForEdit(id);
        return emailSupport().readSelfTest(id, token).orElseThrow(() -> new NotFoundException("No self-test with this token for " + id + "."));
    }

    /** 429. */
    private static final int TOO_MANY_REQUESTS = 429;

    /**
     * The suppression list and the self-test belong to the integration: whoever may
     * edit it may use them. A channel that is not an email integration has neither
     * (404).
     *
     * @return the integration's current version
     */
    private ChannelIntegrationConfiguration requireEmailIntegrationForEdit(String id) {
        restVersionInfo.requireEditAccess(id);
        ChannelIntegrationConfiguration current;
        try {
            current = channelStore.read(id, channelStore.getCurrentResourceId(id).getVersion());
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw new NotFoundException("No channel integration " + id + ".");
        } catch (IResourceStore.ResourceStoreException e) {
            throw new InternalServerErrorException("The channel store could not be read.");
        }
        if (!isEmail(current)) {
            throw new NotFoundException("Channel integration " + id + " is not an email integration.");
        }
        return current;
    }

    @Override
    public String getResourceURI() {
        return restVersionInfo.getResourceURI();
    }

    @Override
    public void requireCurrentVersionAccess(String id) {
        restVersionInfo.requireViewAccess(id);
    }

    @Override
    public IResourceStore.IResourceId getCurrentResourceId(String id)
            throws IResourceStore.ResourceNotFoundException {
        return channelStore.getCurrentResourceId(id);
    }

    // ─── Validation ────────────────────────────────────────────────────────────

    /**
     * {@code platformConfig} keys that hold credentials.
     * <p>
     * A channel's bot token or signing secret is stored exactly as it was written,
     * and an administrator reading
     * {@code GET /channelstore/channels/&#123;id&#125;} gets it back as stored
     * (everyone else reads a redacted copy, see {@link #readChannel}) — so a
     * plaintext value is readable by administrators, and lands in ZIP exports and
     * backups too. {@code ChannelTargetRouter} resolves {@code ${vault:...}}
     * references at send time, so the vault is available here; nothing was telling
     * operators to use it.
     */
    private static final Set<String> SECRET_PLATFORM_CONFIG_KEYS = Set.of(
            "bottoken", "signingsecret", "clientsecret", "apikey", "apisecret", "token",
            "password", "webhooksecret", "appsecret", "verificationtoken");

    /**
     * Warns — rather than rejects — when a credential is written in plaintext.
     * <p>
     * Rejecting would break every existing integration on its next update, and
     * whether a value is a secret is a guess based on its key name. A log line at
     * write time is the honest amount of certainty: it names the key, points at the
     * vault, and leaves the operator's configuration working.
     */
    private void warnOnPlaintextSecrets(ChannelIntegrationConfiguration config) {
        var platformConfig = config.getPlatformConfig();
        if (platformConfig == null || platformConfig.isEmpty()) {
            return;
        }
        for (var entry : platformConfig.entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();
            if (key == null || !(value instanceof String text) || text.isBlank()) {
                continue;
            }
            if (SECRET_PLATFORM_CONFIG_KEYS.contains(key.toLowerCase(Locale.ROOT)) && !text.contains("${vault:")) {
                LOG.warnf("Channel integration '%s' stores platformConfig.%s in plaintext — it is returned verbatim by "
                        + "GET /channelstore/channels/{id} and included in backups. Store it in the secrets vault and "
                        + "reference it as ${vault:<key>} instead; the router resolves that at send time.",
                        sanitize(config.getName()), sanitize(key));
            }
        }
    }

    /** The most agents one {@code health-outcomes} target may bind. */
    static final int MAX_HEALTH_AGENTS = 50;

    /**
     * A target with a {@code kind}: only
     * {@value ChannelTarget#KIND_HEALTH_OUTCOMES} exists, on webhook integrations,
     * bound to 1 to {@value #MAX_HEALTH_AGENTS} agents, without {@code targetId},
     * group type or observe mode.
     */
    static void validateKind(ChannelTarget target, boolean webhook) {
        String name = target.getName();
        if (!target.healthOutcomes()) {
            throw new BadRequestException("Target '" + name + "': unknown kind '" + target.getKind() + "' — the only kind is '"
                    + ChannelTarget.KIND_HEALTH_OUTCOMES + "'.");
        }
        if (!webhook) {
            throw new BadRequestException("Target '" + name + "': kind '" + ChannelTarget.KIND_HEALTH_OUTCOMES
                    + "' is supported for webhook integrations only.");
        }
        if (target.getType() == ChannelTarget.TargetType.GROUP || target.isObserveMode()) {
            throw new BadRequestException("Target '" + name + "': a '" + ChannelTarget.KIND_HEALTH_OUTCOMES
                    + "' target starts no conversation — no GROUP type, no observeMode.");
        }
        if (target.getTargetId() != null && !target.getTargetId().isBlank()) {
            throw new BadRequestException("Target '" + name + "': a '" + ChannelTarget.KIND_HEALTH_OUTCOMES
                    + "' target names its agents in agentIds, not targetId.");
        }
        List<String> agents = target.getAgentIds();
        if (agents == null || agents.isEmpty() || agents.size() > MAX_HEALTH_AGENTS || agents.stream().anyMatch(a -> a == null || a.isBlank())) {
            throw new BadRequestException("Target '" + name + "': a '" + ChannelTarget.KIND_HEALTH_OUTCOMES + "' target needs agentIds — 1 to "
                    + MAX_HEALTH_AGENTS + " agent ids whose outcome events it may report.");
        }
    }

    /** Most {@code readOnlyTools} patterns one target may list. */
    static final int MAX_READ_ONLY_TOOLS = 100;
    /** Longest {@code rejectedReply}. */
    static final int MAX_REJECTED_REPLY_CHARS = 2000;

    /**
     * {@code emailControl.replyReview} is refused with a GROUP target: a group
     * discussion's synthesis is sent when the discussion ends and has no turn that
     * could wait for a reviewer, so the setting could not hold it.
     */
    static void validateReplyReviewTarget(ChannelTarget target, ChannelIntegrationConfiguration config, boolean email) {
        if (email && target.getType() == ChannelTarget.TargetType.GROUP && config.getEmailControl() != null
                && EmailChannelSettings.from(config).replyReview() != EmailControl.ReplyReview.NEVER) {
            throw new BadRequestException("Target '" + target.getName() + "': emailControl.replyReview is not supported with GROUP "
                    + "targets — a group discussion's answer has no turn that could wait for review. Set replyReview to 'never' "
                    + "or target an agent.");
        }
    }

    /**
     * The email approval gate's per-target fields (email plan v3 §8.1): email
     * integrations only, never on a GROUP target (a group turn auto-rejects tool
     * approvals, so the gate could not do what it says), {@code readOnlyTools} in
     * the {@code toolApprovals} pattern language.
     */
    static void validateEmailApprovalFields(ChannelTarget target, boolean email) {
        boolean anySet = target.getApprovalPolicy() != null || target.getReadOnlyTools() != null || target.getRejectedReply() != null;
        if (!anySet) {
            return;
        }
        if (!email) {
            throw new BadRequestException("Target '" + target.getName()
                    + "': approvalPolicy, readOnlyTools and rejectedReply are only supported for email integrations.");
        }
        if (target.getType() == ChannelTarget.TargetType.GROUP) {
            if (target.effectiveApprovalPolicy() != ChannelTarget.ApprovalPolicy.NONE || target.getReadOnlyTools() != null
                    || target.getRejectedReply() != null) {
                throw new BadRequestException("Target '" + target.getName()
                        + "': approvalPolicy is not supported for GROUP targets — a group turn rejects tool approvals automatically, so "
                        + "the gate could not pause anything. Gate the member agents' own toolApprovals instead.");
            }
            return;
        }
        List<String> readOnly = target.getReadOnlyTools();
        if (readOnly != null) {
            if (readOnly.size() > MAX_READ_ONLY_TOOLS) {
                throw new BadRequestException("Target '" + target.getName() + "': readOnlyTools may list at most " + MAX_READ_ONLY_TOOLS
                        + " patterns.");
            }
            for (String pattern : readOnly) {
                var error = ToolApprovalPatterns.validate(pattern);
                if (error.isPresent()) {
                    throw new BadRequestException("Target '" + target.getName() + "': readOnlyTools: " + error.get() + ".");
                }
            }
        }
        if (target.getRejectedReply() != null && target.getRejectedReply().length() > MAX_REJECTED_REPLY_CHARS) {
            throw new BadRequestException("Target '" + target.getName() + "': rejectedReply may be at most " + MAX_REJECTED_REPLY_CHARS
                    + " characters.");
        }
    }

    /**
     * Checks and normalises a whole {@code emailControl}: the sender roles (which
     * only narrow) and the send-out settings, each kept when the other is edited.
     *
     * Every problem is reported at once, as one {@code BadRequestException} thrown
     * by the checks this calls.
     *
     * @return the normalised control, or {@code null} when it holds nothing
     */
    static EmailControl validateEmailControl(EmailControl control, List<ChannelTarget> targets, Map<String, String> platformConfig) {
        if (control == null) {
            return null;
        }
        EmailChannelSettings settings = EmailChannelSettings.from(platformConfig);
        EmailControl roles;
        try {
            roles = EmailSenderRoles.validate(control, targets, settings.maxTurnsPerSenderPerDay());
        } catch (IllegalArgumentException e) {
            throw new BadRequestException(e.getMessage());
        }
        if (roles == null) {
            return null;
        }
        List<String> errors = new ArrayList<>();
        EmailControl merged = EmailSendOut.validate(roles, targets, settings.replies(), errors);
        if (!errors.isEmpty()) {
            throw new BadRequestException(String.join(" ", errors));
        }
        return merged.isEmpty() ? null : merged;
    }

    /**
     * {@code sendOutTarget} (email plan v3 §10): email integrations only, AGENT
     * targets only — a group's members run their own tools, so the grant could not
     * follow.
     */
    static void validateSendOutTarget(ChannelTarget target, boolean email) {
        if (target.getSendOutTarget() == null) {
            return;
        }
        if (!email) {
            throw new BadRequestException("Target '" + target.getName() + "': sendOutTarget is only supported for email integrations.");
        }
        if (target.sendsOut() && target.getType() == ChannelTarget.TargetType.GROUP) {
            throw new BadRequestException("Target '" + target.getName() + "': sendOutTarget is not supported for GROUP targets; make the "
                    + "agent that sends the mail the target.");
        }
    }

    void validateConfiguration(ChannelIntegrationConfiguration config) {
        // A document read through the redacted view must not be stored with the
        // marker in place of the credential — see RedactionMarkerGuard.
        RedactionMarkerGuard.requireNone(config);
        // The application proof is the server's to record: never taken from the
        // request.
        config.setKeyProof(null);
        if (config.getName() == null || config.getName().isBlank()) {
            throw new BadRequestException("Channel integration name is required.");
        }
        // '|' separates the integration name from the subject and card id in a Slack
        // approval button value (<integration>|<subject>|<cardId>). A name containing
        // it is split at the wrong place, so every decision on that integration's
        // cards would be resolved against another integration name and refused. A
        // configuration stored before this rule still loads; its approval cards are
        // posted without buttons (SlackHitlSupport.isBindableIntegrationName).
        if (config.getName().contains("|")) {
            throw new BadRequestException("Channel integration name must not contain '|'.");
        }

        warnOnPlaintextSecrets(config);

        // Channel type must be a registered adapter
        String channelType = config.getChannelType();
        if (channelType == null || channelType.isBlank()) {
            throw new BadRequestException("Channel type is required.");
        }
        ChannelTypeDescriptor descriptor = channelTypes.find(channelType)
                .orElseThrow(() -> new BadRequestException(
                        "Unknown channel type: '" + channelType + "'. Registered types: "
                                + channelTypes.ids()));

        // At least one target
        List<ChannelTarget> targets = config.getTargets();
        if (targets == null || targets.isEmpty()) {
            throw new BadRequestException("At least one target is required.");
        }

        // The type's own rules (webhook, email) and, for a connection-backed type,
        // the allow-list of non-secret keys and the named connection.
        List<String> platformErrors = ChannelTypeRegistry.validatePlatformConfig(descriptor, config.getPlatformConfig());
        if (!platformErrors.isEmpty()) {
            channelTypes.recordRejected(descriptor.id(), "platform_config");
            throw new BadRequestException(String.join(" ", platformErrors));
        }
        if (WebhookChannelSettings.CHANNEL_TYPE.equals(descriptor.id())) {
            requireUsableWebhookSecret(config.getPlatformConfig());
        }
        boolean email = EmailChannelSettings.CHANNEL_TYPE.equals(descriptor.id());
        if (!email && config.getEmailControl() != null) {
            // emailControl holds email-only settings (S/MIME, sender and approval
            // policies); on another channel type it would read as if it did something.
            throw new BadRequestException("emailControl applies to email integrations only (channelType 'email'); remove it from this '"
                    + channelType + "' integration.");
        }
        if (email) {
            // The descriptor checked platformConfig alone; this adds the rules that read
            // emailControl too.
            List<String> emailErrors = EmailChannelSettings.validate(config);
            if (!emailErrors.isEmpty()) {
                throw new BadRequestException(String.join(" ", emailErrors));
            }
        }
        if (channelCredentials != null) {
            List<String> connectionErrors = channelCredentials.validateForSave(descriptor, config.getPlatformConfig());
            // Email is not connection-backed, but its mailbox login is the named
            // connection's: naming one is using it. That USE check needs the stored
            // version (an edit that keeps the login needs no USE on it), so it is
            // EmailChannelSupport.validateAgainstDeployment's, which every email save runs.
            if (!connectionErrors.isEmpty()) {
                throw new BadRequestException(String.join(" ", connectionErrors));
            }
            channelCredentials.proofOfSave(descriptor, config.getPlatformConfig()).ifPresent(config::setKeyProof);
        }
        // The typed email settings (email plan v3 §4): sender roles, which only narrow.
        // (Refused on any other type above.)
        if (config.getEmailControl() != null) {
            config.setEmailControl(validateEmailControl(config.getEmailControl(), targets, config.getPlatformConfig()));
        }

        // Default target must reference an existing target
        String defaultName = config.getDefaultTargetName();
        if (defaultName == null || defaultName.isBlank()) {
            throw new BadRequestException("Default target name is required.");
        }
        boolean defaultFound = targets.stream()
                .anyMatch(t -> t.getName() != null
                        && t.getName().equalsIgnoreCase(defaultName));
        if (!defaultFound) {
            throw new BadRequestException(
                    "Default target '" + defaultName
                            + "' does not match any target name.");
        }

        // No duplicate target names or trigger keywords across targets
        Set<String> usedNames = new HashSet<>();
        Set<String> allTriggers = new HashSet<>();
        Set<String> usedMentions = new HashSet<>();
        Set<String> usedAddresses = new HashSet<>();
        EmailChannelSettings emailSettings = email ? EmailChannelSettings.from(config.getPlatformConfig()) : null;
        for (ChannelTarget target : targets) {
            if (target.getName() == null || target.getName().isBlank()) {
                throw new BadRequestException("Every target must have a name.");
            }
            // Trimmed: names differing only by surrounding spaces are one name, so a
            // consultable
            // entry (matched trimmed) can never resolve to a different target than the one
            // named.
            if (!usedNames.add(target.getName().trim().toLowerCase(Locale.ROOT))) {
                throw new BadRequestException(
                        "Duplicate target name: '" + target.getName()
                                + "'. Each target must have a unique name.");
            }
            if (target.getKind() != null) {
                validateKind(target, WebhookChannelSettings.CHANNEL_TYPE.equalsIgnoreCase(descriptor.id()));
            } else if (target.getTargetId() == null || target.getTargetId().isBlank()) {
                throw new BadRequestException(
                        "Target '" + target.getName() + "' must have a targetId.");
            }
            validateEmailApprovalFields(target, email);
            validateReplyReviewTarget(target, config, email);
            validateSendOutTarget(target, email);
            if (!descriptor.supportsObserveMode() && target.isObserveMode()) {
                // An observer watches chat traffic it was not addressed in. A mailbox or
                // a webhook has no such traffic — every mail and event is addressed to
                // the integration — so the flag could only ever be a mistake.
                throw new BadRequestException(
                        "Target '" + target.getName() + "': observeMode is not supported for " + descriptor.id()
                                + " integrations.");
            }
            if (target.isObserveMode()) {
                // An observer answers channel traffic it was never addressed in, and
                // the guard against that becoming expensive is a per-turn cost the
                // engine can only attribute to a 1:1 conversation. A GROUP observer
                // would start a whole multi-agent discussion off unaddressed chatter
                // with its dollar ceiling unenforceable — refuse it here rather than
                // ship a control that silently does not apply.
                if (target.getType() != ChannelTarget.TargetType.AGENT) {
                    throw new BadRequestException(
                            "Target '" + target.getName()
                                    + "': observeMode is only supported for AGENT targets.");
                }
                // Defaulted rather than rejected: `observeMode: true` with no config
                // would mean no cooldown and no caps, which is the one shape an
                // observer must never be saved in. The defaults are the documented
                // ones on ObserveConfig.
                if (target.getObserveConfig() == null) {
                    target.setObserveConfig(new ObserveConfig());
                }
                // An observer watches traffic it was not part of. Naming it the
                // default makes it the answer to "the bot was mentioned and no
                // trigger matched" as well, so one target would answer both
                // addressed and unaddressed messages under different limits —
                // and the observer's cooldown and caps would not apply to half
                // of what it said.
                if (target.getName().equalsIgnoreCase(config.getDefaultTargetName())) {
                    throw new BadRequestException(
                            "Target '" + target.getName()
                                    + "': an observeMode target cannot also be the default target.");
                }
            }
            if (target.getObserveConfig() != null) {
                var oc = target.getObserveConfig();
                if (oc.getCooldownSeconds() < 0) {
                    throw new BadRequestException(
                            "Target '" + target.getName() + "': cooldownSeconds must be >= 0.");
                }
                // Zero is a valid, meaningful setting on both caps — an observer
                // that is configured but deliberately silent — so only a negative
                // value is a mistake.
                if (oc.getMaxDailyResponses() < 0) {
                    throw new BadRequestException(
                            "Target '" + target.getName() + "': maxDailyResponses must be >= 0.");
                }
                if (oc.getMaxCostPerDay() < 0) {
                    throw new BadRequestException(
                            "Target '" + target.getName() + "': maxCostPerDay must be >= 0.");
                }
                for (String keyword : oc.getTriggerKeywords() == null ? List.<String>of() : oc.getTriggerKeywords()) {
                    if (keyword == null || keyword.isBlank()) {
                        throw new BadRequestException(
                                "Target '" + target.getName()
                                        + "': observeConfig.triggerKeywords contains a null or blank keyword.");
                    }
                }
                for (String mimeType : oc.getTriggerMimeTypes() == null ? List.<String>of() : oc.getTriggerMimeTypes()) {
                    if (mimeType == null || mimeType.isBlank()) {
                        throw new BadRequestException(
                                "Target '" + target.getName()
                                        + "': observeConfig.triggerMimeTypes contains a null or blank type.");
                    }
                }
            }
            if (target.getTriggers() != null) {
                for (String trigger : target.getTriggers()) {
                    if (trigger == null || trigger.isBlank()) {
                        throw new BadRequestException(
                                "Target '" + target.getName()
                                        + "' contains a null or blank trigger keyword.");
                    }
                    String normalized = trigger.toLowerCase(Locale.ROOT).trim();
                    if (RESERVED_TRIGGERS.contains(normalized)) {
                        throw new BadRequestException(
                                "Trigger '" + trigger
                                        + "' is a reserved keyword and cannot be used.");
                    }
                    if (!allTriggers.add(normalized)) {
                        throw new BadRequestException(
                                "Duplicate trigger keyword: '" + trigger
                                        + "'. Each trigger must be unique across all targets.");
                    }
                }
            }
            if (email) {
                validateEmailTargetRules(target, emailSettings, usedMentions, usedAddresses);
            } else if (hasAny(target.getMentions()) || hasAny(target.getAddresses()) || hasAny(target.getAllowedSenders())
                    || hasAny(target.getConsultable())) {
                // Mode-specific keys are refused the same way: a rule that never applies
                // would read as if it did something.
                throw new BadRequestException(
                        "Target '" + target.getName() + "': mentions, addresses, allowedSenders and consultable are only supported "
                                + "for email integrations.");
            }
        }
        if (email) {
            // A second pass: a target may name one that comes after it.
            for (ChannelTarget target : targets) {
                validateConsultable(target, targets);
            }
        }
    }

    /**
     * An email target's {@code consultable} (email v2 plan §10.1): names of other
     * AGENT targets of the same integration, each with a different agent. Names are
     * stored as the targets spell them, so what is matched is what is stored.
     */
    static void validateConsultable(ChannelTarget target, List<ChannelTarget> targets) {
        List<String> names = target.getConsultable();
        if (names == null) {
            return;
        }
        String name = target.getName();
        if (names.isEmpty()) {
            target.setConsultable(null);
            return;
        }
        if (target.getType() != ChannelTarget.TargetType.AGENT) {
            throw new BadRequestException("Target '" + name + "': consultable is only supported for AGENT targets; a group "
                    + "discussion consults its own members.");
        }
        if (names.size() > ChannelTarget.MAX_CONSULTABLE) {
            throw new BadRequestException("Target '" + name + "': at most " + ChannelTarget.MAX_CONSULTABLE + " consultable targets.");
        }
        List<String> resolved = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String entry : names) {
            ChannelTarget other = entry == null
                    ? null
                    : targets.stream()
                            .filter(candidate -> candidate.getName() != null && candidate.getName().trim().equalsIgnoreCase(entry.trim()))
                            .findFirst()
                            .orElse(null);
            if (other == null) {
                throw new BadRequestException("Target '" + name + "': consultable entry '" + entry + "' is not the name of a target "
                        + "of this integration.");
            }
            if (other == target || (other.getTargetId() != null && other.getTargetId().equals(target.getTargetId()))) {
                throw new BadRequestException("Target '" + name + "': consultable entry '" + entry + "' is this target's own agent; "
                        + "an agent does not consult itself.");
            }
            if (other.getType() != ChannelTarget.TargetType.AGENT) {
                throw new BadRequestException("Target '" + name + "': consultable entry '" + entry + "' must be an AGENT target; "
                        + "converseWithAgent talks to a single agent.");
            }
            if (other.isObserveMode()) {
                throw new BadRequestException("Target '" + name + "': consultable entry '" + entry + "' is an observer; only an "
                        + "addressable target can be consulted.");
            }
            if (!seen.add(other.getName().trim().toLowerCase(Locale.ROOT))) {
                throw new BadRequestException("Target '" + name + "': consultable entry '" + entry + "' is listed twice.");
            }
            resolved.add(other.getName());
        }
        target.setConsultable(resolved);
    }

    private static boolean hasAny(List<String> values) {
        return values != null && !values.isEmpty();
    }

    /** Most mentions one email target may have. */
    static final int MAX_MENTIONS_PER_TARGET = 10;
    /** Most addresses or allowed-sender patterns one email target may have. */
    static final int MAX_TARGET_LIST_ENTRIES = EmailChannelSettings.MAX_LIST_ENTRIES;

    /**
     * An email target's {@code mentions}, {@code addresses} and
     * {@code allowedSenders} (email v2 plan §7.1). Normalised in place (handles
     * lower-cased, addresses normalised) so what is stored is what is matched.
     */
    private static void validateEmailTargetRules(ChannelTarget target, EmailChannelSettings settings, Set<String> usedMentions,
                                                 Set<String> usedAddresses) {
        String name = target.getName();
        if (target.getMentions() != null) {
            List<String> mentions = target.getMentions();
            if (mentions.size() > MAX_MENTIONS_PER_TARGET) {
                throw new BadRequestException("Target '" + name + "': at most " + MAX_MENTIONS_PER_TARGET + " mentions.");
            }
            List<String> normalized = new ArrayList<>();
            for (String mention : mentions) {
                String handle = mention == null ? null : MentionExtractor.normalizeHandle(mention);
                if (handle == null) {
                    throw new BadRequestException("Target '" + name + "': mention '" + mention + "' must be 1-40 letters, digits, '_' or '-', "
                            + "starting with a letter or digit, written without the '@'.");
                }
                if (!usedMentions.add(handle)) {
                    throw new BadRequestException(
                            "Duplicate mention: '" + handle + "'. Each mention must be unique across all targets.");
                }
                normalized.add(handle);
            }
            target.setMentions(normalized);
        }
        if (target.getAddresses() != null) {
            List<String> addresses = target.getAddresses();
            if (addresses.size() > MAX_TARGET_LIST_ENTRIES) {
                throw new BadRequestException("Target '" + name + "': at most " + MAX_TARGET_LIST_ENTRIES + " addresses.");
            }
            List<String> normalized = new ArrayList<>();
            for (String address : addresses) {
                String value = address == null ? null : AddressNormalizer.tryNormalize(address).orElse(null);
                if (value == null) {
                    throw new BadRequestException("Target '" + name + "': address '" + address + "' is not a plain email address.");
                }
                // The mailbox has to receive it, or the rule could never match — and an
                // address it does not receive is a typo or a misunderstanding either way.
                if (!settings.aliases().contains(value) && !EmailChannelSettings.isPlusAddressOf(value, settings.address())) {
                    throw new BadRequestException("Target '" + name + "': address '" + value + "' must be listed in platformConfig.aliases "
                            + "or be a plus-address of platformConfig.address, so the mailbox receives it.");
                }
                if (!usedAddresses.add(value)) {
                    throw new BadRequestException(
                            "Duplicate target address: '" + value + "'. Each address may address one target only.");
                }
                normalized.add(value);
            }
            target.setAddresses(normalized);
        }
        if (target.getAllowedSenders() != null) {
            List<String> senders = target.getAllowedSenders();
            if (senders.size() > MAX_TARGET_LIST_ENTRIES) {
                throw new BadRequestException("Target '" + name + "': at most " + MAX_TARGET_LIST_ENTRIES + " allowedSenders.");
            }
            List<String> trimmed = new ArrayList<>();
            for (String sender : senders) {
                if (!EmailChannelSettings.SenderPatternSyntax.isValid(sender)) {
                    throw new BadRequestException("Target '" + name + "': allowedSenders entry '" + sender
                            + "' must be 'user@domain', '*@domain' or '*@*.domain'.");
                }
                trimmed.add(sender.trim());
            }
            target.setAllowedSenders(trimmed);
        }
    }

    // ─── Routing key uniqueness ────────────────────────────────────────────────

    /**
     * Reject create/update if another non-deleted integration of the same type
     * already claims one of this integration's routing keys — the keys its
     * {@link ChannelTypeDescriptor} indexes it under in the router: the
     * {@code channelId} for Slack, an application id for a channel-less type.
     * Prevents silent overwrites in the router's index. Fails closed like
     * {@link #validateUniqueName}: a scan that cannot read the integration holding
     * the key refuses the save (503) rather than store a second route for it.
     *
     * @param excludeId
     *            the resource ID of the config being updated (null on create)
     */
    private void validateUniqueRoutingKeys(ChannelIntegrationConfiguration config, String excludeId) {
        String channelType = config.getChannelType();
        if (channelType == null)
            return;
        // Without the resource id, on both sides: a type routed by its own resource id
        // (webhook) cannot collide, and must not pay for a scan of every integration —
        // or fail its update with a 503 when that scan hiccups.
        List<String> keys = channelTypes.routingKeys(channelType, null, config.getPlatformConfig());
        if (keys.isEmpty())
            return;

        forEachOtherIntegration(excludeId, "routing key", existing -> {
            if (existing.getPlatformConfig() == null || !channelType.equalsIgnoreCase(existing.getChannelType())) {
                return;
            }
            List<String> theirs = channelTypes.routingKeys(existing.getChannelType(), null, existing.getPlatformConfig());
            for (String key : keys) {
                if (theirs.contains(key)) {
                    // The sweep is deliberately unscoped: a channelId collides with every
                    // integration in the deployment, not only the caller's own, so scoping it
                    // would let two workspaces both bind the same Slack channel and route each
                    // other's messages. What the message must NOT do is name the conflicting
                    // integration — that would turn a uniqueness check into an enumeration
                    // oracle for other people's channel integrations.
                    channelTypes.recordRejected(channelType, "routing_key_taken");
                    throw new BadRequestException(
                            "Another channel integration already uses " + ChannelTypeDescriptor.describeRoutingKey(key)
                                    + " for type '" + channelType + "'.");
                }
            }
        });
    }

    /**
     * Refuses a Slack integration that serves a workspace, or names a vault bot
     * token or signing secret, that another Slack integration already serves or
     * names, unless the caller may edit that other integration.
     * <p>
     * The workspace compared is the {@code teamId} the saved integration declares,
     * with the effective one of the other ({@link #effectiveSlackWorkspace}): its
     * declared {@code teamId}, else the workspace of its bot token. Saved without a
     * {@code teamId}, the integration is not looked up at Slack, since the answer
     * would say something about a secret the caller may not read: the save asks for
     * the {@code teamId} instead. Not when it leaves the stored workspace settings
     * as they are, so an ordinary edit stays possible. A declared {@code teamId}
     * the token does not belong to is refused with every event. When Slack cannot
     * be asked about the other integration, the save is refused for now (503).
     * <p>
     * These three settings identify the Slack app and its workspace, so sharing
     * them takes edit access on both sides. A team that runs several channel
     * integrations of one Slack app edits all of them, so it is not refused; an
     * administrator never is. The message names neither the other integration nor
     * the value: no enumeration oracle.
     *
     * @param stored
     *            the version the save replaces, {@code null} for a new integration
     * @see #refuseBorrowedLegacySlackIdentity the same rule for legacy connectors
     */
    private void refuseBorrowedSlackIdentity(ChannelIntegrationConfiguration config, String excludeId, ChannelIntegrationConfiguration stored) {
        if (resourceAccessGuard == null || config.getPlatformConfig() == null || !"slack".equalsIgnoreCase(config.getChannelType())) {
            return;
        }
        Set<SecretReference> tokenReferences = vaultReferences(config.getPlatformConfig().get("botToken"));
        Set<SecretReference> signingReferences = vaultReferences(config.getPlatformConfig().get("signingSecret"));
        if (blankToNull(config.getPlatformConfig().get("teamId")) == null && blankToNull(config.getPlatformConfig().get("botToken")) == null
                && signingReferences.isEmpty()) {
            // No workspace, no token to take one from, no shared secret: nothing of
            // another integration's can be borrowed.
            return;
        }
        boolean workspaceIsNew = slackWorkspaceIsNew(config, stored);
        forEachOtherIntegration(excludeId, "Slack workspace", (descriptor, existing) -> {
            if (existing.getPlatformConfig() == null || !"slack".equalsIgnoreCase(existing.getChannelType())
                    || resourceAccessGuard.canAccess(descriptor, AccessLevel.EDIT)) {
                return;
            }
            boolean sameToken = !Collections.disjoint(tokenReferences, vaultReferences(existing.getPlatformConfig().get("botToken")));
            boolean sameSigning = !Collections.disjoint(signingReferences,
                    vaultReferences(existing.getPlatformConfig().get("signingSecret")));
            boolean sameTeam = !sameToken && !sameSigning && servesTheWorkspaceOf(existing, CHANNEL_SECRET_ACCESS, config, workspaceIsNew);
            if (sameTeam || sameToken || sameSigning) {
                channelTypes.recordRejected("slack", "workspace_not_yours");
                throw slackRefusal(CODE_SLACK_IDENTITY_NOT_YOURS,
                        "Another Slack integration you may not edit already serves this Slack workspace (its "
                                + "platformConfig.teamId, or the workspace of its bot token) or uses this platformConfig.botToken or "
                                + "platformConfig.signingSecret reference. Ask its owner to share it with you for editing, or an administrator "
                                + "to save it.");
            }
        });
    }

    /**
     * Whether the integration being saved declares the workspace the users of
     * {@code other} are named in.
     *
     * @param access
     *            whom the bot token of {@code other} is resolved for
     * @param workspaceIsNew
     *            whether the save sets the integration's workspace; one that leaves
     *            it as stored is not asked for it again, and is compared with the
     *            workspace the other one declares only
     * @throws BadRequestException
     *             if the declared {@code teamId} is needed and missing
     */
    private boolean servesTheWorkspaceOf(ChannelIntegrationConfiguration other, SecretAccess access, ChannelIntegrationConfiguration config,
                                         boolean workspaceIsNew) {
        if (blankToNull(other.getPlatformConfig().get("teamId")) == null && blankToNull(other.getPlatformConfig().get("botToken")) == null) {
            return false;
        }
        String declared = blankToNull(config.getPlatformConfig().get("teamId"));
        if (declared == null) {
            // Without a token there is no workspace that could be the other's.
            if (!workspaceIsNew || blankToNull(config.getPlatformConfig().get("botToken")) == null) {
                return false;
            }
            channelTypes.recordRejected("slack", "workspace_not_declared");
            throw slackRefusal(CODE_SLACK_TEAM_ID_NEEDED, SLACK_TEAM_ID_NEEDED);
        }
        if (!workspaceIsNew && blankToNull(other.getPlatformConfig().get("teamId")) == null) {
            // Judged when it was set; an ordinary edit does not need the other's token.
            return false;
        }
        SlackWorkspaceVerifier.Workspace theirs = effectiveSlackWorkspace(other, access);
        requireSlackAnswered(theirs);
        return declared.equals(theirs.team());
    }

    /**
     * {@code error} of the 400 that asks for the workspace id of a Slack
     * integration.
     */
    public static final String CODE_SLACK_TEAM_ID_NEEDED = "SLACK_TEAM_ID_NEEDED";

    /**
     * {@code error} of the 400 for a workspace or credential of a Slack connection
     * the caller may not edit.
     */
    public static final String CODE_SLACK_IDENTITY_NOT_YOURS = "SLACK_IDENTITY_NOT_YOURS";

    /** A 400 with a code beside its sentence, so a form can say it at its field. */
    private static BadRequestException slackRefusal(String code, String message) {
        return new BadRequestException(message, Response.status(Response.Status.BAD_REQUEST).type(MediaType.APPLICATION_JSON)
                .entity(Map.of("error", code, "message", message)).build());
    }

    static final String SLACK_TEAM_ID_NEEDED = "Please enter the Slack workspace id as platformConfig.teamId. It is needed here because "
            + "there are other Slack integrations or connectors that you may not edit, and this one must not serve the same workspace. The "
            + "id starts with T: open Slack in a browser, it is the part of the address after app.slack.com/client/. To copy an "
            + "integration, enter it in the original first.";

    /**
     * Whether a save sets the workspace of a Slack integration: the integration is
     * new, was another channel type until now, or its {@code teamId},
     * {@code botToken} or {@code signingSecret} changes. The signing secret counts
     * because whoever holds it can name the users of that workspace.
     */
    private static boolean slackWorkspaceIsNew(ChannelIntegrationConfiguration config, ChannelIntegrationConfiguration stored) {
        return stored == null || stored.getPlatformConfig() == null || !"slack".equalsIgnoreCase(stored.getChannelType())
                || !Objects.equals(blankToNull(config.getPlatformConfig().get("teamId")), blankToNull(stored.getPlatformConfig().get("teamId")))
                || !Objects.equals(canonicalCredential(config, "botToken"), canonicalCredential(stored, "botToken"))
                || !Objects.equals(canonicalCredential(config, "signingSecret"), canonicalCredential(stored, "signingSecret"));
    }

    /**
     * The credential under {@code key} with each vault reference in one spelling
     * (see {@link #vaultReferences}) and the text around them kept.
     */
    private static String canonicalCredential(ChannelIntegrationConfiguration config, String key) {
        return SecretReference.scanner().replaceAll(blankToNull(config.getPlatformConfig().get(key)),
                match -> SecretReference.of(match).toReferenceString());
    }

    /** A legacy connector as an integration that declares no workspace. */
    private static ChannelIntegrationConfiguration asIntegration(Map<String, String> legacyConnector) {
        var connector = new ChannelIntegrationConfiguration();
        Map<String, String> token = new HashMap<>();
        token.put("botToken", legacyConnector.get("botToken"));
        connector.setPlatformConfig(token);
        return connector;
    }

    /**
     * The workspace rule cannot be judged without the token and Slack's answer: the
     * save is refused for now rather than stored unjudged.
     */
    private static void requireSlackAnswered(SlackWorkspaceVerifier.Workspace workspace) {
        if (workspace.outcome() == SlackWorkspaceVerifier.Outcome.UNAVAILABLE) {
            throw new ServiceUnavailableException("It could not be determined which workspace the bot token of another Slack "
                    + "integration belongs to, which is needed to check this one against it: the vault or Slack did not answer. Nothing "
                    + "was saved; please retry in a moment. If it stays this way, ask an administrator to check the bot tokens.");
        }
    }

    /**
     * Asks Slack which workspace a bot token belongs to. Field-injected so the
     * constructors keep their shape; null when built outside the container, where
     * only declared workspaces are compared.
     */
    @Inject
    SlackWorkspaceVerifier slackWorkspaceVerifier;

    /**
     * Which hosts a vault secret may be sent to, and the Slack Web API base URL the
     * token would go to: the check the router makes before it uses a bot token.
     * Field-injected like {@link #slackWorkspaceVerifier}, null outside the
     * container.
     */
    @Inject
    VaultHostAllowlist vaultHostAllowlist;

    @Inject
    SlackConfig slackConfig;

    /**
     * The workspace the users of a Slack integration are named in: the one it
     * declares ({@code platformConfig.teamId}), else the one Slack names for its
     * bot token — what the webhook uses for an integration that declares none. A
     * token whose secret does not exist or may not be sent to Slack
     * ({@code allowedHosts}), or that Slack refuses, gives no workspace
     * ({@code REFUSED}); such an integration receives no events either. A secret or
     * allow list that cannot be read now is no answer ({@code UNAVAILABLE}).
     *
     * @param access
     *            whom the router resolves the token for: an integration's outside
     *            the agent grants, a legacy connector's for its agent. A token that
     *            is not granted is no token
     */
    private SlackWorkspaceVerifier.Workspace effectiveSlackWorkspace(ChannelIntegrationConfiguration config, SecretAccess access) {
        String declared = blankToNull(config.getPlatformConfig().get("teamId"));
        if (declared != null) {
            return new SlackWorkspaceVerifier.Workspace(SlackWorkspaceVerifier.Outcome.VERIFIED, declared);
        }
        String token;
        try {
            token = resolvedSlackBotToken(config, access);
        } catch (VaultHostAllowlist.HostNotAllowedException e) {
            LOG.warnf("The hosts a Slack bot token may be sent to could not be read: %s", sanitize(e.getMessage()));
            return new SlackWorkspaceVerifier.Workspace(SlackWorkspaceVerifier.Outcome.UNAVAILABLE, null);
        } catch (RuntimeException e) {
            LOG.warnf("A Slack bot token could not be read from the vault: %s", sanitize(e.getMessage()));
            return new SlackWorkspaceVerifier.Workspace(SlackWorkspaceVerifier.Outcome.UNAVAILABLE, null);
        }
        if (slackWorkspaceVerifier == null || token == null) {
            return new SlackWorkspaceVerifier.Workspace(SlackWorkspaceVerifier.Outcome.REFUSED, null);
        }
        return slackWorkspaceVerifier.workspaceOf(token);
    }

    /**
     * The integration's bot token as the router would resolve it, or null. The
     * hosts a secret may be sent to are checked on the very record its value is
     * read from, before that is decrypted, so a secret not meant for Slack is
     * neither resolved nor sent.
     *
     * @throws VaultHostAllowlist.HostNotAllowedException
     *             if those hosts could not be read (a refusal gives null)
     * @throws RuntimeException
     *             if the vault could not read a secret the token names; one that
     *             does not exist, a reserved one, one whose value is a reference
     *             itself and a deployment without a vault give null
     */
    private String resolvedSlackBotToken(ChannelIntegrationConfiguration config, SecretAccess access) {
        String configured = blankToNull(config.getPlatformConfig().get("botToken"));
        if (configured == null) {
            return null;
        }
        String resolved;
        try {
            // The value is only handed to Slack's auth.test.
            resolved = secretResolver == null
                    ? configured
                    : SecretReference.scanner().replaceAll(configured,
                            match -> secretResolver.resolveWithBinding(match.text(), access, slackHostCheck(match.text())).value());
        } catch (VaultHostAllowlist.HostRefusedException e) {
            return null;
        } catch (SecretResolver.SecretChangingException e) {
            throw e; // no answer yet
        } catch (SecretResolver.SecretNotGrantedException e) {
            return null;
        }
        // What still holds a reference (no vault here, no such secret, or a value that
        // is one) is no token.
        return resolved == null || resolved.isBlank() || !vaultReferences(resolved).isEmpty() ? null : resolved;
    }

    /**
     * Refuses a secret that may not be sent to Slack; null outside the container.
     */
    private Consumer<SecretMetadata> slackHostCheck(String reference) {
        return vaultHostAllowlist == null || slackConfig == null
                ? null
                : metadata -> vaultHostAllowlist.requireAllowed(reference, metadata, slackConfig.getApiBaseUrl(), "Slack integration bot token");
    }

    /**
     * Whose approver list may decide for an agent. Field-injected so the
     * constructors keep their shape; null when built outside the container, where
     * the approval rules are skipped.
     */
    @Inject
    ChannelApproverAuthority approverAuthority;

    private static final String KEY_APPROVERS = "hitlApproverUserIds";

    /**
     * The settings that identify the app whose signature vouches for who clicked: a
     * Slack app and its workspace, a Discord application.
     */
    private static final List<String> APPROVAL_APP_KEYS = List.of("signingSecret", "botToken", "teamId", "applicationId", "publicKey");

    /**
     * Refuses (403) anybody but the integration's owner or an administrator who
     * changes its approver list, or the app behind it while there is a list; for
     * the deployment's default integration, anybody but an administrator.
     * <p>
     * The list decides with the right of the integration's <em>owner</em>
     * ({@link ChannelApproverAuthority}), for agents that need not be targets of
     * it: one that names the integration, one whose card was posted before, every
     * one for the default. Edit access to the integration is therefore not enough
     * to write it, whatever the targets are. It also keeps out a list planted while
     * the owner may not edit an agent, which would start to count once they may.
     *
     * @param stored
     *            the version the save replaces; {@code null} when it cannot be
     *            read, which counts as a change
     */
    private void requireOwnerForApprovers(String id, ChannelIntegrationConfiguration config, ChannelIntegrationConfiguration stored) {
        if (approverAuthority == null || resourceAccessGuard == null || resourceAccessGuard.seesEverything()) {
            return;
        }
        Set<String> approvers = approversOf(config);
        Set<String> before = stored == null ? Set.of() : approversOf(stored);
        boolean listChanged = !approvers.equals(before);
        boolean appChanged = !(approvers.isEmpty() && before.isEmpty())
                && (stored == null || !String.valueOf(config.getChannelType()).equalsIgnoreCase(stored.getChannelType())
                        || APPROVAL_APP_KEYS.stream()
                                .anyMatch(key -> !Objects.equals(canonicalCredential(config, key), canonicalCredential(stored, key))));
        if (!listChanged && !appChanged) {
            return;
        }
        boolean isDefault = approverAuthority.isDeploymentDefault(config)
                || stored != null && approverAuthority.isDeploymentDefault(stored);
        String owner = resourceAccessGuard.ownerOf(id);
        if (isDefault || owner == null || !resourceAccessGuard.callerSpaces().isSelf(owner)) {
            throw forbidden(isDefault
                    ? "This is the deployment's default integration for approvals, so only an administrator may change its approver list "
                            + "(platformConfig." + KEY_APPROVERS + "), or its app credentials, workspace or channel type while it has one."
                    : "Only the integration's owner or an administrator may change its approver list (platformConfig." + KEY_APPROVERS
                            + "), or its app credentials, workspace or channel type while it has one: the list decides approvals with the "
                            + "owner's rights.");
        }
    }

    private static Set<String> approversOf(ChannelIntegrationConfiguration config) {
        String list = config.getPlatformConfig().get(KEY_APPROVERS);
        Set<String> approvers = new HashSet<>();
        for (String entry : list == null ? new String[0] : list.split(",")) {
            if (!entry.isBlank()) {
                approvers.add(entry.trim());
            }
        }
        return approvers;
    }

    private static ForbiddenException forbidden(String message) {
        return new ForbiddenException(message, Response.status(Response.Status.FORBIDDEN).type(MediaType.APPLICATION_JSON)
                .entity(Map.of("error", message)).build());
    }

    /**
     * Refuses (403) adding a target whose approvals the list would then decide with
     * the owner's right, by somebody who may not edit that agent or group.
     *
     * @param stored
     *            the version the save replaces; {@code null} judges every target
     */
    private void refuseBorrowedApproval(String id, ChannelIntegrationConfiguration config, ChannelIntegrationConfiguration stored) {
        if (approverAuthority == null || resourceAccessGuard == null || resourceAccessGuard.seesEverything() || approversOf(config).isEmpty()) {
            return;
        }
        Set<String> added = targetIds(config);
        if (stored != null) {
            added.removeAll(targetIds(stored));
        }
        for (String targetId : added) {
            if (!resourceAccessGuard.hasAccess(targetId, AccessLevel.EDIT) && approverAuthority.ownerMayEdit(id, targetId)) {
                throw forbidden("This integration's approver list (platformConfig." + KEY_APPROVERS + ") would decide for the added target, "
                        + "because the integration's owner may edit it. You may not, so ask the owner or an administrator to add it.");
            }
        }
    }

    /**
     * Refuses (403) taking a Slack integration name that already entitles whoever
     * holds it to decide approvals: the configured deployment default, and a name
     * an agent or group the caller may not edit has in
     * {@code hitlConfig.notify.slack}. Keeping the name an integration already has
     * is not taking it.
     */
    private void refuseReservedName(ChannelIntegrationConfiguration config, ChannelIntegrationConfiguration stored) {
        if (approverAuthority == null || resourceAccessGuard == null || resourceAccessGuard.seesEverything() || config.getName() == null
                || !"slack".equalsIgnoreCase(config.getChannelType())
                || stored != null && "slack".equalsIgnoreCase(stored.getChannelType()) && config.getName().equals(stored.getName())) {
            return;
        }
        boolean named;
        try {
            named = approverAuthority.isDeploymentDefault(config) || approverAuthority.isNamedByOthers(config.getName());
        } catch (IllegalStateException e) {
            LOG.warn("Could not check which agents and groups name a Slack integration - refusing save", e);
            throw new ServiceUnavailableException("Could not verify that no agent or group already sends its approvals to an integration of "
                    + "this name. Please retry.");
        }
        if (named) {
            throw forbidden("The name '" + config.getName() + "' is reserved: this deployment, or an agent or group you may not edit, sends its "
                    + "approvals to the Slack integration of that name. Choose another name, or ask an administrator to save it.");
        }
    }

    /**
     * Refuses (403) naming a vault secret whose grant ({@code allowedAgents})
     * restricts it to particular agents, unless the caller may edit one of them:
     * the router resolves an integration's secrets outside any agent grant, so the
     * save is where the grant can be honoured. Only references the stored version
     * does not have are judged.
     */
    private void refuseRestrictedSecrets(ChannelIntegrationConfiguration config, ChannelIntegrationConfiguration stored) {
        if (spaceReferenceGuard == null || resourceAccessGuard == null || resourceAccessGuard.isAdmin()) {
            return;
        }
        Set<String> introduced = referencesOf(config);
        if (stored != null) {
            introduced.removeAll(referencesOf(stored));
        }
        if (!introduced.isEmpty()) {
            spaceReferenceGuard.requireNoAgentRestrictedSecrets(List.copyOf(introduced), "channel integration");
        }
    }

    /**
     * The vault references (each in one spelling) and global variables the
     * integration's own settings name. A shared connection is governed by USE on
     * it.
     */
    private static Set<String> referencesOf(ChannelIntegrationConfiguration config) {
        Map<String, String> settings = config.getPlatformConfig();
        settings.remove(ChannelTypeDescriptor.KEY_CONNECTION);
        String text = REFERENCE_MAPPER.valueToTree(List.of(settings, config.getEmailControl() == null ? Map.of() : config.getEmailControl()))
                .toString();
        Set<String> references = new HashSet<>(GlobalVariableResolver.variableReferences(text));
        vaultReferences(text).forEach(reference -> references.add(reference.toReferenceString()));
        return references;
    }

    private static final ObjectMapper REFERENCE_MAPPER = new ObjectMapper().registerModule(new JavaTimeModule());

    private static Set<String> targetIds(ChannelIntegrationConfiguration config) {
        Set<String> ids = new HashSet<>();
        if (config.getTargets() != null) {
            config.getTargets().stream().filter(target -> target != null && target.getTargetId() != null)
                    .forEach(target -> ids.add(target.getTargetId()));
        }
        return ids;
    }

    /**
     * {@link #refuseBorrowedSlackIdentity} for the legacy Slack connectors of
     * deployed agents: a vault bot token or signing secret such a connector names
     * needs edit access to its agent. A reference the stored Slack integration
     * already has is not judged again, so an edit that leaves it alone stays
     * possible, as with a channel that {@link #refuseLegacyConnectorTakeover} finds
     * unchanged.
     *
     * @param stored
     *            the version the save replaces, {@code null} for a new integration
     */
    private void refuseBorrowedLegacySlackIdentity(ChannelIntegrationConfiguration config, ChannelIntegrationConfiguration stored) {
        if (channelTargetRouter == null || resourceAccessGuard == null || resourceAccessGuard.seesEverything()
                || config.getPlatformConfig() == null || !"slack".equalsIgnoreCase(config.getChannelType())) {
            return;
        }
        Set<SecretReference> tokenReferences = newSlackReferences(config, stored, "botToken");
        Set<SecretReference> signingReferences = newSlackReferences(config, stored, "signingSecret");
        // The workspace too, as between two integrations: a legacy connector declares
        // none, so its users are named in the workspace of its bot token, and an
        // integration that serves that workspace names the same people. Judged when
        // the integration is new, was another channel type until now, or its workspace
        // settings changed, like a reference.
        boolean workspaceIsNew = slackWorkspaceIsNew(config, stored);
        if (tokenReferences.isEmpty() && signingReferences.isEmpty() && !workspaceIsNew) {
            return;
        }
        Set<String> agentIds;
        try {
            agentIds = channelTargetRouter.agentsWithLegacySlackConnector(
                    // Edit access first: an agent the caller may edit is not compared, so its
                    // connector's token is not sent to Slack and cannot fail the save.
                    (agentId, connector) -> !resourceAccessGuard.hasAccess(agentId, AccessLevel.EDIT)
                            && (!Collections.disjoint(tokenReferences, vaultReferences(connector.get("botToken")))
                                    || !Collections.disjoint(signingReferences, vaultReferences(connector.get("signingSecret")))
                                    || (workspaceIsNew
                                            && servesTheWorkspaceOf(asIntegration(connector), SecretAccess.agent(agentId), config, true))));
        } catch (IllegalStateException e) {
            LOG.warn("Could not compare the deployed agents' legacy channel connectors - refusing save", e);
            throw new ServiceUnavailableException("Could not verify that no deployed agent's channel connector uses this "
                    + "platformConfig.botToken or platformConfig.signingSecret reference. Please retry.");
        }
        if (!agentIds.isEmpty()) {
            channelTypes.recordRejected("slack", "workspace_not_yours");
            throw slackRefusal(CODE_SLACK_IDENTITY_NOT_YOURS, "The legacy channel connector of a deployed agent you may not edit already uses this "
                    + "platformConfig.botToken or platformConfig.signingSecret reference, or serves the same Slack workspace. Ask the "
                    + "agent's owner to share it with you for editing, or an administrator to save the integration.");
        }
    }

    /** A legacy Slack connector of an agent: its settings as stored. */
    public record LegacyConnector(String agentId, Map<String, String> settings) {
    }

    /**
     * The same rules in the other direction, for {@code ChannelConnectorMigration}:
     * the integration or agent whose Slack identity {@code connector} shares
     * although the connector's owner may not edit it. That is a channel, a vault
     * bot token or a vault signing secret both name, or the workspace Slack names
     * for both bot tokens. Whoever holds the connector's signing secret can name
     * the users of that workspace.
     * <p>
     * A connector's token is resolved with its agent's own grant, as the router
     * resolves it; one that is not granted, or that Slack refuses, serves no
     * workspace.
     *
     * @param others
     *            the other connectors to compare with; those of the same agent are
     *            left out
     * @param ownerMayEdit
     *            whether the connector's owner may edit the integration or agent of
     *            that id
     * @return what it conflicts with, for an administrator to read
     * @throws ServiceUnavailableException
     *             when the integrations, the vault or Slack could not be asked
     */
    public Optional<String> legacyConnectorConflict(LegacyConnector connector, Collection<LegacyConnector> others,
                                                    Predicate<String> ownerMayEdit) {
        record Other(String label, Map<String, String> settings, SecretAccess access) {
        }
        List<Other> foreign = new ArrayList<>();
        forEachOtherIntegration(null, "Slack workspace", (descriptor, existing) -> {
            String id = RestUtilities.extractResourceId(descriptor.getResource()).getId();
            if ("slack".equalsIgnoreCase(existing.getChannelType()) && !ownerMayEdit.test(id)) {
                foreign.add(new Other("channel integration '" + existing.getName() + "' (" + id + ")", existing.getPlatformConfig(),
                        CHANNEL_SECRET_ACCESS));
            }
        });
        for (LegacyConnector other : others) {
            if (!other.agentId().equals(connector.agentId()) && !ownerMayEdit.test(other.agentId())) {
                foreign.add(new Other("the connector of agent " + other.agentId(), asIntegration(other.settings()).getPlatformConfig(),
                        SecretAccess.agent(other.agentId())));
                foreign.getLast().settings().put("channelId", other.settings().get("channelId"));
                foreign.getLast().settings().put("signingSecret", other.settings().get("signingSecret"));
            }
        }
        Map<String, String> mine = connector.settings();
        for (Other other : foreign) {
            if (Objects.equals(mine.get("channelId"), other.settings().get("channelId"))
                    || !Collections.disjoint(vaultReferences(mine.get("botToken")), vaultReferences(other.settings().get("botToken")))
                    || !Collections.disjoint(vaultReferences(mine.get("signingSecret")), vaultReferences(other.settings().get("signingSecret")))) {
                return Optional.of(other.label() + ", by its channel, botToken or signingSecret");
            }
        }
        if (foreign.isEmpty()) {
            return Optional.empty();
        }
        // Slack is asked only when there is somebody to compare with.
        SlackWorkspaceVerifier.Workspace workspace = effectiveSlackWorkspace(asIntegration(mine), SecretAccess.agent(connector.agentId()));
        requireSlackAnswered(workspace);
        for (Other other : foreign) {
            if (workspace.team() == null) {
                break;
            }
            var integration = new ChannelIntegrationConfiguration();
            integration.setPlatformConfig(other.settings());
            SlackWorkspaceVerifier.Workspace theirs = effectiveSlackWorkspace(integration, other.access());
            requireSlackAnswered(theirs);
            if (workspace.team().equals(theirs.team())) {
                return Optional.of(other.label() + ", by the Slack workspace " + theirs.team());
            }
        }
        return Optional.empty();
    }

    /**
     * Whether an integration already serves {@code connector}'s channel with the
     * connector's own credentials and routes to its agent or group: the one the
     * startup migration made of it. The router then ignores the connector, so
     * deploying it puts nothing into service.
     */
    public boolean isCoveredByOwnIntegration(LegacyConnector connector) {
        var asIntegration = new ChannelIntegrationConfiguration();
        asIntegration.setPlatformConfig(connector.settings());
        String channelId = connector.settings().get("channelId");
        String groupId = connector.settings().get("groupId");
        boolean[] covered = new boolean[1];
        forEachOtherIntegration(null, "channel", existing -> {
            Set<String> targets = targetIds(existing);
            covered[0] |= "slack".equalsIgnoreCase(existing.getChannelType()) && channelId != null
                    && channelId.equals(existing.getPlatformConfig().get("channelId"))
                    && Objects.equals(canonicalCredential(asIntegration, "botToken"), canonicalCredential(existing, "botToken"))
                    && Objects.equals(canonicalCredential(asIntegration, "signingSecret"), canonicalCredential(existing, "signingSecret"))
                    && targets.contains(groupId == null || groupId.isBlank() ? connector.agentId() : groupId);
        });
        return covered[0];
    }

    /**
     * The secrets {@code config} names under {@code key} and the stored Slack
     * integration does not. Settings stored for another channel type were not
     * judged by the Slack rules, so they do not count as already there.
     */
    private static Set<SecretReference> newSlackReferences(ChannelIntegrationConfiguration config, ChannelIntegrationConfiguration stored,
                                                           String key) {
        Set<SecretReference> references = vaultReferences(config.getPlatformConfig().get(key));
        if (stored != null && stored.getPlatformConfig() != null && "slack".equalsIgnoreCase(stored.getChannelType())) {
            references.removeAll(vaultReferences(stored.getPlatformConfig().get(key)));
        }
        return references;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /**
     * The secrets {@code value} names, as the vault looks them up: every
     * {@code ${vault:…}} / {@code ${eddivault:…}} reference anywhere in it (the
     * resolver expands references inside a longer value too), each as its tenant
     * and key, so {@code ${vault:x}}, {@code ${vault:default/x}} and
     * {@code ${eddivault:x}} are one secret. Comparing the written strings let
     * another spelling of an integration's token reference through.
     */
    private static Set<SecretReference> vaultReferences(String value) {
        Set<SecretReference> references = new HashSet<>();
        for (var match : SecretReference.scanner().findAll(value)) {
            references.add(SecretReference.of(match));
        }
        return references;
    }

    /**
     * Refuses a {@code channelId} a deployed agent's legacy
     * {@code ChannelConnector} already serves. The router lets a standalone
     * integration take precedence over a legacy connector for the same channel, so
     * saving one silently replaced that agent's routing and signing identity,
     * though its author could not edit the agent. Keeping the channel an
     * integration already had is not a takeover.
     */
    private void refuseLegacyConnectorTakeover(ChannelIntegrationConfiguration config, String previousChannelId) {
        if (channelTargetRouter == null || config.getPlatformConfig() == null) {
            return;
        }
        String channelId = config.getPlatformConfig().get("channelId");
        if (channelId == null || channelId.isBlank() || channelId.equals(previousChannelId)) {
            return;
        }
        // Legacy connectors only: validateUniqueRoutingKeys has already judged the
        // standalone integrations against the store. The router answers from the live
        // deployments, not its cache, and throws when it cannot read them.
        boolean servedByLegacyConnector;
        try {
            servedByLegacyConnector = channelTargetRouter.isServedByLegacyConnector(config.getChannelType(), channelId);
        } catch (IllegalStateException e) {
            LOG.warn("Could not check the deployed agents' legacy channel connectors - refusing save", e);
            throw new ServiceUnavailableException("Could not verify that no deployed agent's channel connector serves channelId '"
                    + channelId + "'. Please retry.");
        }
        if (servedByLegacyConnector) {
            throw new BadRequestException("channelId '" + channelId + "' is already served by an agent's legacy channel connector. "
                    + "Migrate that connector to a channel integration (or remove it) before binding the channel here.");
        }
    }

    /** The stored version an update replaces, or null when it cannot be read. */
    private ChannelIntegrationConfiguration storedConfiguration(String id, Integer version) {
        try {
            return channelStore.read(id, restVersionInfo.validateParameters(id, version));
        } catch (Exception e) {
            // unreadable: the channelId is judged new and every target is inspected, the
            // stricter answers
            return null;
        }
    }

    private static String storedChannelId(ChannelIntegrationConfiguration stored) {
        return stored == null || stored.getPlatformConfig() == null ? null : stored.getPlatformConfig().get("channelId");
    }

    // ─── Name uniqueness ───────────────────────────────────────────────────────

    /**
     * Reject create/update when another non-deleted integration of the same channel
     * type already uses this (case-insensitive) name.
     * <p>
     * Names bind HITL approval decisions to an owning integration (the approval
     * button value and the approval-record store key on the name, and
     * {@code ChannelTargetRouter.getIntegrationByName} resolves by name). If two
     * integrations shared a name, a decision could authorize against one while the
     * record belonged to the other — so the name must be unique, and an ambiguous
     * lookup already refuses fail-closed (Finding C). A scan that cannot run at all
     * refuses the save (503) rather than skipping the check; a single unreadable
     * entry is skipped, so one corrupt document cannot block every channel write.
     *
     * @param excludeId
     *            the resource id being updated (null on create)
     */
    void validateUniqueName(ChannelIntegrationConfiguration config, String excludeId) {
        String name = config.getName();
        String channelType = config.getChannelType();
        if (name == null || name.isBlank() || channelType == null) {
            return;
        }
        forEachOtherIntegration(excludeId, "name", existing -> {
            if (channelType.equalsIgnoreCase(existing.getChannelType())
                    && name.equalsIgnoreCase(existing.getName())) {
                // Do not name the conflicting integration — a uniqueness check must
                // not become an enumeration oracle for other people's integrations.
                throw new BadRequestException(
                        "Another channel integration of type '" + channelType
                                + "' already uses the name '" + name + "'.");
            }
        });
    }

    /**
     * Hands every stored channel integration except {@code excludeId} to
     * {@code check}, which throws a {@link BadRequestException} on a conflict. The
     * one error policy of the uniqueness scans:
     * <ul>
     * <li>a descriptor whose integration no longer exists is skipped: it cannot
     * hold a conflicting value;</li>
     * <li>a stored document that no longer deserialises is skipped, so one corrupt
     * entry cannot block every channel write on the instance (a duplicate name that
     * slips past it still cannot be used: the router refuses an ambiguous
     * name);</li>
     * <li>any other failure, the descriptors cannot be listed or an entry cannot be
     * read right now, leaves the check inconclusive: the unread entry may hold the
     * very value being saved, so the save is refused with a 503.</li>
     * </ul>
     * The scan and {@link #uniquenessLock} serialise saves on this node only; two
     * nodes saving the same value at the same moment can still both pass.
     *
     * @param excludeId
     *            the resource id being updated (null on create)
     * @param subject
     *            what is checked, for the log and the 503 ({@code "name"},
     *            {@code "routing key"})
     */
    private void forEachOtherIntegration(String excludeId, String subject,
                                         Consumer<ChannelIntegrationConfiguration> check) {
        forEachOtherIntegration(excludeId, subject, (descriptor, existing) -> check.accept(existing));
    }

    /** {@link #forEachOtherIntegration}, with each integration's descriptor. */
    private void forEachOtherIntegration(String excludeId, String subject,
                                         BiConsumer<DocumentDescriptor, ChannelIntegrationConfiguration> check) {
        List<DocumentDescriptor> descriptors;
        try {
            descriptors = documentDescriptorStore.readDescriptors(
                    "ai.labs.channel", "", 0, IDescriptorStore.NO_LIMIT, false);
        } catch (Exception e) {
            throw uniquenessUnverifiable(subject, e);
        }
        for (var descriptor : descriptors) {
            ChannelIntegrationConfiguration existing;
            try {
                var resId = RestUtilities.extractResourceId(descriptor.getResource());
                if (resId == null || resId.getId() == null || resId.getId().equals(excludeId)) {
                    continue;
                }
                existing = channelStore.read(resId.getId(), resId.getVersion());
            } catch (IResourceStore.ResourceNotFoundException e) {
                LOG.debugf("Skipping a missing channel integration during the %s uniqueness check: %s",
                        subject, sanitize(e.getMessage()));
                continue;
            } catch (Exception e) {
                if (!isUnreadableDocument(e)) {
                    throw uniquenessUnverifiable(subject, e);
                }
                LOG.warnf("Skipping an unreadable channel integration during the %s uniqueness check: %s",
                        subject, sanitize(e.getMessage()));
                continue;
            }
            if (existing != null) {
                check.accept(descriptor, existing);
            }
        }
    }

    private static ServiceUnavailableException uniquenessUnverifiable(String subject, Exception cause) {
        LOG.warnf(cause, "Failed to check channel integration %s uniqueness - refusing save", subject);
        return new ServiceUnavailableException(
                "Could not verify that the channel integration " + subject + " is unique. Please retry.");
    }

    /**
     * Whether a read failure means the stored document itself is unreadable (it no
     * longer deserialises) rather than that the store could not be reached. Only
     * the former is safe to skip in the uniqueness scan.
     */
    private static boolean isUnreadableDocument(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof JsonProcessingException) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    /**
     * A copy name that does not collide with an existing one: "{name} (copy)", then
     * "{name} (copy 2)", "{name} (copy 3)", … until one is free. The names in use
     * are read in ONE scan; the caller's {@link #validateUniqueName} stays the
     * authoritative check.
     */
    private String deriveUniqueDuplicateName(String baseName, String channelType) {
        Set<String> used = namesInUseLowerCase(channelType);
        String candidate = baseName + " (copy)";
        for (int n = 2; used.contains(candidate.toLowerCase(Locale.ROOT)) && n < 1000; n++) {
            candidate = baseName + " (copy " + n + ")";
        }
        return candidate;
    }

    /**
     * The lower-cased names of every integration of {@code channelType}, read with
     * the error policy of {@link #validateUniqueName}, which stays the
     * authoritative check: a scan that cannot read an entry refuses the duplicate
     * (503) here rather than one step later.
     */
    private Set<String> namesInUseLowerCase(String channelType) {
        Set<String> used = new HashSet<>();
        if (channelType == null) {
            return used;
        }
        forEachOtherIntegration(null, "name", existing -> {
            if (existing.getName() != null && channelType.equalsIgnoreCase(existing.getChannelType())) {
                used.add(existing.getName().toLowerCase(Locale.ROOT));
            }
        });
        return used;
    }

    // ─── Descriptor sync ───────────────────────────────────────────────────────

    /**
     * Sync the channel config's name onto the DocumentDescriptor so that the
     * descriptors endpoint returns meaningful display information.
     */
    private void syncDescriptor(String resourceId,
                                ChannelIntegrationConfiguration config) {
        try {
            var currentResourceId = channelStore.getCurrentResourceId(resourceId);
            writeDescriptor(resourceId, currentResourceId.getVersion(), config);
        } catch (Exception e) {
            LOG.warnf(e, "Failed to sync channel descriptor for id=%s",
                    sanitizeForLog(resourceId));
        }
    }

    /**
     * Creates or updates the descriptor of {@code resourceId} at {@code version}
     * (or at {@code version - 1}, where an update's descriptor still lives until
     * the descriptor filter promotes it, or further back when an earlier save never
     * moved it). Throws on failure; the caller decides whether that is fatal.
     */
    private void writeDescriptor(String resourceId, int version, ChannelIntegrationConfiguration config)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        // Use channelType as description for quick identification in lists
        String desc = config.getChannelType() != null
                ? config.getChannelType() + " integration"
                : null;

        // Same lookup as RestAgentGroupStore.syncDescriptor. On CREATE the
        // descriptor does not exist yet — DocumentDescriptorFilter writes it after
        // this method runs — and on UPDATE it still lives at version-1 until the
        // filter promotes it. Reading only the current version failed on both paths,
        // the caller's catch swallowed that, and every channel descriptor kept an empty
        // name, so list_channel_integrations' name filter could never match.
        DocumentDescriptor descriptor = readDescriptorOrNull(resourceId, version);
        int descriptorVersion = version;
        if (descriptor == null && version > 1) {
            descriptor = readDescriptorOrNull(resourceId, version - 1);
            descriptorVersion = version - 1;
        }
        if (descriptor == null && version > 2) {
            IResourceStore.IResourceId lagging = currentDescriptorIdOrNull(resourceId);
            if (lagging != null) {
                descriptor = readDescriptorOrNull(resourceId, lagging.getVersion());
                descriptorVersion = lagging.getVersion();
            }
        }

        if (descriptor == null) {
            descriptor = new DocumentDescriptor();
            descriptor.setResource(RestUtilities.createURI(resourceURI, resourceId, versionQueryParam, version));
            Date now = new Date(System.currentTimeMillis());
            descriptor.setCreatedOn(now);
            descriptor.setLastModifiedOn(now);
            descriptor.setName(config.getName());
            descriptor.setDescription(desc);
            // Stamped like any newly created resource, or the channel is left unowned.
            resourceAccessGuard.stampNewDescriptor(descriptor);
            try {
                documentDescriptorStore.createDescriptor(resourceId, version, descriptor, ChangeKind.CREATE);
            } catch (IResourceStore.ResourceStoreException raced) {
                // The descriptor filter created it between our lookup and this write.
                // NONE: whoever created it first recorded the CREATE.
                documentDescriptorStore.setDescriptor(resourceId, version, descriptor, ChangeKind.NONE);
            }
            return;
        }

        boolean changed = false;
        if (config.getName() != null
                && !config.getName().equals(descriptor.getName())) {
            descriptor.setName(config.getName());
            changed = true;
        }
        if (desc != null && !desc.equals(descriptor.getDescription())) {
            descriptor.setDescription(desc);
            changed = true;
        }

        if (changed) {
            descriptor.setLastModifiedOn(new Date(System.currentTimeMillis()));
            // NONE: mirrors the integration's own name onto its descriptor; the save itself
            // is recorded by DocumentDescriptorFilter as the version's UPDATE.
            documentDescriptorStore.setDescriptor(resourceId, descriptorVersion, descriptor, ChangeKind.NONE);
        }
    }

    /**
     * Moves the descriptor to the version a sender-list edit wrote and records it
     * as an {@code UPDATE}. A failure is logged, not thrown: the version is written
     * and the edit succeeded.
     */
    private void advanceDescriptor(String id, URI written) {
        if (written == null) {
            return;
        }
        try {
            documentDescriptorStore.advanceDescriptor(id, written, ChangeKind.UPDATE);
        } catch (Exception e) {
            LOG.warnf(e, "Saved the sender lists of channel %s but could not move its descriptor to the new version", sanitize(id));
        }
    }

    /**
     * The descriptor at {@code version}, or {@code null} when there is none yet.
     */
    private DocumentDescriptor readDescriptorOrNull(String resourceId, int version) throws IResourceStore.ResourceStoreException {
        try {
            return documentDescriptorStore.readDescriptor(resourceId, version);
        } catch (IResourceStore.ResourceNotFoundException notYet) {
            return null;
        }
    }

    private IResourceStore.IResourceId currentDescriptorIdOrNull(String resourceId) {
        try {
            return documentDescriptorStore.getCurrentResourceId(resourceId);
        } catch (IResourceStore.ResourceNotFoundException none) {
            return null;
        }
    }

    private static String sanitizeForLog(String value) {
        if (value == null)
            return null;
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\r' || c == '\n' || c == '\t' || c < 0x20 || c == 0x7F) {
                sb.append('_');
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
