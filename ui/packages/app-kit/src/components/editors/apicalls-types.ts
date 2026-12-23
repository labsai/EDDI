// ─── Types matching HttpCallsConfiguration backend model ─────────────────────

export interface HttpCodeValidator {
  runOnHttpCode?: number[];
  skipOnHttpCode?: number[];
}

export interface PropertyInstruction {
  name?: string;
  valueString?: string;
  valueObject?: Record<string, unknown>;
  valueList?: unknown[];
  valueInt?: number;
  /** A whole number beyond the `int` range (EDDI 6.6+). */
  valueLong?: number;
  valueFloat?: number;
  /** A decimal at full precision (EDDI 6.6+). */
  valueDouble?: number;
  valueBoolean?: boolean;
  scope?: "step" | "conversation" | "longTerm" | "secret";
  fromObjectPath?: string;
  toObjectPath?: string;
  convertToObject?: boolean;
  override?: boolean;
  runOnValidationError?: boolean;
  httpCodeValidator?: HttpCodeValidator;
}

export interface OutputBuildingInstruction {
  pathToTargetArray?: string;
  iterationObjectName?: string;
  templateFilterExpression?: string;
  outputType?: string;
  outputValue?: string;
  httpCodeValidator?: HttpCodeValidator;
}

export interface QuickRepliesBuildingInstruction {
  pathToTargetArray?: string;
  iterationObjectName?: string;
  templateFilterExpression?: string;
  quickReplyValue?: string;
  quickReplyExpressions?: string;
  httpCodeValidator?: HttpCodeValidator;
}

/**
 * `preRequest.batchRequests`: one request per array element, sent in the
 * background. Read only when the call is `fireAndForget`.
 */
export interface BatchRequestInstruction {
  pathToTargetArray?: string;
  /** Default `obj`. */
  iterationObjectName?: string;
  templateFilterExpression?: string;
  executeCallsSequentially?: boolean;
  /** Unset or `<= 0`: the deployment default (100). */
  maxBatchSize?: number;
}

/** `forEach`: one request per array element, every result collected. */
export interface ForEachInstruction {
  pathToTargetArray?: string;
  /** Default `item`. */
  iterationObjectName?: string;
  templateFilterExpression?: string;
  /** Unset or `<= 0`: the deployment default (100). */
  maxItems?: number;
  /** 1 to 16, default 1. */
  maxConcurrency?: number;
  /** `continue` (default) or `fail`. */
  onItemFailure?: string;
  /** Unset or `<= 0`: the call's `maxResponseSizeInBytes`. */
  maxTotalResponseSizeInBytes?: number;
}

export interface HttpPreRequest {
  propertyInstructions?: PropertyInstruction[];
  batchRequests?: BatchRequestInstruction | null;
  delayBeforeExecutingInMillis?: number;
}

export interface RetryMatchingInfo {
  valuePath?: string;
  contains?: string;
  equals?: string;
  trueIfNoMatch?: boolean;
}

export interface RetryApiCallInstruction {
  maxRetries?: number;
  exponentialBackoffDelayInMillis?: number;
  /** Upper bound for one wait; the engine never waits longer than 30 s. */
  maxBackoffDelayInMillis?: number;
  retryOnHttpCodes?: number[];
  responseValuePathMatchers?: RetryMatchingInfo[];
}

export interface HttpPostResponse {
  propertyInstructions?: PropertyInstruction[];
  outputBuildInstructions?: OutputBuildingInstruction[];
  qrBuildInstructions?: QuickRepliesBuildingInstruction[];
  retryApiCallInstruction?: RetryApiCallInstruction;
}

export interface HttpRequest {
  path: string;
  method: string;
  headers: Record<string, string>;
  queryParams: Record<string, string>;
  /** Keys of `queryParams` left off the request when their value is empty. */
  optionalQueryParams?: string[] | null;
  contentType: string;
  body: string;
}

export interface HttpCall {
  name: string;
  description?: string;
  parameters?: Record<string, string>;
  actions: string[];
  saveResponse?: boolean;
  responseObjectName?: string;
  responseHeaderObjectName?: string;
  fireAndForget?: boolean;
  /**
   * Declared on the backend model but read by nothing in the engine, so the
   * form no longer offers them (batching is `preRequest.batchRequests`). Kept
   * in the type so a stored value survives a round trip untouched.
   */
  isBatchCalls?: boolean;
  iterationObjectName?: string;
  /** Unset or `<= 0`: the deployment default (30 s). */
  timeoutInMillis?: number;
  /** Unset or `<= 0`: the deployment default (2 MB). */
  maxResponseSizeInBytes?: number;
  forEach?: ForEachInstruction | null;
  /** JSON Schema of the arguments a model may pass to this call. */
  argumentSchema?: Record<string, unknown> | null;
  /** `reject` (default with a schema), `drop` or `allow`. */
  unknownFields?: string | null;
  /** Default true. */
  escapeToolArguments?: boolean | null;
  preRequest?: HttpPreRequest;
  /**
   * Always written by this editor, but a hand-written or imported config can
   * carry `null` here — the call editor guards for it rather than trusting the
   * type.
   */
  request: HttpRequest;
  postResponse?: HttpPostResponse;
}

export interface HttpCallsConfig {
  targetServerUrl?: string;
  /** One line on what this group of calls does, shown to the model by `discover_tools`. */
  description?: string | null;
  httpCalls: HttpCall[];
}
