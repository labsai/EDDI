import { useState, useEffect, useCallback, useMemo } from "react";
import { useTranslation } from "react-i18next";
import { useNavigate } from "react-router-dom";
import { X } from "lucide-react";
import { toast } from "sonner";
import { getErrorMessage } from "@eddi/app-kit/lib/api-client";
import { useCreateResource } from "@/hooks/use-resources";
import { initialResourceBody, needsServerUrl, serverUrlProblem } from "@/lib/resource-create";

/** Backend pattern for snippet names: lowercase letters, digits, underscores only */
const SNIPPET_NAME_PATTERN = /^[a-z0-9_]+$/;

interface CreateResourceDialogProps {
  open: boolean;
  onClose: () => void;
  typeSlug: string;
  typeName: string;
  /** Optional workflow name to use as default name prefix */
  workflowName?: string;
}

export function CreateResourceDialog({
  open,
  onClose,
  typeSlug,
  typeName,
  workflowName,
}: CreateResourceDialogProps) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const createMutation = useCreateResource(typeSlug);
  const isSnippet = typeSlug === "snippets";
  // A store that validates on create cannot take an empty document: the MCP
  // store refuses one without a server address, so it is asked for here.
  const asksServerUrl = needsServerUrl(typeSlug);

  const defaultName = useMemo(() => {
    if (isSnippet) {
      // Snippet names must match [a-z0-9_]+ — generate a compliant default
      const base = workflowName
        ? workflowName.toLowerCase().replace(/[^a-z0-9_]/g, "_").replace(/_+/g, "_").replace(/^_|_$/g, "")
        : "new_snippet";
      return base || "new_snippet";
    }
    return workflowName
      ? `${workflowName} — ${typeName}`
      : `${t("common.new", "New")} ${typeName}`;
  }, [isSnippet, workflowName, typeName, t]);

  const [name, setName] = useState(defaultName);
  const [description, setDescription] = useState("");
  const [serverUrl, setServerUrl] = useState("");
  // Chosen here because the server fixes it at creation.
  const isKnowledgeBase = typeSlug === "rag";
  const [ownerOnly, setOwnerOnly] = useState(false);
  const serverUrlError = asksServerUrl ? serverUrlProblem(serverUrl) : null;

  // Client-side validation for snippet names
  const snippetNameError = useMemo(() => {
    if (!isSnippet) return "";
    const trimmed = name.trim();
    if (!trimmed) return t("resources.snippetNameRequired", "Snippet name is required.");
    if (!SNIPPET_NAME_PATTERN.test(trimmed)) {
      return t("resources.snippetNameInvalid", "Only lowercase letters (a-z), digits (0-9), and underscores (_) are allowed.");
    }
    return "";
  }, [isSnippet, name, t]);

  // Reset form fields when the dialog opens (handles stale default name)
  useEffect(() => {
    if (open) {
      setName(defaultName);
      setDescription("");
      setServerUrl("");
      setOwnerOnly(false);
    }
  }, [open, defaultName]);

  // Close on Escape
  useEffect(() => {
    if (!open) return;
    function handleKeyDown(e: KeyboardEvent) {
      if (e.key === "Escape") onClose();
    }
    document.addEventListener("keydown", handleKeyDown);
    return () => document.removeEventListener("keydown", handleKeyDown);
  }, [open, onClose]);

  const handleSubmit = useCallback(
    async (e: React.FormEvent) => {
      e.preventDefault();
      if (snippetNameError || serverUrlError) return;
      try {
        // Snippets and test suites carry their name in the document, and an
        // MCP configuration its server address: each store validates on create.
        const body = initialResourceBody(typeSlug, {
          name,
          description,
          mcpServerUrl: serverUrl,
          ownerOnly,
        });

        const result = await createMutation.mutateAsync({
          body,
          name: name.trim() || undefined,
          description: description.trim() || undefined,
        });
        toast.success(
          t("resources.createSuccess", {
            type: typeName,
            defaultValue: `${typeName} created successfully`,
          })
        );
        onClose();
        // Navigate to the new resource detail page
        if (result.location) {
          const parts = result.location.split("/");
          const lastPart = parts[parts.length - 1] ?? "";
          const id = lastPart.split("?")[0];
          if (id) {
            navigate(`/manage/resources/${typeSlug}/${id}`);
          }
        }
      } catch (err) {
        toast.error(getErrorMessage(err));
      }
    },
    [createMutation, name, description, serverUrl, ownerOnly, typeName, typeSlug, navigate, onClose, t, snippetNameError, serverUrlError]
  );

  if (!open) return null;

  return (
    <>
      {/* Backdrop */}
      <div
        className="fixed inset-0 z-50 bg-black/50 backdrop-blur-sm"
        onClick={onClose}
        data-testid="create-resource-backdrop"
      />

      {/* Dialog */}
      <div className="fixed inset-0 z-50 flex items-center justify-center p-4">
        <div
          className="w-full max-w-md rounded-xl border bg-card p-6 shadow-2xl"
          onClick={(e) => e.stopPropagation()}
          data-testid="create-resource-dialog"
        >
          {/* Header */}
          <div className="flex items-center justify-between">
            <h2 className="text-lg font-semibold text-foreground">
              {t("resources.createTitle", {
                type: typeName,
                defaultValue: `Create ${typeName}`,
              })}
            </h2>
            <button
              aria-label={t("common.close", "Close")}
              onClick={onClose}
              className="rounded-md p-1 text-muted-foreground hover:bg-secondary hover:text-foreground"
              data-testid="create-resource-close"
            >
              <X className="h-5 w-5" />
            </button>
          </div>

          {/* Form */}
          <form onSubmit={handleSubmit} className="mt-6 space-y-4">
            <div>
              <label
                htmlFor="resource-name"
                className="mb-1.5 block text-sm font-medium text-foreground"
              >
                {t("common.name", "Name")}
              </label>
              <input
                id="resource-name"
                type="text"
                value={name}
                onChange={(e) => {
                  if (isSnippet) {
                    // Auto-sanitize: lowercase + replace invalid chars with underscores
                    setName(e.target.value.toLowerCase().replace(/[^a-z0-9_]/g, "_"));
                  } else {
                    setName(e.target.value);
                  }
                }}
                placeholder={isSnippet ? "e.g. cautious_mode" : `My ${typeName}`}
                className={`w-full rounded-lg border bg-background px-3 py-2 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring ${
                  snippetNameError ? "border-destructive focus:ring-destructive" : "border-input"
                }`}
                autoFocus
                data-testid="resource-name-input"
              />
              {snippetNameError && (
                <p className="mt-1 text-xs text-destructive">{snippetNameError}</p>
              )}
              {isSnippet && !snippetNameError && name.trim() && (
                <p className="mt-1 text-[11px] text-muted-foreground font-mono">
                  {t("snippetEditor.usageHint", "Usage:")}{" "}
                  <code className="rounded bg-primary/10 px-1 py-0.5 text-primary">
                    {"{{"}<wbr />snippets.{name.trim()}{"}}"}
                  </code>
                </p>
              )}
            </div>

            {asksServerUrl && (
              <div>
                <label
                  htmlFor="resource-server-url"
                  className="mb-1.5 block text-sm font-medium text-foreground"
                >
                  {t("mcpcallsEditor.serverUrl", "MCP Server URL")}
                </label>
                <input
                  id="resource-server-url"
                  type="url"
                  value={serverUrl}
                  onChange={(e) => setServerUrl(e.target.value)}
                  placeholder="http://localhost:7070/mcp"
                  aria-invalid={serverUrlError === "scheme"}
                  aria-describedby="resource-server-url-hint"
                  className={`w-full rounded-lg border bg-background px-3 py-2 font-mono text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring ${
                    serverUrlError === "scheme" ? "border-destructive focus:ring-destructive" : "border-input"
                  }`}
                  data-testid="resource-server-url-input"
                />
                <p
                  id="resource-server-url-hint"
                  className={`mt-1 text-xs ${
                    serverUrlError === "scheme" ? "text-destructive" : "text-muted-foreground"
                  }`}
                  data-testid="resource-server-url-hint"
                >
                  {t(
                    "resources.mcpServerUrlHint",
                    "The MCP server's address, starting with http:// or https://. An MCP configuration cannot be created without it."
                  )}
                </p>
              </div>
            )}

            <div>
              <label
                htmlFor="resource-description"
                className="mb-1.5 block text-sm font-medium text-foreground"
              >
                {t("common.description", "Description")}
              </label>
              <textarea
                id="resource-description"
                value={description}
                onChange={(e) => setDescription(e.target.value)}
                placeholder={t(
                  "resources.descriptionPlaceholder",
                  "Describe this {{type}} configuration...",
                  { type: typeName.toLowerCase() }
                )}
                rows={3}
                className="w-full rounded-lg border border-input bg-background px-3 py-2 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring resize-none"
                data-testid="resource-description-input"
              />
            </div>

            {isKnowledgeBase && (
              <label className="flex items-start gap-2 text-sm text-foreground">
                <input
                  type="checkbox"
                  checked={ownerOnly}
                  onChange={(e) => setOwnerOnly(e.target.checked)}
                  className="mt-0.5"
                  data-testid="resource-owner-only"
                />
                <span>
                  {t("resources.ragOwnerOnly", "Only I can get answers from it")}
                  <span className="mt-0.5 block text-xs text-muted-foreground">
                    {t(
                      "resources.ragOwnerOnlyHint",
                      "Needed to read your own OneDrive. This cannot be changed later.",
                    )}
                  </span>
                </span>
              </label>
            )}

            {/* Error */}
            {createMutation.isError && (
              <p className="text-sm text-destructive" data-testid="create-resource-error">
                {getErrorMessage(createMutation.error)}
              </p>
            )}

            {/* Actions */}
            <div className="flex justify-end gap-2 pt-2">
              <button
                type="button"
                onClick={onClose}
                className="rounded-lg px-4 py-2 text-sm font-medium text-muted-foreground hover:bg-secondary transition-colors"
              >
                {t("common.cancel")}
              </button>
              <button
                type="submit"
                disabled={createMutation.isPending || !!snippetNameError || !!serverUrlError}
                className="rounded-lg bg-primary px-4 py-2 text-sm font-medium text-primary-foreground transition-colors hover:bg-primary/90 disabled:cursor-not-allowed disabled:opacity-50"
                data-testid="create-resource-submit"
              >
                {createMutation.isPending
                  ? t("common.loading")
                  : t("common.create")}
              </button>
            </div>
          </form>
        </div>
      </div>
    </>
  );
}
