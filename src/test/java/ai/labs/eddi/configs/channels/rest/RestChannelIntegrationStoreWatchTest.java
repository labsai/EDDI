/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels.rest;

import ai.labs.eddi.configs.channels.IChannelIntegrationStore;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.channels.model.WatchSettings;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.schedule.IRestScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.integrations.email.EmailChannelSupport;
import ai.labs.eddi.integrations.watch.WatchIntegrationDirectory;
import ai.labs.eddi.integrations.watch.WatchOperations;
import ai.labs.eddi.integrations.watch.WatchPollScheduler;
import io.quarkus.security.ForbiddenException;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The watch parts of {@code RestChannelIntegrationStore}: validation, the
 * deployment limit, and who may use the watch endpoints.
 */
class RestChannelIntegrationStoreWatchTest {

    private static final String ID = "aabbccddee1122334455aabb";

    private final IChannelIntegrationStore channelStore = mock(IChannelIntegrationStore.class);
    private final ResourceAccessGuard guard = mock(ResourceAccessGuard.class);
    private final WatchPollScheduler scheduler = mock(WatchPollScheduler.class);
    private final WatchIntegrationDirectory directory = mock(WatchIntegrationDirectory.class);
    private final WatchOperations operations = mock(WatchOperations.class);
    private final IRestScheduleStore scheduleRest = mock(IRestScheduleStore.class);
    private RestChannelIntegrationStore sut;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        Instance<EmailChannelSupport> email = mock(Instance.class);
        sut = new RestChannelIntegrationStore(channelStore, mock(IDocumentDescriptorStore.class), guard, email);
        sut.watchScheduler = instance(scheduler);
        sut.watchDirectory = instance(directory);
        sut.watchOperations = instance(operations);
        sut.scheduleRest = instance(scheduleRest);
        when(channelStore.getCurrentResourceId(ID)).thenReturn(new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return ID;
            }

