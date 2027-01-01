import type { GroupHitlReviewConfig } from "./api/hitl";

/**
 * A group's `hitlConfig.review`, checked as `HitlReviewConfigValidation` does:
 * whether an approver may rewrite results, and the category each phase's
 * approvals are recorded under.
 */

/** `HitlReviewConfig.DEFAULT_MAX_EDIT_CHARS` and its ceiling. */
export const DEFAULT_MAX_EDIT_CHARS = 16_000;
export const MAX_EDIT_CHARS_CEILING = 65_536;

const CATEGORY = /^[a-z0-9][a-z0-9._:/-]{0,127}$/;

export function isValidApprovalCategory(category: string): boolean {
  return CATEGORY.test(category);
}

/** Whether the server would refuse the values this editor offers. */
export function groupReviewHasErrors(review: GroupHitlReviewConfig | null | undefined): boolean {
  const max = review?.maxEditChars;
  if (max != null && (max < 1 || max > MAX_EDIT_CHARS_CEILING)) return true;
  return Object.values(review?.phaseCategories ?? {}).some(
    (category) => category !== "" && !isValidApprovalCategory(category),
  );
}

/**
 * The review block to save: cleared categories are dropped, fields without a
 * control (`reasonCodes`) are kept, and a block that says nothing is not written.
 */
export function savedGroupReview(
  review: GroupHitlReviewConfig | null | undefined,
): GroupHitlReviewConfig | undefined {
  if (!review) return undefined;
  const categories = Object.entries(review.phaseCategories ?? {}).filter(([, category]) => category !== "");
  const next: GroupHitlReviewConfig = {
    ...review,
    phaseCategories: categories.length > 0 ? Object.fromEntries(categories) : undefined,
  };
  return Object.values(next).some((value) => value != null) ? next : undefined;
}
