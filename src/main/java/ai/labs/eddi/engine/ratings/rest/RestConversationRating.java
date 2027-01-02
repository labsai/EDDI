/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.ratings.rest;

import ai.labs.eddi.engine.alerts.AlertErasureRedactor;
import ai.labs.eddi.engine.api.IRestAgentProfile.RatingProfile;
import ai.labs.eddi.engine.api.IRestConversationRating;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.descriptor.ConversationDescriptorMemo;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.ratings.ConversationRatingMetrics;
import ai.labs.eddi.engine.ratings.ConversationRatingPolicy;
import ai.labs.eddi.engine.ratings.ConversationRatingWithdrawn;
import ai.labs.eddi.engine.ratings.ConversationRatingWriter;
import ai.labs.eddi.engine.ratings.IConversationRatingStore;
import ai.labs.eddi.engine.ratings.model.ConversationRating;
import ai.labs.eddi.engine.security.ConversationAccessGuard;
import ai.labs.eddi.engine.security.OwnershipValidator;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * @see IRestConversationRating
 */
@ApplicationScoped
@OrgBound
public class RestConversationRating implements IRestConversationRating {

    private static final Logger LOGGER = Logger.getLogger(RestConversationRating.class);

    private final ConversationAccessGuard conversationAccessGuard;
    private final OwnershipValidator ownershipValidator;
    private final SecurityIdentity identity;
    private final IConversationRatingStore ratingStore;
    private final ConversationRatingMetrics metrics;
    private final ConversationRatingWriter writer;

    /**
     * Tells Agent Health a rating was withdrawn, so a session judged with it is
     * judged again. Field-injected so the constructor stays as it is; {@code null}
     * in unit tests that build the resource by hand.
     */
    @Inject
    Event<ConversationRatingWithdrawn> ratingWithdrawn;

    /**
     * Blanks the comment excerpts alerts copied from a rating before the rating is
     * withdrawn. Alert events carry no user id: erasure finds them only through the
     * ratings that still exist, so a withdrawn rating's excerpt could never be
     * erased. Field-injected so the constructor stays as it is; {@code null} in
     * unit tests that build the resource by hand.
     */
    @Inject
    AlertErasureRedactor alertRedactor;

    @Inject
    public RestConversationRating(ConversationAccessGuard conversationAccessGuard, OwnershipValidator ownershipValidator,
            SecurityIdentity identity, IConversationRatingStore ratingStore, ConversationRatingMetrics metrics,
            ConversationRatingWriter writer) {
        this.conversationAccessGuard = conversationAccessGuard;
        this.ownershipValidator = ownershipValidator;
        this.identity = identity;
        this.ratingStore = ratingStore;
        this.metrics = metrics;
        this.writer = writer;
    }

    /**
     * Test seam: the writer built from its parts, with a fixed clock for the rating
     * window.
     */
    RestConversationRating(ConversationAccessGuard conversationAccessGuard, OwnershipValidator ownershipValidator,
            SecurityIdentity identity, IConversationDescriptorStore descriptorStore, Instance<ConversationDescriptorMemo> descriptorMemo,
            IConversationMemoryStore memoryStore, ConversationRatingPolicy ratingPolicy, IConversationRatingStore ratingStore,
            GdprComplianceService gdprComplianceService, ConversationRatingMetrics metrics, Clock clock) {
        this(conversationAccessGuard, ownershipValidator, identity, ratingStore, metrics, new ConversationRatingWriter(descriptorStore,
                descriptorMemo, memoryStore, ratingPolicy, ratingStore, gdprComplianceService, metrics, clock));
    }

    @Override
    public ConversationRating rateConversation(String conversationId, RatingRequest rating) {
        return rate(conversationId, ConversationRating.CONVERSATION_STEP_INDEX, rating);
    }

    @Override
    public ConversationRating rateStep(String conversationId, int stepIndex, RatingRequest rating) {
        if (stepIndex < 0) {
            // Checked again after ownership; refusing early never leaks anything, since
            // a negative index is invalid for every conversation.
            throw RatingErrors.badRequest(RatingErrors.INVALID_STEP, "stepIndex must be 0 or greater");
        }
        return rate(conversationId, stepIndex, rating);
    }

