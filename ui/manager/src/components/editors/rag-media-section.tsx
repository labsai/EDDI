import { type ReactNode, type MutableRefObject } from "react";
import { useTranslation } from "react-i18next";
import { AlertCircle } from "lucide-react";
import { EditorSection } from "@eddi/app-kit/components/editors/editor-section";
import { NumberInput } from "@eddi/app-kit/components/editors/number-input";
import { ProviderSelect } from "@eddi/app-kit/components/shared/provider-select";
import { LLM_PROVIDERS } from "@eddi/app-kit/lib/api/agent-setup";
import { Field } from "@/components/editors/editor-field";
import { MediaStatusLine } from "@/components/editors/ingestion-media-status";
import { modelParamSpec } from "@/components/editors/llm/model-params";
import type { KnowledgeBaseMedia, MediaVectorMode, MultimodalSettings } from "@/lib/media-status";
import {
  documentIndexProblem,
  imageVectors,
  MAX_CAPTION_TOKENS,
  multimodalProblem,
  ragProblemText,
  type CheckedKnowledgeBase,
} from "@/lib/rag-config-problems";

const INPUT =
  "h-8 w-full rounded-md border border-input bg-background px-2 text-sm text-foreground focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-60";

/** A parameter the caption model's form names; the rest can be added by key. */
export interface CaptionParamHint {
  key: string;
  example?: string;
  required?: boolean;
}

/** A checkbox with a sentence that says what it does. */
export function CheckSetting({
  label,
  hint,
  checked,
  onChange,
  disabled,
  testId,
}: {
  label: string;
  hint?: string;
  checked: boolean;
  onChange: (checked: boolean) => void;
  disabled?: boolean;
  testId: string;
}) {
  return (
    <label className="flex items-start gap-2 text-xs">
      <input
        type="checkbox"
        checked={checked}
        onChange={(e) => onChange(e.target.checked)}
        disabled={disabled}
        className="mt-0.5 h-4 w-4 shrink-0 rounded border-input accent-primary"
        data-testid={testId}
      />
      <span>
        <span className="font-medium text-foreground/80">{label}</span>
        {hint && <span className="block text-[11px] text-muted-foreground">{hint}</span>}
      </span>
    </label>
  );
}

/** What the server would refuse, said where it can be fixed. */
export function ProblemLine({ text, testId }: { text: string; testId: string }) {
  return (
    <p className="flex items-start gap-1.5 text-xs text-destructive" role="alert" data-testid={testId}>
      <AlertCircle className="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden />
      <span>{text}</span>
    </p>
  );
}

/**
 * How this knowledge base indexes images (`multimodal`): what is stored per image
 * and which model writes the captions. Which source reads images is set on the
 * source itself.
 */
