import { describe, it, expect } from "vitest";
import { useState } from "react";
import { screen, within } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { OutputEditor, type OutputConfig } from "@/components/editors/output-editor";
import { withItemType } from "@/lib/output-item-type";

/**
 * The fields each backend OutputItem class declares (modules/output/model/types).
 * The strict config parser refuses any other key with "Unknown field" (400).
 */
const DECLARED: Record<string, string[]> = {
  text: ["type", "text", "delay", "fallback"],
  image: ["type", "uri", "alt", "fallback"],
  quickReply: ["type", "value", "expressions", "isDefault", "fallback"],
  agentFace: ["type", "uri", "alt", "delay", "fallback"],
  inputField: ["type", "subType", "placeholder", "label", "defaultValue", "validation", "fallback"],
  applicationLink: ["type", "path", "label", "delay", "fallback"],
  button: ["type", "buttonType", "label", "onPress", "fallback"],
};

describe("switching an output item's type", () => {
  it.each(Object.keys(DECLARED).filter((type) => type !== "text"))(
    "a new alternative switched to %s carries no field %s does not declare",
    (type) => {
      // What every new alternative starts as.
      const switched = withItemType({ type: "text", text: "", delay: 0 }, type);
      for (const key of Object.keys(switched)) expect(DECLARED[type]).toContain(key);
      expect(switched.type).toBe(type);
    },
  );

  it("keeps what both types declare, and the fallback marker", () => {
    expect(withItemType({ type: "applicationLink", path: "/x", label: "Open", delay: 5, fallback: true }, "button")).toEqual({
      type: "button",
      label: "Open",
      fallback: true,
    });
  });

  it("keeps only string values for 'other', the backend's string map", () => {
    expect(withItemType({ type: "text", text: "hi", delay: 3 }, "other")).toEqual({ type: "other", text: "hi" });
  });

  it("the editor saves an image alternative without the text it started with", async () => {
    const user = userEvent.setup();
    let saved: OutputConfig | null = null;
    function Harness() {
      const [data, setData] = useState<OutputConfig>({
        outputSet: [
          {
            action: "greet",
            timesOccurred: 0,
            outputs: [{ valueAlternatives: [{ type: "text", text: "" }] }],
            quickReplies: [],
          },
        ],
      });
      return (
        <OutputEditor
          data={data}
          onChange={(next) => {
            saved = next as OutputConfig;
            setData(next as OutputConfig);
          }}
        />
      );
    }
    renderWithProviders(<Harness />);

    const row = (await screen.findAllByTestId("output-item-row"))[0]!;
    await user.selectOptions(within(row).getByTestId("output-item-type"), "image");
    await user.type(screen.getByTestId("output-image-uri"), "https://example.com/a.png");

    const item = saved!.outputSet[0]!.outputs[0]!.valueAlternatives[0]!;
    expect(item).toEqual({ type: "image", uri: "https://example.com/a.png" });
    expect(item).not.toHaveProperty("text");
  });
});
