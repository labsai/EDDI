import { useId, useState } from "react";
import { useTranslation } from "react-i18next";
import { ChevronDown, ChevronRight, Copy, Handshake, Link2, Plus, X } from "lucide-react";
import { toast } from "sonner";
import { cn } from "@eddi/app-kit/lib/utils";
import { isImeComposing } from "@eddi/app-kit/lib/ime";
import { useBrand } from "@eddi/app-kit/hooks/use-brand";
import type { Agent } from "@eddi/app-kit/lib/api/agents";
import type { AgentEdit } from "@/lib/agent-draft";
import { ModifiedPill } from "./modified-pill";

/* ─── A2A Protocol Section ─── */
export function A2ASection({
  agent,
  agentId,
  agentName,
  version,
  onChange,
  disabled,
  modified,
}: {
  /** The page's draft of the agent document. */
  agent: Agent;
  agentId: string;
  /** The agent's name from its descriptor — the document does not carry it. */
  agentName?: string;
  /** The agent version being edited. */
  version: number;
  /** Records an edit in the draft — nothing is saved until the page's Save. */
  onChange: AgentEdit;
  disabled: boolean;
  modified: boolean;
}) {
  const { t } = useTranslation();
  const [skillInput, setSkillInput] = useState("");
  const [showCard, setShowCard] = useState(false);
  const [copied, setCopied] = useState<string | null>(null);
  // The card's defaults name the deployment's product, as AgentCardService does.
  const { productName } = useBrand();

  const isEnabled = agent.a2aEnabled ?? false;

  function handleToggleA2A() {
    onChange({ ...agent, a2aEnabled: !isEnabled });
  }

  function handleAddSkill() {
    const trimmed = skillInput.trim();
    if (!trimmed) return;
    const current = agent.a2aSkills ?? [];
    if (current.includes(trimmed)) return;
    onChange({ ...agent, a2aSkills: [...current, trimmed] });
    setSkillInput("");
  }

  function handleRemoveSkill(idx: number) {
    const updated = (agent.a2aSkills ?? []).filter((_, i) => i !== idx);
    onChange({ ...agent, a2aSkills: updated });
  }

  function copyToClipboard(text: string, label: string) {
    // `navigator.clipboard` is absent outside a secure context (plain-http
    // deployments), and a denied write rejects — both used to fail silently.
    // Wrapped so the synchronous TypeError lands in the same catch.
    Promise.resolve()
      .then(() => navigator.clipboard.writeText(text))
      .then(() => {
        setCopied(label);
        setTimeout(() => setCopied(null), 2000);
      })
      .catch(() => {
        toast.error(t("common.copyFailed", "Failed to copy to clipboard"));
      });
  }

  const baseUrl = window.location.origin;
  const cardUrl = `${baseUrl}/a2a/agents/${agentId}/agent.json`;
  const rpcUrl = `${baseUrl}/a2a/agents/${agentId}`;

  // Build a preview of the Agent Card (mirrors AgentCardService.java)
  const agentCard = {
    name: agentName || `${productName} Agent ${agentId}`,
    description: agent.description || `${productName} conversational AI agent`,
    url: rpcUrl,
    provider: productName,
    // The agent version being edited — the card the server serves carries the
    // platform's own version, which this page does not know.
    version: String(version),
    capabilities: { streaming: false, pushNotifications: false, stateTransitionHistory: true },
    skills: (agent.a2aSkills && agent.a2aSkills.length > 0)
      ? agent.a2aSkills.map((s) => ({
          id: s.toLowerCase().replace(/ /g, "-"),
          name: s,
          description: `Skill: ${s}`,
        }))
      : [{ id: "chat", name: "Conversational AI", description: `General conversational AI agent powered by ${productName}` }],
  };

  const [isOpen, setIsOpen] = useState(false);
  const panelId = useId();
  const descriptionId = useId();
  const skillsId = useId();
  const skillInputId = useId();

  return (
    <section className="rounded-xl border bg-card shadow-sm" data-testid="a2a-section">
      <h2 className="text-lg font-semibold text-foreground">
        <button
          type="button"
          onClick={() => setIsOpen(!isOpen)}
          aria-expanded={isOpen}
          aria-controls={panelId}
          className={cn(
            "flex w-full items-center gap-2 p-5 text-start",
            isOpen && "border-b border-border"
          )}
        >
          {isOpen ? (
            <ChevronDown className="h-4 w-4 text-muted-foreground" aria-hidden="true" />
          ) : (
            <ChevronRight className="h-4 w-4 text-muted-foreground rtl:rotate-180" aria-hidden="true" />
          )}
          <Handshake className="h-5 w-5 text-primary" aria-hidden="true" />
          {t("agentDetail.a2aSection", "Agent-to-Agent (A2A)")}
          {modified && <ModifiedPill />}
          {isEnabled && (
            <span className="inline-flex items-center gap-1 rounded-full bg-emerald-500/10 px-2 py-0.5 text-xs font-medium text-emerald-600 dark:text-emerald-400">
              <Link2 className="h-3 w-3" aria-hidden="true" />
              {t("agentDetail.a2aEnabled", "Enabled")}
            </span>
          )}
        </button>
      </h2>

      {isOpen && <div id={panelId} className="p-5">
        {!isEnabled ? (
          /* ── Disabled state: CTA ── */
          <div className="flex flex-col items-center justify-center py-8 text-center">
            <Handshake className="h-10 w-10 text-muted-foreground/50" />
            <p className="mt-3 text-sm text-muted-foreground max-w-md">
              {t(
                "agentDetail.a2aEnabledDesc",
                "Make this agent discoverable by other agents via the A2A protocol. Other {{productName}} instances can find and call this agent as a tool."
              )}
            </p>
            <button
              onClick={handleToggleA2A}
              disabled={disabled}
              className="mt-4 inline-flex items-center gap-2 rounded-lg bg-primary px-4 py-2 text-sm font-medium text-primary-foreground shadow-sm transition-all hover:bg-primary/90 hover:shadow-md disabled:opacity-50"
              data-testid="enable-a2a-btn"
            >
              <Link2 className="h-4 w-4" />
              {t("agentDetail.a2aEnable", "Enable A2A")}
            </button>
          </div>
        ) : (
          /* ── Enabled state: full editor ── */
          <div className="space-y-5">
            {/* Description */}
            <div>
              <label htmlFor={descriptionId} className="mb-1.5 block text-sm font-medium text-foreground">
                {t("agentDetail.a2aDescription", "Agent Description")}
              </label>
              <input
                id={descriptionId}
                type="text"
                value={agent.description ?? ""}
                onChange={(e) => onChange({ ...agent, description: e.target.value })}
                disabled={disabled}
                placeholder={t("agentDetail.a2aDescPlaceholder", "What does this agent do?")}
                className="w-full rounded-lg border border-input bg-background px-3 py-2 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring transition-shadow"
                data-testid="a2a-description"
              />
              <p className="mt-1 text-xs text-muted-foreground">
                {t("agentDetail.a2aDescHint", "Shown in the Agent Card — helps other agents understand what this agent does")}
              </p>
            </div>

            {/* Skills */}
            <div>
              <label htmlFor={skillInputId} id={skillsId} className="mb-1.5 block text-sm font-medium text-foreground">
                {t("agentDetail.a2aSkills", "A2A Skills")}
              </label>
              <div className="flex flex-wrap gap-1.5 mb-2">
                {(agent.a2aSkills ?? []).map((skill, i) => (
                  <span
                    key={i}
                    className="inline-flex items-center gap-1 rounded-md bg-primary/10 px-2 py-0.5 text-xs font-medium text-primary"
                  >
                    {skill}
                    <button
                      type="button"
                      onClick={() => handleRemoveSkill(i)}
                      disabled={disabled}
                      className="rounded p-0.5 hover:bg-primary/20 transition-colors disabled:opacity-50"
                      aria-label={t("common.removeItem", { item: skill, defaultValue: "Remove {{item}}" })}
                    >
                      <X className="h-3 w-3" />
                    </button>
                  </span>
                ))}
                {(agent.a2aSkills ?? []).length === 0 && (
                  <span className="text-xs text-muted-foreground italic">
                    {t("agentDetail.a2aNoSkills", "No skills — a default 'chat' skill will be used")}
                  </span>
                )}
              </div>
              <div className="flex gap-1.5">
                <input
                  id={skillInputId}
                  type="text"
                  value={skillInput}
                  onChange={(e) => setSkillInput(e.target.value)}
                  disabled={disabled}
                  onKeyDown={(e) => {
                    if (isImeComposing(e)) return;
                    if (e.key === "Enter") {
                      e.preventDefault();
                      handleAddSkill();
                    }
                  }}
                  placeholder={t("agentDetail.a2aSkillPlaceholder", "e.g. translation, code-review")}
                  className="h-8 flex-1 rounded-md border border-input bg-background px-2 text-xs text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                  data-testid="a2a-skill-input"
                />
                <button
                  type="button"
                  onClick={handleAddSkill}
                  disabled={disabled}
                  className="inline-flex h-8 items-center gap-1 rounded-md border border-input px-2 text-xs font-medium text-foreground transition-colors hover:bg-secondary disabled:opacity-50"
                  aria-label={t("agentDetail.a2aAddSkill", "Add skill")}
                  data-testid="a2a-add-skill"
                >
                  <Plus className="h-3 w-3" aria-hidden="true" />
                </button>
              </div>
            </div>

            {/* Endpoints */}
            <div>
              <p id={`${panelId}-endpoints`} className="mb-1.5 block text-sm font-medium text-foreground">
                {t("agentDetail.a2aEndpoints", "Endpoints")}
              </p>
              <div className="space-y-1.5" role="group" aria-labelledby={`${panelId}-endpoints`}>
                {[
                  { method: "GET", url: cardUrl, label: "card" },
                  { method: "POST", url: rpcUrl, label: "rpc" },
                ].map(({ method, url, label }) => (
                  <div key={label} className="flex items-center gap-2 rounded-lg bg-secondary/50 px-3 py-2">
                    <span className={cn(
                      "rounded px-1.5 py-0.5 text-[10px] font-bold uppercase tracking-wider",
                      method === "GET" ? "bg-sky-500/10 text-sky-600 dark:text-sky-400" : "bg-emerald-500/10 text-emerald-600 dark:text-emerald-400"
                    )}>
                      {method}
                    </span>
                    <code className="flex-1 truncate font-mono text-xs text-foreground" dir="ltr">
                      {url}
                    </code>
                    <button
                      type="button"
                      onClick={() => copyToClipboard(url, label)}
                      className="rounded p-1 text-muted-foreground hover:text-foreground transition-colors"
                      aria-label={t("agentDetail.copyUrl", "Copy URL")}
                      data-testid={`copy-url-${label}`}
                    >
                      {copied === label ? (
                        <span className="text-[10px] font-medium text-emerald-500">✓</span>
                      ) : (
                        <Copy className="h-3.5 w-3.5" />
                      )}
                    </button>
                  </div>
                ))}
              </div>
            </div>

            {/* Agent Card Preview (collapsible) */}
            <div>
              <button
                type="button"
                onClick={() => setShowCard(!showCard)}
                aria-expanded={showCard}
                className="flex items-center gap-1 text-xs font-medium text-muted-foreground hover:text-foreground transition-colors"
                data-testid="a2a-card-toggle"
              >
                {showCard ? <ChevronDown className="h-3 w-3" /> : <ChevronRight className="h-3 w-3 rtl:rotate-180" />}
                {t("agentDetail.agentCardPreview", "Agent Card Preview")}
              </button>
              {showCard && (
                <pre className="mt-2 max-h-48 overflow-auto rounded-lg bg-secondary p-3 text-xs text-foreground font-mono">
                  {JSON.stringify(agentCard, null, 2)}
                </pre>
              )}
            </div>
          </div>
        )}
      </div>}
    </section>
  );
}
