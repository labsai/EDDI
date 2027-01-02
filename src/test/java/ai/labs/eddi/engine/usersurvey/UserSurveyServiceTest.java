/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.usersurvey;

import ai.labs.eddi.configs.branding.BrandRequest;
import ai.labs.eddi.configs.branding.BrandingService;
import ai.labs.eddi.configs.branding.model.ResolvedBrand;
import ai.labs.eddi.engine.updatecheck.ISystemSettingStore;
import ai.labs.eddi.engine.usersurvey.UserSurveyService.Answer;
import jakarta.ws.rs.BadRequestException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The card must be rare and easy to end: never in the first week, never again
 * after a final answer, and not at all when switched off or white-labelled.
 */
class UserSurveyServiceTest {

    private static final Instant START = Instant.parse("2027-01-02T10:00:00Z");

    private static final class MemoryStore implements ISystemSettingStore {
        final Map<String, String> values = new HashMap<>();
        int calls;

        @Override
        public Optional<String> read(String key) {
            calls++;
            return Optional.ofNullable(values.get(key));
        }

        @Override
        public void write(String key, String value, String updatedBy) {
            calls++;
            values.put(key, value);
        }
    }

    private MemoryStore store;
    private BrandingService branding;

    @BeforeEach
    void setUp() {
        store = new MemoryStore();
        branding = mock(BrandingService.class);
        when(branding.current(any(BrandRequest.class))).thenReturn(ResolvedBrand.defaults(false));
    }

    /** The service as it is {@code after} the first look at the Manager. */
    private UserSurveyService at(Duration after) {
        return new UserSurveyService(true, store, branding, Clock.fixed(START.plus(after), ZoneOffset.UTC));
    }

    private boolean shownAfter(Duration after) {
        return at(after).status().show();
    }

    @Test
    @DisplayName("the first look starts a week's wait, and looking again does not restart it")
    void waitsAWeek() {
        assertFalse(shownAfter(Duration.ZERO));
        assertFalse(shownAfter(Duration.ofDays(6)));
        assertFalse(shownAfter(Duration.ofDays(7).minusSeconds(1)));
        assertTrue(shownAfter(Duration.ofDays(7)));
        assertTrue(shownAfter(Duration.ofDays(90)));
    }

    @ParameterizedTest
    @EnumSource(value = Answer.class, names = {"TAKEN", "NEVER"})
    @DisplayName("opening or declining the survey ends it for good")
    void finalAnswers(Answer answer) {
        at(Duration.ZERO).status();
        assertFalse(at(Duration.ofDays(8)).answer(answer).show());

        assertFalse(shownAfter(Duration.ofDays(8)));
        assertFalse(shownAfter(Duration.ofDays(5000)));
    }

    @Test
    @DisplayName("later asks again after 30 days, not before")
    void later() {
        at(Duration.ZERO).status();
        assertFalse(at(Duration.ofDays(8)).answer(Answer.LATER).show());

        assertFalse(shownAfter(Duration.ofDays(37)));
        assertTrue(shownAfter(Duration.ofDays(38)));
    }

    @Test
    @DisplayName("a stale tab's later does not reopen what another administrator closed")
    void laterAfterNever() {
        at(Duration.ofDays(8)).answer(Answer.NEVER);
        at(Duration.ofDays(8)).answer(Answer.LATER);

        assertFalse(shownAfter(Duration.ofDays(5000)));
    }

    @Test
    @DisplayName("switched off by property: not shown, and the database is never touched")
    void switchedOff() {
        store.values.put(UserSurveyService.SETTING, START.toString());
        UserSurveyService off = new UserSurveyService(false, store, branding, Clock.fixed(START.plus(Duration.ofDays(9)), ZoneOffset.UTC));

        assertEquals(new UserSurveyService.Status(false, false), off.status());
        assertFalse(off.answer(Answer.LATER).show());
        assertEquals(0, store.calls);
    }

    @Test
    @DisplayName("a white-labelled deployment is never asked")
    void branded() {
        store.values.put(UserSurveyService.SETTING, START.toString());
        assertTrue(shownAfter(Duration.ofDays(1)));

        ResolvedBrand brand = mock(ResolvedBrand.class);
        when(brand.branded()).thenReturn(true);
        when(branding.current(any(BrandRequest.class))).thenReturn(brand);
        assertEquals(new UserSurveyService.Status(false, false), at(Duration.ofDays(1)).status());

        assertFalse(at(Duration.ofDays(1)).answer(Answer.NEVER).enabled());
        assertEquals(START.toString(), store.values.get(UserSurveyService.SETTING), "nothing is stored when branded");
    }

    @Test
    @DisplayName("the link on the Updates page stays available before, during and after the card")
    void linkStays() {
        assertTrue(at(Duration.ZERO).status().enabled());
        assertTrue(at(Duration.ofDays(7)).status().enabled());
        at(Duration.ofDays(8)).answer(Answer.NEVER);
        assertEquals(new UserSurveyService.Status(true, false), at(Duration.ofDays(9)).status());
    }

    @Test
    @DisplayName("an unreadable brand hides both, since it might be somebody else's product")
    void unreadableBrand() {
        store.values.put(UserSurveyService.SETTING, START.toString());
        when(branding.current(any(BrandRequest.class))).thenThrow(new IllegalStateException("down"));
        assertEquals(new UserSurveyService.Status(false, false), at(Duration.ofDays(1)).status());
    }

    @Test
    @DisplayName("an unreadable store or value hides the card instead of failing the dashboard")
    void unreadable() {
        store.values.put(UserSurveyService.SETTING, "not a date");
        assertFalse(shownAfter(Duration.ofDays(9)));

        ISystemSettingStore broken = mock(ISystemSettingStore.class);
        when(broken.read(any())).thenThrow(new IllegalStateException("down"));
        assertFalse(new UserSurveyService(true, broken, branding, Clock.systemUTC()).status().show());
    }

    @Test
    @DisplayName("a missing body or answer is a 400 and stores nothing")
    void missingAnswer() {
        RestUserSurvey rest = new RestUserSurvey(at(Duration.ZERO));

        assertThrows(BadRequestException.class, () -> rest.answer(null));
        assertThrows(BadRequestException.class, () -> rest.answer(new IRestUserSurvey.Response(null)));
        assertTrue(store.values.isEmpty());

        rest.answer(new IRestUserSurvey.Response(Answer.NEVER));
        assertEquals("NEVER", store.values.get(UserSurveyService.SETTING));
    }
}
