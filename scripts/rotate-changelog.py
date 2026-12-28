#!/usr/bin/env python3
"""Rotate the oldest entries and register rows out of docs/changelog.md into
docs/changelog/<YYYY-MM>.md.

The nightly collation job (`.github/workflows/changelog-collate.yml`) runs this
straight after `collate-changelog.py`, so in normal operation nobody has to.
Run it by hand when ChangelogRotationTest fails between collations, or to make
room before adding a long entry:

    python scripts/rotate-changelog.py            # rotate down to the target
    python scripts/rotate-changelog.py --check    # report only, change nothing

Two different thresholds, deliberately: rotation trims the live file back to
TARGET_BYTES (200 KB) whenever it is over that, while ChangelogRotationTest —
and `--check` — fail only at CAP_BYTES (250 KB). Rotating at the cap would mean
the session that wrote the entry pushing the file over it is the session told to
rotate, so the gap is the headroom that keeps that chore off the critical path.
The consequence is that a nightly run rotates a file that is under the cap, and
is supposed to.

Why a script rather than a paragraph of instructions: the mechanical part is
easy to get wrong in a way nothing catches. Archived text moves one directory
deeper, so every relative link in it needs one more `../` — except the ones
inside code spans and fenced blocks, which are documentation *of* link syntax
(the `![alt](uri)` rows in the output-format tables) and must be left alone. A
hand-rotation that misses either half produces broken links or corrupted
examples, and both survive review easily. That transform lives in
`changelog_common.py`, beside its inverse.

The two running registers (Decision Log, Regression Notes) are rotated too,
row by row. Each may keep REGISTER_SHARE_BYTES of the live file; beyond that the
oldest rows BY DATE (the tables are not strictly date-ordered) move to the
archive of the month each row is dated, under a heading of the same name at the
bottom of that file. Rows that stay, and rows that move, keep their relative
order. Only a complete single-line table row that leads with a real date is ever
moved: anything else in a register — undated rows, rows broken over several
lines, rows with a same-page `#anchor` link, prose — stays exactly where it is.
Entries then get whatever the target leaves.

The archives are written before the live file. If a run by hand is interrupted,
restore docs/ from git before running it again: a rerun on the half-written
files would archive the same text twice.

The Archive table in docs/changelog.md is regenerated from what is on disk, so
it cannot drift from the files it points at.
"""
import argparse
import collections
import os
import re
import sys

from changelog_common import (
    ARCHIVE_DIR,
    CAP_BYTES,
    LIVE,
    REGISTER,
    REGISTER_HEADINGS,
    REGISTER_SHARE_BYTES,
    ROW_DATE,
    SEPARATOR_ROW,
    TABLE_ROW,
    TARGET_BYTES,
    fence_mask,
    heading_indices,
    is_real_date,
    merge_register,
    month_of,
    normalised_size,
    pretty_month,
    read,
    redepth,
    register_separator,
    require_repo_root,
    split_sections,
    write,
)

ARCHIVE_ROW = re.compile(r"^\| \[.*?\]\(changelog/\d{4}-\d{2}\.md\) \|.*\|$", re.MULTILINE)

SUMMARY = os.path.join("docs", "SUMMARY.md")
SUMMARY_ANCHOR = "- [Changelog](changelog.md)"
SUMMARY_ENTRY = re.compile(r"^\s+- \[.*?\]\(changelog/\d{4}-\d{2}\.md\)\s*$")
# Any indented child of the anchor, month archive or not — the "Pending entries"
# link is one of these, and must survive being regenerated around.
SUMMARY_CHILD = re.compile(r"^\s+- \[")


def archives_on_disk():
    """Every archive file, newest month first."""
    if not os.path.isdir(ARCHIVE_DIR):
        return []
    found = []
    for name in sorted(os.listdir(ARCHIVE_DIR), reverse=True):
        m = re.match(r"^(\d{4}-\d{2})\.md$", name)
        if m:
            found.append((m.group(1), name))
    return found


def update_summary():
    """Regenerate SUMMARY.md's changelog sub-list from the files on disk.

    A rotation that creates a new archive and does not list it here fails
    DocumentationLinksTest — the page exists under docs/ and nothing navigates
    to it. That used to be a printed reminder, which is a step a tired human
    skips and an automated rotation cannot perform at all.
    """
    if not os.path.isfile(SUMMARY):
        return
    lines = read(SUMMARY).split("\n")
    try:
        anchor = lines.index(SUMMARY_ANCHOR)
    except ValueError:
        sys.exit("docs/SUMMARY.md has no '%s' line to hang the archives from." % SUMMARY_ANCHOR)

    # Consume EVERY indented child, not just the month rows. Stopping at the
    # first non-month line meant that moving the "Pending entries" link above
    # the months — a perfectly natural place for it — had the regenerated list
    # inserted above it while the old month rows stayed below it, doubling
    # them. Nothing would have caught that: every duplicated link resolves.
    end = anchor + 1
    while end < len(lines) and SUMMARY_CHILD.match(lines[end]):
        end += 1
    children = lines[anchor + 1:end]

    months = ["  - [%s](changelog/%s)" % (pretty_month(mo), name)
              for mo, name in archives_on_disk()]
    listed = months + [c for c in children if not SUMMARY_ENTRY.match(c)]
    if children == listed:
        return
    write(SUMMARY, "\n".join(lines[:anchor + 1] + listed + lines[end:]))
    print("  %-28s <- %d archives listed" % (SUMMARY, len(months)))


