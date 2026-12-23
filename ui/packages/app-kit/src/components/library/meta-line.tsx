import { Fragment } from "react";

/**
 * Short facts on one line, separated by dots. Each keeps its own direction: in a
 * right-to-left page a Latin name beside a date otherwise swaps places with it.
 */
export function MetaLine({ parts }: { parts: ReadonlyArray<string | null | undefined> }) {
  return parts
    .filter((part): part is string => !!part)
    .map((part, i) => (
      <Fragment key={i}>
        {i > 0 && " · "}
        <bdi>{part}</bdi>
      </Fragment>
    ));
}
