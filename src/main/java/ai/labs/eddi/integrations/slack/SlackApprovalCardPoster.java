/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.slack;

import ai.labs.eddi.integrations.channels.RequestDelivery;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Map;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Posts an approval card, with the retries every path that posts one shares:
 * the conversation's thread, a group discussion's listener and
 * {@link SlackPauseNotifier}.
 * <p>
 * Two of them can announce the same pause at the same moment. Whichever writes
 * the approval record first owns the card, and the other one leaves for good —
 * so the owner has to try as hard as either would, or the pause ends up without
 * a card.
 */
final class SlackApprovalCardPoster {

    private static final Logger LOGGER = Logger.getLogger(SlackApprovalCardPoster.class);

    private SlackApprovalCardPoster() {
    }

    /**
     * Posts the card, retrying an HTTP 429 or 5xx answer
     * ({@link SlackDeliveryException} without a cause) and a connection that was
     * never made, with the Slack API's backoff ({@code eddi.slack.api-max-retries},
     * {@code eddi.slack.api-retry-base-ms}), or after the longer wait a 429 asks
     * for ({@link SlackEventHandler#retryDelayMillis}). A lost connection is not
     * retried, since Slack may already have accepted the card, and a second post
     * would leave a copy nothing tracks. A refusal ({@code ok:false}, answered as
     * {@code null}) is not retried either. Blocks the calling thread while it
     * waits.
     *
     * @param slackConfig
     *            the retry budget; {@code null} means the default number of
     *            attempts with no wait between them
     * @param contextShown
     *            whether the card carries conversation text: it is then posted
     *            without a link or media preview of anything a model wrote
     * @param subject
     *            the paused conversation or discussion, for the log
     * @return the card's {@code ts}, or {@code null} when it was not posted
     */
    static String post(SlackWebApiClient slackApi, SlackConfig slackConfig, String auth, String approvalChannel,
                       List<Map<String, Object>> blocks, String fallback, boolean contextShown, String subject) {
        int attempts = slackConfig != null ? slackConfig.getApiMaxRetries() : SlackConfig.DEFAULT_API_MAX_RETRIES;
        long baseMs = slackConfig != null ? slackConfig.getApiRetryBaseMs() : 0L;
        for (int attempt = 1;; attempt++) {
            try {
                return contextShown
                        ? slackApi.postBlocksMessage(auth, approvalChannel, null, blocks, fallback, false)
                        : slackApi.postBlocksMessage(auth, approvalChannel, null, blocks, fallback);
            } catch (SlackDeliveryException e) {
                if (mayHaveBeenAccepted(e)) {
                    LOGGER.warnf("Not retrying the Slack approval card for %s: Slack may have accepted it: %s", sanitize(subject),
                            sanitize(e.getMessage()));
                    return null;
                }
                if (attempt >= attempts) {
                    LOGGER.warnf("Failed to post the Slack approval card for %s after %d attempt(s): %s", sanitize(subject), attempt,
                            sanitize(e.getMessage()));
                    return null;
                }
                long backoff = SlackEventHandler.retryDelayMillis(baseMs, attempt, e);
                LOGGER.debugf("Slack approval card for %s not posted (attempt %d/%d), retrying in %dms: %s", sanitize(subject), attempt,
                        attempts, backoff, sanitize(e.getMessage()));
                if (backoff > 0) {
                    try {
                        Thread.sleep(backoff);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return null;
                    }
                }
            }
        }
    }

    /**
     * Whether Slack may have taken the message: the failure carries a cause that is
     * not a connection that was never made. An HTTP error answer has no cause.
     */
    static boolean mayHaveBeenAccepted(SlackDeliveryException e) {
        return e.getCause() != null && RequestDelivery.mayHaveBeenAccepted(e.getCause());
    }
}
