import { describe, it, expect, vi } from "vitest";
import { useState } from "react";
import { fireEvent, screen } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { NumberInput } from "@eddi/app-kit/components/editors/number-input";

/** A parent that stores what the field reports, like every editor does. */
function Harness({
  initial,
  emptyValue,
  onValue,
}: {
  initial: number | undefined;
  emptyValue?: number;
  onValue?: (v: number | undefined) => void;
}) {
  const [value, setValue] = useState<number | undefined>(initial);
  return (
    <>
      <NumberInput
        value={value}
        emptyValue={emptyValue}
        integer
        onChange={(v) => {
          setValue(v);
          onValue?.(v);
        }}
        data-testid="num"
      />
      <button type="button" onClick={() => setValue(42)}>
        reset
      </button>
    </>
  );
}

describe("NumberInput", () => {
  it("does not append to the fallback after the field is cleared (-1 then 8 is 8, not -18)", async () => {
    // The editors rendered `value={x ?? -1}` with `parseInt(v) || -1`:
    // clearing stored -1, -1 was rendered back, and the next key appended to it.
    const user = userEvent.setup();
    const onValue = vi.fn();
    renderWithProviders(<Harness initial={-1} emptyValue={-1} onValue={onValue} />);
    const input = screen.getByTestId("num");

    await user.clear(input);
    expect(input).toHaveValue(null);
    await user.type(input, "8");

    expect(input).toHaveValue(8);
    expect(onValue).toHaveBeenLastCalledWith(8);
  });

  it("reports emptyValue (or undefined) while the field is empty", async () => {
    const user = userEvent.setup();
    const onValue = vi.fn();
    renderWithProviders(<Harness initial={5} onValue={onValue} />);
    await user.clear(screen.getByTestId("num"));
    expect(onValue).toHaveBeenLastCalledWith(undefined);
  });

  it("shows the stored fallback once the user leaves an empty field", () => {
    renderWithProviders(<Harness initial={5} emptyValue={0} />);
    const input = screen.getByTestId("num");
    fireEvent.change(input, { target: { value: "" } });
    expect(input).toHaveValue(null);
    fireEvent.blur(input);
    expect(input).toHaveValue(0);
  });

  it("takes a value set from outside (a reset, a version switch)", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Harness initial={5} />);
    await user.click(screen.getByText("reset"));
    expect(screen.getByTestId("num")).toHaveValue(42);
  });

  it("keeps decimals unless integer is set", () => {
    const onChange = vi.fn();
    renderWithProviders(<NumberInput value={1} onChange={onChange} data-testid="dec" />);
    fireEvent.change(screen.getByTestId("dec"), { target: { value: "2.5" } });
    expect(onChange).toHaveBeenLastCalledWith(2.5);
  });
});

describe("NumberInput integer parsing", () => {
  it("does not store 1 for '1.5' in an integer field, and shows what was stored on blur", () => {
    const onValue = vi.fn();
    renderWithProviders(<Harness initial={5} emptyValue={0} onValue={onValue} />);
    const input = screen.getByTestId("num");
    fireEvent.change(input, { target: { value: "1.5" } });
    expect(onValue).not.toHaveBeenCalled();
    expect(input).toHaveAttribute("aria-invalid", "true");
    fireEvent.blur(input);
    expect(input).toHaveValue(5);
    expect(input).not.toHaveAttribute("aria-invalid");
  });

  it("keeps an invalid draft local: the stored value survives, even without an emptyValue", () => {
    // An optional field (no emptyValue) reported `undefined` for invalid text,
    // which removed the key from the config — and the save path does not look
    // at aria-invalid, so the removal was saved.
    const onValue = vi.fn();
    renderWithProviders(<Harness initial={3} onValue={onValue} />);
    const input = screen.getByTestId("num");
    fireEvent.change(input, { target: { value: "7" } });
    expect(onValue).toHaveBeenLastCalledWith(7);
    fireEvent.change(input, { target: { value: "2.5" } });
    expect(onValue).toHaveBeenCalledTimes(1);
    fireEvent.blur(input);
    expect(input).toHaveValue(7);
  });

  it("still reports the empty value for a cleared field after an invalid draft", () => {
    const onValue = vi.fn();
    renderWithProviders(<Harness initial={5} emptyValue={0} onValue={onValue} />);
    const input = screen.getByTestId("num");
    fireEvent.change(input, { target: { value: "1.5" } });
    fireEvent.change(input, { target: { value: "" } });
    expect(onValue).toHaveBeenLastCalledWith(0);
    fireEvent.blur(input);
    expect(input).toHaveValue(0);
  });

  it("stores 1000 for '1e3' and displays 1000 once the field is left", () => {
    const onValue = vi.fn();
    renderWithProviders(<Harness initial={5} onValue={onValue} />);
    const input = screen.getByTestId("num");
    fireEvent.change(input, { target: { value: "1e3" } });
    expect(onValue).toHaveBeenLastCalledWith(1000);
    fireEvent.blur(input);
    expect(input).toHaveValue(1000);
  });

  it("keeps the caller's own aria-invalid, for a value only the page can refuse", () => {
    renderWithProviders(<NumberInput value={800} onChange={() => {}} aria-invalid data-testid="num" />);
    expect(screen.getByTestId("num")).toHaveAttribute("aria-invalid", "true");
  });
});
