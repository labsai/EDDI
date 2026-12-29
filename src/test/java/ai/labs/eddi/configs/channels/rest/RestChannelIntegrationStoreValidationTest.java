/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels.rest;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.channels.model.EmailControl;
import ai.labs.eddi.configs.channels.model.ObserveConfig;
import jakarta.ws.rs.BadRequestException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import ai.labs.eddi.secrets.SecretResolver;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link RestChannelIntegrationStore#validateConfiguration}.
 * Covers all validation rules: name, channelType, targets, defaultTarget,
 * trigger uniqueness, null/blank triggers, and observe-mode configuration.
 */
class RestChannelIntegrationStoreValidationTest {

    private RestChannelIntegrationStore store;
    private ChannelIntegrationConfiguration config;

    @BeforeEach
    void setUp() {
        // Construct with null dependencies — we only call validateConfiguration()
        store = new RestChannelIntegrationStore(null, null, mock(ResourceAccessGuard.class));
        config = validConfig();
    }

    /**
     * Produces a minimal valid config so tests can mutate one field at a time.
     */
    private static ChannelIntegrationConfiguration validConfig() {
        var cfg = new ChannelIntegrationConfiguration();
        cfg.setName("My Slack Hub");
        cfg.setChannelType("slack");
        cfg.setDefaultTargetName("support");

        var target = new ChannelTarget();
        target.setName("support");
        target.setTargetId("agent-abc");
        target.setType(ChannelTarget.TargetType.AGENT);
        target.setTriggers(List.of("support"));

        cfg.setTargets(List.of(target));
        return cfg;
    }

    // ─── Happy path ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("valid config passes validation without exception")
    void validConfigPasses() {
        assertDoesNotThrow(() -> store.validateConfiguration(config));
    }

    @Test
    @DisplayName("emailControl on a non-email integration is refused (400)")
    void emailControlOnSlackIsRefused() {
        config.setEmailControl(new EmailControl(new EmailControl.Smime(EmailControl.SignMode.TRUE, null)));
        var e = assertThrows(BadRequestException.class, () -> store.validateConfiguration(config));
        assertTrue(e.getMessage().contains("emailControl applies to email integrations only"), e.getMessage());
    }

    // ─── Name ──────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("Name validation")
    class NameValidation {

        @Test
        @DisplayName("null name → BadRequest")
        void nullName() {
            config.setName(null);
            var ex = assertThrows(BadRequestException.class,
                    () -> store.validateConfiguration(config));
            assertTrue(ex.getMessage().contains("name"));
        }

        @Test
        @DisplayName("blank name → BadRequest")
        void blankName() {
            config.setName("   ");
            assertThrows(BadRequestException.class,
                    () -> store.validateConfiguration(config));
        }

        @Test
        @DisplayName("a name containing '|' → BadRequest (it would split a Slack approval button value)")
        void pipeInName() {
            config.setName("acme|victim");
            var ex = assertThrows(BadRequestException.class,
                    () -> store.validateConfiguration(config));
            assertTrue(ex.getMessage().contains("|"));
        }
    }

    // ─── Channel type ──────────────────────────────────────────────────────────

    @Nested
    @DisplayName("Channel type validation")
    class ChannelTypeValidation {

        @Test
        @DisplayName("null channelType → BadRequest")
        void nullChannelType() {
            config.setChannelType(null);
            assertThrows(BadRequestException.class,
                    () -> store.validateConfiguration(config));
        }

        @Test
        @DisplayName("unknown channelType → BadRequest with registered types")
        void unknownChannelType() {
            config.setChannelType("telegram");
            var ex = assertThrows(BadRequestException.class,
                    () -> store.validateConfiguration(config));
            assertTrue(ex.getMessage().contains("telegram"));
            assertTrue(ex.getMessage().contains("Registered types"));
        }

        @Test
        @DisplayName("'slack' is accepted")
        void slackAccepted() {
            config.setChannelType("slack");
            assertDoesNotThrow(() -> store.validateConfiguration(config));
        }
    }

    // ─── Targets ───────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("Target validation")
    class TargetValidation {

        @Test
        @DisplayName("null targets → BadRequest")
        void nullTargets() {
            config.setTargets(null);
            assertThrows(BadRequestException.class,
                    () -> store.validateConfiguration(config));
        }

        @Test
        @DisplayName("empty targets → BadRequest")
        void emptyTargets() {
            config.setTargets(List.of());
            assertThrows(BadRequestException.class,
                    () -> store.validateConfiguration(config));
        }

