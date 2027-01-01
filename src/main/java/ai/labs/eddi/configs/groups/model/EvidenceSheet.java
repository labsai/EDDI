/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.model;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * A durable list of claims, each tied to its sources, that a team keeps across
 * discussions. Unlike a {@link SharedArtifact} it is owned by a <em>group</em>,
 * not by one discussion: deleting a discussion leaves it alone, and only the
 * permanent deletion of the owning group (or the erasure of the user whose
 * discussion created it) removes it.
 * <p>
 * Two counters, on purpose. {@link #version} is the <em>content</em> version:
 * it moves when a claim is added or changed, and is what an editor presents to
 * say "this is what I read". {@link #revision} moves on every stored write,
 * including usage records, and is the store's compare-and-set token - so a
 * reader recording that it used a claim never makes the owner's edit stale.
 * <p>
 * Everything a model wrote (title, claim text, note, sources) is untrusted
 * data. It is shown and quoted, never used as a template source.
 */
public class EvidenceSheet {

    /** Most claims one sheet holds. */
    public static final int MAX_CLAIMS = 200;
    /**
     * Most sheets one team keeps. Checked before a create, so concurrent
     * discussions of one team can exceed it by a few.
     */
    public static final int MAX_SHEETS_PER_GROUP = 100;
    /** Most usage records one sheet holds. */
    public static final int MAX_USAGES = 200;
    /** Most sources one claim names. */
    public static final int MAX_SOURCES = 10;
    /** Most correction notices kept on one usage record; oldest dropped. */
    public static final int MAX_NOTICES = 20;

    public static final int MAX_TITLE_LENGTH = 200;
    public static final int MAX_CLAIM_LENGTH = 1000;
    public static final int MAX_NOTE_LENGTH = 1000;
    public static final int MAX_EXCERPT_LENGTH = 500;
    public static final int MAX_PUBLISHER_LENGTH = 200;
    public static final int MAX_URL_LENGTH = 2000;
    public static final int MAX_REFERENCE_LENGTH = 500;

    public enum SheetStatus {
        /** Accepts changes. */
        OPEN,
        /** Refuses agent writes. */
        CLOSED
    }

    public enum ClaimStatus {
        UNVERIFIED, CONFIRMED, DISPUTED, RETRACTED
    }

    public enum SourceKind {
        PRIMARY, SECONDARY, SIGNAL
    }

    /**
     * Where a claim comes from. At least one of {@code url} and {@code reference}
     * is set.
     *
     * @param url
     *            an http or https address
     * @param reference
     *            names a retrieved document when there is no address
     * @param publisher
     *            who published it
     * @param kind
     *            primary, secondary or a mere signal
     * @param publishedAt
     *            ISO date or instant the model read off the source, or {@code null}
     * @param retrievedAt
     *            when the engine saw the source fetched; {@code null} when unknown.
     *            Never set from model input
     * @param excerpt
     *            the passage the claim rests on
     * @param fetched
     *            whether the engine saw this turn's tools fetch the URL;
     *            {@code null} means unknown, which is what the engine records today
     *            (a tool cannot see the turn's other calls). Never set from model
     *            input
     */
    public record Source(String url, String reference, String publisher, SourceKind kind, String publishedAt, Instant retrievedAt,
            String excerpt, Boolean fetched) {
    }

    /**
     * @param id
     *            assigned by the engine ({@code c1}, {@code c2}, …)
     * @param changedInVersion
     *            the content version of the sheet that last gave the claim this
     *            text and status; a use declared against an older version is
     *            refused
     */
    public record Claim(String id, String text, ClaimStatus status, List<Source> sources, String note, Instant addedAt,
            Instant updatedAt, long changedInVersion) {

        public Claim {
            sources = sources == null ? List.of() : List.copyOf(sources);
        }
    }

    /**
     * The outcome of telling a team that a claim it used was corrected.
     *
     * @param claimId
     *            the claim
     * @param sheetVersion
     *            the content version that made the correction
     * @param outcome
     *            the {@code HandoffResult.Outcome} name; anything but
     *            {@code FILED}, {@code QUEUED_FOR_REVIEW} or {@code DUPLICATE}
     *            means the team was not told
     */
    public record CorrectionNotice(String claimId, long sheetVersion, String outcome, Instant at) {
    }

    /**
     * A team's declaration that a piece of its work relies on some claims.
     *
     * @param groupId
     *            the using team, derived by the engine
     * @param reference
     *            the piece of work, in the team's own words
     */
    public record Usage(String groupId, String reference, List<String> claimIds, Instant at, List<CorrectionNotice> notices) {

        public Usage {
            claimIds = claimIds == null ? List.of() : List.copyOf(claimIds);
            notices = notices == null ? List.of() : List.copyOf(notices);
        }
    }

    private String id;
    private String ownerGroupId;
    private String title;
    private SheetStatus status = SheetStatus.OPEN;
    private long version = 1;
    private long revision = 1;
    private int nextClaimNumber = 1;
    /**
     * The {@code userId} of the discussion that created the sheet, for GDPR
     * erasure, exactly like {@code SharedArtifact.ownerUserId}.
     */
    private String createdBy;
    private Instant createdAt;
    private Instant updatedAt;
    private List<Claim> claims = new ArrayList<>();
    private List<Usage> usages = new ArrayList<>();

    /** The claim with {@code claimId}, or {@code null}. */
    public Claim claim(String claimId) {
        for (Claim claim : claims) {
            if (claim.id().equals(claimId)) {
                return claim;
            }
        }
        return null;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getOwnerGroupId() {
        return ownerGroupId;
    }

    public void setOwnerGroupId(String ownerGroupId) {
        this.ownerGroupId = ownerGroupId;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public SheetStatus getStatus() {
        return status;
    }

    public void setStatus(SheetStatus status) {
        this.status = status;
    }

    public long getVersion() {
        return version;
    }

    public void setVersion(long version) {
        this.version = version;
    }

    public long getRevision() {
        return revision;
    }

    public void setRevision(long revision) {
        this.revision = revision;
    }

    public int getNextClaimNumber() {
        return nextClaimNumber;
    }

    public void setNextClaimNumber(int nextClaimNumber) {
        this.nextClaimNumber = nextClaimNumber;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(String createdBy) {
        this.createdBy = createdBy;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }

    public List<Claim> getClaims() {
        return claims;
    }

    public void setClaims(List<Claim> claims) {
        this.claims = claims != null ? new ArrayList<>(claims) : new ArrayList<>();
    }

    public List<Usage> getUsages() {
        return usages;
    }

    public void setUsages(List<Usage> usages) {
        this.usages = usages != null ? new ArrayList<>(usages) : new ArrayList<>();
    }
}
