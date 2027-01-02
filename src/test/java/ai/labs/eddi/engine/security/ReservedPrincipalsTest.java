/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L3: {@link ReservedPrincipals} is the one list of principal namespaces EDDI
 * makes up for itself, and it must not fall behind the code.
 * <p>
 * Deliberately simple: it finds every {@code "<word>:"} literal in
 * {@code src/main/java} that is either concatenated with something
 * ({@code "a2a:" + principal}) or assigned to a {@code *PREFIX*} constant, and
 * demands that each is either reserved or listed below as not a principal. A
 * new synthetic principal namespace fails here until somebody decides which.
 */
class ReservedPrincipalsTest {

    private static final Path MAIN = Path.of("src", "main", "java");

    private static final Pattern CONCATENATED = Pattern.compile("\"([a-z][a-z0-9-]*:)\"\\s*\\+");
    private static final Pattern PREFIX_CONSTANT = Pattern.compile("PREFIX\\w*\\s*=\\s*\"([a-z][a-z0-9-]*:)\"");

    /**
     * Prefixes the scan finds that are not principals, with where they come from.
     * Adding one here is a claim that no {@code userId}/owner/{@code decidedBy} is
     * ever built from it.
     */
    private static final Map<String, String> NOT_PRINCIPALS = Map.ofEntries(
            Map.entry("self-test-slot:",
                    "email self-test rate-limit slot idempotency key (EmailSelfTest.SLOT_PREFIX), a ledger key, not a principal"),
            Map.entry("changed:",
                    "log de-duplication key of the vault's grant check (VaultGrantGuard), followed by tenant/key; never a principal"),
            Map.entry("unchecked:",
                    "log de-duplication key of the vault's grant check (VaultGrantGuard), followed by a reason; never a principal"),
            Map.entry("g1:", "version marker of a vault grant tag (VaultGrantBinding.PREFIX), followed by an HMAC; never a principal"),
            Map.entry("self-test:", "email self-test token hash used as a ledger sourceRef (EmailSelfTest), not a principal"),
            Map.entry("user:", "grant subject / attachment lock key (Subjects.USER_PREFIX encodes the principal)"),
            Map.entry("team:", "grant subject (Subjects.TEAM_PREFIX)"),
            Map.entry("role:",
                    "a reviewers entry naming a role (EmailChannelSettings.REVIEWER_ROLE_PREFIX), matched against the caller's roles, never a principal"),
            Map.entry("owner:", "descriptor access token (Subjects.OWNER_TOKEN_PREFIX)"),
            Map.entry("space:", "descriptor access token (Subjects.SPACE_TOKEN_PREFIX)"),
            Map.entry("conversation:", "attachment lock key"),
            Map.entry("session:",
                    "Agent Health session row id in the erasure guard (HealthErasureWriter.SESSION_PREFIX), names a row, not a principal"),
            Map.entry("confirmed:",
                    "suppression reason of an address an administrator stopped (EmailReplySender.confirmBounce), never a principal"),
            Map.entry("outbox:", "spend outbox row id in the erasure guard (SpendErasureWriter.OUTBOX_PREFIX), names a charge, not a principal"),
            Map.entry("day:", "daily spend row id in the erasure guard (SpendErasureWriter.DAY_PREFIX), names a charge, not a principal"),
            Map.entry("health:",
                    "Agent Health alert dedupe subject (AlertEngine.fireHealth), a ledger key naming the condition, not a principal"),
            Map.entry("discussion:", "Slack thread-to-discussion cache key (SlackEventHandler), names a thread, not a principal"),
            Map.entry("refused:", "email ledger outcome key (IEmailMessageLedger.outcomeKey), counted in the owner digest"),
            Map.entry("role-:", "audit change label of a sender role (EmailSenderRoles), names a role entry, never a principal"),
            Map.entry("policy-:", "audit change label of a role policy (EmailSenderRoles), names a policy entry, never a principal"),
            Map.entry("deferred:", "email ledger outcome key (IEmailMessageLedger.outcomeKey), counted in the owner digest"),
            Map.entry("graph:",
                    "source reference of a Microsoft Graph message in the email ledger (GraphMailTransport.sourceRefOf), never a principal"),
            Map.entry("attachment:", "provenance source label of a forwarded attachment's fenced text "
                    + "(AttachmentForwarder -> ToolResultProvenance.markRetrieved), never a principal"),
            Map.entry("derived:", "ConversationListing de-duplication key of a recorded derived selector, never a principal"),
            Map.entry("manifest:",
                    "derived-blob unit id of a cached manifest (DocumentStructureService.MANIFEST_UNIT_PREFIX + split hash), never a principal"),
            Map.entry("library:", "personal library bucket lock id (LibraryStoreSupport.bucketLock, library:<ownerKey>), never a principal"),
            Map.entry("image:",
                    "derived-blob unit id of a stored document image (DocumentStructureService.IMAGE_UNIT_PREFIX + image id + edge), never a principal"),
            Map.entry("audio:",
                    "derived-blob unit id of a stored embedded audio clip (DocumentStructureService.AUDIO_UNIT_PREFIX + clip id), never a principal"),
            Map.entry("description:", "derived-blob unit id of a cached figure description or audio transcript "
                    + "(DocumentModalityBridge.DESCRIPTION_PREFIX + medium + id + model hash), never a principal"),
            Map.entry("table:",
                    "derived-blob unit id of a stored document table (DocumentStructureService.TABLE_UNIT_PREFIX + table id), never a principal"),
            Map.entry("key:", "embedding-provider cooldown key component, a hash of the credential (ProviderThrottleKey), never a principal"),
            Map.entry("project:", "embedding-provider cooldown key component naming a cloud project (ProviderThrottleKey), never a principal"),
            Map.entry("doc-index:",
                    "vector ingestion id of one claim of a document index job (DocumentIndexJobs.ingestionId: job id + claim count), never a principal"),
            Map.entry("sumreq:",
                    "derived-blob unit id of a stored summary request (SummaryRequest: prefix + request hash), never a principal"),
            Map.entry("rag-ingestion-cont:", "schedule-name prefix of a RAG ingestion continuation (RagIngestionSchedules), never a principal"),
            Map.entry("dead-letter-replay:", "Idempotency-Key prefix (ClusterAdminService), not a principal"),
            Map.entry("fire:", "toolQuotas run id of a scheduled fire (hashed into a counter name, never a principal)"),
            Map.entry("schedule:", "Idempotency-Key of a scheduled turn (ScheduleFireExecutor), not a principal"),
            Map.entry("legacy:", "ChannelTargetRouter warn-once key for a legacy Slack connector's credentials"),
            Map.entry("integration:",
                    "ChannelTargetRouter signer key of a channel integration (UserConversation.channelSigner), names an app, not a principal"),
            Map.entry("channel:", "DiscordRestTransport rate-limit bucket key of a channel route (DiscordApiClient), never a principal"),
            Map.entry("commands:", "DiscordRestTransport rate-limit bucket key of a command upsert (DiscordApiClient), never a principal"),
            Map.entry("proof:", "circuit-breaker key of a Discord application proof call (DiscordApplicationProof), never a principal"),
            Map.entry("claim:",
                    "value of a Discord thread's group link while a discussion starts (DiscordGroupThreads.CLAIM_PREFIX), never a principal"),
            Map.entry("eh:", "custom_id prefix of a Discord approval-card component (DiscordHitlCards.PREFIX), never a principal"),
            Map.entry("msg:", "SlackEventHandler de-duplication key of one Slack message (msg:<workspace>:<channel>:<ts>)"),
            Map.entry("eddi-audit-entry:", "audit agent-signature domain-separation prefix (AuditAgentSigner.SIGNED_PREFIX), not a principal"),
            Map.entry("workflow:", "ResourceInUseGuard de-duplication key for a workflow id, never a principal"),
            Map.entry("mailto:", "URI scheme of the send-out preview an approver sees (SendMailTool), not a principal"),
            Map.entry("sendout:", "source and idempotency prefix of an email send-out ledger row, not a principal"),
            Map.entry("vars:", "label of another workspace's global variable in an approval (NamedValue.label), never a principal"),
            Map.entry("agent:", "tool-cache scope tag"),
            Map.entry("context:", "cache/template key"),
            Map.entry("file:", "URL scheme"),
            Map.entry("rag:",
                    "SpendEvent detail of an ingestion run's spend, rag:<knowledge base id>:<source id> (IngestionPipeline), a label and never a principal"),
            Map.entry("md5:", "Google Drive stored-file version token (GoogleDriveSourceConnector), a validator and never a principal"),
            Map.entry("rev:", "Google Drive stored-file revision token (GoogleDriveSourceConnector), a validator and never a principal"),
            Map.entry("v:", "Google Drive native-file version token (GoogleDriveSourceConnector), a validator and never a principal"),
            Map.entry("drive-filters:", "Google Drive listing-filter fingerprint (GoogleDriveSourceConnector), a digest and never a principal"),
            Map.entry("page:", "media segment locator id of one PDF page (MediaSegment.Locator.Page), never a principal"),
            Map.entry("drive:",
                    "Microsoft Graph concurrency key of a drive (Microsoft365FilesSourceConnector via GraphCall.service), names a drive, never a principal"),
            Map.entry("etag:", "Microsoft 365 stored-file eTag version token (Microsoft365FilesSourceConnector), a validator and never a principal"),
            Map.entry("qxh:",
                    "Microsoft 365 stored-file quickXorHash version token (Microsoft365FilesSourceConnector), a validator and never a principal"),
            Map.entry("url:", "cache key"),
            Map.entry("src:", "cache key"),
            Map.entry("ref:", "cache key"),
            Map.entry("name:", "cache key"),
            Map.entry("httpcall:", "cache key"),
            Map.entry("http:",
                    "tool-approval address of an httpcall tool (http:<toolName>, as ToolApprovalGate.addressesOf builds it; ApiAgentSyncService matches exemptions against it)"),
            Map.entry("openai:", "token-estimator cache key"),
            Map.entry("mandatory:",
                    "gateReason prefix of a call a mandatory-approval rule gated (MandatoryApprovals.GATE_REASON_PREFIX), never a principal"),
            Map.entry("doclib:",
                    "kbId chunk tag of a document index (KnowledgeBaseStorage.DOCLIB_KB_ID_PREFIX + RAG configuration id), never a principal"),
            Map.entry("doc:",
                    "user-memory key of a library document card (UserMemoryWriteRules.DOCUMENT_CARD_KEY_PREFIX) on a hash of the document, a derived key and never a principal"),
            Map.entry("s:", "hash input tag"),
            Map.entry("location:", "hash input of a knowledge-base destination key (IngestionPipeline.destinationOf), never a principal"),
            Map.entry("c:", "hash input tag"),
            Map.entry("h:", "hash input tag"),
            Map.entry("h1:", "hash input tag"),
            Map.entry("k1:", "erasure subject key-version prefix (ErasureGuard.SUBJECT_KEY_PREFIX) on an HMAC digest, never a principal"),
            Map.entry("v1:", "HITL plan-hash version prefix (HitlPlanHash.VERSION_PREFIX), a digest, never a principal"),
            Map.entry("k:", "hash input tag"),
            Map.entry("u:", "hash input tag"),
            Map.entry("b:", "webhook signature digest tag"),
            Map.entry("t:", "webhook signature digest tag"),
            Map.entry("event:", "webhook event dedup fallback key"),
            Map.entry("budget:", "source watch once-a-day notice key (WatchDelivery), not a principal"),
            Map.entry("deliveries:", "source watch once-a-day notice key (WatchDelivery), not a principal"),
            Map.entry("watch-poll:", "schedule name of a source watch poll (WatchPollSchedules), not a principal"),
            Map.entry("hash:", "feed item key derived from a content hash (FeedReader), not a principal"),
            Map.entry("evidence:", "handoff dedupe key of an evidence correction task (EvidenceService), not a principal"),
            Map.entry("label:", "email processedAction value label:<name> (EmailProcessedAction), not a principal"),
            Map.entry("move:", "email processedAction value move:<folder> (EmailProcessedAction), not a principal"),
            Map.entry("tool:", "tool quota counter name (ToolQuotaRules)"),
            Map.entry("sample:", "sampled-audit daily cap counter name (SampledAuditRecorder)"),
            Map.entry("suspended:", "gate refusal reason string (SuspendedGate.REASON_PREFIX)"),
            Map.entry("pool:", "tool quota counter name (ToolQuotaRules)"),
            Map.entry("status:", "ingestion status cache key (RagIngestionService)"),
            Map.entry("warning:", "ingestion warning cache key (RagIngestionService)"),
            Map.entry("extraction-policy:",
                    "ingestion state-store key of a source's recorded visibleTextOnly policy (IngestionPipeline), not a principal"),
            Map.entry("rule:", "derived HITL approval category of a rule pause (ApprovalCategories)"),
            Map.entry("hitl:", "transcript speaker id of a reviewer's SYNTHESIS edit (GroupReviewEditor)"),
            Map.entry("v2:", "ciphertext/HMAC format version"),
            Map.entry("v3:", "ciphertext/HMAC format version"),
            Map.entry("v4:", "ciphertext/HMAC format version"),
            Map.entry("v5:", "ciphertext/HMAC format version"),
            Map.entry("data:", "data URL scheme"),
            Map.entry("str:", "Qute string namespace named in template-limit errors (BoundedFormat)"),
            // One entry for two uses: Map.ofEntries rejects a duplicate key, and two
            // features each adding their own "sha256:" broke class init.
            Map.entry("sha256:", "content hash prefix: brand image hash and ETag (BrandAssetValidator.hash); "
                    + "synthetic Message-ID / hash prefix (MimeMessageParser, email ledger)"),
            Map.entry("dkim-signature:", "email ledger key of a DKIM signature's replay marker (EmailInboundProcessor.signatureKey), "
                    + "a digest, never a principal"),
            Map.entry("retro:", "RETRO memory entry key"),
            Map.entry("rag-ingestion:", "schedule name"),
            Map.entry("audit-key-id:", "audit key id record"),
            Map.entry("agent-signing-key:", "vault key name"),
            Map.entry("eddi-attachments-quota:", "advisory lock key"),
            Map.entry("eddi-attachments-source:", "per-root advisory lock key of a derived-blob write (PostgresAttachmentStore)"),
            Map.entry("source:", "per-root lease lock key of a derived-blob write (GridFsAttachmentStore)"),
            Map.entry("system-value:", "template value tag"),
            Map.entry("pii:", "guardrail audit reason code (PiiRedactionGuardrail: pii:<kinds>)"),
            Map.entry("unknown:", "in-memory dedupe key for the unknown-guardrail-type WARN (GuardrailService)"),
            Map.entry("notify:", "email ledger idempotency key (HitlEmailNotifier)"),
            Map.entry("notice:", "email ledger idempotency key (EmailOwnerNotifier)"),
            Map.entry("reply:", "email ledger idempotency key of a conversation-mode reply (EmailReplySender)"),
            Map.entry("bounce:", "email suppression reason, e.g. bounce:5.1.1 (EmailReplySender)"),
            Map.entry("in:", "email ledger idempotency key of an inbound mail"),
            Map.entry("imap:", "email ledger sourceRef (IMAP folder:uidvalidity:uid)"),
            Map.entry("signature-of:", "email ledger sourceRef of a DKIM replay marker, naming the mail's own row (EmailInboundProcessor)"),
            Map.entry("email-poll:", "schedule name (EmailPollSchedules)"),
            Map.entry("loop:", "inbound mail refusal reason"),
            Map.entry("unauthenticated:", "inbound mail refusal reason"),
            Map.entry("failed:", "inbound mail refusal reason"),
            Map.entry("recovered:", "inbound ledger note of the stranded-turn sweep"),
            Map.entry("delete:", "per-request de-duplication key of a resource delete (ConfigChangeRecorder), never a principal"),
            Map.entry("p:", "in-memory route step into a named property (ArtifactSchemaComplexity's recursion check)"),
            Map.entry("m365-scope:",
                    "hash of the folders a Microsoft 365 source reads (Microsoft365FolderScope.signature), a change marker, never a principal"),
            Map.entry("exclude-id:", "hash input naming an excluded folder by id (Microsoft365FolderScope), never a principal"),
            Map.entry("id:", "comparison key of a source's folder given by id (IngestionSource), never a principal"),
            Map.entry("path:", "comparison key of a source's folder given by path (IngestionSource), never a principal"),
            Map.entry("account:",
                    "ingestion state-store key of the account a source reads as (IngestionPipeline), names a source, never a principal"),
            Map.entry("drive-scope:", "hash of what a Google Drive source reads (DriveScope.signature), a change marker, never a principal"));

