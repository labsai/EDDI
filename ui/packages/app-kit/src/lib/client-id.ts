/**
 * A unique id for something that lives only in this browser: a wizard slot, a
 * saved template, a list row.
 *
 * `crypto.randomUUID` exists only in a secure context (HTTPS or localhost), and
 * EDDI is often served over plain http from an internal host name, where the
 * bare call throws `TypeError: crypto.randomUUID is not a function` — inside a
 * click handler it silently did nothing, inside an effect it took the page
 * down. Never use it for anything that must be unguessable: the fallback is
 * unique, not secret.
 */
let sequence = 0;

export function clientId(prefix = "id"): string {
  const uuid = globalThis.crypto?.randomUUID?.();
  if (uuid) return uuid;
  sequence += 1;
  return `${prefix}-${Date.now().toString(36)}-${sequence.toString(36)}-${Math.random().toString(36).slice(2, 10)}`;
}
