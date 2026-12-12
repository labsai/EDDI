/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.schedule;

import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.schedule.model.ScheduleFireLog;
import jakarta.annotation.security.RolesAllowed;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.List;

/**
 * REST API for managing scheduled Agent triggers.
 * <p>
 * Provides CRUD operations for schedules, plus admin endpoints for managing
 * fire history and dead-lettered schedules.
 *
 * @author ginccc
 * @since 6.0.0
 */
@Path("/schedulestore/schedules")
@Tag(name = "Operations / Schedules", description = "Scheduled agent triggers (heartbeat, cron)")
@RolesAllowed({"eddi-admin", "eddi-editor"})
public interface IRestScheduleStore {

    @GET
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "List schedules, newest first. Optional filter by agentId. "
            + "Paged: 'limit' is capped at 1000 (default 500) and 'offset' skips that many rows. "
            + "A response holding exactly 'limit' entries may be truncated — request the next page to find out. "
            + "Human-in-the-loop approval-timeout schedules are excluded for non-admins by the query itself, "
            + "so they never occupy a slot in the page.")
    List<ScheduleConfiguration> readAllSchedules(@QueryParam("agentId") String agentId, @QueryParam("limit")
    @DefaultValue("500") int limit, @QueryParam("offset")
    @DefaultValue("0") int offset);

    @GET
    @Path("/{scheduleId}")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "Read a specific schedule by ID.")
    ScheduleConfiguration readSchedule(@PathParam("scheduleId") String scheduleId);

    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "Create a new schedule. Returns the created schedule with generated ID.")
    Response createSchedule(ScheduleConfiguration schedule);

    @PUT
    @Path("/{scheduleId}")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(description = "Update an existing schedule. Omitted metadata, tenantId and allowSelfScheduling keep their "
            + "stored values. enabled is ignored and always keeps its stored value — use /enable and /disable. While a run is "
            + "unresolved (firing, retrying or dead-lettered), the update keeps its due time, which names that run; the edited "
            + "cron or interval applies once the run completes or is resolved with /enable or /dismiss (/retry fires at once, and "
            + "the edited timing applies after it); an edited oneTimeAt is armed only by /enable. A RAG-ingestion schedule cannot be updated here (409 — change the source's cron on the knowledge "
            + "base); a team-cadence schedule requires EDIT on its group.")
    Response updateSchedule(@PathParam("scheduleId") String scheduleId, ScheduleConfiguration schedule);

    @DELETE
    @Path("/{scheduleId}")
    @Operation(description = "Delete a schedule.")
    Response deleteSchedule(@PathParam("scheduleId") String scheduleId);

    @POST
    @Path("/{scheduleId}/enable")
    @Operation(description = "Enable a schedule.")
    Response enableSchedule(@PathParam("scheduleId") String scheduleId);

    @POST
    @Path("/{scheduleId}/disable")
    @Operation(description = "Disable a schedule.")
    Response disableSchedule(@PathParam("scheduleId") String scheduleId);

    @POST
    @Path("/{scheduleId}/reset-conversation")
    @Operation(description = "Start over with a fresh persistent conversation: the schedule forgets its persistent conversation, "
            + "and the next fire creates a new one. The old conversation is ended when it is idle (READY, ERROR or interrupted); "
            + "one that is running or awaiting a human is left as it is. Use it when a persistent conversation has outgrown the "
            + "document limit and every fire fails. The schedule's own settings, schedule state and fire history are untouched. "
            + "An agent check-back that continues the conversation it was booked in is only detached, and only after a run "
            + "failed (retrying or dead-lettered) without reaching that conversation: the pointer goes, and the user's "
            + "conversation is left open as it is.")
    @APIResponse(responseCode = "200", description = "The schedule no longer points at a conversation. For an agent check-back "
            + "booked into a user's conversation, after a failed or dead-lettered run that did not reach it: the check-back "
            + "is detached and that conversation stays open.")
    @APIResponse(responseCode = "404", description = "No schedule with this id.")
    @APIResponse(responseCode = "409", description = "The schedule is firing, or a pending retry's turn is running or stored in "
            + "the conversation; reset it once that run is over. For an agent check-back booked into a user's conversation: "
            + "no run has failed, so that conversation is not the schedule's to reset; or the dead-lettered run's turn is "
            + "running or stored there, so the check-back cannot be detached (delete it instead).")
    Response resetPersistentConversation(@PathParam("scheduleId") String scheduleId);

    @POST
    @Path("/{scheduleId}/fire")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "Manually trigger a schedule fire immediately.")
    Response fireNow(@PathParam("scheduleId") String scheduleId);

    // --- Fire Log ---

    @GET
    @Path("/{scheduleId}/fires")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "Read fire history for a schedule, newest first. "
            + "'limit' must be > 0 and is capped at 500.")
    List<ScheduleFireLog> readFireLogs(@PathParam("scheduleId") String scheduleId, @QueryParam("limit")
    @DefaultValue("20") int limit);

    // --- Admin ---

    @GET
    @Path("/admin/failed")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "List all failed and dead-lettered fire logs across all schedules, newest first. "
            + "'limit' must be > 0 and is capped at 500.")
    List<ScheduleFireLog> readFailedFires(@QueryParam("limit")
    @DefaultValue("50") int limit);

    @POST
    @Path("/{scheduleId}/retry")
    @Operation(description = "Re-queue a dead-lettered schedule for another fire attempt.")
    Response retryDeadLetter(@PathParam("scheduleId") String scheduleId);

    @POST
    @Path("/{scheduleId}/dismiss")
    @Operation(description = "Reset a dead-lettered schedule to PENDING without immediate retry, re-armed at its next "
            + "regular fire (a one-shot with nothing left to fire is disabled). The enabled flag is not changed: a schedule "
            + "that was disabled stays disabled and does not fire until POST /{scheduleId}/enable. 409 if the schedule is "
            + "not dead-lettered.")
    @APIResponse(responseCode = "200",
                 description = "Dismissed: back to PENDING at its next regular fire. A disabled schedule stays disabled.")
    @APIResponse(responseCode = "404", description = "No schedule with this id.")
    @APIResponse(responseCode = "409",
                 description = "The schedule is not dead-lettered (it recovered, was requeued or is running) — nothing was changed.")
    Response dismissDeadLetter(@PathParam("scheduleId") String scheduleId);
}