        @Test
        @DisplayName("target with null name → BadRequest")
        void targetNullName() {
            // Include a valid target so the default-target check passes;
            // the null-name target must be second to reach the per-target loop
            var validTarget = new ChannelTarget();
            validTarget.setName("x");
            validTarget.setTargetId("agent-valid");
            validTarget.setTriggers(List.of("x"));

            var badTarget = new ChannelTarget();
            badTarget.setName(null);
            badTarget.setTargetId("agent-x");
            badTarget.setTriggers(List.of("y"));

            config.setTargets(List.of(validTarget, badTarget));
            config.setDefaultTargetName("x");

            var ex = assertThrows(BadRequestException.class,
                    () -> store.validateConfiguration(config));
            assertTrue(ex.getMessage().contains("name"));
        }

        @Test
        @DisplayName("target with null targetId → BadRequest")
        void targetNullTargetId() {
            var target = new ChannelTarget();
            target.setName("support");
            target.setTargetId(null);
            target.setTriggers(List.of("support"));
            config.setTargets(List.of(target));

            var ex = assertThrows(BadRequestException.class,
                    () -> store.validateConfiguration(config));
            assertTrue(ex.getMessage().contains("targetId"));
        }

        @Test
        @DisplayName("duplicate target names (case-insensitive) → BadRequest")
        void duplicateTargetNames() {
            var t1 = new ChannelTarget();
            t1.setName("Support");
            t1.setTargetId("agent-1");
            t1.setTriggers(List.of("assist"));

            var t2 = new ChannelTarget();
            t2.setName("support"); // same name, different case
            t2.setTargetId("agent-2");
            t2.setTriggers(List.of("review"));

            config.setTargets(List.of(t1, t2));
            config.setDefaultTargetName("Support");

            var ex = assertThrows(BadRequestException.class,
                    () -> store.validateConfiguration(config));
            assertTrue(ex.getMessage().contains("Duplicate target name"));
        }
    }

    // ─── Default target ────────────────────────────────────────────────────────

    @Nested
    @DisplayName("Default target validation")
    class DefaultTargetValidation {

        @Test
        @DisplayName("null defaultTargetName → BadRequest")
        void nullDefaultTarget() {
            config.setDefaultTargetName(null);
            assertThrows(BadRequestException.class,
                    () -> store.validateConfiguration(config));
        }

        @Test
        @DisplayName("defaultTargetName not matching any target → BadRequest")
        void defaultTargetMismatch() {
            config.setDefaultTargetName("nonexistent");
            var ex = assertThrows(BadRequestException.class,
                    () -> store.validateConfiguration(config));
            assertTrue(ex.getMessage().contains("nonexistent"));
        }
    }

    // ─── Trigger validation ────────────────────────────────────────────────────

    @Nested
    @DisplayName("Trigger validation")
    class TriggerValidation {

        @Test
        @DisplayName("duplicate trigger across targets → BadRequest")
        void duplicateTrigger() {
            var t1 = new ChannelTarget();
            t1.setName("alpha");
            t1.setTargetId("agent-1");
            t1.setTriggers(List.of("support"));

            var t2 = new ChannelTarget();
            t2.setName("beta");
            t2.setTargetId("agent-2");
            t2.setTriggers(List.of("SUPPORT")); // case-insensitive dup

            config.setTargets(List.of(t1, t2));
            config.setDefaultTargetName("alpha");

            var ex = assertThrows(BadRequestException.class,
                    () -> store.validateConfiguration(config));
            assertTrue(ex.getMessage().toLowerCase().contains("duplicate"));
        }

        @Test
        @DisplayName("null trigger in list → BadRequest")
        void nullTrigger() {
            var triggers = new ArrayList<String>();
            triggers.add("support");
            triggers.add(null);

            var target = new ChannelTarget();
            target.setName("support");
            target.setTargetId("agent-abc");
            target.setTriggers(triggers);
            config.setTargets(List.of(target));

            var ex = assertThrows(BadRequestException.class,
                    () -> store.validateConfiguration(config));
            assertTrue(ex.getMessage().contains("null or blank"));
        }

        @Test
        @DisplayName("blank trigger in list → BadRequest")
        void blankTrigger() {
            var target = new ChannelTarget();
            target.setName("support");
            target.setTargetId("agent-abc");
            target.setTriggers(List.of("support", "   "));
            config.setTargets(List.of(target));

            assertThrows(BadRequestException.class,
                    () -> store.validateConfiguration(config));
        }
    }

