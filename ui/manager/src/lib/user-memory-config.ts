import type { DreamConfig } from "@eddi/app-kit/lib/api/agents";

/** Whether the save would refuse the Dream settings (`AgentStore.validateUserMemoryConfig`). */
export function dreamTargetInvalid(dream: DreamConfig | null | undefined): boolean {
  return dream?.summarizeTargetEntries != null && !(dream.summarizeTargetEntries >= 1);
}
