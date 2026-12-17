import { useState, useCallback, useEffect, useId } from "react";
import { useTranslation } from "react-i18next";
import {
  Plus,
  X,
  RefreshCw,
  ArrowLeft,
  FilePlus,
  FolderSearch,
} from "lucide-react";
import { toast } from "sonner";
import { getErrorMessage } from "@eddi/app-kit/lib/api-client";
import { useExtensionTypes } from "@/hooks/use-extensions-store";
import {
  getExtensionIcon,
  getExtensionLabel,
  getResourceSlugForExtension,
  sortExtensionTypes,
} from "@eddi/app-kit/lib/api/extensions";
import type { ExtensionDescriptor } from "@eddi/app-kit/lib/api/extensions";
import {
  getResourceType,
  getResourceDescriptors,
  createResource,
  type ResourceTypeConfig,
} from "@eddi/app-kit/lib/api/resources";
import { parseResourceUri } from "@eddi/app-kit/lib/api/agents";
import { updateDescriptor } from "@eddi/app-kit/lib/api/descriptors";
import { initialResourceBody, needsServerUrl, serverUrlProblem } from "@/lib/resource-create";

/** How many existing configs the picker lists at once; the search reaches the rest. */
const EXISTING_LIMIT = 200;
/** Wait for typing to pause before asking the server. */
const SEARCH_DEBOUNCE_MS = 250;

/** Build an eddi:// resource URI from resource type, ID, and version */
function buildEddiUri(rt: ResourceTypeConfig, id: string, version: number): string {
  // Extension type slug → eddi host mapping
  const slugToHost: Record<string, string> = {
    dictionary: "ai.labs.dictionary",
    rules: "ai.labs.rules",
    apicalls: "ai.labs.apicalls",
    llm: "ai.labs.llm",
    output: "ai.labs.output",
    propertysetter: "ai.labs.property",
    mcpcalls: "ai.labs.mcpcalls",
  };
  const host = slugToHost[rt.slug] ?? `ai.labs.${rt.slug}`;
  return `eddi://${host}/${rt.store}/${rt.plural}/${id}?version=${version}`;
}

export interface AddExtensionResult {
  descriptor: ExtensionDescriptor;
  configUri?: string; // eddi:// URI if resource was created/selected
  /**
   * Set when this call just CREATED the resource (rather than picking an
   * existing one). The new resource exists on the server even though the step
   * referencing it only exists in unsaved workflow state, so the caller can
   * offer to remove it again if that state is discarded.
   */
  created?: { resourceType: ResourceTypeConfig; id: string; version: number; name: string };
}

export interface AddExtensionDialogProps {
  open: boolean;
  onClose: () => void;
  onSelect: (result: AddExtensionResult) => void;
}

type Step = "pick-type" | "pick-resource";

interface ResourceDescItem {
  id: string;
  version: number;
  name: string;
  lastModifiedOn?: number;
  resource: string;
}

/**
 * Two-step dialog for adding an extension to the workflow pipeline.
 *
 * Step 1: Pick the extension type (Parser, Rules, LLM, etc.)
 * Step 2: For types with a resource store, choose "Create New" or "Use Existing"
 *         Types without a store (Parser, Output Template) skip step 2.
 */
