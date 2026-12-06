## fix(schedule): deleting, resetting or editing an agent check-back never ends the user's conversation (2026-12-04)

**Repo:** EDDI (`fix/schedule-check-back-markers`)

Follow-ups of #1467 (`fix/schedule-and-alert-defects`) that were committed locally on 2026-12-02 but never pushed before that PR merged. The two code commits are recovered from their surviving git objects and carried onto the current `main`; the conflicts were with #1467's later rework of the reset path (`clearPersistentConversation`, the `409` while a fire may still land) and of `endPersistentConversation` (the end now runs in the conversation's turn order).

### What changed and why

- **Deleting or resetting an agent check-back never ends the user's conversation.** A check-back booked with `schedule_followup` (default target `conversation`) stores the booker's own conversation as its `persistentConversationId`; deleting it through REST, the Manager or MCP queued that live chat's end. `ScheduleFireExecutor.endPersistentConversation` now leaves alone the conversation a check-back was booked into (`FollowUpTools.continuesBookersConversation`: metadata `followupType: agent_followup` and the id still equal to the booked `conversationId`, or no booked id recorded), and `POST …/reset-conversation` answers `409` for such a schedule instead of detaching it. A check-back the fire path has since moved to a conversation of its own (a rollover) is treated like any other schedule. Tests in `ScheduleFireExecutorTest` and `RestScheduleStoreTest`; [`scheduling.md`](../scheduling.md) says so.
- **An update keeps a check-back's markers.** A `PUT` whose body brings its own `metadata` used to replace the stored markers, so an edit could strip `followupType`, `bookedByAgentId` and `conversationId`: the check-back then vanished from `list_followups` / `cancel_followup` and a later delete ended the user's chat again. `RestScheduleStore.carryOverNonEditableFields` now keeps the stored check-back markers (`FollowUpTools.carryCheckBackMarkers`) while the rest of the edit applies. Test in `RestScheduleStoreTest`.
- **An update keeps a check-back's email origin taint, and cannot add one.** #1498 marks a check-back booked by a mail-started turn with `metadata.turnOrigin: email` (`TurnOrigin.CONTEXT_KEY`), which `ScheduleFireExecutor` reads to taint every fire. `carryCheckBackMarkers` did not carry that key, so a `PUT` replacing the metadata dropped it and the check-back's fires escaped the escalation guard. The key is now one of the carried markers and mirrors the stored row exactly: a stored taint survives a body with other metadata, `{}` or `null`, and a body cannot overwrite it (`web`, an empty string, `null`) nor forge one onto a check-back an untainted turn booked — only the booking turn decides it, as on create. Tests in `RestScheduleStoreTest`; [`scheduling.md`](../scheduling.md) and [`email-integration.md`](../email-integration.md#a-mail-cannot-change-its-own-rules) say so.

### Design decisions

- The check-back test fails safe: a check-back marker with no recorded conversation counts as booked into the one it points at, so it is never ended.
- The original commit also made the give-up log of a persistent fire say when there was no running turn to cancel. `main` already does this since #1467's turn-scoped cancel, so that part was dropped.

### Left for a decision

- **A check-back booked into the user's conversation is still subject to the persistent rollover.** With `eddi.schedule.persistent-conversation-max-steps` set, a fire that finds that conversation at the limit and idle ends it (`ScheduleFireExecutor.rollOverIfDue`) and continues in a new one: the user's chat is ended by a schedule that did not create it. Exempting check-backs, or refusing the fire instead, is a behaviour choice, so it is recorded here rather than changed.
