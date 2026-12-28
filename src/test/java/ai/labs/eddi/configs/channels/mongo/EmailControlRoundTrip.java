/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels.mongo;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.channels.model.WatchSettings;
import ai.labs.eddi.configs.channels.model.EmailControl;
import ai.labs.eddi.configs.channels.model.EmailControl.RolePolicy;
import ai.labs.eddi.configs.channels.model.EmailControl.SenderRole;
import ai.labs.eddi.datastore.IResourceStore;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The round trip both datastore tests run, so they check the same thing. */
final class EmailControlRoundTrip {

    private EmailControlRoundTrip() {
    }

    static void assertRoundTrip(ChannelIntegrationStore store) throws Exception {
        var sendOut = new EmailControl.SendOut(true, List.of("jane@customer-a.com", "*@customer-b.de"), "every", "new", 15, true, false, "P7D");
        var control = new EmailControl(
                List.of(new SenderRole("exec", List.of("cfo@company.com")), new SenderRole("customer", List.of("*@customer-a.com"))),
                Map.of("exec", new RolePolicy(null, null, "actions", true, null),
                        "customer", new RolePolicy(List.of("support"), List.of("kb_search"), "none", false, 10),
                        "anonymous", new RolePolicy(List.of("support"), List.of(), null, null, null)),
                sendOut, List.of("company.com", "*.company.de"));
        var config = new ChannelIntegrationConfiguration();
        config.setName("Support");
        config.setChannelType("email");
        config.setPlatformConfig(Map.of("mode", "trigger", "address", "support@company.com"));
        var target = new ChannelTarget();
        target.setName("support");
        target.setTargetId("agent-1");
        target.setSendOutTarget(true);
        config.setTargets(List.of(target));
        config.setDefaultTargetName("support");
        config.setEmailControl(control);

        IResourceStore.IResourceId id = store.create(config);
        ChannelIntegrationConfiguration read = store.read(id.getId(), id.getVersion());
        assertEquals(control.getSenderRoles(), read.getEmailControl().getSenderRoles(), "order and senders kept: first match wins");
        assertEquals(control.getRolePolicies(), read.getEmailControl().getRolePolicies());
        assertEquals(sendOut, read.getEmailControl().getSendOut(), "the send-out settings survive the store");
        assertEquals(List.of("company.com", "*.company.de"), read.getEmailControl().getInternalDomains());
        assertEquals(Boolean.TRUE, read.getTargets().getFirst().getSendOutTarget(), "and the send-out target");

        // A new version keeps it, and an old version keeps its own.
        read.setEmailControl(new EmailControl(List.of(new SenderRole("exec", List.of("ceo@company.com"))),
                Map.of("exec", new RolePolicy(null, null, null, null, null))));
        Integer next = store.update(id.getId(), id.getVersion(), read);
        assertEquals(List.of("ceo@company.com"), store.read(id.getId(), next).getEmailControl().getSenderRoles().getFirst().senders());
        assertEquals(control.getSenderRoles(), store.read(id.getId(), id.getVersion()).getEmailControl().getSenderRoles());

        // A non-email document simply has none.
        var slack = new ChannelIntegrationConfiguration();
        slack.setName("Slack");
        slack.setChannelType("slack");
        IResourceStore.IResourceId slackId = store.create(slack);
        assertNull(store.read(slackId.getId(), slackId.getVersion()).getEmailControl());
    }

    /** The {@code watch} block of a source watch survives the store. */
    static void assertWatchRoundTrip(ChannelIntegrationStore store) throws Exception {
        var watch = new WatchSettings(600,
                List.of(new WatchSettings.Source("wire", "feed", "https://example.org/rss", "Wire", List.of("primary"))),
                new WatchSettings.Filter(List.of("budget"), List.of("quiz"), 48), List.of("NEW", "CHANGED"), "LATEST",
                new WatchSettings.DeliveryOptions("PER_ITEM", 5), new WatchSettings.Limits(10, 20, 2.5), "{event.id}");
        var config = new ChannelIntegrationConfiguration();
        config.setName("Wire");
        config.setChannelType("watch");
        config.setWatch(watch);

        IResourceStore.IResourceId id = store.create(config);

        assertEquals(watch, store.read(id.getId(), id.getVersion()).getWatch());
    }
}