export function RagMediaSettings({
  knowledgeBase,
  minScore,
  onChange,
  readOnly,
  renderParameters,
  parameterCache,
}: {
  knowledgeBase: KnowledgeBaseMedia;
  /** The knowledge base's own threshold, which images use when they have none. */
  minScore: number;
  onChange: (multimodal: MultimodalSettings) => void;
  readOnly?: boolean;
  /** Kept by the editor: this component is unmounted while its section is closed. */
  parameterCache: MutableRefObject<Record<string, Record<string, string>>>;
  /** The editor's parameter form (secret picker and free keys included). */
  renderParameters: (
    provider: string,
    entries: Record<string, string>,
    onChange: (entries: Record<string, string>) => void,
    hints: CaptionParamHint[],
  ) => ReactNode;
}) {
  const { t } = useTranslation();
  const multimodal = knowledgeBase.multimodal ?? {};
  const companion = multimodal.companionText;
  const provider = companion?.provider?.trim() ?? "";
  const problem = multimodalProblem(knowledgeBase);

  const patch = (change: Partial<MultimodalSettings>) => onChange({ ...multimodal, ...change });
  const patchCompanion = (change: Partial<NonNullable<MultimodalSettings["companionText"]>>) =>
    patch({ companionText: { ...companion, ...change } });

  const setVectors = (mode: MediaVectorMode | undefined) => {
    const stored = multimodal.vectors;
    // A map can hold other modalities; only the image entry is this field's.
    if (mode && stored != null && typeof stored === "object") {
      patch({ vectors: { ...stored, image: mode } });
    } else if (!mode && stored != null && typeof stored === "object") {
      // "Default" is image and caption: say so where the map's own default would give less.
      const rest: Record<string, unknown> = { ...stored };
      delete rest.image;
      const fallback = String(rest.default ?? "BOTH").trim().toUpperCase();
      if (fallback !== "BOTH") rest.image = "BOTH";
      patch({ vectors: Object.keys(rest).length > 0 ? (rest as typeof stored) : undefined });
    } else {
      patch({ vectors: mode });
    }
  };

  const setProvider = (next: string) => {
    if (provider && companion?.parameters) parameterCache.current[provider] = companion.parameters;
    patchCompanion({ provider: next || undefined, parameters: next ? parameterCache.current[next] : undefined });
  };

  const spec = modelParamSpec(provider);
  const hints: CaptionParamHint[] = [
    {
      key: spec.modelKey,
      required: true,
      example: LLM_PROVIDERS.find((p) => p.id === provider)?.defaultModel || undefined,
    },
    ...(spec.credentialKey ? [{ key: spec.credentialKey, required: !spec.credentialOptional }] : []),
  ];

  return (
    <div className="space-y-3" data-testid="rag-media-settings">
      <CheckSetting
        label={t("ragEditor.media.enable", "Index images")}
        hint={t(
          "ragEditor.media.enableHint",
          "Makes pictures searchable. Off by default. Each Files or Google Drive source then has its own switch for reading them.",
        )}
        checked={multimodal.enabled === true}
        onChange={(enabled) => patch({ enabled })}
        disabled={readOnly}
        testId="rag-media-enabled"
      />

      {multimodal.enabled && (
        <>
          <Field
            label={t("ragEditor.media.vectors", "Stored for each image")}
            hint={t(
              "ragEditor.media.vectorsHint",
              "The image itself finds what looks similar; the caption finds what the words describe. Storing both means two paid calls per image.",
            )}
          >
            {(control) => (
              <select
                {...control}
                className={INPUT}
                value={imageVectors(multimodal.vectors) ?? ""}
                onChange={(e) => setVectors((e.target.value || undefined) as MediaVectorMode | undefined)}
                disabled={readOnly}
                data-testid="rag-media-vectors"
              >
                <option value="">{t("ragEditor.media.vectorsDefault", "Default (image and caption)")}</option>
                <option value="BOTH">{t("ragEditor.media.vectorsBoth", "Image and caption")}</option>
                <option value="MEDIA">{t("ragEditor.media.vectorsMedia", "Image only")}</option>
                <option value="CAPTION">{t("ragEditor.media.vectorsCaption", "Caption only")}</option>
              </select>
            )}
          </Field>

          <Field
            label={t("ragEditor.media.captionModel", "Caption model")}
            hint={t(
              "ragEditor.media.captionModelHint",
              "A chat model that can see images and describes each one in words. Every indexed image is sent to it.",
            )}
          >
            {(control) => (
              <ProviderSelect
                id={control.id}
                value={provider}
                onChange={setProvider}
                disabled={readOnly}
                className={INPUT}
                testId="rag-media-caption-provider"
                leadingOptions={<option value="">{t("ragEditor.media.captionNone", "None")}</option>}
              />
            )}
          </Field>
          {provider &&
            renderParameters(
              provider,
              companion?.parameters ?? {},
              (parameters) =>
                patchCompanion({ parameters: Object.keys(parameters).length > 0 ? parameters : undefined }),
              hints,
            )}

          <EditorSection
            label={t("ragEditor.media.advanced", "Advanced image settings")}
            defaultOpen={false}
            toggleTestId="rag-media-advanced"
          >
            <Field
              label={t("ragEditor.media.minScore", "Image similarity score")}
              hint={t(
                "ragEditor.media.minScoreHint",
                "How close an image must be to the question, from 0 to 1. Empty uses the knowledge base's score, {{score}}.",
                { score: minScore },
              )}
            >
              {(control) => (
                <NumberInput
                  {...control}
                  className={INPUT}
                  min={0}
                  max={1}
                  step={0.05}
                  value={multimodal.mediaMinScore ?? undefined}
                  onChange={(mediaMinScore) => patch({ mediaMinScore })}
                  placeholder={String(minScore)}
                  disabled={readOnly}
                  data-testid="rag-media-min-score"
                />
              )}
            </Field>
            {provider && (
              <>
                <Field
                  label={t("ragEditor.media.instructions", "Caption instructions")}
                  hint={t(
                    "ragEditor.media.instructionsHint",
                    "What the caption model is asked. Empty asks it to transcribe visible text, describe the picture and name nobody from their appearance.",
                  )}
                >
                  {(control) => (
                    <textarea
                      {...control}
                      rows={3}
                      className="w-full rounded-md border border-input bg-background px-2 py-1.5 text-sm text-foreground focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-60"
                      value={companion?.instructions ?? ""}
                      onChange={(e) => patchCompanion({ instructions: e.target.value || undefined })}
                      disabled={readOnly}
                      data-testid="rag-media-instructions"
                    />
                  )}
                </Field>
                <Field
                  label={t("ragEditor.media.maxTokens", "Longest caption (tokens)")}
                  hint={t("ragEditor.media.maxTokensHint", "Empty means 512; at most {{max}}.", {
                    max: MAX_CAPTION_TOKENS,
                  })}
                >
                  {(control) => (
                    <NumberInput
                      {...control}
                      integer
                      className={INPUT}
                      min={1}
                      max={MAX_CAPTION_TOKENS}
                      value={companion?.maxOutputTokens ?? undefined}
                      onChange={(maxOutputTokens) => patchCompanion({ maxOutputTokens })}
                      placeholder="512"
                      disabled={readOnly}
                      data-testid="rag-media-max-tokens"
                    />
                  )}
                </Field>
              </>
            )}
          </EditorSection>

          {problem ? (
            <ProblemLine text={ragProblemText(t, problem)} testId="rag-media-problem" />
          ) : (
            <MediaStatusLine
              media={{ enabled: true, acknowledgeProviderProcessing: true }}
              knowledgeBase={knowledgeBase}
              testId="rag-media-summary"
            />
          )}
        </>
      )}
    </div>
  );
}

