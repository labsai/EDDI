import { describe, expect, it } from "vitest";
import { render } from "@testing-library/react";
import { isolateReferences } from "@eddi/app-kit/components/shared/isolate-references";

describe("isolateReferences", () => {
  it("returns a sentence without a reference as it is", () => {
    expect(isolateReferences("No reference, only {{this}} and $5.")).toBe("No reference, only {{this}} and $5.");
  });

  it("isolates every reference left-to-right without changing the sentence", () => {
    const sentence = "Use ${vault:key} or ${vars:key}, not ${connection:…}.";
    const { container } = render(<p>{isolateReferences(sentence)}</p>);

    expect(container).toHaveTextContent(sentence);
    expect([...container.querySelectorAll('bdi[dir="ltr"]')].map((e) => e.textContent)).toEqual([
      "${vault:key}",
      "${vars:key}",
      "${connection:…}",
    ]);
  });
});
