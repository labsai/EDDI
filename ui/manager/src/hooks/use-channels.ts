import { useQuery, useMutation, useQueryClient, useIsMutating } from "@tanstack/react-query";
import { useHasRole } from "@eddi/app-kit/hooks/use-auth";
import {
  getEnrichedChannelDescriptors,
  getAllEnrichedChannelDescriptors,
  getChannelDescriptors,
  getChannel,
  getChannelCurrentVersion,
  createChannel,
  updateChannel,
  deleteChannel,
  duplicateChannel,
  getEmailSenders,
  updateEmailSenders,
  getEmailRoles,
  updateEmailRoles,
  getAllHeldEmail,
  getHeldEmailPreview,
  decideHeldEmail,
  type HeldEmailDecision,
  type HeldEmailQueue,
  getEmailSendOut,
  getEmailPolicy,
  updateEmailSendOut,
  type ChannelIntegrationConfiguration,
  type EmailSendOutChange,
  type EmailSenderChange,
  type EmailRolesChange,
} from "@/lib/api/channels";

const CHANNELS_KEY = ["channels"] as const;

/**
 * The key of every mutation that writes a new version of an integration (a save,
 * a targeted email edit): the Mail control tab disables its other sections while
 * one is in flight, so a second apply cannot 409 against the first.
 */
export const CHANNEL_WRITE_KEY = ["channels", "write"] as const;

// ─── Channel Config Hooks ────────────────────────────────────────

export function useEnrichedChannelDescriptors(
  limit = 20,
  index = 0,
  filter = "",
  enabled = true,
) {
  return useQuery({
    queryKey: [...CHANNELS_KEY, "enriched", { limit, index, filter }],
    queryFn: () => getEnrichedChannelDescriptors(limit, index, filter),
    enabled,
  });
}

/** Every integration, all pages, with its config: for a picker of one type. */
export function useAllEnrichedChannelDescriptors(enabled = true) {
  return useQuery({
    queryKey: [...CHANNELS_KEY, "enriched", "all"],
    queryFn: getAllEnrichedChannelDescriptors,
    enabled,
  });
}

/**
 * The plain descriptors (no per-channel config read), for a page that only needs
 * the caller's level on one channel. `enabled` keeps it silent until the page knows
 * which version it shows.
 */
export function useChannelDescriptors(limit = 20, index = 0, filter = "", enabled = true) {
  return useQuery({
    queryKey: [...CHANNELS_KEY, "descriptors", { limit, index, filter }],
    queryFn: () => getChannelDescriptors(limit, index, filter),
    enabled,
  });
}

export function useChannel(id: string, version?: number, enabled = true) {
  return useQuery({
    queryKey: [...CHANNELS_KEY, id, version],
    queryFn: () => getChannel(id, version),
    enabled: enabled && !!id,
  });
}

/**
 * The channel's current version, for a link that names none. Keyed by the
 * navigation, so each navigation gets its own request: never an answer, or a
 * pending request, that belongs to an earlier one.
 */
export function useChannelCurrentVersion(id: string, navigationKey: string, enabled = true) {
  return useQuery({
    queryKey: [...CHANNELS_KEY, id, "currentversion", navigationKey],
    queryFn: () => getChannelCurrentVersion(id),
    enabled: enabled && !!id,
    // Always this navigation's answer, never a cached one: another editor may
    // have saved a newer version since.
    staleTime: 0,
    gcTime: 0,
    retry: false,
  });
}

export function useCreateChannel() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (config: ChannelIntegrationConfiguration) =>
      createChannel(config),
    onSuccess: () => {
      queryClient.invalidateQueries({ queryKey: CHANNELS_KEY });
    },
  });
}

export function useUpdateChannel() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationKey: CHANNEL_WRITE_KEY,
    mutationFn: ({
      id,
      version,
      config,
      confirmOpen,
    }: {
      id: string;
      version: number;
      config: ChannelIntegrationConfiguration;
      confirmOpen?: boolean;
    }) => updateChannel(id, version, config, confirmOpen ?? false),
    onSuccess: () => {
      queryClient.invalidateQueries({ queryKey: CHANNELS_KEY });
    },
  });
}

export function useDeleteChannel() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({
      id,
      version,
      permanent,
    }: {
      id: string;
      version: number;
      permanent?: boolean;
    }) => deleteChannel(id, version, permanent),
    onSuccess: () => {
      queryClient.invalidateQueries({ queryKey: CHANNELS_KEY });
    },
  });
}

export function useDuplicateChannel() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({ id, version }: { id: string; version: number }) =>
      duplicateChannel(id, version),
    onSuccess: () => {
      queryClient.invalidateQueries({ queryKey: CHANNELS_KEY });
    },
  });
}

// ─── Email sender lists ──────────────────────────────────────────

export function useEmailSenders(id: string, enabled = true) {
  return useQuery({
    queryKey: [...CHANNELS_KEY, id, "email-senders"],
    queryFn: () => getEmailSenders(id),
    enabled: !!id && enabled,
  });
}

/**
 * A targeted sender-list change. It writes a new version of the integration,
 * so every channel query is stale afterwards — including the document the
 * detail page was seeded from, which would otherwise write the old lists back
 * on its next save.
 */
