import { memo, useEffect, useMemo, useRef } from "react";
import { useTranslation } from "react-i18next";
import { Link, useLocation } from "react-router-dom";
import { ClipboardCheck } from "lucide-react";
import type { Agent } from "@eddi/app-kit/lib/api/agents";
import type { AgentHitlConfig } from "@eddi/app-kit/lib/api/hitl";
import { EditorSection } from "@eddi/app-kit/components/editors/editor-section";
import type { AgentEdit } from "@/lib/agent-draft";
import { oversightProblems, reviewProblems } from "@/lib/hitl-oversight-config";
import { HitlReviewFields, OversightFields } from "./hitl-oversight-fields";
import { SettingsHint } from "./settings-fields";

/**
 * `hitlConfig.review` and `hitlConfig.oversight`: what a reviewer may change,
 * the reasons they pick from, spot checks and earned autonomy. Apart from the
 * Human-in-the-Loop section because none of it needs a pause setting. A link
 * ending in `#oversight` opens the section and brings it into view.
 */
export const HitlOversightSection = memo(function HitlOversightSection({
  agent,
  onChange,
  disabled = false,
  modified = false,
  onValidityChange,
}: {
  agent: Agent;
  onChange: AgentEdit;
  disabled?: boolean;
  modified?: boolean;
  /** Told whether the section holds a value the backend would refuse. */
  onValidityChange?: (invalid: boolean) => void;
}) {
  const { t } = useTranslation();
  const { hash, key: locationKey } = useLocation();
  const linked = hash === "#oversight";
  const rootRef = useRef<HTMLDivElement>(null);
  useEffect(() => {
    if (linked) rootRef.current?.scrollIntoView?.({ block: "start" });
  }, [linked, locationKey]);

  const hitl = useMemo<AgentHitlConfig>(() => agent.hitlConfig ?? {}, [agent.hitlConfig]);
  const problems = useMemo(() => ({ ...reviewProblems(hitl.review), ...oversightProblems(hitl.oversight, hitl.review) }), [hitl]);
  const invalid = Object.keys(problems).length > 0;
  useEffect(() => {
    onValidityChange?.(invalid);
    return () => onValidityChange?.(false);
  }, [invalid, onValidityChange]);

  const patch = (next: Partial<AgentHitlConfig>) => onChange({ ...agent, hitlConfig: { ...hitl, ...next } });

  return (
    <div ref={rootRef} className="scroll-mt-4">
      <EditorSection
        // Following the link again reopens a section collapsed meanwhile.
        key={linked ? locationKey : "section"}
        label={t("agentDetail.oversight.title", "Review and oversight")}
        icon={ClipboardCheck}
        accent="text-warn-500"
        variant="card"
        modified={modified}
        defaultOpen={linked || !!hitl.review || !!hitl.oversight}
        toggleTestId="hitl-oversight-toggle"
      >
        <div className="space-y-4" data-testid="hitl-oversight-section">
          <SettingsHint>
            {t("agentDetail.oversight.description", "How people check this agent's work: before something happens, and afterwards.")}{" "}
            <Link to="/manage/oversight" className="text-primary underline-offset-2 hover:underline">
              {t("agentDetail.oversight.openPage", "Open the Oversight page")}
            </Link>
          </SettingsHint>
          <HitlReviewFields value={hitl.review} onChange={(review) => patch({ review })} problems={problems} disabled={disabled} />
          <OversightFields hitl={hitl} onChange={(oversight) => patch({ oversight })} problems={problems} disabled={disabled} />
        </div>
      </EditorSection>
    </div>
  );
});
