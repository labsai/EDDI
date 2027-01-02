import { api } from "@eddi/app-kit/lib/api-client";

/**
 * The EDDI user survey. A plain link, always opened with `noreferrer`: the page
 * must not learn this deployment's address. Never add a query parameter, and
 * never embed or fetch it — the Manager sends nothing on its own.
 */
export const USER_SURVEY_URL = "https://eddi.technology/survey/";

/** TAKEN and NEVER end the question for the whole deployment; LATER waits 30 days. */
export type UserSurveyAnswer = "TAKEN" | "LATER" | "NEVER";

export interface UserSurveyStatus {
  /** False when switched off or white-labelled: no card and no link. */
  enabled: boolean;
  /** Whether the dashboard card is due. */
  show: boolean;
}

/** Administrators only, as is the answer. Same-origin: the backend keeps the state. */
export function getUserSurveyStatus(): Promise<UserSurveyStatus> {
  return api.get<UserSurveyStatus>("/administration/user-survey");
}

export function answerUserSurvey(answer: UserSurveyAnswer): Promise<UserSurveyStatus> {
  return api.put<UserSurveyStatus>("/administration/user-survey", { answer });
}
