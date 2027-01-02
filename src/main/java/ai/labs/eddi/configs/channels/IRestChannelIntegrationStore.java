/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels;

import ai.labs.eddi.configs.IRestVersionInfo;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.EmailLogView;
import ai.labs.eddi.configs.channels.model.EmailHeldMailView;
import ai.labs.eddi.configs.channels.model.EmailPolicySummary;
import ai.labs.eddi.configs.channels.model.EmailSelfTestResult;
import ai.labs.eddi.configs.channels.model.EmailSenderLists;
import ai.labs.eddi.configs.channels.model.EmailSendOut;
import ai.labs.eddi.configs.channels.model.EmailSenderRoles;
import ai.labs.eddi.configs.channels.model.EmailSuppressionView;
import ai.labs.eddi.integrations.watch.WatchViews;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

import java.util.List;

/**
 * JAX-RS interface for channel integration configuration CRUD.
 * <p>
 * The authoring tier ({@code eddi-admin} and {@code eddi-editor}), the same
 * security posture as {@code IRestAgentStore} — channel configurations expose
 * target topology and vault references.
 *
 * @since 6.1.0
 */
@Path("/channelstore/channels")
@Tag(name = "Integrations / Channels", description = "Channel integration configuration (Slack, webhook, email, watch)")
@RolesAllowed({"eddi-admin", "eddi-editor"})
public interface IRestChannelIntegrationStore extends IRestVersionInfo {
    String resourceBaseType = "eddi://ai.labs.channel";
    String resourceURI = resourceBaseType + "/channelstore/channels/";