    // ─── Observe mode ──────────────────────────────────────────────────────────

    @Nested
    @DisplayName("Observe mode validation")
    class ObserveModeValidation {

        /**
         * The channel's ordinary default target, which the fixture names.
         *
         * Every observer test needs one: an observer may not itself be the default, so
         * a config whose only target is an observer is invalid for a reason unrelated
         * to what these tests are checking.
         */
        private ChannelTarget plainDefault() {
            var target = new ChannelTarget();
            target.setName("support");
            target.setTargetId("agent-abc");
            target.setType(ChannelTarget.TargetType.AGENT);
            return target;
        }

        private ChannelTarget observer() {
            var target = new ChannelTarget();
            target.setName("incident-watch");
            target.setTargetId("agent-watch");
            target.setType(ChannelTarget.TargetType.AGENT);
            target.setTriggers(List.of("incident"));
            target.setObserveMode(true);
            return target;
        }

        /** The fixture's default target plus this observer. */
        private void useObserver(ChannelTarget observer) {
            config.setTargets(List.of(plainDefault(), observer));
        }

        @Test
        @DisplayName("observeMode=true on an AGENT target → passes")
        void observeModeAccepted() {
            useObserver(observer());
            assertDoesNotThrow(() -> store.validateConfiguration(config));
        }

        @Test
        @DisplayName("observeMode=true with no config → defaulted, never saved unguarded")
        void observeConfigDefaulted() {
            // `observeMode: true` with a null config would mean no cooldown and no
            // caps, which is the one shape an observer must never be stored in.
            var target = observer();
            target.setObserveConfig(null);
            useObserver(target);

            store.validateConfiguration(config);

            assertNotNull(target.getObserveConfig());
            assertTrue(target.getObserveConfig().getCooldownSeconds() > 0);
            assertTrue(target.getObserveConfig().getMaxDailyResponses() > 0);
            assertTrue(target.getObserveConfig().getMaxCostPerDay() > 0);
        }

        @Test
        @DisplayName("observeMode=true on a GROUP target → BadRequest")
        void observeModeGroupRejected() {
            // An observer's dollar ceiling is measured against a per-turn cost the
            // engine can attribute to a 1:1 conversation and not to a group
            // discussion, so a GROUP observer would run with its primary control
            // unenforceable.
            var target = observer();
            target.setType(ChannelTarget.TargetType.GROUP);
            useObserver(target);

            var ex = assertThrows(BadRequestException.class,
                    () -> store.validateConfiguration(config));
            assertTrue(ex.getMessage().contains("AGENT"));
        }

        @Test
        @DisplayName("an observer named as the default target → BadRequest")
        void observerCannotBeDefaultTarget() {
            // An observer watches traffic it was not part of; making it the
            // default also makes it the answer to an unmatched mention, so one
            // target would answer both addressed and unaddressed messages with
            // the observer's limits applying to only half of what it says.
            var target = observer();
            config.setTargets(List.of(target));
            config.setDefaultTargetName(target.getName());

            var ex = assertThrows(BadRequestException.class,
                    () -> store.validateConfiguration(config));
            assertTrue(ex.getMessage().contains("default target"));
        }

        @Test
        @DisplayName("an observer alongside a separate default target → passes")
        void observerBesideADefaultIsFine() {
            useObserver(observer());
            config.setDefaultTargetName("support");
            assertDoesNotThrow(() -> store.validateConfiguration(config));
        }

        @Test
        @DisplayName("negative cooldown / caps → BadRequest")
        void negativeBoundsRejected() {
            for (var mutate : List.<Consumer<ObserveConfig>>of(
                    oc -> oc.setCooldownSeconds(-1),
                    oc -> oc.setMaxDailyResponses(-1),
                    oc -> oc.setMaxCostPerDay(-0.01))) {
                var target = observer();
                var oc = new ObserveConfig();
                mutate.accept(oc);
                target.setObserveConfig(oc);
                useObserver(target);

                assertThrows(BadRequestException.class, () -> store.validateConfiguration(config));
            }
        }

        @Test
        @DisplayName("zero caps → passes (a configured but deliberately silent observer)")
        void zeroCapsAllowed() {
            var target = observer();
            var oc = new ObserveConfig();
            oc.setMaxDailyResponses(0);
            oc.setMaxCostPerDay(0);
            oc.setCooldownSeconds(0);
            target.setObserveConfig(oc);
            useObserver(target);

            assertDoesNotThrow(() -> store.validateConfiguration(config));
        }

