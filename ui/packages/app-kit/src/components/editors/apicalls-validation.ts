import type { TFunction } from "i18next";
import type { BatchRequestInstruction, HttpCall } from "./apicalls-types";

/** `ForEachInstruction.MAX_CONCURRENCY_CEILING` on the server. */
export const MAX_FOR_EACH_CONCURRENCY = 16;

export const UNKNOWN_FIELDS_VALUES = ["reject", "drop", "allow"] as const;
export const ON_ITEM_FAILURE_VALUES = ["continue", "fail"] as const;

/**
 * The first reason the server would refuse to save this call, in the order of
 * `ApiCallsConfigurationValidator`. The size ceilings are left to the server:
 * they are a deployment setting the browser does not know.
 */
export type HttpCallProblem =
  | "responseNameMissing"
  | "unknownFieldsValue"
  | "forEachFireAndForget"
  | "forEachBatch"
  | "forEachPathMissing"
  | "forEachConcurrency"
  | "forEachOnItemFailure";

/** What the server treats as "not set": null, empty or only spaces. */
function isBlank(value: unknown): boolean {
  return typeof value !== "string" || value.trim() === "";
}

function isKnown(value: unknown, known: readonly string[]): boolean {
  return isBlank(value) || known.includes(String(value).trim().toLowerCase());
}

export function httpCallProblem(call: HttpCall): HttpCallProblem | null {
  if (call.saveResponse === true && isBlank(call.responseObjectName)) return "responseNameMissing";
  if (!isKnown(call.unknownFields, UNKNOWN_FIELDS_VALUES)) return "unknownFieldsValue";
  const forEach = call.forEach;
  if (!forEach) return null;
  if (call.fireAndForget === true) return "forEachFireAndForget";
  if (call.preRequest?.batchRequests) return "forEachBatch";
  if (isBlank(forEach.pathToTargetArray)) return "forEachPathMissing";
  const concurrency = forEach.maxConcurrency;
  if (typeof concurrency === "number" && (concurrency < 1 || concurrency > MAX_FOR_EACH_CONCURRENCY)) {
    return "forEachConcurrency";
  }
  if (!isKnown(forEach.onItemFailure, ON_ITEM_FAILURE_VALUES)) return "forEachOnItemFailure";
  return null;
}

/** The plain-words reason the server would refuse this call, by problem. */
export function httpCallProblemText(t: TFunction, problem: HttpCallProblem): string {
  switch (problem) {
    case "responseNameMissing":
      return t("apiCallsEditor.problemResponseName", "Name the object the response is saved under, or turn Save Response off.");
    case "unknownFieldsValue":
      return t("apiCallsEditor.problemUnknownFields", "Choose what happens to undeclared arguments: refuse, remove or pass on.");
    case "forEachFireAndForget":
      return t(
        "apiCallsEditor.problemForEachFireAndForget",
        "Repeating a call collects every result, so it cannot be combined with Fire and Forget. Turn one of them off.",
      );
    case "forEachBatch":
      return t(
        "apiCallsEditor.problemForEachBatch",
        "This call is already repeated for each item. Remove the background batch under Pre-Request.",
      );
    case "forEachPathMissing":
      return t("apiCallsEditor.problemForEachPath", "Enter the path of the list to repeat the call for.");
    case "forEachConcurrency":
      return t("apiCallsEditor.problemForEachConcurrency", "Requests at once must be between 1 and {{max}}.", {
        max: MAX_FOR_EACH_CONCURRENCY,
      });
    case "forEachOnItemFailure":
      return t("apiCallsEditor.problemForEachOnItemFailure", "Choose what happens when one item fails.");
  }
}

/**
 * `optionalQueryParams` after the query parameters were edited: a renamed
 * parameter keeps its mark under the new name, a removed one loses it. Names
 * that matched no parameter before the edit are left as stored. `undefined`
 * when nothing is marked, so an untouched config gains no empty list.
 */
export function followQueryParams(
  optional: readonly string[] | null | undefined,
  before: Record<string, string>,
  after: Record<string, string>,
): string[] | undefined {
  if (!optional || optional.length === 0) return optional ? [] : undefined;
  const oldKeys = Object.keys(before);
  const newKeys = Object.keys(after);
  const next = optional.flatMap((name) => {
    if (newKeys.includes(name) || !oldKeys.includes(name)) return [name];
    // A rename keeps the number of rows and adds one name. Found by name, not
    // position: integer-like keys sort first.
    const added = newKeys.filter((key) => !oldKeys.includes(key));
    return newKeys.length === oldKeys.length && added.length === 1 ? added : [];
  });
  return next.length > 0 ? next : undefined;
}

/** The batch instruction the form starts with. */
export function newBatchInstruction(): BatchRequestInstruction {
  return { pathToTargetArray: "", iterationObjectName: "item" };
}
