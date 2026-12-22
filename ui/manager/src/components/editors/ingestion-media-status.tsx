import { useTranslation } from "react-i18next";
import type { TFunction } from "i18next";
import { Image as ImageIcon } from "lucide-react";
import { cn } from "@eddi/app-kit/lib/utils";
import {
  mediaStatus,
  type KnowledgeBaseMedia,
  type MediaSourceSettings,
  type ModalityStatus,
} from "@/lib/media-status";

/**
 * What a source does with media files: off, enabled but blocked, or which
 * vectors each image gets — including the fallback to captions when the
 * embedding model cannot embed images itself.
 */
export function MediaStatusLine({
  media,
  knowledgeBase,
  testId,
}: {
  media?: MediaSourceSettings;
  knowledgeBase?: KnowledgeBaseMedia;
  testId: string;
}) {
  const { t } = useTranslation();
  const status = mediaStatus(media, knowledgeBase);
  let text: string;
  let warn = false;
  if (status.state === "off") {
    text = t("ragEditor.media.off", "Off: images are not indexed (settings.media)");
  } else if (status.state === "blocked") {
    warn = true;
    text =
      status.reason === "kbDisabled"
        ? t(
            "ragEditor.media.kbDisabled",
            "Enabled on this source, but multimodal is off on the knowledge base, so no media is indexed",
          )
        : t(
            "ragEditor.media.notAcknowledged",
            "Enabled, but acknowledgeProviderProcessing is not set: the knowledge base will not save",
          );
  } else {
    warn = status.modalities.some((modality) => modality.mode === null);
    text = status.modalities.map((modality) => modalityText(t, modality)).join(" · ");
  }
  return (
    <p
      className={cn(
        "mt-2 flex items-start gap-1.5 text-[11px]",
        warn ? "text-warn-700 dark:text-warn-400" : "text-muted-foreground",
      )}
      data-testid={testId}
      data-state={status.state}
    >
      <ImageIcon className="mt-0.5 h-3 w-3 shrink-0" aria-hidden />
      <span>
        <span className="font-medium">{t("ragEditor.media.title", "Media")}: </span>
        {text}
      </span>
    </p>
  );
}

function modalityText(t: TFunction, status: ModalityStatus): string {
  if (status.mode === null) {
    return t(
      "ragEditor.media.imageSkipped",
      "Images are skipped: the embedding model cannot embed them and no companion model is configured",
    );
  }
  if (status.fallback) {
    return t(
      "ragEditor.media.imageFallback",
      "Images: a caption vector only, because the embedding model cannot embed images itself",
    );
  }
  switch (status.mode) {
    case "MEDIA":
      return t("ragEditor.media.imageMedia", "Images: a native image vector only");
    case "CAPTION":
      return t("ragEditor.media.imageCaption", "Images: a caption vector only");
    default:
      return t("ragEditor.media.imageBoth", "Images: a native image vector and a caption vector per image");
  }
}
