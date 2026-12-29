/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.alerts;

import ai.labs.eddi.engine.alerts.model.AlertCondition;
import ai.labs.eddi.engine.alerts.model.AlertCondition.HealthTrigger;
import ai.labs.eddi.engine.alerts.model.AlertRule;
import ai.labs.eddi.engine.alerts.model.AlertScope;
import ai.labs.eddi.engine.alerts.model.AlertSource;
import ai.labs.eddi.engine.alerts.model.WatchAlertEvent;
import ai.labs.eddi.engine.alerts.model.DeliveryTarget;
import ai.labs.eddi.engine.alerts.model.ErrorKind;
import ai.labs.eddi.modules.llm.tools.UrlValidationUtils;
import ai.labs.eddi.secrets.model.SecretReference;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Save-time validation of an {@link AlertRule}: every problem is reported, each
 * naming its field, so a rule is never stored that would misbehave or silently
 * never fire. Access (who may scope or target what) is the REST layer's.
 */
public final class AlertRuleValidator {

    public static final int MAX_NAME_LENGTH = 120;
    public static final int MAX_AGENTS = 100;
    public static final int MAX_TAGS = 20;
    public static final int MAX_TAG_LENGTH = 60;
    public static final int MAX_TARGETS = 5;
    public static final int MAX_URL_LENGTH = 2048;
    public static final int MAX_WINDOW_MINUTES = 1440;
    public static final int MAX_PER_WINDOW = 1000;

    /**
     * A Slack channel or conversation id: C…, G… or D… plus upper-case
     * alphanumerics.
     */
    private static final Pattern SLACK_CHANNEL = Pattern.compile("[CGD][A-Z0-9]{2,30}");

    private AlertRuleValidator() {
    }

    /** @return the problems, empty when the rule is valid */
    public static List<String> validate(AlertRule rule) {
        List<String> problems = new ArrayList<>();
        if (rule == null) {
            problems.add("a rule body is required");
            return problems;
        }
        if (rule.name() == null || rule.name().isBlank()) {
            problems.add("name is required");
        } else if (rule.name().length() > MAX_NAME_LENGTH) {
            problems.add("name may be at most " + MAX_NAME_LENGTH + " characters");
        }
        if (rule.source() == AlertSource.WATCH) {
            if (rule.scope() != null && (rule.scope().allAgents() || !rule.scope().agentIds().isEmpty())) {
                problems.add("a WATCH rule takes no agent scope: leave scope out; condition.watchIds selects the watches");
            }
        } else {
            validateScope(rule.scope(), problems);
        }
        if (rule.source() == null) {
            problems.add("source is required: RATING, CONVERSATION_ERROR, OUTPUT_MATCH, HEALTH or WATCH");
        } else {
            validateCondition(rule, problems);
        }
        validateDelivery(rule.delivery(), problems);
        if (rule.throttle() != null) {
            if (rule.throttle().windowMinutes() < 1 || rule.throttle().windowMinutes() > MAX_WINDOW_MINUTES) {
                problems.add("throttle.windowMinutes must be between 1 and " + MAX_WINDOW_MINUTES);
            }
            if (rule.throttle().maxPerWindow() < 1 || rule.throttle().maxPerWindow() > MAX_PER_WINDOW) {
                problems.add("throttle.maxPerWindow must be between 1 and " + MAX_PER_WINDOW);
            }
        }
        return problems;
    }

    private static void validateScope(AlertScope scope, List<String> problems) {
        if (scope == null) {
            problems.add("scope is required: allAgents, or agentIds");
            return;
        }
        if (scope.allAgents() && !scope.agentIds().isEmpty()) {
            problems.add("scope: set allAgents or agentIds, not both");
        }
        if (!scope.allAgents() && scope.agentIds().isEmpty()) {
            problems.add("scope.agentIds must name at least one agent (or set allAgents)");
        }
        if (scope.agentIds().size() > MAX_AGENTS) {
            problems.add("scope.agentIds may list at most " + MAX_AGENTS + " agents");
        }
        Set<String> seen = new HashSet<>();
        for (String agentId : scope.agentIds()) {
            if (agentId == null || agentId.isBlank()) {
                problems.add("scope.agentIds must not contain a blank id");
            } else if (!seen.add(agentId)) {
                problems.add("scope.agentIds lists " + agentId + " twice");
            }
        }
    }

