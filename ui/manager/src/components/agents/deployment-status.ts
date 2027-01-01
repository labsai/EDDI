import { AlertTriangle, CircleDashed, Clock, Rocket } from "lucide-react";

/* ─── Status icons (labels resolved via i18n in component) ─── */
export const statusIcons = {
  READY: { icon: Rocket, color: "text-emerald-500", bg: "bg-emerald-500/10" },
  IN_PROGRESS: { icon: Clock, color: "text-warn-500", bg: "bg-warn-500/10" },
  ERROR: { icon: AlertTriangle, color: "text-destructive", bg: "bg-destructive/10" },
  NOT_FOUND: { icon: CircleDashed, color: "text-muted-foreground", bg: "bg-muted" },
};

export const envLabels: Record<string, string> = {
  production: "agentDetail.envProduction",
  test: "agentDetail.envTest",
};
