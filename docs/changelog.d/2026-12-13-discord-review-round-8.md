## Discord: review round 8 and main merge (2026-12-13)

**Repo:** EDDI · **Branch:** `feat/discord-d2`

- **Signing key.** An admitted interaction is answered only by a binding that still carries the
  public key that verified it: a router refresh that stored another key for the same application and
  channel no longer lets the interaction run against it (`DiscordInteractionHandler.sameBinding`).
- **Routing.** A group command whose text is only the trigger (`research:`) is refused with the help
  line before the thread is locked to the group. A group link that cannot be read (shared cache
  unreachable) refuses the command with the shared-state notice instead of locking the thread to the
  default agent. The active-thread limit (160006) is reported as the limit on group commands too.
- **Group threads.** A failed replacement start puts the previous discussion's link back. A link
  write that fails on the client after the server applied it is read back before the discussion is
  cancelled, and an unreadable link is not cancelled.
- **Delivery.** A first edit of the deferred message whose answer was lost is not edited again by
  the delivery-error notice (it goes out as a follow-up). A retried thread post that a rate limit
  refused falls back to the parent channel (`DiscordDeliveryException.isNotApplied`). An older
  answer that also reports zero capacity no longer shortens a newer exhaustion deadline.
- **Metrics.** `application_deauthorized` with `erasure_failed` and `erasure_unproven` is registered
  at zero at startup so the delivery panel sees the first occurrence.
- **Docs and UI.** The erasure runbook warns that the logged user id is unauthenticated and must be
  confirmed before the irreversible erasure; the thread intent, fallback audience, claim fencing,
  command cleanup, key repair, erasure log paths, `handled`/`busy` and `missing_header` semantics are
  corrected; the channel tool count is 13. The Discord fields mark required inputs and tie their
  hints to the inputs, and the setup panel remounts per integration and version.
- **Merge.** `origin/main` merged; the dashboard panels are re-added after main's email panel, the
  Kubernetes copies regenerated, the operator revision is main's plus one.
