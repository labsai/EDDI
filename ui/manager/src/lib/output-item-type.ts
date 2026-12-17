/**
 * Switching an output item's type in the Output Set editor.
 *
 * `OutputItem` is polymorphic on `type` in the backend, and a config save goes
 * through the strict parser (FAIL_ON_UNKNOWN_PROPERTIES): a field the target
 * class does not declare is a 400 "Unknown field". New alternatives start as
 * `{type: "text", text: ""}`, so switching one to `image` and keeping the rest
 * of the item saved a `text` the image class does not have, and the form had
 * no field to remove it from. A type change therefore keeps only what the new
 * type declares.
 *
 * The lists mirror `modules/output/model/types/*OutputItem.java`. `fallback` is
 * declared on `OutputItem` itself, so every type keeps it.
 */
const FIELDS_BY_TYPE: Readonly<Record<string, readonly string[] | null>> = {
  text: ["text", "delay"],
  image: ["uri", "alt"],
  quickReply: ["value", "expressions", "isDefault"],
  agentFace: ["uri", "alt", "delay"],
  inputField: ["subType", "placeholder", "label", "defaultValue", "validation"],
  applicationLink: ["path", "label", "delay"],
  button: ["buttonType", "label", "onPress"],
  // OtherOutputItem is a map of strings: any key, a string value.
  other: null,
};

const COMMON_FIELDS = ["fallback"];

/** `item` as an item of `type`, carrying over only the fields that type declares. */
export function withItemType<T extends { type: string; [key: string]: unknown }>(item: T, type: string): T {
  if (item.type === type) return item;
  const allowed = FIELDS_BY_TYPE[type];
  const next: Record<string, unknown> = { type };
  for (const [key, value] of Object.entries(item)) {
    if (key === "type" || value === undefined) continue;
    if (COMMON_FIELDS.includes(key)) {
      next[key] = value;
    } else if (allowed === null) {
      // Other: only string values survive the backend's Map<String, String>.
      if (typeof value === "string") next[key] = value;
    } else if (allowed?.includes(key)) {
      next[key] = value;
    }
  }
  return next as T;
}