/**
 * The `documentIndex` flag: this knowledge base holds the chunks of users' own
 * documents instead of an agent's knowledge. The server never lets it be switched
 * off once saved, so a saved one is shown as a fact, not as a choice.
 */
export function DocumentIndexSetting({
  knowledgeBase,
  saved,
  isNew,
  onChange,
  readOnly,
}: {
  knowledgeBase: CheckedKnowledgeBase;
  /** The stored configuration is a document index already. */
  saved: boolean;
  isNew: boolean;
  onChange: (documentIndex: boolean | undefined) => void;
  readOnly?: boolean;
}) {
  const { t } = useTranslation();
  const problem = documentIndexProblem(knowledgeBase, isNew);
  return (
    <div className="space-y-2" data-testid="rag-document-index">
      <CheckSetting
        label={t("ragEditor.documentIndex.enable", "Use as a document index")}
        hint={
          saved
            ? t(
                "ragEditor.documentIndex.savedHint",
                "This is a document index and stays one. Its vector store and embedding model cannot be changed, and agents cannot use it as a knowledge base.",
              )
            : t(
                "ragEditor.documentIndex.enableHint",
                "Holds the documents users add to their conversations and libraries, so agents can search them by meaning. Off by default. Once saved it cannot be switched off, and no workflow may use it as a knowledge base.",
              )
        }
        checked={knowledgeBase.documentIndex === true}
        onChange={(checked) => onChange(checked || undefined)}
        // A flag removed in the JSON tab must stay restorable here.
        disabled={readOnly || (saved && knowledgeBase.documentIndex === true)}
        testId="rag-document-index-toggle"
      />
      {problem && <ProblemLine text={ragProblemText(t, problem)} testId="rag-document-index-problem" />}
    </div>
  );
}