    @Test
    @DisplayName("every principal-shaped prefix in src/main is either reserved or known not to be a principal")
    void everyPrefixClassified() throws IOException {
        Map<String, Set<String>> found = new TreeMap<>();
        try (Stream<Path> files = Files.walk(MAIN)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String source = Files.readString(file);
                for (Pattern pattern : new Pattern[]{CONCATENATED, PREFIX_CONSTANT}) {
                    Matcher matcher = pattern.matcher(source);
                    while (matcher.find()) {
                        found.computeIfAbsent(matcher.group(1), k -> new TreeSet<>()).add(MAIN.relativize(file).toString());
                    }
                }
            }
        }
        assertTrue(found.containsKey("slack:") && found.containsKey("a2a:"), "the scan found nothing it should have: " + found.keySet());

        Map<String, Set<String>> unclassified = new TreeMap<>();
        found.forEach((prefix, where) -> {
            if (!ReservedPrincipals.PREFIXES.contains(prefix) && !NOT_PRINCIPALS.containsKey(prefix)) {
                unclassified.put(prefix, where);
            }
        });
        assertTrue(unclassified.isEmpty(), "Principal-shaped prefixes that are neither in ReservedPrincipals.PREFIXES (a synthetic principal "
                + "no signed-in user may carry) nor in this test's NOT_PRINCIPALS: " + unclassified);
    }

    @Test
    @DisplayName("nothing is both reserved and declared not a principal")
    void listsDisjoint() {
        for (String prefix : ReservedPrincipals.PREFIXES) {
            assertTrue(!NOT_PRINCIPALS.containsKey(prefix), prefix + " is in both lists");
        }
    }

    @Test
    @DisplayName("matching is a case-insensitive prefix match, and ordinary names pass")
    void matching() {
        assertTrue(ReservedPrincipals.isReserved("SLACK:T1:U2"));
        assertTrue(ReservedPrincipals.isReserved("anonymous"));
        assertTrue(ReservedPrincipals.isReserved("gdpr-erased"), "the remote log-erasure marker");
        assertTrue(!ReservedPrincipals.isReserved("gdpr-erased-fan"));
        assertTrue(ReservedPrincipals.isReserved("Unverified:alice"));
        // A dedicated mailbox's grant principal: no signed-in user may carry it, or
        // they could list, overwrite or resolve that mailbox's grant as their own.
        assertTrue(ReservedPrincipals.isReserved("mailbox:support@company.example"));
        assertTrue(ReservedPrincipals.isReserved("MAILBOX:support@company.example"));
        assertTrue(!ReservedPrincipals.isReserved("alice"));
        assertTrue(!ReservedPrincipals.isReserved("anonymous.user"));
        assertTrue(!ReservedPrincipals.isReserved(null));
    }
}
