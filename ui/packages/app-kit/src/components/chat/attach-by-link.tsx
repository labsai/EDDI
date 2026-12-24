/**
 * "Add PDF by link": a button for a composer's row and the small form it opens
 * above it. The server fetches the file; the browser never opens the link.
 *
 * Renders nothing where the server does not offer it. The form is positioned
 * against the composer row, which must be `relative`.
 */
import { lazy, Suspense, type ComponentProps } from "react";
import type { AttachmentStaging } from "../../hooks/use-attachment-staging";

const Control = lazy(() => import("./attach-by-link-control").then((m) => ({ default: m.AttachByLinkControl })));

export function AttachByLink({
  staging,
  ...props
}: Omit<ComponentProps<typeof Control>, "staging"> & {
  staging: Pick<AttachmentStaging, "canAddByLink" | "stageUrl">;
}) {
  if (!staging.canAddByLink) return null;
  return (
    <Suspense fallback={null}>
      <Control staging={staging} {...props} />
    </Suspense>
  );
}
