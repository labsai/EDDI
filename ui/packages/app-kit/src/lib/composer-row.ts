import type { AttachmentStaging } from "../hooks/use-attachment-staging";

/**
 * Classes for a composer row that has the link button: where the row is narrow
 * (a phone, a drawer) its message field takes a line of its own above the
 * buttons, instead of being squeezed between them. The row's parent must be an
 * `@container`. Without the button the row stays as it is.
 */
export function composerRowClasses({ canAddByLink }: Pick<AttachmentStaging, "canAddByLink">) {
  return canAddByLink
    ? { row: "@max-md:flex-wrap", field: "@max-md:order-first @max-md:basis-full", send: "@max-md:ms-auto" }
    : { row: "", field: "", send: "" };
}
