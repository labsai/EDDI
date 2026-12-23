import { useTranslation } from "react-i18next";
import { EditorSection } from "@eddi/app-kit/components/editors/editor-section";
import { NumberInput } from "@eddi/app-kit/components/editors/number-input";
import { Field } from "@/components/editors/editor-field";
import { CheckSetting, ProblemLine } from "@/components/editors/rag-media-section";
import type { IngestionSettings, IngestionSource } from "@/lib/api/ingestion-sources";
import type { MultimodalSettings } from "@/lib/media-status";
import {
  MAX_MEDIA_MB,
  ragProblemText,
  readsMedia,
  sourceSettingsProblem,
  type SourceMedia,
  type SourceSettings,
} from "@/lib/rag-config-problems";

const INPUT =
  "h-8 w-full rounded-md border border-input bg-background px-2 text-sm text-foreground focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-60";
const MB = 1024 * 1024;

/**
 * The settings of one source that apply to every type: whether it reads images,
 * what it may cost, and whether hidden text counts. Folded, because each has a
 * working default.
 */
export function SourceExtraSettings({
  source,
  multimodal,
  onChange,
  readOnly,
  testId,
}: {
  source: IngestionSource;
  multimodal?: MultimodalSettings;
  onChange: (settings: IngestionSettings) => void;
  readOnly?: boolean;
  testId: string;
}) {
  const { t } = useTranslation();
  const settings: SourceSettings = source.settings ?? {};
  const media: SourceMedia = settings.media ?? {};
  const patch = (change: Partial<SourceSettings>) => onChange({ ...settings, ...change });
  const patchMedia = (change: Partial<SourceMedia>) => patch({ media: { ...media, ...change } });
  const problem = sourceSettingsProblem(source, multimodal);
  const canReadMedia = readsMedia(source.type);

  const money = (
    key: "costPerMillionTokens" | "maxCostPerRunUsd" | "maxCostPerDayUsd" | "mediaCostPerItemUsd",
    label: string,
    hint: string,
    placeholder: string,
  ) => (
    <Field label={label} hint={hint}>
      {(control) => (
        <NumberInput
          {...control}
          className={INPUT}
          min={0}
          step={0.01}
          value={settings[key] ?? undefined}
          onChange={(value) => patch({ [key]: value })}
          placeholder={placeholder}
          disabled={readOnly}
          data-testid={`${testId}-${key}`}
        />
      )}
    </Field>
  );

  return (
    <div className="space-y-3">
      {(canReadMedia || media.enabled) && (
        <div className="space-y-2" data-testid={`${testId}-media-settings`}>
          <CheckSetting
            label={t("ragEditor.media.sourceEnable", "Index images from this source")}
            hint={
              multimodal?.enabled
                ? t("ragEditor.media.sourceEnableHint", "Off by default. PNG, JPEG, GIF, BMP and TIFF are read.")
                : t("ragEditor.media.sourceNeedsKb", "Turn on “Index images” for this knowledge base first, under Images.")
            }
            checked={media.enabled === true}
            onChange={(enabled) => patchMedia({ enabled })}
            // Turning it off must always work: that is how a refused save is fixed.
            disabled={readOnly || (!media.enabled && !multimodal?.enabled)}
            testId={`${testId}-media-enabled`}
          />
          {media.enabled && canReadMedia && (
            <>
              <CheckSetting
                label={t("ragEditor.media.ack", "These images may be sent to the AI providers")}
                hint={t(
                  "ragEditor.media.ackHint",
                  "Required. Every image goes to the embedding provider and the caption model; on Gemini's free tier, Google may use it to improve its products.",
                )}
                checked={media.acknowledgeProviderProcessing === true}
                onChange={(acknowledgeProviderProcessing) => patchMedia({ acknowledgeProviderProcessing })}
                disabled={readOnly}
                testId={`${testId}-media-ack`}
              />
              <CheckSetting
                label={t("ragEditor.media.paidTier", "The provider keys are on a paid tier")}
                hint={t(
                  "ragEditor.media.paidTierHint",
                  "Paid tiers do not use your content to improve the model. Needed only if your deployment requires it; saving then fails without it.",
                )}
                checked={media.acknowledgePaidTier === true}
                onChange={(acknowledgePaidTier) => patchMedia({ acknowledgePaidTier })}
                disabled={readOnly}
                testId={`${testId}-media-paid-tier`}
              />
              {media.acknowledgeProviderProcessing && media.acknowledgedBy && (
                <p className="text-[11px] text-muted-foreground" data-testid={`${testId}-media-acknowledged`}>
                  {media.acknowledgedAt
                    ? t("ragEditor.media.acknowledgedAt", "Confirmed by {{who}} on {{when}}", {
                        who: media.acknowledgedBy,
                        when: formatDate(media.acknowledgedAt),
                      })
                    : t("ragEditor.media.acknowledged", "Confirmed by {{who}}", { who: media.acknowledgedBy })}
                </p>
              )}
              <Field
                label={t("ragEditor.media.maxSize", "Largest image (MB)")}
                hint={t("ragEditor.media.maxSizeHint", "Larger images are skipped and counted. Empty means 20; at most {{max}}.", {
                  max: MAX_MEDIA_MB,
                })}
              >
                {(control) => (
                  <NumberInput
                    {...control}
                    className={INPUT}
                    min={1}
                    max={MAX_MEDIA_MB}
                    value={media.maxMediaBytes == null ? undefined : Number((media.maxMediaBytes / MB).toFixed(2))}
                    onChange={(mb) =>
                      patchMedia({ maxMediaBytes: mb === undefined ? undefined : Math.round(mb * MB) })
                    }
                    placeholder="20"
                    disabled={readOnly}
                    data-testid={`${testId}-media-max-mb`}
                  />
                )}
              </Field>
            </>
          )}
        </div>
      )}

      <EditorSection
        label={t("ragEditor.sources.advanced", "Costs and hidden text")}
        defaultOpen={false}
        toggleTestId={`${testId}-advanced`}
      >
        <div className="grid gap-3 sm:grid-cols-2">
          {money(
            "maxCostPerRunUsd",
            t("ragEditor.sources.maxCostPerRun", "Ceiling per run (USD)"),
            t(
              "ragEditor.sources.maxCostPerRunHint",
              "A run stops before it would spend more on embedding; the rest waits for the next run. Needs a known price for the embedding model.",
            ),
            t("ragEditor.sources.noCeiling", "No ceiling"),
          )}
          {money(
            "maxCostPerDayUsd",
            t("ragEditor.sources.maxCostPerDay", "Ceiling per day (USD)"),
            t(
              "ragEditor.sources.maxCostPerDayHint",
              "The same for all runs of one day, counted in UTC. What is left continues after midnight UTC.",
            ),
            t("ragEditor.sources.noCeiling", "No ceiling"),
          )}
          {money(
            "costPerMillionTokens",
            t("ragEditor.sources.costPerMillionTokens", "Embedding price (USD per million tokens)"),
            t(
              "ragEditor.sources.costPerMillionTokensHint",
              "Set it when the price list does not know your embedding model. Empty uses the price list.",
            ),
            t("ragEditor.sources.fromPriceList", "From the price list"),
          )}
          {media.enabled &&
            canReadMedia &&
            money(
              "mediaCostPerItemUsd",
              t("ragEditor.sources.mediaCostPerItem", "Cost per image call (USD)"),
              t(
                "ragEditor.sources.mediaCostPerItemHint",
                "What one image call counts as when the provider reports no tokens. Empty means 0.01. An image stored with its caption is two calls.",
              ),
              "0.01",
            )}
          <Field
            label={t("ragEditor.sources.hiddenText", "Hidden text")}
            hint={
              <>
                {t(
                  "ragEditor.sources.hiddenTextHint",
                  "For example a hidden Excel sheet or a closed section of a web page. It can be useful, or planted there to mislead the AI. PDFs are not affected.",
                )}{" "}
                {source.id &&
                  t(
                    "ragEditor.sources.hiddenTextRerun",
                    "Changing this reads and embeds every document of the source again on its next run.",
                  )}
              </>
            }
          >
            {(control) => (
              <select
                {...control}
                className={INPUT}
                value={settings.visibleTextOnly == null ? "" : String(settings.visibleTextOnly)}
                onChange={(e) =>
                  patch({ visibleTextOnly: e.target.value === "" ? undefined : e.target.value === "true" })
                }
                disabled={readOnly}
                data-testid={`${testId}-visible-text-only`}
              >
                <option value="">
                  {source.type === "upload"
                    ? t("ragEditor.sources.hiddenTextDefaultSkip", "Default (leave it out)")
                    : t("ragEditor.sources.hiddenTextDefaultKeep", "Default (index it)")}
                </option>
                <option value="true">{t("ragEditor.sources.hiddenTextSkip", "Leave it out")}</option>
                <option value="false">{t("ragEditor.sources.hiddenTextKeep", "Index it")}</option>
              </select>
            )}
          </Field>
        </div>
      </EditorSection>

      {problem && <ProblemLine text={ragProblemText(t, problem)} testId={`${testId}-settings-problem`} />}
    </div>
  );
}

function formatDate(iso: string): string {
  const date = new Date(iso);
  return Number.isNaN(date.getTime()) ? iso : date.toLocaleString();
}