        @Test
        @DisplayName("blank trigger keyword or MIME type → BadRequest")
        void blankObserveTriggersRejected() {
            var target = observer();
            var oc = new ObserveConfig();
            oc.setTriggerKeywords(List.of("incident", " "));
            target.setObserveConfig(oc);
            useObserver(target);
            assertThrows(BadRequestException.class, () -> store.validateConfiguration(config));

            var other = observer();
            var otherConfig = new ObserveConfig();
            otherConfig.setTriggerMimeTypes(List.of(""));
            other.setObserveConfig(otherConfig);
            useObserver(other);
            assertThrows(BadRequestException.class, () -> store.validateConfiguration(config));
        }

        @Test
        @DisplayName("observeMode=false → passes")
        void observeModeFalse() {
            var target = plainDefault();
            target.setTriggers(List.of("support"));
            target.setObserveMode(false);
            config.setTargets(List.of(target));

            assertDoesNotThrow(() -> store.validateConfiguration(config));
            // A non-observer is not given a config it has no use for.
            assertNull(target.getObserveConfig());
        }
    }

    // ─── Reserved triggers ────────────────────────────────────────────────────

    @Nested
    @DisplayName("Reserved trigger validation")
    class ReservedTriggerValidation {

        @Test
        @DisplayName("trigger 'help' → BadRequest (reserved)")
        void helpTriggerRejected() {
            var target = new ChannelTarget();
            target.setName("support");
            target.setTargetId("agent-abc");
            target.setTriggers(List.of("help"));
            config.setTargets(List.of(target));

            var ex = assertThrows(BadRequestException.class,
                    () -> store.validateConfiguration(config));
            assertTrue(ex.getMessage().contains("reserved"));
        }

        @Test
        @DisplayName("trigger 'HELP' → BadRequest (case-insensitive)")
        void helpUpperCaseRejected() {
            var target = new ChannelTarget();
            target.setName("support");
            target.setTargetId("agent-abc");
            target.setTriggers(List.of("HELP"));
            config.setTargets(List.of(target));

            assertThrows(BadRequestException.class,
                    () -> store.validateConfiguration(config));
        }

        @Test
        @DisplayName("trigger 'helper' → passes (not reserved)")
        void helperAllowed() {
            var target = new ChannelTarget();
            target.setName("support");
            target.setTargetId("agent-abc");
            target.setTriggers(List.of("helper"));
            config.setTargets(List.of(target));

            assertDoesNotThrow(() -> store.validateConfiguration(config));
        }
    }

    // ─── Webhook channel type ───────────────────────────────────────────────────

    @Nested
    @DisplayName("Webhook channel type")
    class WebhookType {

        private ChannelIntegrationConfiguration webhook(Map<String, String> platformConfig) {
            var cfg = validConfig();
            cfg.setChannelType("webhook");
            cfg.setPlatformConfig(platformConfig);
            return cfg;
        }

        @Test
        @DisplayName("is a registered type and accepts a vault-referenced secret")
        void accepted() {
            assertDoesNotThrow(() -> store.validateConfiguration(webhook(Map.of("signingSecret", "${vault:hook}"))));
            assertDoesNotThrow(() -> store.validateConfiguration(webhook(Map.of("signingSecret", "${vault:hook}",
                    "signatureScheme", "github", "conversationStrategy", "correlate", "correlationKeyPath", "/data/number"))));
        }

        @Test
        @DisplayName("without a signing secret → BadRequest")
        void missingSecret() {
            var ex = assertThrows(BadRequestException.class, () -> store.validateConfiguration(webhook(Map.of())));
            assertTrue(ex.getMessage().contains("signingSecret"));
        }

        @Test
        @DisplayName("with a plaintext signing secret → BadRequest")
        void plaintextSecret() {
            var ex = assertThrows(BadRequestException.class,
                    () -> store.validateConfiguration(webhook(Map.of("signingSecret", "hunter2"))));
            assertTrue(ex.getMessage().contains("vault reference"));
        }

