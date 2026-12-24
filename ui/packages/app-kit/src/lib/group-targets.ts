import type { DynamicAgentConfig } from "./api/groups";

/** Backend `DynamicAgentConfig.MAX_ALLOWED_GROUP_TARGETS`, refused above it at save. */
export const MAX_ALLOWED_GROUP_TARGETS = 50;

/** Whether members may delegate at all: without both switches the target list has no effect. */
export function delegationEnabled(dynamic: Pick<DynamicAgentConfig, "enabled" | "allowDelegation"> | null | undefined): boolean {
  return dynamic?.enabled === true && dynamic.allowDelegation === true;
}

/**
 * The block with a new list of teams its members may start
 * (`delegate_to_group`). An empty list removes the key: absent and empty both
 * mean "none, and the tool is not offered".
 */
export function withGroupTargets<T extends object>(dynamic: T, targets: readonly string[]): T {
  const next = { ...dynamic } as T & { allowedGroupTargets?: string[] | null };
  if (targets.length === 0) delete next.allowedGroupTargets;
  else next.allowedGroupTargets = [...targets];
  return next;
}
