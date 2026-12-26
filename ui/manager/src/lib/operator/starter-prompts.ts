/**
 * Suggested opening questions, shown by the operator chat (page and drawer).
 *
 * Apart from system-prompt.ts because the drawer is in the first load and the
 * prompt text must not be.
 */
export const OPERATOR_STARTER_PROMPTS: readonly string[] = [
  "operator.starters.whatsDeployed",
  "operator.starters.recentConversations",
  "operator.starters.healthCheck",
  "operator.starters.diagnoseAgent",
] as const;
