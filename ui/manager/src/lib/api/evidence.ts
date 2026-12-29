/** Read side of `IRestGroupEvidence`; the shapes are the backend's `EvidenceSheet`. */
import { api } from "@eddi/app-kit/lib/api-client";
import { seg } from "@eddi/app-kit/lib/api/path-segment";

export interface EvidenceSource {
  url?: string | null;
  reference?: string | null;
  publisher?: string | null;
  kind?: string | null;
  publishedAt?: string | null;
  excerpt?: string | null;
}

export interface EvidenceClaim {
  id: string;
  text: string;
  status: string;
  sources?: EvidenceSource[];
  note?: string | null;
}

export interface EvidenceUsage {
  groupId: string;
  reference?: string | null;
  claimIds?: string[];
  at?: string | null;
}

export interface EvidenceSheet {
  id: string;
  ownerGroupId: string;
  title: string;
  status: string;
  version: number;
  updatedAt?: string | null;
  claims?: EvidenceClaim[];
  usages?: EvidenceUsage[];
}

/** The sheets the group owns, claims included. */
export function getEvidenceSheets(groupId: string): Promise<EvidenceSheet[]> {
  return api.get<EvidenceSheet[]>(`/groupstore/groups/${seg(groupId)}/evidence`);
}