const EMAIL_SENDERS_UPDATE_KEY = ["email-senders-update"] as const;

/** Whether a sender change for this integration is still being applied, even by an editor since unmounted. */
export function useIsApplyingEmailSenders(id: string): boolean {
  return (
    useIsMutating({
      mutationKey: EMAIL_SENDERS_UPDATE_KEY,
      predicate: (mutation) => (mutation.state.variables as { id?: string } | undefined)?.id === id,
    }) > 0
  );
}

export function useUpdateEmailSenders() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationKey: EMAIL_SENDERS_UPDATE_KEY,
    mutationFn: ({ id, change }: { id: string; change: EmailSenderChange }) => updateEmailSenders(id, change),
    onSettled: () => {
      queryClient.invalidateQueries({ queryKey: CHANNELS_KEY });
    },
  });
}

// ─── Email sender roles ──────────────────────────────────────────

export function useEmailRoles(id: string, enabled = true) {
  return useQuery({
    queryKey: [...CHANNELS_KEY, id, "email-roles"],
    queryFn: () => getEmailRoles(id),
    enabled: !!id && enabled,
  });
}

// ─── Email policy summary ────────────────────────────────────────

/**
 * The plain-words policy of an email integration. Keyed on the version the
 * page shows, so a section that stores a new version also refreshes the
 * summary (and the channel-store invalidation after every write covers the rest).
 */
export function useEmailPolicy(id: string, version: number | undefined, enabled = true) {
  return useQuery({
    queryKey: [...CHANNELS_KEY, id, "email-policy", version],
    queryFn: () => getEmailPolicy(id),
    enabled: !!id && enabled,
  });
}

// ─── Email send-out ──────────────────────────────────────────────

export function useEmailSendOut(id: string, enabled = true) {
  return useQuery({
    queryKey: [...CHANNELS_KEY, id, "email-send-out"],
    queryFn: () => getEmailSendOut(id),
    enabled: !!id && enabled,
  });
}

/** A targeted send-out change: a new version of the integration, as for the roles. */
export function useUpdateEmailSendOut() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationKey: CHANNEL_WRITE_KEY,
    mutationFn: ({ id, change }: { id: string; change: EmailSendOutChange }) => updateEmailSendOut(id, change),
    onSettled: () => {
      queryClient.invalidateQueries({ queryKey: CHANNELS_KEY });
    },
  });
}

/**
 * A targeted sender-role change: a new version of the integration, so every
 * channel query is stale afterwards (as for the sender lists).
 */
export function useUpdateEmailRoles() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationKey: CHANNEL_WRITE_KEY,
    mutationFn: ({ id, change }: { id: string; change: EmailRolesChange }) => updateEmailRoles(id, change),
    onSettled: () => {
      queryClient.invalidateQueries({ queryKey: CHANNELS_KEY });
    },
  });
}

// ─── Held mail ────────────────────────────────────────────────────

const HELD_EMAIL_KEY = ["held-email"] as const;

/**
 * The held mail of every email integration the caller may review, in one read
 * (an approver cannot list the integrations) — the approvals page lists it as
 * its own kind.
 */
export function useAllHeldEmail(enabled = true) {
  // Only the roles the endpoint admits ask at all; a refusal stops the polling.
  const isAdmin = useHasRole("eddi-admin");
  const isEditor = useHasRole("eddi-editor");
  const isApprover = useHasRole("eddi-approver");
  const query = useQuery({
    queryKey: [...HELD_EMAIL_KEY, "all"],
    queryFn: () => getAllHeldEmail(),
    enabled: enabled && (isAdmin || isEditor || isApprover),
    retry: false,
    // Only a refusal (401/403) stops the polling: a transient failure is retried
    // on the next tick, and shown meanwhile, never as an empty queue.
    refetchInterval: (q) => {
      const status = (q.state.error as { status?: number } | null)?.status;
      return status === 401 || status === 403 ? false : 30_000;
    },
  });
  const queues: HeldEmailQueue[] = query.data ?? [];
  return { queues, isLoading: query.isLoading, error: query.error, refetch: query.refetch };
}
export function useHeldEmailPreview(id: string, rowId: string, enabled = true) {
  return useQuery({
    queryKey: [...HELD_EMAIL_KEY, id, rowId, "preview"],
    queryFn: () => getHeldEmailPreview(id, rowId),
    enabled: !!id && !!rowId && enabled,
    retry: false,
    // Live, never cached: the mail is re-read each time the dialog opens.
    gcTime: 0,
    staleTime: 0,
  });
}

/** A held-mail decision; runAndAllow writes a new integration version too. */
export function useDecideHeldEmail() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({ id, rowId, decision, note }: { id: string; rowId: string; decision: HeldEmailDecision; note?: string }) =>
      decideHeldEmail(id, rowId, decision, note),
    onSettled: () => {
      queryClient.invalidateQueries({ queryKey: HELD_EMAIL_KEY });
      queryClient.invalidateQueries({ queryKey: CHANNELS_KEY });
    },
  });
}
