import type { DreamConfig } from "@eddi/app-kit/lib/api/agents";

/** Whether the save would refuse the Dream settings (`AgentStore.validateUserMemoryConfig`). */
export function dreamTargetInvalid(dream: DreamConfig | null | undefined): boolean {
  const target = dream?.summarizeTargetEntries;
  // A fraction is not refused but cut off on save, which would store another number than the one typed.
  return target != null && !(Number.isInteger(target) && target >= 1);
}

/** Whether the minimum entry count holds a fraction, which the save would cut off. */
export function dreamMinEntriesInvalid(dream: DreamConfig | null | undefined): boolean {
  return dream?.summarizeMinEntries != null && !Number.isInteger(dream.summarizeMinEntries);
}