        @Test
        @DisplayName("unknown scheme, bad pointer or correlate without key path → BadRequest")
        void badSettings() {
            assertThrows(BadRequestException.class, () -> store.validateConfiguration(
                    webhook(Map.of("signingSecret", "${vault:hook}", "signatureScheme", "md5"))));
            assertThrows(BadRequestException.class, () -> store.validateConfiguration(
                    webhook(Map.of("signingSecret", "${vault:hook}", "eventTypePath", "data.type"))));
            assertThrows(BadRequestException.class, () -> store.validateConfiguration(
                    webhook(Map.of("signingSecret", "${vault:hook}", "conversationStrategy", "correlate"))));
            assertThrows(BadRequestException.class, () -> store.validateConfiguration(
                    webhook(Map.of("signingSecret", "${vault:hook}", "signatureScheme", "generic-hmac", "signatureEncoding", "rot13"))));
        }

        @Test
        @DisplayName("a vault secret that already exists but is shorter than 16 characters → BadRequest")
        void shortVaultSecretRejected() {
            var resolver = mock(SecretResolver.class);
            when(resolver.resolveValue(eq("${vault:short}"), any())).thenReturn("a".repeat(15));
            when(resolver.resolveValue(eq("${vault:ok}"), any())).thenReturn("a".repeat(16));
            when(resolver.resolveValue(eq("${vault:later}"), any())).thenReturn("${vault:later}");
            var guard = mock(ResourceAccessGuard.class);
            when(guard.isAdmin()).thenReturn(true);
            var strict = new RestChannelIntegrationStore(null, null, guard, resolver);

            var ex = assertThrows(BadRequestException.class,
                    () -> strict.validateConfiguration(webhook(Map.of("signingSecret", "${vault:short}"))));
            assertTrue(ex.getMessage().contains("16"));
            assertDoesNotThrow(() -> strict.validateConfiguration(webhook(Map.of("signingSecret", "${vault:ok}"))));
            // Not in the vault yet: cannot be judged here (the router re-checks at
            // runtime).
            assertDoesNotThrow(() -> strict.validateConfiguration(webhook(Map.of("signingSecret", "${vault:later}"))));
            // Another tenant's reference is never resolved at save time (no
            // existence/length oracle).
            when(resolver.resolveValue(eq("${vault:other/short}"), any())).thenReturn("a".repeat(3));
            assertDoesNotThrow(() -> strict.validateConfiguration(webhook(Map.of("signingSecret", "${vault:other/short}"))));
            verify(resolver, never()).resolveValue(eq("${vault:other/short}"), any());
        }

        @Test
        @DisplayName("for a caller who does not manage the vault the secret is not measured: the save answers the same for a short one, a long one and none")
        void secretIsMeasuredForAdministratorsOnly() {
            var resolver = mock(SecretResolver.class);
            when(resolver.resolveValue(eq("${vault:short}"), any())).thenReturn("a".repeat(15));
            var editor = new RestChannelIntegrationStore(null, null, mock(ResourceAccessGuard.class), resolver);

            assertDoesNotThrow(() -> editor.validateConfiguration(webhook(Map.of("signingSecret", "${vault:short}"))));
            assertDoesNotThrow(() -> editor.validateConfiguration(webhook(Map.of("signingSecret", "${vault:no-such}"))));

            verify(resolver, never()).resolveValue(any(), any());
        }

        @Test
        @DisplayName("maxDeliveriesPerWindow must be an integer from 1 to 100000")
        void deliveryBudgetValidated() {
            assertDoesNotThrow(() -> store.validateConfiguration(webhook(Map.of("signingSecret", "${vault:hook}", "maxDeliveriesPerWindow", "500"))));
            for (String bad : new String[]{"0", "-1", "abc", "100001", "1.5"}) {
                assertThrows(BadRequestException.class, () -> store.validateConfiguration(
                        webhook(Map.of("signingSecret", "${vault:hook}", "maxDeliveriesPerWindow", bad))), bad);
            }
        }

        @Test
        @DisplayName("observeMode target → BadRequest")
        void observerRejected() {
            var cfg = webhook(Map.of("signingSecret", "${vault:hook}"));
            var observer = new ChannelTarget();
            observer.setName("watcher");
            observer.setTargetId("agent-xyz");
            observer.setObserveMode(true);
            var targets = new ArrayList<>(cfg.getTargets());
            targets.add(observer);
            cfg.setTargets(targets);
            var ex = assertThrows(BadRequestException.class, () -> store.validateConfiguration(cfg));
            assertTrue(ex.getMessage().contains("webhook"));
        }

        @Test
        @DisplayName("a Slack integration with a plaintext secret still only warns (unchanged)")
        void slackUnaffected() {
            config.setPlatformConfig(Map.of("channelId", "C123", "signingSecret", "plaintext"));
            assertDoesNotThrow(() -> store.validateConfiguration(config));
        }
    }
}