    private static void validateCondition(AlertRule rule, List<String> problems) {
        AlertCondition condition = rule.condition();
        if (condition == null) {
            problems.add("condition is required");
            return;
        }
        boolean ratingFields = condition.maxNormalizedScore() != null || condition.onComment() != null
                || (condition.tags() != null && !condition.tags().isEmpty());
        boolean errorFields = condition.errorKinds() != null && !condition.errorKinds().isEmpty();
        if (rule.source() != AlertSource.OUTPUT_MATCH && condition.hasOutputMatchFields()) {
            problems.add("condition.path, op, value and includeValue belong to OUTPUT_MATCH rules");
        }
        if (rule.source() != AlertSource.HEALTH && condition.hasHealthFields()) {
            problems.add("condition.healthTriggers and healthStatuses belong to HEALTH rules");
        }
        if (rule.source() != AlertSource.WATCH && condition.hasWatchFields()) {
            problems.add("condition.watchIds and watchEvents belong to WATCH rules");
        }
        switch (rule.source()) {
            case WATCH -> {
                if (ratingFields || errorFields) {
                    problems.add("condition.maxNormalizedScore, onComment, tags and errorKinds do not belong to WATCH rules");
                }
                validateWatch(condition, problems);
            }
            case HEALTH -> {
                if (ratingFields || errorFields) {
                    problems.add("condition.maxNormalizedScore, onComment, tags and errorKinds do not belong to HEALTH rules");
                }
                validateHealth(condition, problems);
            }
            case OUTPUT_MATCH -> {
                if (ratingFields || errorFields) {
                    problems.add("condition.maxNormalizedScore, onComment, tags and errorKinds do not belong to OUTPUT_MATCH rules");
                }
                problems.addAll(OutputMatcher.problems(condition));
            }
            case RATING -> {
                if (errorFields) {
                    problems.add("condition.errorKinds belongs to CONVERSATION_ERROR rules");
                }
                if (!condition.hasRatingCriteria()) {
                    problems.add("a RATING rule needs condition.maxNormalizedScore, condition.onComment=true or condition.tags");
                }
                Double max = condition.maxNormalizedScore();
                if (max != null && (max.isNaN() || max < 0 || max > 1)) {
                    problems.add("condition.maxNormalizedScore is a normalized score between 0 and 1");
                }
                if (condition.tags() != null) {
                    if (condition.tags().size() > MAX_TAGS) {
                        problems.add("condition.tags may list at most " + MAX_TAGS + " tags");
                    }
                    for (String tag : condition.tags()) {
                        if (tag == null || tag.isBlank() || tag.length() > MAX_TAG_LENGTH) {
                            problems.add("condition.tags: each tag is 1 to " + MAX_TAG_LENGTH + " characters");
                            break;
                        }
                    }
                }
            }
            case CONVERSATION_ERROR -> {
                if (ratingFields) {
                    problems.add("condition.maxNormalizedScore, onComment and tags belong to RATING rules");
                }
                if (!errorFields) {
                    problems.add("a CONVERSATION_ERROR rule needs condition.errorKinds (one or more of " + List.of(ErrorKind.values()) + ")");
                } else if (new HashSet<>(condition.errorKinds()).size() != condition.errorKinds().size()) {
                    problems.add("condition.errorKinds must not repeat a kind");
                }
            }
        }
    }

    /** The most watches one rule may list. */
    public static final int MAX_WATCHES = 100;

    private static void validateWatch(AlertCondition condition, List<String> problems) {
        List<WatchAlertEvent> events = condition.watchEvents();
        if (events == null || events.isEmpty()) {
            problems.add("a WATCH rule needs condition.watchEvents (one or more of " + List.of(WatchAlertEvent.values()) + ")");
        } else if (events.stream().anyMatch(Objects::isNull)) {
            problems.add("condition.watchEvents must not contain null");
        } else if (new HashSet<>(events).size() != events.size()) {
            problems.add("condition.watchEvents must not repeat an event");
        }
        List<String> ids = condition.watchIds();
        if (ids == null) {
            return;
        }
        if (ids.size() > MAX_WATCHES) {
            problems.add("condition.watchIds may list at most " + MAX_WATCHES + " watches");
        }
        if (ids.stream().anyMatch(id -> id == null || id.isBlank())) {
            problems.add("condition.watchIds must not contain a blank id");
        } else if (new HashSet<>(ids).size() != ids.size()) {
            problems.add("condition.watchIds must not repeat a watch");
        }
    }

    /** The statuses a HEALTH rule's STATUS_CHANGE may fire on. */
    public static final List<String> HEALTH_STATUSES = List.of("WATCH", "NEEDS_ATTENTION");