def rebuild_archive_table(header, pending):
    """Regenerate the Archive table from the files on disk, as they will be once
    the `pending` {path: text} archives are written."""
    names = dict((name, mo) for mo, name in archives_on_disk())
    names.update((os.path.basename(path), os.path.basename(path)[:-3]) for path in pending)
    rows = []
    for name, mo in sorted(names.items(), reverse=True):
        path = os.path.join(ARCHIVE_DIR, name)
        content = pending[path] if path in pending else read(path)
        # Register sections are not entries.
        count = sum(1 for l in content.split("\n") if l.startswith("## ") and not REGISTER.match(l))
        rows.append("| [%s](changelog/%s) | %d | %.0f KB |"
                    % (pretty_month(mo), name, count, len(content.encode("utf-8")) / 1024))
    if not rows:
        return header
    if not ARCHIVE_ROW.search(header):
        sys.exit("Could not find the Archive table in docs/changelog.md — fix the header by hand.")
    first = ARCHIVE_ROW.search(header)
    end = list(ARCHIVE_ROW.finditer(header))[-1].end()
    return header[:first.start()] + "\n".join(rows) + header[end:]


def size_of(text):
    return len(text.encode("utf-8"))


def split_register(body):
    """(section without its oldest rows, [(date, row)] taken out, table head).

    Takes rows out until the section fits REGISTER_SHARE_BYTES, oldest date
    first. What is kept is the newest by date; among rows of one date, the ones
    nearer the top. See the module docstring for what may move at all.
    """
    lines = body.split("\n")
    inside, _ = fence_mask(lines)
    sep = next((i for i, l in enumerate(lines) if not inside[i] and SEPARATOR_ROW.match(l)), None)
    if sep is None or sep == 0:
        return body, [], []

    movable = {}
    for i in range(sep + 1, len(lines)):
        row = ROW_DATE.match(lines[i])
        if inside[i] or not row or not TABLE_ROW.match(lines[i]) or not is_real_date(row.group(1)):
            continue
        # A line directly after a row is part of it unless it is the next row,
        # a blank or the closing rule; moving the row alone would orphan it.
        after = lines[i + 1].strip() if i + 1 < len(lines) else ""
        if after and after != "---" and not after.startswith("|"):
            continue
        # A same-page link points at a heading of the live file and would resolve
        # against the archive after the move.
        if "](#" in lines[i]:
            continue
        movable[i] = row.group(1)

    if size_of(body) <= REGISTER_SHARE_BYTES:
        return body, [], []

    room = REGISTER_SHARE_BYTES - size_of("\n".join(l for i, l in enumerate(lines) if i not in movable))
    # Stable sort: newest first, and top-to-bottom within a date.
    newest_first = sorted(movable, key=lambda i: movable[i], reverse=True)
    staying = set()
    for i in newest_first:
        room -= size_of(lines[i]) + 1
        if room < 0:
            break
        staying.add(i)

    moved = [i for i in sorted(movable) if i not in staying]
    gone = set(moved)
    kept = "\n".join(l for i, l in enumerate(lines) if i not in gone)
    return kept, [(movable[i], lines[i]) for i in moved], lines[sep - 1:sep + 1]


def archive_text(path, month, entry_bodies, register_rows):
    """The new content of one month's archive.

    `register_rows` is {register heading: (table head, [rows])}.
    """
    if os.path.exists(path):
        existing = read(path)
    else:
        existing = ("# Changelog — " + pretty_month(month) + "\n\n"
                    "> Archived entries for " + pretty_month(month) + ", newest first. "
                    "For recent work see [the live changelog](../changelog.md).\n\n"
                    "---\n\n")

    lines = existing.split("\n")
    starts = [i for i in heading_indices(lines) if REGISTER.match(lines[i])]
    sections = collections.OrderedDict()
    for n, start in enumerate(starts):
        end = starts[n + 1] if n + 1 < len(starts) else len(lines)
        sections[lines[start].rstrip()] = "\n".join(lines[start:end]).rstrip() + "\n"
    entries = "\n".join(lines[:starts[0]]).rstrip() + "\n\n" if starts else existing

    if entry_bodies:
        # Newest-first ordering holds inside an archive too, so rotated entries
        # go above what is already there.
        block = "\n".join(redepth(b) for b in entry_bodies)
        head, sep, rest = entries.partition("\n---\n\n")
        if not sep:
            entries = entries + "\n" + block
        elif rest:
            entries = head + sep + block + "\n" + rest
        else:
            entries = head + sep + block

    for heading, (table_head, rows) in register_rows.items():
        rows = [redepth(row) for row in rows]
        if heading in sections:
            sections[heading] = merge_register(sections[heading], heading, rows, path)
        else:
            sections[heading] = "\n".join(
                [heading, "", "_Rows moved out of [the live register](../changelog.md)._", ""]
                + table_head + rows) + "\n"

    if not sections:
        return entries
    ordered = sorted(sections, key=REGISTER_HEADINGS.index)
    entries = entries.rstrip() + "\n"
    return entries + register_separator([entries]) + "\n".join(sections[h] for h in ordered)