            @Override
            public Integer getVersion() {
                return 1;
            }
        });
        when(channelStore.read(ID, 1)).thenReturn(watch(settings()));
    }

    @SuppressWarnings("unchecked")
    private static <T> Instance<T> instance(T bean) {
        Instance<T> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(bean);
        return instance;
    }

    private static WatchSettings settings() {
        return new WatchSettings(null, List.of(new WatchSettings.Source("a", null, "https://example.org/rss", null, null)), null, null,
                null, null, null, null);
    }

    private static ChannelIntegrationConfiguration watch(WatchSettings settings) {
        var config = new ChannelIntegrationConfiguration();
        config.setName("Wire");
        config.setChannelType("watch");
        config.setWatch(settings);
        var target = new ChannelTarget();
        target.setName("desk");
        target.setTriggers(List.of("desk"));
        target.setType(ChannelTarget.TargetType.AGENT);
        target.setTargetId("agent-1");
        config.setTargets(List.of(target));
        config.setDefaultTargetName("desk");
        return config;
    }

    private static void assertRefused(Runnable call, String inMessage) {
        var refused = assertThrows(BadRequestException.class, call::run);
        assertEquals(true, refused.getMessage().contains(inMessage), refused.getMessage());
    }

    @Test
    void refusesAWatchWithoutItsBlockOrWithAnInvalidOne() {
        assertRefused(() -> sut.createChannel(watch(null)), "'watch' block");
        assertRefused(() -> sut.createChannel(watch(new WatchSettings(1, null, null, null, null, null, null, null))), "pollSeconds");
    }

    @Test
    void refusesACronTogetherWithPollSecondsOrTooFrequent() {
        var source = settings().sources();
        assertRefused(() -> sut.createChannel(watch(new WatchSettings(600, source, null, null, null, null, null, null, "0 7 * * *", null))),
                "not both");
        assertRefused(() -> sut.createChannel(watch(new WatchSettings(null, source, null, null, null, null, null, null, "* * * * *", null))),
                "300 s");
    }

    @Test
    void refusesTheBlockOnAnotherType() {
        var config = watch(settings());
        config.setChannelType("webhook");
        config.setPlatformConfig(Map.of("signingSecret", "${vault:hook-secret}"));

        assertRefused(() -> sut.createChannel(config), "watch applies to watch integrations only");
    }

    @Test
    void refusesOneWatchMoreThanTheDeploymentAllows() {
        sut.maxWatches = 1;
        when(directory.scan())
                .thenReturn(List.of(new WatchIntegrationDirectory.WatchIntegration("other", watch(settings()))));

        assertRefused(() -> sut.createChannel(watch(settings())), "eddi.watch.max-integrations");
        verifyNoInteractions(scheduler);
    }

    @Test
    void readingNeedsViewAccessAndChangingNeedsEditAccess() {
        doThrow(new ForbiddenException("view")).when(guard).requireAccess(ID, AccessLevel.VIEW, "channel");
        doThrow(new ForbiddenException("edit")).when(guard).requireAccess(ID, AccessLevel.EDIT, "channel");

        assertThrows(ForbiddenException.class, () -> sut.readWatchStatus(ID));
        assertThrows(ForbiddenException.class, () -> sut.readWatchItems(ID, null, null, null, null));
        assertThrows(ForbiddenException.class, () -> sut.pollWatch(ID));
        assertThrows(ForbiddenException.class, () -> sut.redeliverWatchItem(ID, "item", "a"));
        verifyNoInteractions(operations, scheduleRest);
    }

    @Test
    void pollNowGoesThroughTheScheduleAndAtMostOnceAMinute() throws Exception {
        var schedule = new ScheduleConfiguration();
        schedule.setId("s-1");
        when(operations.schedule(ID)).thenReturn(Optional.of(schedule));
        when(scheduleRest.fireNow("s-1")).thenReturn(Response.ok().build());

        assertEquals(200, sut.pollWatch(ID).getStatus());

        schedule.setLastFired(Instant.now().minusSeconds(10));
        assertEquals(429, sut.pollWatch(ID).getStatus());
        verify(scheduleRest).fireNow(anyString());
    }

    @Test
    void redeliverAnswersUnknownBusyAndQueued() throws Exception {
        when(operations.redeliver(ID, "a", "gone")).thenReturn(Optional.empty());
        when(operations.redeliver(ID, "a", "busy")).thenReturn(Optional.of(false));
        when(operations.redeliver(ID, "a", "ok")).thenReturn(Optional.of(true));

        assertThrows(NotFoundException.class, () -> sut.redeliverWatchItem(ID, "gone", "a"));
        assertEquals(409, sut.redeliverWatchItem(ID, "busy", "a").getStatus());
        assertEquals(202, sut.redeliverWatchItem(ID, "ok", "a").getStatus());
        assertThrows(BadRequestException.class, () -> sut.redeliverWatchItem(ID, "ok", null));
        verify(operations, never()).redeliver(ID, null, "ok");
        verify(operations, never()).status(any(), any());
    }

    private static ChannelIntegrationConfiguration backlogWatch(String inputTemplate, String mode) {
        var config = watch(new WatchSettings(null, List.of(new WatchSettings.Source("a", null, "https://example.org/rss", null, null)), null,
                null, null, mode == null ? null : new WatchSettings.DeliveryOptions(mode, null), null, inputTemplate));
        var target = config.getTargets().getFirst();
        target.setType(ChannelTarget.TargetType.BACKLOG);
        target.setTargetId("group-1");
        config.setTargets(List.of(target));
        return config;
    }

    @Test
    void aBacklogTargetNeedsUseAccessOnTheGroupAndIsSaved() throws Exception {
        var createdId = channelStore.getCurrentResourceId(ID);
        when(channelStore.create(any())).thenReturn(createdId);

        assertEquals(201, sut.createChannel(backlogWatch(null, null)).getStatus());

        verify(guard).requireUseAccess("group-1", "group");
        verify(guard, never()).requireAgentUseAccess(anyString());
    }

    @Test
    void aBacklogTargetWithoutAccessToTheGroupIsNotSaved() throws Exception {
        doThrow(new ForbiddenException("use")).when(guard).requireUseAccess("group-1", "group");

        assertThrows(ForbiddenException.class, () -> sut.createChannel(backlogWatch(null, "PER_ITEM")));

        verify(channelStore, never()).create(any());
    }

    @Test
    void aBacklogTargetRefusesDigestModeAndAnUnusedInputTemplate() {
        assertRefused(() -> sut.createChannel(backlogWatch(null, "DIGEST")), "DIGEST");
        assertRefused(() -> sut.createChannel(backlogWatch("{event.data.items}", null)), "inputTemplate");
    }

    @Test
    void anInputTemplateStaysAllowedForTheOtherTargetsOfTheSameWatch() throws Exception {
        var createdId = channelStore.getCurrentResourceId(ID);
        when(channelStore.create(any())).thenReturn(createdId);
        var config = backlogWatch("{event.data.items}", null);
        var agent = new ChannelTarget();
        agent.setName("live");
        agent.setTriggers(List.of("ai.labs.eddi.watch.item.changed"));
        agent.setTargetId("agent-1");
        config.setTargets(List.of(config.getTargets().getFirst(), agent));

        assertEquals(201, sut.createChannel(config).getStatus());
        verify(guard).requireUseAccess("group-1", "group");
        verify(guard).requireAgentUseAccess("agent-1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"slack", "webhook", "email"})
    void everyOtherChannelTypeRefusesABacklogTarget(String channelType) throws Exception {
        var config = backlogWatch(null, null);
        config.setChannelType(channelType);
        config.setWatch(null);

        assertRefused(() -> sut.createChannel(config), "watch integrations only");

        verify(channelStore, never()).create(any());
    }

    @Test
    void creatingSyncsTheScheduleAndDeletingOrRetypingRemovesIt() throws Exception {
        var createdId = channelStore.getCurrentResourceId(ID);
        when(channelStore.create(any())).thenReturn(createdId);
        assertEquals(201, sut.createChannel(watch(settings())).getStatus());
        verify(scheduler).sync(ID, settings());

        sut.deleteChannel(ID, 1, false);
        verify(scheduler).remove(ID);

        var webhook = watch(null);
        webhook.setChannelType("webhook");
        webhook.setPlatformConfig(Map.of("signingSecret", "${vault:hook-secret}"));
        when(channelStore.update(eq(ID), eq(1), any())).thenReturn(2);
        sut.updateChannel(ID, 1, null, webhook);
        verify(scheduler, times(2)).remove(ID);
    }
}
