import type { TFunction } from "i18next";
import type { WatchProblem, WatchUrlProblem } from "./watch-channel";

function urlText(t: TFunction, problem: WatchUrlProblem): string {
  switch (problem) {
    case "required": return t("sourceWatch.problem.urlRequired", "A URL is required.");
    case "tooLong": return t("sourceWatch.problem.urlTooLong", "The URL is longer than 2048 characters.");
    case "reference": return t("sourceWatch.problem.urlReference", "The URL must not contain a ${…} reference: a watch reads public addresses only.");
    case "notHttp": return t("sourceWatch.problem.urlNotHttp", "The URL must be an http or https address.");
    case "userInfo": return t("sourceWatch.problem.urlUserInfo", "The URL must not carry a user name or password.");
    case "credentialQuery": return t("sourceWatch.problem.urlCredentialQuery", "The URL must not carry a key or token in its query.");
  }
}

export function watchProblemText(t: TFunction, problem: WatchProblem): string {
  switch (problem.code) {
    case "noSources": return t("sourceWatch.problem.noSources", "Add at least one source.");
    case "tooManySources": return t("sourceWatch.problem.tooManySources", "A watch holds at most 50 sources.");
    case "sourceId": return t("sourceWatch.problem.sourceId", "Source {{source}}: the ID needs 1 to 40 characters from a–z, 0–9 and '-'.", { source: problem.source });
    case "sourceIdTwice": return t("sourceWatch.problem.sourceIdTwice", "Source ID {{source}} is used twice.", { source: problem.source });
    case "sourceType": return t("sourceWatch.problem.sourceType", "Source {{source}}: the only supported type is feed.", { source: problem.source });
    case "sourceUrl": return t("sourceWatch.problem.sourceUrl", "Source {{source}}: {{reason}}", { source: problem.source, reason: urlText(t, problem.url) });
    case "labelTooLong": return t("sourceWatch.problem.labelTooLong", "Source {{source}}: the label is longer than 200 characters.", { source: problem.source });
    case "tags": return t("sourceWatch.problem.tags", "Source {{source}}: at most 10 tags of 50 characters each.", { source: problem.source });
    case "terms": return t("sourceWatch.problem.terms", "Filter terms: at most 100 per list, each up to 200 characters.");
    case "cronAndPoll": return t("sourceWatch.problem.cronAndPoll", "Use either an interval or fixed times, not both.");
    case "cron": return t("sourceWatch.problem.cron", "Enter a 5-field cron expression.");
    case "cronGap": return t("sourceWatch.problem.cronGap", "The times must be at least 5 minutes apart.");
    case "range":
      if (problem.field === "pollSeconds") return t("sourceWatch.problem.interval", "The interval must be from 5 to 1440 minutes.");
      return t("sourceWatch.problem.range", "{{field}} must be a whole number from {{min}} to {{max}}.", { field: problem.field, min: problem.min, max: problem.max });
    case "events": return t("sourceWatch.problem.events", "The events must include new items, and may add changed ones.");
    case "firstRun": return t("sourceWatch.problem.firstRun", "The first run must be baseline or latest.");
    case "mode": return t("sourceWatch.problem.mode", "The delivery mode must be digest or per item.");
    case "backlogDigest":
      return t("sourceWatch.problem.backlogDigest", "A team backlog target delivers item by item: choose one start per item.");
    case "backlogTemplate":
      return t("sourceWatch.problem.backlogTemplate", "The input template does not apply when every target is a team backlog. Clear it.");
    case "budget": return t("sourceWatch.problem.budget", "The daily budget must be a positive amount, or empty.");
    case "templateTooLong": return t("sourceWatch.problem.templateTooLong", "The input template is longer than 4000 characters.");
  }
}
