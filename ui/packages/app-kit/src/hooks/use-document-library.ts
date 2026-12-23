import { useMemo } from "react";
import { useInfiniteQuery, useMutation, useQuery, useQueryClient, type QueryClient } from "@tanstack/react-query";
import { isApiError } from "../lib/api-client";
import { listAttachments } from "../lib/api/attachments";
import {
  addLibraryDocument,
  getTeamLibrarySettings,
  listLibraryDocuments,
  listRemovedDocuments,
  moveLibraryDocument,
  removeLibraryDocument,
  restoreLibraryDocument,
  updateTeamLibrarySettings,
  type AddLibraryDocumentRequest,
  type LibraryDocument,
  type LibraryQuery,
  type TeamLibrarySettings,
} from "../lib/api/document-library";
import { getWorkspaceInfo, searchDirectory, type SpaceInfo } from "../lib/api/workspaces";

export const documentLibraryKeys = {
  all: ["document-library"] as const,
  documents: ["document-library", "documents"] as const,
  available: ["document-library", "available"] as const,
  list: (q: LibraryQuery, removed: boolean) =>
    ["document-library", "documents", q.team, q.scope ?? null, q.query?.trim() ?? "", removed] as const,
  settings: (spaceId: string) => ["document-library", "settings", spaceId] as const,
};

/** The key the Manager's attachments list uses for the same data. */
export const conversationFilesKey = (conversationId: string) => ["conversation-attachments", conversationId] as const;

/** A refusal is an answer; only a hiccup is worth another try. */
function retryTransient(failures: number, error: unknown): boolean {
  if (isApiError(error) && error.status >= 400 && error.status < 500) return false;
  return failures < 1;
}

/** The active documents of one library, page by page. */
export function useLibraryDocuments(query: LibraryQuery, enabled = true) {
  return useInfiniteQuery({
    queryKey: documentLibraryKeys.list(query, false),
    queryFn: ({ pageParam }) => listLibraryDocuments(query, { offset: pageParam }),
    initialPageParam: 0,
    getNextPageParam: (last) => {
      const next = last.offset + last.items.length;
      return last.items.length > 0 && next < last.total ? next : undefined;
    },
    enabled,
    retry: retryTransient,
  });
}

/**
 * Whether the caller has a document library at all (the API answers 404 without
 * sign-in). False until known, so nothing offers a save that cannot work.
 */
export function useLibraryAvailable(): boolean {
  const { isSuccess } = useQuery({
    queryKey: documentLibraryKeys.available,
    queryFn: () => listLibraryDocuments({ team: null }, { limit: 1 }),
    staleTime: 5 * 60 * 1000,
    retry: retryTransient,
    refetchOnWindowFocus: false,
  });
  return isSuccess;
}

/** The removed documents the caller may restore. */
export function useRemovedDocuments(query: LibraryQuery, enabled = true) {
  return useQuery({
    queryKey: documentLibraryKeys.list(query, true),
    queryFn: () => listRemovedDocuments(query),
    enabled,
    retry: retryTransient,
  });
}

function refreshDocuments(queryClient: QueryClient) {
  return queryClient.invalidateQueries({ queryKey: documentLibraryKeys.documents });
}

export function useRemoveLibraryDocument() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (doc: LibraryDocument) => removeLibraryDocument(doc.ref, doc.team),
    onSettled: () => refreshDocuments(queryClient),
  });
}

export function useRestoreLibraryDocument() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (doc: LibraryDocument) => restoreLibraryDocument(doc.ref, doc.team),
    onSettled: () => refreshDocuments(queryClient),
  });
}

export function useMoveLibraryDocument() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({ doc, toTeam }: { doc: LibraryDocument; toTeam: string }) =>
      moveLibraryDocument(doc.ref, doc.team ?? "", toTeam),
    onSettled: () => refreshDocuments(queryClient),
  });
}

