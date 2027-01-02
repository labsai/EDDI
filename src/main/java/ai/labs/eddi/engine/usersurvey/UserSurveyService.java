/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.usersurvey;

import ai.labs.eddi.configs.branding.BrandRequest;
import ai.labs.eddi.configs.branding.BrandingService;
import ai.labs.eddi.engine.updatecheck.ISystemSettingStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Optional;

/**
 * Decides whether the Manager shows administrators the card that links to the
 * EDDI user survey.
 *
 * <h3>Nothing is sent</h3> This class makes no outbound request and the card is
 * a plain link. The survey is an external page that only opens when an
 * administrator clicks, and the link carries nothing about the deployment.
 *
 * <h3>When</h3> The first time an administrator's Manager asks, the date to ask
 * is set {@link #FIRST_ASK_AFTER} ahead, so nobody is asked before they have
 * had time to form an opinion. "Later" moves it {@link #ASK_AGAIN_AFTER} ahead.
 * Opening the survey or declining it ends the matter for the whole deployment:
 * one administrator's answer holds for every other one, every browser and every
 * node.
 *
 * <h3>Never shown</h3> while {@code eddi.user-survey.enabled=false} (read
 * before the database is touched) or on a white-labelled deployment, where it
 * would name EDDI inside somebody else's product. Both also remove the link on
 * the Updates page. When the store cannot be read, only the card stays away.
 */
@ApplicationScoped
public class UserSurveyService {

    private static final Logger LOGGER = Logger.getLogger(UserSurveyService.class);

    /** {@code eddi.user-survey.enabled}: the operator's switch. */
    public static final String ENABLED_PROPERTY = "eddi.user-survey.enabled";

    /**
     * Holds either the instant from which to ask, or the final answer
     * ({@link Answer#TAKEN} or {@link Answer#NEVER}).
     */
    static final String SETTING = "user-survey";

    static final Duration FIRST_ASK_AFTER = Duration.ofDays(7);
    static final Duration ASK_AGAIN_AFTER = Duration.ofDays(30);

    /** What an administrator did with the card. */
    public enum Answer {
        /** Opened the survey. Whether it was sent is not known here. */
        TAKEN,
        /** Ask again in {@link #ASK_AGAIN_AFTER}. */
        LATER,
        /** Do not ask this deployment again. */
        NEVER
    }

    /**
     * What the Manager is told.
     *
     * @param enabled
     *            whether the Manager may link to the survey at all
     * @param show
     *            whether to show the card now
     */
    public record Status(boolean enabled, boolean show) {
    }

    /** No card and no link. */
    private static final Status OFF = new Status(false, false);
    /** The link on the Updates page, but no card. */
    private static final Status LINK_ONLY = new Status(true, false);

    private final boolean enabled;
    private final ISystemSettingStore settings;
    private final BrandingService branding;
    private final Clock clock;

    @Inject
    public UserSurveyService(@ConfigProperty(name = ENABLED_PROPERTY, defaultValue = "true") boolean enabled, ISystemSettingStore settings,
            BrandingService branding) {
        this(enabled, settings, branding, Clock.systemUTC());
    }

    UserSurveyService(boolean enabled, ISystemSettingStore settings, BrandingService branding, Clock clock) {
        this.enabled = enabled;
        this.settings = settings;
        this.branding = branding;
        this.clock = clock;
    }

    /** Whether to show the card now. The first call starts the waiting time. */
    public Status status() {
        if (!available()) {
            return OFF;
        }
        try {
            Optional<String> stored = settings.read(SETTING);
            if (stored.isEmpty()) {
                askAfter(FIRST_ASK_AFTER);
                return LINK_ONLY;
            }
            if (isFinal(stored.get())) {
                return LINK_ONLY;
            }
            return new Status(true, !clock.instant().isBefore(Instant.parse(stored.get())));
        } catch (DateTimeParseException e) {
            LOGGER.debugf("Unreadable user survey setting: %s", e.getMessage());
            return LINK_ONLY;
        } catch (RuntimeException e) {
            // A courtesy question must never turn into an error on the dashboard.
            LOGGER.debugf("Could not read the user survey setting: %s", e.getMessage());
            return LINK_ONLY;
        }
    }

    /**
     * Stores an administrator's answer for the whole deployment. {@code LATER} does
     * not reopen a question another administrator has already closed. The store has
     * no conditional write, so a {@code LATER} in the same instant as a final
     * answer can still win; the cost is one more card in 30 days.
     *
     * @return the resulting status, which never shows the card
     */
    public Status answer(Answer answer) {
        if (!available()) {
            return OFF;
        }
        if (answer != Answer.LATER) {
            settings.write(SETTING, answer.name(), null);
        } else if (settings.read(SETTING).filter(UserSurveyService::isFinal).isEmpty()) {
            askAfter(ASK_AGAIN_AFTER);
        }
        return LINK_ONLY;
    }

    /**
     * Not switched off and not white-labelled. Reads the brand, never the store.
     */
    private boolean available() {
        if (!enabled) {
            return false;
        }
        try {
            return !branding.current(BrandRequest.NONE).branded();
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not read the brand for the user survey: %s", e.getMessage());
            return false;
        }
    }

    private void askAfter(Duration wait) {
        settings.write(SETTING, clock.instant().plus(wait).toString(), null);
    }

    private static boolean isFinal(String stored) {
        return Answer.TAKEN.name().equals(stored) || Answer.NEVER.name().equals(stored);
    }
}
