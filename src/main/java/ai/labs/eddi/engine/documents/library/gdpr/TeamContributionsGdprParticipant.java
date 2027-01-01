/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.gdpr;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit.DeletionReason;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryRecord;
import ai.labs.eddi.engine.documents.library.team.TeamLibrarySettingsService;
import ai.labs.eddi.engine.documents.library.team.TeamLifecycleSettings;
import ai.labs.eddi.engine.documents.library.team.TeamLifecycleSettings.ContributorErasure;
import ai.labs.eddi.engine.documents.library.team.TeamSpace;
import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import ai.labs.eddi.engine.gdpr.IGdprParticipant;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.ConfigProvider;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * GDPR erasure of the documents a person added to teams' libraries (WP-5b.3),
 * by {@value TeamLifecycleSettings#ON_CONTRIBUTOR_ERASURE}:
 * <ul>
 * <li>{@code keep}: the documents belong to the team and stay, with their views
 * and chunks. The person is replaced by their erasure pseudonym as the
 * contributor. Counted as {@value #RETAINED}, and every document is listed in
 * {@link #reviewItems}: its content, title or file name can still be about the
 * person, which no code can tell;</li>
 * <li>{@code delete}: every document they added is deleted, soft-removed ones
 * included, also those an earlier erasure under {@code keep} left behind.
 * Counted as {@value #DELETED}. Bytes and jobs that could not be removed with a
 * document keep the step failing ({@link TeamDocumentCleanup});</li>
 * </ul>
 * In both, the person also goes from documents <b>others</b> added: as the
 * approver, as the one it was added for, and as the uploader the file records.
 * <p>
 * <b>Undecided.</b> With the team library on, startup requires the decision. If
 * it was switched off and the decision removed while documents of the person
 * remain, the step fails and names the property: it must be decided, not
 * guessed. A person who added nothing needs no decision.
 * <p>
 * <b>Stateless and repeatable.</b> The documents a {@code keep} erasure left
 * are found again by the pseudonym, so a repeated erasure counts and lists the
 * same ones. A pseudonym written under an earlier audit key is not found again;
 * the person's id is gone from those documents all the same.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class TeamContributionsGdprParticipant implements IGdprParticipant {

    private static final Logger LOGGER = Logger.getLogger(TeamContributionsGdprParticipant.class);

    /** The name in erasure results under {@code keep}. */
    public static final String RETAINED = "teamDocumentsRetained";
    /** The name in erasure results under {@code delete}. */
    public static final String DELETED = "teamDocumentsDeleted";
    /** The name while the operator has not decided. */
    public static final String UNDECIDED = "teamDocuments";

    static final int BATCH = 100;

    private final Supplier<IAttachmentStore> store;
    private final TeamLibrarySettingsService teams;
    private final DocumentLibraryAudit audit;
    private final UnaryOperator<String> pseudonyms;
    private final Supplier<Optional<ContributorErasure>> decision;
    private final TeamDocumentCleanup cleanup;

    @Inject
    public TeamContributionsGdprParticipant(Instance<IAttachmentStore> store, TeamLibrarySettingsService teams, DocumentLibraryAudit audit,
            GdprPseudonymizer pseudonymizer, TeamDocumentCleanup cleanup) {
        this(() -> store.isResolvable() ? store.get() : null, teams, audit, pseudonymizer::pseudonymFor,
                () -> TeamLifecycleSettings.onContributorErasure(ConfigProvider.getConfig()), cleanup);
    }

    /** For tests: explicit parts. */
    public TeamContributionsGdprParticipant(Supplier<IAttachmentStore> store, TeamLibrarySettingsService teams, DocumentLibraryAudit audit,
            UnaryOperator<String> pseudonyms, Supplier<Optional<ContributorErasure>> decision, TeamDocumentCleanup cleanup) {
        this.store = store;
        this.teams = teams;
        this.audit = audit;
        this.pseudonyms = pseudonyms;
        this.decision = decision;
        this.cleanup = cleanup;
    }

    @Override
    public String name() {
        return decision.get().map(d -> d == ContributorErasure.KEEP ? RETAINED : DELETED).orElse(UNDECIDED);
    }

    /**
     * @return the documents retained, or deleted
     * @throws IllegalStateException
     *             when a document could not be deleted, its bytes still await
     *             deletion, or nobody decided what to do with the person's
     *             documents; never with an identifier in the text
     */
    @Override
    public long erase(String userId) {
        IAttachmentStore attachments = store.get();
        if (attachments == null || userId == null || userId.isBlank()) {
            return 0;
        }
        String pseudonym = pseudonyms.apply(userId);
        // First, and whatever follows: on documents others added, nothing needs a
        // decision.
        attachments.pseudonymizeTeamReferences(userId, pseudonym, false);
        Optional<ContributorErasure> decided = decision.get();
        if (decided.isEmpty() && attachments.teamDocumentsContributedBy(userId, 0, 1).isEmpty()
                && attachments.teamDocumentsContributedBy(pseudonym, 0, 1).isEmpty()) {
            return 0;
        }
        return switch (decided.orElseThrow(() -> new IllegalStateException(("The person added documents to a team's library, and %s does not "
                + "say what to do with them: set it to 'keep' or 'delete' and retry the erasure")
                .formatted(TeamLifecycleSettings.ON_CONTRIBUTOR_ERASURE)))) {
            case KEEP -> keep(attachments, userId, pseudonym);
            case DELETE -> delete(attachments, userId, pseudonym);
        };
    }

    private long keep(IAttachmentStore attachments, String userId, String pseudonym) {
        // Recorded per document before the replacement; the record names nobody.
        Names names = new Names();
        for (int offset = 0;;) {
            List<LibraryEntry> page = attachments.teamDocumentsContributedBy(userId, offset, BATCH);
            if (page.isEmpty()) {
                break;
            }
            page.forEach(entry -> audit.contributorPseudonymized(names.spaceIdOrNull(entry.ownerKey()), entry.storageRef()));
            offset += page.size();
        }
        attachments.pseudonymizeTeamReferences(userId, pseudonym, true);
        long retained = 0;
        for (List<LibraryEntry> page = attachments.teamDocumentsContributedBy(pseudonym, 0, BATCH); !page.isEmpty(); page = attachments
                .teamDocumentsContributedBy(pseudonym, (int) retained, BATCH)) {
            retained += page.size();
        }
        return retained;
    }

    private long delete(IAttachmentStore attachments, String userId, String pseudonym) {
        Names names = new Names();
        long deleted = 0;
        int failed = 0;
        for (String contributor : List.of(userId, pseudonym)) {
            int failedHere = 0;
            // A deleted document leaves the listing; one that failed stays in front of
            // those not tried yet, and is stepped over.
            for (List<LibraryEntry> page = attachments.teamDocumentsContributedBy(contributor, 0, BATCH); !page.isEmpty(); page = attachments
                    .teamDocumentsContributedBy(contributor, failedHere, BATCH)) {
                for (LibraryEntry entry : page) {
                    try {
                        cleanup.owe(userId, entry);
                        if (attachments.deleteLibraryDocument(entry.ownerKey(), entry.storageRef())) {
                            cleanup.deleted(userId, entry);
                            deleted++;
                            audit.deleted(names.spaceIdOrNull(entry.ownerKey()), entry.storageRef(), DeletionReason.CONTRIBUTOR_ERASED);
                        } else {
                            // Gone, or moved to another team since it was listed: listed again
                            // under its new owner on the retry.
                            failedHere++;
                        }
                    } catch (RuntimeException e) {
                        failedHere++;
                        LOGGER.warnf("[GDPR] Could not delete a team document of an erased contributor: %s", e.getClass().getSimpleName());
                    }
                }
            }
            failed += failedHere;
        }
        if (failed > 0) {
            throw new IllegalStateException(("%d document(s) the person added to teams' libraries were deleted and %d could not be deleted; retry "
                    + "the erasure").formatted(deleted, failed));
        }
        // Also what earlier attempts owe: a retry no longer finds their documents.
        cleanup.settle(userId);
        return deleted;
    }

    @Override
    public List<String> reviewItems(String userId) {
        IAttachmentStore attachments = store.get();
        if (attachments == null || userId == null || userId.isBlank()) {
            return List.of();
        }
        String pseudonym = pseudonyms.apply(userId);
        Names names = new Names();
        List<String> items = new ArrayList<>();
        for (List<LibraryEntry> page = attachments.teamDocumentsContributedBy(pseudonym, 0, BATCH); !page.isEmpty(); page = attachments
                .teamDocumentsContributedBy(pseudonym, items.size(), BATCH)) {
            for (LibraryEntry entry : page) {
                items.add("team:" + names.path(entry.ownerKey()) + "/" + entry.slug() + " (document kept; contributor pseudonymized)");
            }
        }
        return items;
    }

    /** Nothing: what a person gave a team is the team's. */
    @Override
    public Object export(String userId) {
        return null;
    }

    /** The teams behind the owner keys of one call, each looked up once. */
    private final class Names {

        private final Map<String, Optional<String>> spaceIds = new HashMap<>();

        /** The space id, or {@code null} when the library was never noted. */
        String spaceId(String ownerKey) {
            return spaceIds.computeIfAbsent(ownerKey, key -> teams.register().record(key).map(TeamLibraryRecord::spaceId)).orElse(null);
        }

        /** For an audit record, which must not stop an erasure. */
        String spaceIdOrNull(String ownerKey) {
            try {
                return spaceId(ownerKey);
            } catch (RuntimeException e) {
                return null;
            }
        }

        String path(String ownerKey) {
            return Optional.ofNullable(spaceId(ownerKey)).flatMap(TeamSpace::parse).map(TeamSpace::path).orElse("(unknown team)");
        }
    }
}
