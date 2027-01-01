import type { AttachmentStaging } from "../hooks/use-attachment-staging";

/**
 * Classes for a composer row whose message field takes a line of its own above
 * the buttons where the row is narrow (a phone, a drawer), instead of being
 * squeezed between them. The row's parent must be an `@container`.
 */
export const WRAPPING_COMPOSER_ROW = { row: "@max-md:flex-wrap", field: "@max-md:order-first @max-md:basis-full", send: "@max-md:ms-auto" };

/** The wrapping classes for a row that has the link button; without it the row stays as it is. */
export function composerRowClasses({ canAddByLink }: Pick<AttachmentStaging, "canAddByLink">) {
  return canAddByLink ? WRAPPING_COMPOSER_ROW : { row: "", field: "", send: "" };
}
