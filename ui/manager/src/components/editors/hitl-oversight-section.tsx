import { memo, useEffect, useMemo, useRef, useState } from "react";
import { useTranslation } from "react-i18next";
import { useLocation } from "react-router-dom";
import { ClipboardCheck } from "lucide-react";
import type { Agent } from "@eddi/app-kit/lib/api/agents";
import type { AgentHitlConfig } from "@eddi/app-kit/lib/api/hitl";
import { EditorSection } from "@eddi/app-kit/components/editors/editor-section";
import type { AgentEdit } from "@/lib/agent-draft";
import { oversightProblems, reviewProblems } from "@/lib/hitl-oversight-config";
import { HitlReviewFields, OversightFields } from "./hitl-oversight-fields";
import { SettingsHint } from "./settings-fields";
import { ScreenLink } from "@/components/agents/screen-link";

/**
 * `hitlConfig.review` and `hitlConfig.oversight`: what a reviewer may change,
 * the reasons they pick from, spot checks and earned autonomy. Apart from the
 * Approvals section because none of it needs a pause setting. A link
 * ending in `#oversight` opens the section and brings it into view.
 */
export const HitlOversightSection = memo(function HitlOversightSection({
  agent,
  onChange,
  disabled = false,
  modified = false,
  onValidityChange,
  agentId,
}: {
  agent: Agent;
  onChange: AgentEdit;
  disabled?: boolean;
  modified?: boolean;
  /** Told whether the section holds a value the backend would refuse. */
  onValidityChange?: (invalid: boolean) => void;
  /** Narrows the Oversight page to this agent. */
  agentId?: string;
}) {
  const { t } = useTranslation();
  const { hash, key: locationKey } = useLocation();
  const linked = hash === "#oversight";
  const rootRef = useRef<HTMLDivElement>(null);
  // Changes only when the link is followed: leaving the hash (a tab click) must
  // not remount, and so collapse, the section.
  const [followed, setFollowed] = useState(linked ? locationKey : null);
  if (linked && followed !== locationKey) setFollowed(locationKey);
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
        key={followed ?? "section"}
        label={t("agentDetail.oversight.title", "Approval oversight")}
        icon={ClipboardCheck}
        accent="text-warn-500"
        variant="card"
        modified={modified}
        defaultOpen={followed !== null || !!hitl.review || !!hitl.oversight}
        toggleTestId="hitl-oversight-toggle"
      >
        <div className="space-y-4" data-testid="hitl-oversight-section">
          <SettingsHint>
            {t("agentDetail.oversight.description", "How people check this agent's work: before something happens, and afterwards.")}
          </SettingsHint>
          <ScreenLink
            to={agentId ? `/manage/oversight?agentId=${encodeURIComponent(agentId)}` : "/manage/oversight"}
            label={t("agentDetail.oversight.openPage", "Open the Oversight page")}
            testId="oversight-link"
          />
          <HitlReviewFields value={hitl.review} onChange={(review) => patch({ review })} problems={problems} disabled={disabled} />
          <OversightFields hitl={hitl} onChange={(oversight) => patch({ oversight })} problems={problems} disabled={disabled} />
        </div>
      </EditorSection>
    </div>
  );
});
