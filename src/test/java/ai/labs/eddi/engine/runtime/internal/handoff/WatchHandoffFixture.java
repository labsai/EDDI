/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal.handoff;

import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.GroupWorkspace;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.AcceptPolicy;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.AcceptRule;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.GroupHandoffConfig;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The real {@link TeamHandoffService} against the in-memory handoff stores, for
 * tests outside this package (the source watch).
 */
public final class WatchHandoffFixture {

    public static final String GROUP = "desk-group";

    private final HandoffFakes.WorkspaceStore workspaces = new HandoffFakes.WorkspaceStore();
    private final List<AcceptRule> accept = new ArrayList<>();
    private final TeamHandoffService service;

    @SuppressWarnings("unchecked")
    public WatchHandoffFixture(Clock clock) throws Exception {
        var groupStore = mock(IAgentGroupStore.class);
        var resourceId = new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return GROUP;
            }

            @Override
            public Integer getVersion() {
                return 1;
            }
        };
        when(groupStore.getCurrentResourceId(GROUP)).thenReturn(resourceId);
        when(groupStore.read(any(), any())).thenAnswer(inv -> {
            var config = new AgentGroupConfiguration();
            config.setHandoffConfig(new GroupHandoffConfig(null, null, 0, 0, 0, null, new AcceptPolicy(List.copyOf(accept), 0, 0)));
            return config;
        });
        Instance<HandoffAdmission> admissions = mock(Instance.class);
        when(admissions.isUnsatisfied()).thenReturn(true);
        service = new TeamHandoffService(workspaces, groupStore, new HandoffFakes.QuotaStore(), mock(AuditLedgerService.class),
                new SimpleMeterRegistry(), admissions, 3, Duration.ofDays(30), clock);
    }

    public void accept(AcceptRule rule) {
        accept.add(rule);
    }

    public TeamHandoffService service() {
        return service;
    }

    public GroupWorkspace workspace() throws IResourceStore.ResourceStoreException {
        return workspaces.readOrCreate(GROUP);
    }

    public TeamHandoffIntake intake() {
        return new TeamHandoffIntake(workspaces, mock(AuditLedgerService.class), new SimpleMeterRegistry());
    }
}
