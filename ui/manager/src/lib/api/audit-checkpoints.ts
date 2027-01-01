import { api } from "@eddi/app-kit/lib/api-client";

/** The fields of `AuditCheckpoint` the Manager shows. */
export interface AuditCheckpoint {
  number: number;
  /** How many ledger entries it covers. */
  leafCount: number;
  /** Epoch milliseconds. */
  createdAt: number;
}

/**
 * What one publication sink has done, as far as the node that answered knows
 * (`AuditCheckpointPublisher.SinkStatus`). Null fields are absent on the wire.
 */
export interface CheckpointSinkStatus {
  /** `log` or `webhook`. */
  sink: string;
  enabled: boolean;
  lastDeliveredNumber?: number | null;
  /** Epoch milliseconds. */
  lastDeliveredAt?: number | null;
  /** The last failure, cleared by the next success. */
  lastProblem?: string | null;
  lastProblemAt?: number | null;
}

/** `IRestAuditCheckpoints.StatusView`, without the public keys. */
export interface AuditCheckpointStatus {
  enabled: boolean;
  intervalSeconds: number;
  /** How many checkpoints are stored. */
  checkpoints: number;
  latest?: AuditCheckpoint | null;
  publications: CheckpointSinkStatus[];
}

/** Whether the ledger is sealed with signed checkpoints. eddi-admin only. */
export function getAuditCheckpointStatus(): Promise<AuditCheckpointStatus> {
  return api.get<AuditCheckpointStatus>("/auditstore/checkpoints/status");
}
