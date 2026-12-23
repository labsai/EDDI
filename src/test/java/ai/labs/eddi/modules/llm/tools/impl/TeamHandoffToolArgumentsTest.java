/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.configs.groups.model.HandoffPolicies.HandoffTarget;
import ai.labs.eddi.configs.groups.model.WorkspaceHandoffs.SourceKind;
import ai.labs.eddi.engine.runtime.internal.handoff.HandoffRequest;
import ai.labs.eddi.engine.runtime.internal.handoff.HandoffResult;
import ai.labs.eddi.engine.runtime.internal.handoff.HandoffResult.Outcome;
import ai.labs.eddi.engine.runtime.internal.handoff.TeamHandoffService;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The hand-built spec and its executor cannot drift apart (WP-7.4 risk): the
 * spec declares exactly {@link TeamHandoffTool#ARGUMENTS}, and the executor
 * reads every one of them into the request. Plus the one parse of the files
 * argument that the approval rule and the executor share.
 */
@DisplayName("handoff_to_team — declared parameters equal the ones read")
class TeamHandoffToolArgumentsTest {

    static TeamHandoffTool tool(TeamHandoffService service) {
        var ctx = new TeamHandoffTool.Context(SourceKind.AGENT, "agent-1", 1, "conv-1", null, "user-1",
                List.of(new HandoffTarget("desk", "g-desk", null, null)), 3, 2000, 0, List.of(), null, null, null);
        return new TeamHandoffTool(service, ctx);
    }

    @Test
    @DisplayName("the spec declares exactly ARGUMENTS without a file binding")
    void specDeclaresTheArguments() {
        var schema = (JsonObjectSchema) tool(mock(TeamHandoffService.class)).specification().parameters();
        assertEquals(TeamHandoffTool.ARGUMENTS, List.copyOf(schema.properties().keySet()));
    }

    @Test
    @DisplayName("the executor reads every declared argument")
    void executorReadsEveryArgument() {
        TeamHandoffService service = mock(TeamHandoffService.class);
        when(service.file(any())).thenReturn(new HandoffResult(Outcome.FILED, "h-1", null, "Handed off."));
        String json = "{\"team\":\"desk\",\"subject\":\"S\",\"description\":\"D\",\"priority\":4,\"reference\":\"R\","
                + "\"hypothesis\":\"H\",\"metric\":\"M\",\"target\":\"T\",\"reviewDate\":\"2027-01-15\"}";
        tool(service).executor().execute(ToolExecutionRequest.builder().name(TeamHandoffTool.TOOL_NAME).arguments(json).build(), null);

        var captor = ArgumentCaptor.forClass(HandoffRequest.class);
        verify(service).file(captor.capture());
        HandoffRequest request = captor.getValue();
        assertEquals("g-desk", request.targetGroupId(), TeamHandoffTool.ARG_TEAM);
        assertEquals("S", request.subject(), TeamHandoffTool.ARG_SUBJECT);
        assertEquals("D", request.description(), TeamHandoffTool.ARG_DESCRIPTION);
        assertEquals(4, request.priority(), TeamHandoffTool.ARG_PRIORITY);
        assertEquals("R", request.reference(), TeamHandoffTool.ARG_REFERENCE);
        assertEquals("H", request.bet().hypothesis(), TeamHandoffTool.ARG_HYPOTHESIS);
        assertEquals("M", request.bet().metric(), TeamHandoffTool.ARG_METRIC);
        assertEquals("T", request.bet().target(), TeamHandoffTool.ARG_TARGET);
        assertEquals(Instant.parse("2027-01-15T00:00:00Z"), request.bet().reviewDate(), TeamHandoffTool.ARG_REVIEW_DATE);
        assertNull(request.attachments(), "no file binding, no attachments");
        assertEquals(9, TeamHandoffTool.ARGUMENTS.size(), "a new argument needs a line above");
    }

    @Test
    @DisplayName("the files parse: absent, null and empty carry none; anything but a list of strings, or a repeated key, is an error")
    void fileNames() {
        assertEquals(List.of(), TeamHandoffTool.fileNames("{}"));
        assertEquals(List.of(), TeamHandoffTool.fileNames(null));
        assertEquals(List.of(), TeamHandoffTool.fileNames("{\"attachments\":null}"));
        assertEquals(List.of(), TeamHandoffTool.fileNames("{\"attachments\":[]}"));
        assertEquals(List.of("a.pdf", "b.pdf"), TeamHandoffTool.fileNames("{\"attachments\":[\"a.pdf\",\"b.pdf\"]}"));
        for (String bad : List.of("not json", "[]", "{\"attachments\":\"a.pdf\"}", "{\"attachments\":[1]}",
                "{\"attachments\":[],\"attachments\":[\"a.pdf\"]}")) {
            assertThrows(IllegalArgumentException.class, () -> TeamHandoffTool.fileNames(bad), bad);
        }
        assertTrue(TeamHandoffTool.ARGUMENTS.stream().noneMatch(TeamHandoffTool.ARG_ATTACHMENTS::equals));
    }
}