    @Override
    public ConversationRatings readRatings(String conversationId) {
        // The owner, or an administrator — who may read the transcript itself anyway.
        conversationAccessGuard.requireConversationOwner(conversationId);
        ConversationRating conversation = null;
        List<ConversationRating> steps = new ArrayList<>();
        for (ConversationRating stored : ratingStore.readByConversation(conversationId)) {
            // The maintainers' triage (status, reviewer, internal note) is not the
            // rater's to see.
            if (stored.isConversationRating()) {
                conversation = stored.withoutReview();
            } else {
                steps.add(stored.withoutReview());
            }
        }
        return new ConversationRatings(conversation, steps, controlsOf(conversationId));
    }

    /**
     * The rating controls of the version this conversation runs on — resolved the
     * same way {@link #rate} resolves it, so a client never shows a control whose
     * write would be refused. Null when that version takes no ratings, or when the
     * conversation can no longer be resolved (a read must not fail for it).
     */
    private RatingProfile controlsOf(String conversationId) {
        return writer.ratingConfigOf(conversationId).map(RatingProfile::of).orElse(null);
    }

    @Override
    public Response withdrawConversationRating(String conversationId) {
        return withdraw(conversationId, ConversationRating.CONVERSATION_STEP_INDEX);
    }

    @Override
    public Response withdrawStepRating(String conversationId, int stepIndex) {
        if (stepIndex < 0) {
            throw RatingErrors.badRequest(RatingErrors.INVALID_STEP, "stepIndex must be 0 or greater");
        }
        return withdraw(conversationId, stepIndex);
    }

    private Response withdraw(String conversationId, int stepIndex) {
        // Withdrawing is the owner's (or an administrator's, moderating) call; it is
        // never blocked by the rating window, a disabled config or a restriction —
        // removing personal data is always allowed.
        conversationAccessGuard.requireConversationOwner(conversationId);
        if (alertRedactor != null) {
            List<String> withdrawn = ratingStore.readByConversation(conversationId).stream().filter(r -> r.stepIndex() == stepIndex)
                    .map(ConversationRating::id).filter(Objects::nonNull).toList();
            if (!withdrawn.isEmpty()) {
                // First, while the rating still names them; waits out a delivery that
                // holds a send claim on one of these alerts.
                alertRedactor.redactRatingComments(withdrawn);
            }
        }
        if (ratingStore.delete(conversationId, stepIndex)) {
            metrics.recordWithdrawal(stepIndex == ConversationRating.CONVERSATION_STEP_INDEX);
            Event<ConversationRatingWithdrawn> event = ratingWithdrawn;
            if (event != null) {
                try {
                    event.fire(new ConversationRatingWithdrawn(conversationId, stepIndex));
                } catch (RuntimeException e) {
                    LOGGER.debugf("Withdrawal hook for a rating of %s failed: %s", sanitize(conversationId), e.getMessage());
                }
            }
        }
        return Response.noContent().build();
    }

    private ConversationRating rate(String conversationId, int stepIndex, RatingRequest request) {
        // Who: the conversation's owner, and nobody on their behalf.
        String owner = conversationAccessGuard.requireConversationOwner(conversationId);
        if (owner == null || owner.isBlank()) {
            // An administrator addressing a conversation with no descriptor or no
            // owner: there is nobody whose rating this could be.
            throw RatingErrors.notFound(RatingErrors.CONVERSATION_NOT_FOUND, "Conversation not found");
        }
        if (!ownershipValidator.isOwner(identity, owner)) {
            // requireConversationOwner admits administrators too. A rating is the
            // owner's own voice; an administrator writing one would forge it.
            throw RatingErrors.forbidden(RatingErrors.NOT_CONVERSATION_OWNER, "Only the person who had the conversation may rate it");
        }
        return writer.rate(owner, conversationId, stepIndex, request).withoutReview();
    }

    /** @see ConversationRatingWriter#sanitizeComment */
    static String sanitizeComment(String comment) {
        return ConversationRatingWriter.sanitizeComment(comment);
    }

    /** @see ConversationRatingWriter#channelOf */
    static String channelOf(String requested) {
        return ConversationRatingWriter.channelOf(requested);
    }
}
