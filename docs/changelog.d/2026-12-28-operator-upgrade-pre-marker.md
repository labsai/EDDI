## A Platform Operator set up by EDDI 6.5 or earlier can be upgraded again (2026-12-28)

**Repo:** EDDI, `ui/manager` — **Branch:** `fix/operator-upgrade-pre-marker`

**The problem.** Since 6.6 the Manager trusts the registered operator only when its descriptor carries the
operator marker and its approval gate is verified. 6.5 and earlier never wrote the marker, so after an update
their operator showed as "could not be verified", with no chat and no Upgrade button, although the upgrade is
what would have added the marker. The upgrade guide said the Manager offers it.

**What changed**

- `operator-trust.ts` reports such an operator as `untrusted` with `preMarker: true`. The operator page then
  shows a plain "upgrade to keep using it" panel and the upgrade notice. The upgrade retires the old agent and
  hands its vault grant on, like any other. Chat, history, redeploy, the probes and removal still need a
  trusted operator. A paused one gets an Upgrade button that opens the pre-filled form.
- `isPreMarkerOperator` (`operator-discovery.ts`) decides, and only when the marker is the sole failure: the
  recorded revision is from before the marker (`OPERATOR_MARKER_SINCE_REVISION`), the agent is named as an
  operator, its gate is verified, and its current tools call an address this EDDI or this page reports.
- Real-upgrade E2E: besides the previous release it now upgrades from 6.5.0 (no marker), 6.6.0 and 6.7.0
  (trimmed instructions), pinned in `e2e/operator/older-releases.json`. The model stub also speaks Ollama's
  protocol, because 6.5.0 has no `openai-compatible` provider. A new `operator-oidc-upgrade` tier upgrades the
  previous release's operator under Keycloak and checks that its tool calls still run as the signed-in user.
- [upgrading-from-6.5.md](../upgrading-from-6.5.md) says what 6.6.0 to 6.7.1 do with such an operator
  (Reconfigure, then delete the old agent) and what later releases do.

**Decisions**

- The trust check is not loosened: an unmarked agent is still never chatted with. `platform.operator` is a
  variable and can name any agent, so its own `apiBaseUrl` does not count as proof that the agent's tools
  target this instance. An operator pointed at a hand-typed address is therefore not recognised, and is
  replaced with Reconfigure.
- The prompt, the allow-list and the gate are unchanged, so there is no revision note.
- The older releases in the E2E are fixed, unlike `previous-release.json`: each stands for a kind of operator.
