import { render, screen } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import { OriginBadge } from "./origin-badge";

describe("OriginBadge", () => {
  it("labels mail and feed origins and nothing else", () => {
    const { container, rerender } = render(<OriginBadge origin="feed" />);
    expect(screen.getByTestId("origin-badge-feed")).toBeInTheDocument();
    rerender(<OriginBadge origin="email" />);
    expect(screen.getByTestId("origin-badge-email")).toBeInTheDocument();
    rerender(<OriginBadge origin={undefined} />);
    expect(container).toBeEmptyDOMElement();
    rerender(<OriginBadge origin="something" />);
    expect(container).toBeEmptyDOMElement();
  });
});