    @GET
    @Path("/descriptors")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "Read list of channel integration descriptors.")
    @APIResponse(responseCode = "200", description = "List of channel integration descriptors")
    List<DocumentDescriptor> readChannelDescriptors(
                                                    @QueryParam("filter")
                                                    @DefaultValue("") String filter,
                                                    @QueryParam("index")
                                                    @DefaultValue("0") Integer index,
                                                    @QueryParam("limit")
                                                    @DefaultValue("20") Integer limit);

    @GET
    @Path("/{id}")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "Read channel integration configuration.")
    @APIResponse(responseCode = "200", description = "Channel integration configuration retrieved")
    @APIResponse(responseCode = "404", description = "Channel integration configuration not found")
    ChannelIntegrationConfiguration readChannel(
                                                @PathParam("id") String id,
                                                @Parameter(name = "version", required = true, example = "1")
                                                @QueryParam("version") Integer version);

    @PUT
    @Path("/{id}")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(description = "Update channel integration configuration. For an email integration, a save that empties a non-empty "
            + "sender allowlist opens the integration to every sender: it is refused with 400 unless confirmOpen=true, and then answered "
            + "with the warning email.allowlist-emptied. Every change to the sender lists is recorded in the audit ledger.")
    Response updateChannel(
                           @PathParam("id") String id,
                           @Parameter(name = "version", required = true, example = "1")
                           @QueryParam("version") Integer version,
                           @Parameter(name = "confirmOpen", description = "Confirms emptying a non-empty email sender allowlist.")
                           @QueryParam("confirmOpen") Boolean confirmOpen,
                           ChannelIntegrationConfiguration channelConfiguration);

    /**
     * {@link #updateChannel(String, Integer, Boolean, ChannelIntegrationConfiguration)}
     * without confirming an emptied allowlist.
     */
    default Response updateChannel(String id, Integer version, ChannelIntegrationConfiguration channelConfiguration) {
        return updateChannel(id, version, null, channelConfiguration);
    }

    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(description = "Create channel integration configuration.")
    Response createChannel(ChannelIntegrationConfiguration channelConfiguration);

    @POST
    @Path("/{id}")
    @Operation(description = "Duplicate this channel integration configuration.")
    Response duplicateChannel(@PathParam("id") String id,
                              @QueryParam("version") Integer version);

    @DELETE
    @Path("/{id}")
    @Operation(description = "Delete channel integration configuration.")
    Response deleteChannel(
                           @PathParam("id") String id,
                           @Parameter(name = "version", required = true, example = "1")
                           @QueryParam("version") Integer version,
                           @QueryParam("permanent")
                           @DefaultValue("false") Boolean permanent);

    @GET
    @Path("/{id}/email-suppressions")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "List the addresses an email integration no longer replies to because a reply to them bounced "
            + "permanently: the SHA-256 of each address, its domain, the reason and when. Needs edit access to the integration.")
    List<EmailSuppressionView> readEmailSuppressions(@PathParam("id") String id,
                                                     @QueryParam("limit")
                                                     @DefaultValue("100") Integer limit);

    @POST
    @Path("/{id}/email-suppressions")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "Stop mail from an email integration to one address. The body is {\"address\": \"...\"}, with \"logRowId\" to "
            + "confirm what an unproven delivery report says about that recipient of a reply in the mail log (its undelivered list). Answers "
            + "the entry of the suppression list; 404, and nothing is stopped, when that row waits for no decision about that address. "
            + "Undone with email-suppressions/clear. Needs edit access.")
    EmailSuppressionView suppressEmailAddress(@PathParam("id") String id, EmailSuppressionView.SuppressRequest request);

    @POST
    @Path("/{id}/email-suppressions/clear")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(description = "Clear one suppressed address of an email integration, so replies to it are sent again. The body is "
            + "{\"address\": \"...\"}; 204 when an entry was removed, 404 when the address was not suppressed. Needs edit access.")
    Response clearEmailSuppression(@PathParam("id") String id, EmailSuppressionView.ClearRequest request);

    @GET
    @Path("/{id}/email-log")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "The mail log of an email integration, newest first: every mail it received or sent in the ledger's retention "
            + "(30 days by default), its state and, for a mail it did not act on, the reason (e.g. blocked:not_allowlisted). No subjects or "
            + "bodies. Filters: direction (IN|OUT), kind (TRIGGER|REPLY|NOTIFY|NOTICE|SELF_TEST), state, reason (a whole reason category such as 'blocked' or 'loop', the reasonCategory of a row; anything else is a 400), "
            + "since/until (ISO-8601), limit (default 50, clamped to 1-200); pass nextCursor as 'after' for the next page. Needs edit access.")
    EmailLogView.Page readEmailLog(@PathParam("id") String id,
                                   @QueryParam("direction") String direction,
                                   @QueryParam("kind") String kind,
                                   @QueryParam("state") String state,
                                   @QueryParam("reason") String reason,
                                   @QueryParam("since") String since,
                                   @QueryParam("until") String until,
                                   @QueryParam("limit") String limit,
                                   @QueryParam("after") String after);

    @POST
    @Path("/{id}/email-log/lookup")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "Look up one message in an email integration's mail log by its Message-ID — why EDDI did or did not answer "
            + "a mail. The body is {\"messageId\": \"<...@...>\"}; returns the row of that id (an inbound mail, or a reply or notice EDDI sent, which has its own Message-ID; the conversationId links a mail to its reply), 404 when the "
            + "ledger has none. Read-only. Needs edit access.")
    List<EmailLogView> lookupEmailLog(@PathParam("id") String id, EmailLogView.LookupRequest request);

    @GET
    @Path("/{id}/email-senders")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "Read the sender allowlist and blocklist of an email integration's current version: "
            + "{\"version\", \"allow\": [...], \"block\": [...]}. An empty allowlist allows every sender. Needs view access.")
    EmailSenderLists.View readEmailSenders(@PathParam("id") String id);

    @POST
    @Path("/{id}/email-senders")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "Add and remove sender-list entries of an email integration without rewriting it. The body is "
            + "{\"expectedVersion\", \"add\": {\"allow\": [...], \"block\": [...]}, \"remove\": {...}, \"reason\", \"confirmOpen\"}; "
            + "entries are user@domain, *@domain or *@*.domain. A change is a new version of the integration, saved like any "
            + "other; entries that change nothing are reported, not refused. 409 with the current lists when expectedVersion is "
            + "not the current version; 400 for an invalid entry, an entry on both lists, more than 200 entries, or removing "
            + "the last allowlist entry without confirmOpen: true. Needs edit access.")
    Response updateEmailSenders(@PathParam("id") String id, EmailSenderLists.UpdateRequest request);

    @GET
    @Path("/email-held")
    @Produces(MediaType.APPLICATION_JSON)
    @RolesAllowed({"eddi-admin", "eddi-editor", "eddi-approver"})
    @Operation(description = "The held mail of every email integration the caller may review (its editors, or its "
            + "emailControl.review.reviewers; by default eddi-approver) — one queue per integration that holds any, as GET "
            + ".../{id}/email-held answers it. What the Manager's approvals page lists; an approver cannot list the integrations "
            + "themselves.")
    List<EmailHeldMailView.Queue> readAllHeldEmail(@QueryParam("limit")
    @DefaultValue("50") Integer limit);
    @GET
    @Path("/{id}/email-held")
    @Produces(MediaType.APPLICATION_JSON)
    @RolesAllowed({"eddi-admin", "eddi-editor", "eddi-approver"})
    @Operation(description = "The mail of an email integration held for review instead of dropped (emailControl.onRefused): "
            + "{\"integrationId\", \"integrationName\", \"items\": [{\"rowId\", \"sender\", \"authVerdict\", \"heldFor\", \"heldAt\", \"expiresAt\", "
            + "\"runAndAllowOffered\", \"runsAnonymously\"}], \"truncated\"}, oldest first. No content: open one with GET .../email-held/{rowId}. Needs edit access to the "
            + "integration, or to be one of its reviewers (emailControl.review.reviewers; by default eddi-approver).")
    EmailHeldMailView.Queue readHeldEmail(@PathParam("id") String id, @QueryParam("limit")
    @DefaultValue("50") Integer limit);

    @GET
    @Path("/{id}/email-held/{rowId}")
    @Produces(MediaType.APPLICATION_JSON)
    @RolesAllowed({"eddi-admin", "eddi-editor", "eddi-approver"})
    @Operation(description = "A live preview of one held mail, re-read from the mailbox by its Message-ID (polled, move and Held "
            + "folders) and never stored: sender, authentication verdict, subject, the first 4000 characters of the text (quoted history "
            + "stripped), attachment names. 404 when the row is not held, 409 when the mail is no longer in the mailbox, 503 when the "
            + "mailbox cannot be read. Same access as the list.")
    EmailHeldMailView.Preview readHeldEmailPreview(@PathParam("id") String id, @PathParam("rowId") String rowId);

    @POST
    @Path("/{id}/email-held/{rowId}/decision")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @RolesAllowed({"eddi-admin", "eddi-editor", "eddi-approver"})
    @Operation(description = "Decide a held mail: {\"decision\": \"discard\" | \"runOnce\" | \"runAndAllow\", \"note\": \"...\"}. discard "
            + "drops it (review_discarded). runOnce runs it at the next poll, skipping only the checks that held it; it still meets the "
            + "target's approvalPolicy. runAndAllow also adds the exact sender address to the allowlist (a new version, audited, the note "
            + "as reason; allowlistVersion in the result), unless the allowlist is empty or already admits the sender: then nothing is "
            + "written, allowlistVersion is null and a warning says why. It needs edit access and an aligned DKIM pass of the sender. A mail "
            + "released without one runs anonymously, with the target's readOnlyTools only, and never causes outgoing mail. 404 when the "
            + "row is not held; 409 when the integration changed while deciding (nothing released, nothing written) or the mail was decided "
            + "meanwhile (the message says whether the allowlist was written). Never callable from a conversation an email started. "
            + "Audited.")
    Response decideHeldEmail(@PathParam("id") String id, @PathParam("rowId") String rowId, EmailHeldMailView.DecisionRequest request);

    @POST
    @Path("/{id}/email-self-test")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "Start the sending-health self-test of an email integration: it sends one short mail from the "
            + "integration to its own address through its SMTP relay (smtpHost; trigger mode too), signed as emailControl.smime says, "
            + "carrying a single-use token valid for 15 minutes. The answer holds the token — shown only here — and status 'waiting'; "
            + "poll GET .../email-self-test/{token} for the result once the mailbox poll has picked the mail up. The test mail never "
            + "starts an agent turn. At most 5 tests per integration per hour (429). Needs edit access.")
    EmailSelfTestResult startEmailSelfTest(@PathParam("id") String id);

    @GET
    @Path("/{id}/email-self-test/{token}")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "The result of an email self-test: status waiting | done | expired | send_failed and, once done, "
            + "the DKIM verdict and signing domain, DMARC alignment, whether the S/MIME signature verified and whether the domain "
            + "publishes DMARC, each as a plain-language finding with what to do. On Microsoft 365 an unsigned result is "
            + "'inconclusive' (it does not DKIM-sign mail inside one organisation). 404 for an unknown token. Needs edit access.")
    EmailSelfTestResult readEmailSelfTest(@PathParam("id") String id, @PathParam("token") String token);
    @GET
    @Path("/{id}/email-roles")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "Read the sender roles of an email integration's current version: {\"version\", \"senderRoles\": "
            + "[{\"role\", \"senders\": [...]}], \"rolePolicies\": {\"role\": {\"targets\", \"tools\", \"maxTurnsPerSenderPerDay\"}}}. "
            + "A role binds to the authenticated sender of an aligned DKIM pass only; an unauthenticated mail is 'anonymous'. "
            + "Needs view access.")
    EmailSenderRoles.View readEmailRoles(@PathParam("id") String id);

    @PUT
    @Path("/{id}/email-roles")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "Replace the sender roles and role policies of an email integration without rewriting it. The body is "
            + "{\"expectedVersion\", \"senderRoles\": [...], \"rolePolicies\": {...}, \"reason\"}; the first matching role wins, so "
            + "the list is replaced as a whole. A role can only narrow: targets among the integration's, tools as a ceiling, a cap of "
            + "at most the integration's maxTurnsPerSenderPerDay. A change is a new version of the integration, audited with its "
            + "reason. 409 with the current roles when expectedVersion is not the current version; 400 for a policy that would "
            + "widen, a role without a policy, or an invalid pattern. Needs edit access.")
    Response updateEmailRoles(@PathParam("id") String id, EmailSenderRoles.UpdateRequest request);

    @GET
    @Path("/{id}/email-policy")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "The policy of an email integration's current version in plain words, derived from its configuration "
            + "(never stored, no model involved): {\"version\", \"mode\", \"emailControl\" (as stored), \"effective\" (requireAuthentication, "
            + "the sender lists, what happens to mail from unknown and unauthenticated senders, whether roles apply, replyReview, sendOut "
            + "with defaults applied), \"targets\": [{\"name\", \"type\", \"approvalPolicy\", \"readOnlyTools\", \"allowedSenders\", "
            + "\"sendOutTarget\", \"defaultTarget\"}], \"summary\": {\"text\", \"statements\": [{\"code\", \"params\", \"text\"}]}}. "
            + "Each statement has a stable code and its parameters, so a client can show it in its own language; text is English. "
            + "Read-only. Needs view access.")
    EmailPolicySummary.View readEmailPolicy(@PathParam("id") String id);

    @GET
    @Path("/{id}/email-send-out")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "Read the send-out settings of an email integration's current version: {\"version\", \"sendOut\": "
            + "{\"enabled\", \"outboundRecipients\", \"approveExternal\", \"approveInternal\", \"maxPerDay\", \"copyRequester\", "
            + "\"allowReplies\", \"replyWindow\"}, \"internalDomains\": [...]}. A send-out agent may mail only an address on "
            + "outboundRecipients; a send outside internalDomains is approved by a person every time. Needs view access.")
    EmailSendOut.View readEmailSendOut(@PathParam("id") String id);

    @PUT
    @Path("/{id}/email-send-out")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "Change the send-out settings and internal domains of an email integration without rewriting it; the "
            + "sender roles are kept. A JSON merge patch: a field left out (or null) keeps its stored value, an empty list clears it. The body is {\"expectedVersion\", \"sendOut\": {...}, \"internalDomains\": [...], \"reason\"}. "
            + "outboundRecipients (user@domain, *@domain, *@*.domain, at most 500) is required when enabled; approveExternal is fixed "
            + "at 'every'; approveInternal is every, new or never; send-out needs conversation mode and a target with sendOutTarget. "
            + "A change is a new version of the integration, audited with its reason. 409 with the current settings when "
            + "expectedVersion is not the current version; 400 for an invalid setting. Needs edit access.")
    Response updateEmailSendOut(@PathParam("id") String id, EmailSendOut.UpdateRequest request);

    @GET
    @Path("/{id}/watch/status")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "State of a source watch: each source's last poll, failures, back-off, possible gaps and TDM reservation, "
            + "today's deliveries and spend, pending items and the next poll. Needs view access.")
    WatchViews.Status readWatchStatus(@PathParam("id") String id);

    @GET
    @Path("/{id}/watch/items")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "Items a source watch has seen, newest first, with their state and the conversation or group discussion "
            + "they started. Filters: sourceId, state (BASELINE|FILTERED|PENDING|CLAIMED|DELIVERED|FAILED); limit (default 50, at "
            + "most 200); pass nextCursor as 'after' for the next page. Titles are text from the feed. Needs view access.")
    WatchViews.ItemPage readWatchItems(@PathParam("id") String id, @QueryParam("sourceId") String sourceId,
                                       @QueryParam("state") String state, @QueryParam("limit") Integer limit,
                                       @QueryParam("after") String after);

    @POST
    @Path("/{id}/watch/poll")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "Poll a source watch now, through its schedule, at most once a minute. 409 when a poll is already "
            + "running, 429 within a minute of the last one. Sources that are backing off stay skipped. Needs edit access.")
    Response pollWatch(@PathParam("id") String id);

    @POST
    @Path("/{id}/watch/items/{itemKey: .+}/redeliver")
    @Operation(description = "Make one item of a source watch pending again, also a delivered, filtered or baseline one; the next poll "
            + "delivers it. itemKey is URL-encoded; sourceId is required. 404 for an unknown item, 409 while it is being delivered. "
            + "Needs edit access.")
    Response redeliverWatchItem(@PathParam("id") String id, @PathParam("itemKey") String itemKey, @QueryParam("sourceId") String sourceId);
}