export function AddExtensionDialog({
  open,
  onClose,
  onSelect,
}: AddExtensionDialogProps) {
  const { t } = useTranslation();
  const [filter, setFilter] = useState("");
  const { data: extensionTypes, isLoading } = useExtensionTypes();

  const [step, setStep] = useState<Step>("pick-type");
  const [selectedType, setSelectedType] = useState<ExtensionDescriptor | null>(null);
  const [resourceType, setResourceType] = useState<ResourceTypeConfig | null>(null);
  const [existingResources, setExistingResources] = useState<ResourceDescItem[]>([]);
  const [loadingResources, setLoadingResources] = useState(false);
  const [creatingResource, setCreatingResource] = useState(false);
  const [newName, setNewName] = useState("");
  const [newServerUrl, setNewServerUrl] = useState("");
  /** Search over the existing configs, sent to the server as its `filter`. */
  const [existingFilter, setExistingFilter] = useState("");
  /** The picked type has existing configs: the search box stays, whatever a search finds. */
  const [hasExisting, setHasExisting] = useState(false);
  const nameInputId = useId();
  const serverUrlInputId = useId();
  // The MCP store validates on create and refuses a config without a server
  // address, so "Create new" asks for it instead of posting an empty document.
  const asksServerUrl = !!resourceType && needsServerUrl(resourceType.slug);
  const serverUrlError = asksServerUrl ? serverUrlProblem(newServerUrl) : null;
  const canCreate = !!newName.trim() && !serverUrlError;

  const resetDialog = useCallback(() => {
    setStep("pick-type");
    setSelectedType(null);
    setResourceType(null);
    setExistingResources([]);
    setFilter("");
    setLoadingResources(false);
    setCreatingResource(false);
    setNewName("");
    setNewServerUrl("");
    setExistingFilter("");
    setHasExisting(false);
  }, []);

  const handleClose = useCallback(() => {
    resetDialog();
    onClose();
  }, [onClose, resetDialog]);

  // Esc key closes the dialog
  useEffect(() => {
    if (!open) return;
    function handleKeyDown(e: KeyboardEvent) {
      if (e.key === "Escape") handleClose();
    }
    window.addEventListener("keydown", handleKeyDown);
    return () => window.removeEventListener("keydown", handleKeyDown);
  }, [open, handleClose]);

  // Step 1: User picks an extension type
  const handlePickType = useCallback(
    async (descriptor: ExtensionDescriptor) => {
      const resourceSlug = getResourceSlugForExtension(descriptor.type);

      if (!resourceSlug) {
        // No resource store (e.g. parser, output.template) — add directly
        onSelect({ descriptor });
        handleClose();
        return;
      }

      const rt = getResourceType(resourceSlug);
      if (!rt) {
        // Fallback: add without config URI
        onSelect({ descriptor });
        handleClose();
        return;
      }

      // Move to step 2: pick resource
      setSelectedType(descriptor);
      setResourceType(rt);
      setStep("pick-resource");

      // The existing configs are listed by the effect below.
      setExistingFilter("");
      setHasExisting(false);
    },
    [onSelect, handleClose]
  );

  // The existing configs of the picked type, newest first. Only the first
  // EXISTING_LIMIT are listed; anything older is found through the search box,
  // which the server applies to the whole store (name, description, id). The
  // list used to be the newest 200 with no search at all, so an older config
  // could not be picked by any means.
  useEffect(() => {
    if (step !== "pick-resource" || !resourceType) return;
    let current = true;
    setLoadingResources(true);
    const timer = setTimeout(() => {
      getResourceDescriptors(resourceType, EXISTING_LIMIT, 0, existingFilter.trim())
        .then((descriptors) => {
          if (!current) return;
          if (descriptors.length > 0) setHasExisting(true);
          setExistingResources(
            descriptors.map((d) => {
              const { id, version } = parseResourceUri(d.resource);
              return { id, version, name: d.name || id, lastModifiedOn: d.lastModifiedOn, resource: d.resource };
            }),
          );
        })
        .catch(() => {
          if (current) setExistingResources([]);
        })
        .finally(() => {
          if (current) setLoadingResources(false);
        });
    }, existingFilter ? SEARCH_DEBOUNCE_MS : 0);
    return () => {
      current = false;
      clearTimeout(timer);
    };
  }, [step, resourceType, existingFilter]);

  // Step 2a: Create a new empty resource config
  const handleCreateNew = useCallback(async () => {
    const name = newName.trim();
    if (!selectedType || !resourceType || !name) return;
    if (needsServerUrl(resourceType.slug) && serverUrlProblem(newServerUrl)) return;
    setCreatingResource(true);
    try {
      const response = await createResource(
        resourceType,
        initialResourceBody(resourceType.slug, { name, mcpServerUrl: newServerUrl })
      );
      // Parse ID from Location header (eddi:// URI or relative path)
      const url = new URL(response.location, "http://dummy");
      const parts = url.pathname.split("/").filter(Boolean);
      const id = parts[parts.length - 1]!;
      const version = parseInt(url.searchParams.get("version") || "1", 10);

      // An unnamed resource is indistinguishable from every other one in the
      // list, and nothing ever asks for the name later.
      try {
        await updateDescriptor(id, version, { name });
      } catch {
        toast.warning(
          t("packageEditor.configNameFailed", "Config created, but its name could not be saved. Rename it later.")
        );
      }

      const configUri = buildEddiUri(resourceType, id, version);
      toast.success(
        t("packageEditor.configCreatedUnsaved", "Config created — save the workflow to keep it in the pipeline")
      );
      onSelect({
        descriptor: selectedType,
        configUri,
        created: { resourceType, id, version, name },
      });
      handleClose();
    } catch (err) {
      toast.error(getErrorMessage(err));
    } finally {
      setCreatingResource(false);
    }
  }, [selectedType, resourceType, newName, newServerUrl, onSelect, handleClose, t]);

  // Step 2b: Use an existing resource
  const handlePickExisting = useCallback(
    (item: ResourceDescItem) => {
      if (!selectedType) return;
      onSelect({ descriptor: selectedType, configUri: item.resource });
      handleClose();
    },
    [selectedType, onSelect, handleClose]
  );

  if (!open) return null;

  const sorted = sortExtensionTypes(extensionTypes ?? []);

  const filtered = filter
    ? sorted.filter(
        (ext) =>
          ext.displayName.toLowerCase().includes(filter.toLowerCase()) ||
          ext.type.toLowerCase().includes(filter.toLowerCase())
      )
    : sorted;

  return (
    <div
      className="fixed inset-0 z-50 flex items-center justify-center p-4"
      data-testid="add-extension-dialog"
    >
      {/* Backdrop */}
      <div
        className="absolute inset-0 bg-black/50 backdrop-blur-sm"
        onClick={handleClose}
        aria-hidden="true"
      />

      {/* Dialog */}
      <div
        className="relative z-10 w-full max-w-md rounded-xl border bg-card shadow-xl max-h-[calc(100dvh-2rem)] overflow-y-auto"
        role="dialog"
        aria-modal="true"
        aria-labelledby="add-ext-dialog-title"
      >
        {/* Header */}
        <div className="flex items-center justify-between border-b border-border p-5">
          <div className="flex items-center gap-2">
            {step === "pick-resource" ? (
              <button
                aria-label={t("common.back", "Back")}
                onClick={() => {
                  setStep("pick-type");
                  setSelectedType(null);
                  setResourceType(null);
                  setFilter("");
                  setNewServerUrl("");
                }}
                className="rounded-md p-1 text-muted-foreground hover:bg-secondary transition-colors"
                data-testid="back-to-types"
              >
                <ArrowLeft className="h-5 w-5 rtl:rotate-180" />
              </button>
            ) : (
              <Plus className="h-5 w-5 text-primary" />
            )}
            <h3 id="add-ext-dialog-title" className="text-lg font-semibold text-foreground">
              {step === "pick-type"
                ? t("packageEditor.addTask", "Add Task")
                : t("packageEditor.chooseConfig", "Choose Config")}
            </h3>
          </div>
          <button
            onClick={handleClose}
            className="rounded-md p-1 text-muted-foreground hover:bg-secondary transition-colors"
            aria-label={t("common.close", "Close")}
          >
            <X className="h-5 w-5" aria-hidden="true" />
          </button>
        </div>

        {/* Step 1: Pick extension type */}
        {step === "pick-type" && (
          <>
            {/* Search */}
            <div className="p-4 pb-0">
              <input
                type="text"
                value={filter}
                onChange={(e) => setFilter(e.target.value)}
                placeholder={t("common.search")}
                className="w-full rounded-lg border border-input bg-background px-3 py-2 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring"
                data-testid="extension-search"
                autoFocus
              />
            </div>

            {/* Extension list */}
            <div className="max-h-80 divide-y divide-border overflow-y-auto p-2">
              {isLoading && (
                <div className="flex items-center justify-center py-8">
                  <RefreshCw className="h-5 w-5 animate-spin text-primary" />
                </div>
              )}

              {!isLoading && filtered.length === 0 && (
                <p className="py-8 text-center text-sm text-muted-foreground">
                  {t("common.noResults")}
                </p>
              )}

              {filtered.map((ext) => {
                const Icon = getExtensionIcon(ext.type);
                const label = getExtensionLabel(ext.type, t);
                const hasStore = !!getResourceSlugForExtension(ext.type);
                return (
                  <button
                    key={ext.type}
                    onClick={() => handlePickType(ext)}
                    className="flex w-full items-center gap-3 rounded-lg px-3 py-3 text-start hover:bg-secondary/70 transition-colors"
                    data-testid={`ext-option-${ext.type}`}
                  >
                    <div className="flex h-9 w-9 shrink-0 items-center justify-center rounded-lg bg-primary/10">
                      <Icon className="h-5 w-5 text-primary" />
                    </div>
                    <div className="min-w-0 flex-1">
                      <p className="text-sm font-medium text-foreground">
                        {label}
                      </p>
                      <p className="text-xs text-muted-foreground truncate">
                        {ext.type}
                        {!hasStore && (
                          <span className="ms-1 text-muted-foreground/60">
                            (embedded config)
                          </span>
                        )}
                      </p>
                    </div>
                    <Plus className="h-4 w-4 shrink-0 text-primary" />
                  </button>
                );
              })}
            </div>

            {/* Footer hint */}
            <div className="border-t border-border p-3">
              <p className="text-xs text-center text-muted-foreground">
                {t(
                  "packageEditor.addHintDialog",
                  "Select a task type to add to the pipeline"
                )}
              </p>
            </div>
          </>
        )}

        {/* Step 2: Pick resource (Create New or Use Existing) */}
        {step === "pick-resource" && selectedType && resourceType && (
          <>
            {/* Selected type info */}
            <div className="border-b border-border p-4">
              <div className="flex items-center gap-2">
                {(() => {
                  const SelIcon = getExtensionIcon(selectedType.type);
                  return <SelIcon className="h-4 w-4 text-primary" />;
                })()}
                <span className="text-sm font-medium text-foreground">
                  {getExtensionLabel(selectedType.type, t)}
                </span>
              </div>
              <p className="mt-1 text-xs text-muted-foreground">
                {t(
                  "packageEditor.chooseConfigHint",
                  "Create a new config or link an existing one"
                )}
              </p>
            </div>

            {/* Create New button */}
            <div className="p-4 space-y-3">
              <div>
                <label htmlFor={nameInputId} className="mb-1 block text-xs font-medium text-foreground">
                  {t("packageEditor.newConfigName", "Name for the new config")}
                </label>
                <input
                  id={nameInputId}
                  type="text"
                  value={newName}
                  onChange={(e) => setNewName(e.target.value)}
                  onKeyDown={(e) => {
                    if (e.key === "Enter" && canCreate && !creatingResource) {
                      e.preventDefault();
                      void handleCreateNew();
                    }
                  }}
                  placeholder={t("packageEditor.newConfigNamePlaceholder", "e.g. Support greeting")}
                  className="w-full rounded-lg border border-input bg-background px-3 py-2 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring"
                  data-testid="new-config-name"
                />
              </div>
              {asksServerUrl && (
                <div>
                  <label htmlFor={serverUrlInputId} className="mb-1 block text-xs font-medium text-foreground">
                    {t("mcpcallsEditor.serverUrl", "MCP Server URL")}
                  </label>
                  <input
                    id={serverUrlInputId}
                    type="url"
                    value={newServerUrl}
                    onChange={(e) => setNewServerUrl(e.target.value)}
                    onKeyDown={(e) => {
                      if (e.key === "Enter" && canCreate && !creatingResource) {
                        e.preventDefault();
                        void handleCreateNew();
                      }
                    }}
                    placeholder="http://localhost:7070/mcp"
                    aria-invalid={serverUrlError === "scheme"}
                    aria-describedby={`${serverUrlInputId}-hint`}
                    className={`w-full rounded-lg border bg-background px-3 py-2 font-mono text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring ${
                      serverUrlError === "scheme" ? "border-destructive focus:ring-destructive" : "border-input"
                    }`}
                    data-testid="new-config-server-url"
                  />
                  <p
                    id={`${serverUrlInputId}-hint`}
                    className={`mt-1 text-xs ${
                      serverUrlError === "scheme" ? "text-destructive" : "text-muted-foreground"
                    }`}
                    data-testid="new-config-server-url-hint"
                  >
                    {t(
                      "resources.mcpServerUrlHint",
                      "The MCP server's address, starting with http:// or https://. An MCP configuration cannot be created without it."
                    )}
                  </p>
                </div>
              )}
              <button
                onClick={handleCreateNew}
                disabled={creatingResource || !canCreate}
                className="flex w-full items-center gap-3 rounded-xl border-2 border-dashed border-primary/30 bg-primary/5 px-4 py-4 text-start hover:bg-primary/10 hover:border-primary/50 transition-all disabled:opacity-50"
                data-testid="create-new-config"
              >
                <div className="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg bg-primary/15">
                  <FilePlus className="h-5 w-5 text-primary" />
                </div>
                <div className="min-w-0 flex-1">
                  <p className="text-sm font-semibold text-foreground">
                    {t("packageEditor.createNewConfig", "Create New Config")}
                  </p>
                  <p className="text-xs text-muted-foreground">
                    {t(
                      "packageEditor.createNewConfigHint",
                      "Creates an empty config you can edit later"
                    )}
                  </p>
                </div>
                {creatingResource && (
                  <RefreshCw className="h-4 w-4 animate-spin text-primary" />
                )}
              </button>

              {/* Existing resources separator */}
              {(hasExisting || loadingResources || existingFilter) && (
                <div className="flex items-center gap-3">
                  <div className="h-px flex-1 bg-border" />
                  <span className="text-xs text-muted-foreground">
                    {t("packageEditor.orExisting", "or use existing")}
                  </span>
                  <div className="h-px flex-1 bg-border" />
                </div>
              )}

              {/* Search the existing configs (server-side, the whole store). Kept
                  mounted while a search finds nothing: clearing it must not
                  unmount the box under the keyboard. */}
              {(hasExisting || existingFilter) && (
                <input
                  type="search"
                  value={existingFilter}
                  onChange={(e) => setExistingFilter(e.target.value)}
                  placeholder={t("packageEditor.searchExisting", "Search existing configs by name or id")}
                  aria-label={t("packageEditor.searchExisting", "Search existing configs by name or id")}
                  className="w-full rounded-lg border border-input bg-background px-3 py-2 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring"
                  data-testid="existing-config-search"
                />
              )}

              {/* Loading existing */}
              {loadingResources && (
                <div className="flex items-center justify-center py-4">
                  <RefreshCw className="h-4 w-4 animate-spin text-muted-foreground" />
                </div>
              )}

              {/* Existing resource list */}
              {!loadingResources && existingResources.length > 0 && (
                <div className="max-h-48 divide-y divide-border overflow-y-auto rounded-lg border border-border">
                  {existingResources.map((item) => (
                    <button
                      key={`${item.id}-${item.version}`}
                      onClick={() => handlePickExisting(item)}
                      className="flex w-full items-center gap-3 px-3 py-2.5 text-start hover:bg-secondary/70 transition-colors"
                      data-testid={`existing-resource-${item.id}`}
                    >
                      <FolderSearch className="h-4 w-4 shrink-0 text-muted-foreground" />
                      <div className="min-w-0 flex-1">
                        <p className="text-sm font-medium text-foreground truncate">
                          {item.name}
                        </p>
                        <p className="text-xs text-muted-foreground truncate">
                          {item.id} · v{item.version}
                        </p>
                      </div>
                    </button>
                  ))}
                </div>
              )}

              {/* No existing resources */}
              {!loadingResources && existingResources.length === 0 && (
                <p className="text-xs text-center text-muted-foreground py-2" data-testid="existing-configs-empty">
                  {t(
                    "packageEditor.noExistingConfigs",
                    "No existing configs found — create a new one above"
                  )}
                </p>
              )}
            </div>
          </>
        )}
      </div>
    </div>
  );
}
