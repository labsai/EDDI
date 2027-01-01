import { buildToolApprovals, endpointsForScope, type OperatorScope } from "./tool-scopes";
import {
  buildOperatorSystemPrompt,
  defaultOperatorPromptBody,
  safetyPreambleForScope,
} from "./system-prompt";
import { DEFAULT_BRAND } from "@eddi/app-kit/lib/brand";

const SCOPES: readonly OperatorScope[] = ["read_only", "read_write"];

/**
 * The canonical text of everything operator provisioning derives from Manager
 * code rather than from the admin's choices: the approval gate, and per scope
 * the endpoint allow-list, the safety preamble, the default instructions and
 * the prompt as it is actually sent.
 *
 * `scripts/check-operator-revision.mjs` renders this at a pull request's base
 * and at its head. When the two differ, the PR changed what every existing
 * operator would be rebuilt with, so it must add a revision note under
 * `revisions/` (see `revisions/README.md`) — that is what tells deployments to
 * upgrade.
 *
 * This module is deliberately kept free of anything but the prompt, the
 * allow-list and the brand, so that script can load it straight out of git at
 * any commit (`scripts/lib/git-module-loader.mjs` resolves no npm packages and
 * no `import.meta.glob`). Do not import the revision number, the API client or
 * an npm package here.
 *
 * Deliberately excluded: the model, provider, credential, environment, base URL
 * and auth mode (admin choices, carried across an upgrade unchanged), the
 * tool-iteration budget (a backend-ceiling constant, not operator knowledge) and
 * the deployment's brand. The preamble names the product, so it is rendered with
 * the EDDI default: a rebrand is a deployment's own choice, not a change to what
 * this Manager provisions.
 */
export function operatorProvisioningSource(): string {
  return JSON.stringify({
    gate: buildToolApprovals(),
    scopes: SCOPES.map((scope) => ({
      scope,
      endpoints: endpointsForScope(scope),
      preamble: safetyPreambleForScope(scope, DEFAULT_BRAND.productName),
      defaultBody: defaultOperatorPromptBody(scope),
      // The text provisioning actually sends: the same prompt after literal braces
      // are escaped for Qute, so a change to that escaping reaches existing operators.
      sentPrompt: buildOperatorSystemPrompt(
        defaultOperatorPromptBody(scope),
        scope,
        DEFAULT_BRAND.productName,
      ),
    })),
  });
}