    private static void validateHealth(AlertCondition condition, List<String> problems) {
        List<HealthTrigger> triggers = condition.healthTriggers();
        if (triggers == null || triggers.isEmpty()) {
            problems.add("a HEALTH rule needs condition.healthTriggers (one or more of " + List.of(HealthTrigger.values()) + ")");
            return;
        }
        if (triggers.stream().anyMatch(Objects::isNull)) {
            problems.add("condition.healthTriggers must not contain null");
        } else if (new HashSet<>(triggers).size() != triggers.size()) {
            problems.add("condition.healthTriggers must not repeat a trigger");
        }
        List<String> statuses = condition.healthStatuses();
        if (statuses != null) {
            if (!triggers.contains(HealthTrigger.STATUS_CHANGE)) {
                problems.add("condition.healthStatuses applies only with the STATUS_CHANGE trigger");
            }
            if (statuses.isEmpty()) {
                problems.add("condition.healthStatuses must list at least one status, or be left out for " + HEALTH_STATUSES);
            }
            for (String status : statuses) {
                if (status == null || !HEALTH_STATUSES.contains(status)) {
                    problems.add("condition.healthStatuses: each status is one of " + HEALTH_STATUSES);
                    break;
                }
            }
            if (new HashSet<>(statuses).size() != statuses.size()) {
                problems.add("condition.healthStatuses must not repeat a status");
            }
        }
    }

    private static void validateDelivery(List<DeliveryTarget> delivery, List<String> problems) {
        if (delivery.size() > MAX_TARGETS) {
            problems.add("delivery may list at most " + MAX_TARGETS + " targets (the Manager inbox is always included)");
        }
        Set<String> keys = new HashSet<>();
        for (int i = 0; i < delivery.size(); i++) {
            DeliveryTarget target = delivery.get(i);
            String field = "delivery[" + i + "]";
            if (target == null || target.type() == null) {
                problems.add(field + ".type is required: SLACK or WEBHOOK");
                continue;
            }
            switch (target.type()) {
                case SLACK -> {
                    if (target.channelId() == null || !SLACK_CHANNEL.matcher(target.channelId()).matches()) {
                        problems.add(field + ".channelId must be a Slack channel id such as C0123456789");
                    }
                    if (target.url() != null || target.signingSecret() != null) {
                        problems.add(field + ": url and signingSecret belong to WEBHOOK targets");
                    }
                }
                case WEBHOOK -> {
                    validateWebhookUrl(field, target.url(), problems);
                    if (target.signingSecret() == null || !SecretReference.isVaultReference(target.signingSecret())
                            || !target.signingSecret().strip().startsWith("${vault:") || !target.signingSecret().strip().endsWith("}")) {
                        problems.add(field + ".signingSecret must be a ${vault:...} reference — store the secret in the vault first");
                    }
                    if (target.channelId() != null) {
                        problems.add(field + ": channelId belongs to SLACK targets");
                    }
                }
            }
            if (target.type() != null && (target.channelId() != null || target.url() != null) && !keys.add(target.key())) {
                problems.add(field + " repeats an earlier target");
            }
        }
    }

    private static void validateWebhookUrl(String field, String url, List<String> problems) {
        if (url == null || url.isBlank()) {
            problems.add(field + ".url is required");
            return;
        }
        if (DeliveryTarget.isMaskedUrl(url)) {
            problems.add(field
                    + ".url is the masked value a read returns, and its targetId matches no stored target; send the targetId the read returned, or enter the URL again");
            return;
        }
        String trimmed = url.strip();
        if (trimmed.startsWith("${vault:")) {
            if (!trimmed.endsWith("}") || !SecretReference.isVaultReference(trimmed)) {
                problems.add(field + ".url: a vault reference must be ${vault:...}");
            }
            return;
        }
        if (url.length() > MAX_URL_LENGTH) {
            problems.add(field + ".url may be at most " + MAX_URL_LENGTH + " characters");
            return;
        }
        try {
            URI uri = UrlValidationUtils.validateUrlSyntax(url);
            if (!"https".equalsIgnoreCase(uri.getScheme())) {
                problems.add(field + ".url must be an https URL");
            }
            if (UrlValidationUtils.isBlockedHostname(uri.getHost().toLowerCase(Locale.ROOT))) {
                problems.add(field + ".url points at a local or internal host");
            }
            if (uri.getUserInfo() != null) {
                problems.add(field + ".url must not carry credentials");
            }
        } catch (IllegalArgumentException e) {
            problems.add(field + ".url: " + e.getMessage());
        }
    }
}
