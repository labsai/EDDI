import { useTranslation } from "react-i18next";
import { LineChart, Lock, ListTree, Wand2 } from "lucide-react";
import type { HealthQuery, HealthSection } from "@eddi/app-kit/lib/api/health";
import { useHealthSeries } from "./use-agent-health";
import { Button, Card, CardContent, CardHeader, CardTitle, ErrorState, Skeleton } from "./deps";
import { drillForMeasure, drillForResolution, type DrillFilter } from "./drill";
import { formatMeasureValue, sectionTitle } from "./format";
import { MeasureCard } from "./measure-card";
import { sparklineGeometry } from "./sparkline-geometry";

export interface SectionCardProps {
  agentId: string;
  sectionId: string;
  section: HealthSection;
  query: HealthQuery;
  onDrill: (filter: DrillFilter) => void;
  onMapOutcomes: () => void;
}

/**
 * One section: its measures with their trends, or the access message when restricted. When no
 * measure of the section has enough days for a trend (a young agent, a 7-day period with one busy
 * day) the section says so once, instead of every measure repeating the same line.
 */
export function SectionCard({ agentId, sectionId, section, query, onDrill, onMapOutcomes }: SectionCardProps) {
  const { t } = useTranslation();
  const measures = section.measures ?? [];
  const series = useHealthSeries(
    agentId,
    measures.map((m) => m.id),
    query,
    !section.restricted,
  );
  const anyTrend = measures.some((m) => {
    const points = series.byMeasure.get(m.id);
    return points !== undefined && sparklineGeometry(points, series.markers).filled >= 2;
  });
  const trendsLoaded = !series.isLoading && series.byMeasure.size > 0;

  return (
    <Card className="overflow-hidden" data-testid={`health-section-${sectionId}`}>
      <CardHeader className="flex-row items-center justify-between space-y-0 pb-0">
        <CardTitle className="text-base">{sectionTitle(t, sectionId)}</CardTitle>
        {sectionId === "effectiveness" && section.coverage !== undefined && section.coverage !== null && (
          <span className="text-xs text-muted-foreground" data-testid="health-coverage">
            {t("health.coverage", { value: formatMeasureValue(section.coverage, "ratio"), defaultValue: "Outcome coverage {{value}}" })}
          </span>
        )}
      </CardHeader>
      <CardContent className="space-y-3 pt-3">
        {section.restricted ? (
          <p className="flex items-center gap-2 text-sm text-muted-foreground" data-testid="health-restricted">
            <Lock className="h-4 w-4" aria-hidden="true" />
            {t("health.restricted", "You don't have access to this section.")}
          </p>
        ) : measures.length === 0 ? (
          <p className="text-sm text-muted-foreground">{t("health.noMeasures", "No measures in this section yet.")}</p>
        ) : (
          measures.map((m) => {
            const drill = sectionId === "effectiveness" ? drillForMeasure(m.id) : null;
            const isCoverage = m.id === "outcomeCoverage";
            return (
              <MeasureCard
                key={m.id}
                measure={m}
                points={anyTrend ? series.byMeasure.get(m.id) : undefined}
                markers={series.markers}
                onResolutionDrill={sectionId === "effectiveness" ? (key) => onDrill(drillForResolution(key)) : undefined}
                actions={
                  <>
                    {drill && (
                      <Button size="sm" variant="outline" onClick={() => onDrill(drill)} data-testid={`health-drill-${m.id}`}>
                        <ListTree className="me-1.5 h-3.5 w-3.5" aria-hidden="true" />
                        {t("health.viewSessions", "View sessions")}
                      </Button>
                    )}
                    {isCoverage && (
                      <Button size="sm" variant={m.band === "GREEN" ? "outline" : "primary"} onClick={onMapOutcomes} data-testid="health-map-outcomes">
                        <Wand2 className="me-1.5 h-3.5 w-3.5" aria-hidden="true" />
                        {t("health.mapOutcomes", "Map outcomes")}
                      </Button>
                    )}
                  </>
                }
              />
            );
          })
        )}
        {!section.restricted && series.isLoading && measures.length > 0 && <Skeleton className="h-6 w-full" />}
        {/* A failed trend call is said, not hidden: its sparklines are missing, the ones that loaded stay. */}
        {!section.restricted && series.isError && measures.length > 0 && (
          <div data-testid="health-series-error">
            <ErrorState message={t("health.seriesError", "Some trends could not be loaded.")} error={series.error} onRetry={series.retry} />
          </div>
        )}
        {!section.restricted && measures.length > 0 && trendsLoaded && !anyTrend && (
          <p className="flex items-center gap-1.5 text-xs text-muted-foreground" data-testid="health-section-no-trend">
            <LineChart className="h-3.5 w-3.5" aria-hidden="true" />
            {t("health.noTrendSection", "Trends appear once this section has data on at least two days.")}
          </p>
        )}
      </CardContent>
    </Card>
  );
}