def plan(header, keep, move, registers, rows_by_month):
    """(live text, {archive path: text}) for one choice of entries to keep."""
    # Assign months, inheriting from the newest kept entry so an undated
    # continuation lands with the entry it continues.
    fallback = month_of(keep[-1][0], None) if keep else None
    by_month = collections.OrderedDict()
    for heading, body in move:
        fallback = month_of(heading, fallback)
        if fallback is None:
            sys.exit("Cannot date entry: " + heading[:80])
        by_month.setdefault(fallback, []).append(body)

    pending = collections.OrderedDict()
    for mo in sorted(set(by_month) | set(rows_by_month), reverse=True):
        path = os.path.join(ARCHIVE_DIR, mo + ".md")
        pending[path] = archive_text(path, mo, by_month.get(mo, []), rows_by_month.get(mo, {}))

    kept_bodies = [b for _, b in keep]
    live = (rebuild_archive_table(header, pending) + "\n"
            + "\n".join(kept_bodies)
            + register_separator(kept_bodies)
            + "\n".join(b for _, b in registers))
    return live, pending


def main():
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--check", action="store_true", help="report only, change nothing")
    args = ap.parse_args()

    require_repo_root()

    size = normalised_size(LIVE)
    print(f"docs/changelog.md is {size:,} bytes "
          f"(cap {CAP_BYTES:,}, rotate target {TARGET_BYTES:,})")

    if args.check:
        print("OVER CAP — rotation needed" if size > CAP_BYTES else "under cap — no rotation needed")
        return 1 if size > CAP_BYTES else 0

    if size <= TARGET_BYTES:
        print("Already at or below the target; nothing to do.")
        return 0

    text = read(LIVE)
    header, entries, registers = split_sections(text)

    # Registers first: entries get what is left.
    trimmed, rows_by_month, moved_rows = [], {}, 0
    for heading, body in registers:
        kept_body, rows, table_head = split_register(body)
        trimmed.append((heading, kept_body))
        moved_rows += len(rows)
        for date, row in rows:
            month = rows_by_month.setdefault(date[:7], {})
            month.setdefault(heading.rstrip(), (table_head, []))[1].append(row)
    registers = trimmed

    register_bytes = sum(size_of(b) for _, b in registers)
    budget = TARGET_BYTES - size_of(header) - register_bytes
    count, used = 0, 0
    for _, body in entries:
        used += size_of(body) + 1
        if used > budget:
            break
        count += 1

    # The estimate above uses the old header. The Archive table grows with the
    # rotation, so measure the text that would actually be written.
    while True:
        live, pending = plan(header, entries[:count], entries[count:], registers, rows_by_month)
        if size_of(live) <= TARGET_BYTES or count == 0:
            break
        count -= 1

    if size_of(live) > TARGET_BYTES or (entries and count == 0):
        newest = size_of(entries[0][1]) if entries else 0
        sys.exit(
            "Cannot rotate: the newest entry does not fit under the %s-byte target.\n"
            "  header: %s bytes\n"
            "  running registers, after moving every row they may give up: %s bytes\n"
            "  newest entry: %s bytes\n"
            "Nothing was written. Shrink whichever of these is out of proportion: split the "
            "entry, or look in the registers for lines that are not dated single-line rows, "
            "which never move."
            % tuple(format(n, ",") for n in (TARGET_BYTES, size_of(header), register_bytes, newest)))

    move = entries[count:]
    if not move and not moved_rows:
        print("Nothing to move.")
        return 0

    os.makedirs(ARCHIVE_DIR, exist_ok=True)
    for path, content in pending.items():
        write(path, content)
        print("  %s updated" % path)
    write(LIVE, live)

    update_summary()

    print(f"moved {len(move)} entries and {moved_rows} register rows; "
          f"docs/changelog.md is now {normalised_size(LIVE):,} bytes")
    return 0


if __name__ == "__main__":
    sys.exit(main())