/** Saves a chat's file. It leaves the chat's file list, so that is read again too. */
export function useAddLibraryDocument() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (request: AddLibraryDocumentRequest) => addLibraryDocument(request),
    onSettled: (_data, _error, request) =>
      Promise.all([
        refreshDocuments(queryClient),
        queryClient.invalidateQueries({ queryKey: conversationFilesKey(request.conversationId) }),
      ]),
  });
}

/** A file of a conversation that is not in a library yet. */
export interface ConversationFile {
  storageRef: string;
  fileName: string;
  mimeType?: string;
  sizeBytes?: number;
}

/** The files of one of the caller's conversations that can still be saved. */
export function useConversationFiles(conversationId: string | null | undefined) {
  return useQuery({
    queryKey: conversationFilesKey(conversationId ?? ""),
    enabled: !!conversationId,
    queryFn: async (): Promise<ConversationFile[]> =>
      (await listAttachments(conversationId!)).map((a) => ({
        storageRef: a.storageRef,
        fileName: a.filename || a.storageRef,
        mimeType: a.mimeType,
        sizeBytes: a.sizeBytes,
      })),
  });
}

const NO_TEAMS: SpaceInfo[] = [];

/**
 * The team spaces the caller belongs to. Empty with workspaces off, which is
 * also when no team library exists.
 */
export function useMyTeams(): { teams: SpaceInfo[]; enforced: boolean; isLoading: boolean; error: unknown } {
  const { data, isLoading, error } = useQuery({
    queryKey: ["workspaces", "info"],
    queryFn: getWorkspaceInfo,
    staleTime: 5 * 60 * 1000,
    retry: 1,
    refetchOnWindowFocus: false,
  });
  const teams = useMemo(
    () => (data?.enabled ? data.spaces.filter((s) => s.kind === "team") : NO_TEAMS),
    [data],
  );
  return { teams, enforced: data?.enabled === true, isLoading, error };
}

/**
 * The caller's teams, where this deployment has team libraries. Workspaces can
 * be on while team libraries are off (the default), and nothing but a team's
 * listing tells: it answers 404 to a member only when they are off. One switch
 * covers every team, so the first one answers for all. When the answer cannot
 * be had, the teams are offered and the library explains itself.
 */
export function useLibraryTeams(): { teams: SpaceInfo[]; isLoading: boolean } {
  const { teams, isLoading } = useMyTeams();
  const first = teams[0]?.id ?? null;
  const probe = useQuery({
    queryKey: [...documentLibraryKeys.available, first],
    queryFn: () => listLibraryDocuments({ team: first }, { limit: 1 }),
    enabled: first !== null,
    staleTime: 5 * 60 * 1000,
    retry: retryTransient,
    refetchOnWindowFocus: false,
  });
  const off = isApiError(probe.error) && probe.error.status === 404;
  const pending = isLoading || (first !== null && probe.isPending);
  return { teams: pending || off ? NO_TEAMS : teams, isLoading: pending };
}

/** Teams by name, beyond the caller's own (administrators and editors only). */
export function useTeamSearch(query: string, enabled: boolean) {
  return useQuery({
    queryKey: ["workspaces", "directory", "teams", query],
    queryFn: async () => (await searchDirectory(query, 20)).filter((m) => m.kind === "team"),
    enabled: enabled && query.trim().length > 0,
    staleTime: 30_000,
    retry: false,
  });
}

export function useTeamLibrarySettings(spaceId: string | null, enabled = true) {
  return useQuery({
    queryKey: documentLibraryKeys.settings(spaceId ?? ""),
    queryFn: () => getTeamLibrarySettings(spaceId!),
    enabled: enabled && !!spaceId,
    retry: retryTransient,
  });
}

export function useUpdateTeamLibrarySettings(spaceId: string) {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (settings: TeamLibrarySettings) => updateTeamLibrarySettings(spaceId, settings),
    onSuccess: (view) => queryClient.setQueryData(documentLibraryKeys.settings(spaceId), view),
  });
}
