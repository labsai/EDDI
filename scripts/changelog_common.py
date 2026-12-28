#!/usr/bin/env python3
"""Shared pieces of the changelog pipeline, used by both scripts that move
entries between its three depths.

An entry lives at one of three places, and moves between them in one direction:

    docs/changelog.d/<date>-<slug>.md   a pending fragment, written by a PR
              |  collate-changelog.py
              v
    docs/changelog.md                   the live file, newest first
              |  rotate-changelog.py
              v
    docs/changelog/<YYYY-MM>.md         a monthly archive

A fragment and an archive are both one directory below the live file, so text
moving *up* loses one `../` from each relative link and text moving *down*
gains one. Getting that wrong produces broken links that render fine in the
diff and are only noticed by DocumentationLinksTest, so both transforms live
here rather than being written twice.

Fenced code blocks and code spans are excluded from every scan in this module —
the link transforms, the heading scan and the register-block scan alike. A
changelog entry frequently *quotes* the markdown it is describing, and text
inside a fence is an example rather than structure: re-depthing it corrupts the
example, and reading a `## ` inside it as a heading splits an entry in half.
"""
import datetime
import io
import os
import posixpath
import re
import sys

LIVE = os.path.join("docs", "changelog.md")
ARCHIVE_DIR = os.path.join("docs", "changelog")
FRAGMENT_DIR = os.path.join("docs", "changelog.d")

# Must match ChangelogRotationTest.LIVE_CAP_BYTES.
CAP_BYTES = 250 * 1024
# Rotation trims back to this, leaving headroom below the cap.
TARGET_BYTES = 200 * 1024
# What ONE running register may occupy of the live file after a rotation, its
# heading and table header included. The registers only ever grow, so without a
# bound they eventually fill the whole target and leave no room for entries at
# all. An eighth each caps the two together at a quarter of the target: roughly
# the last 70 decisions and every regression note of the last months, while at
# least two thirds of the file stays available for entries.
REGISTER_SHARE_BYTES = TARGET_BYTES // 8

# The two running registers at the bottom of the live file. Anchored to the end
# of the line rather than tested as a prefix: "## Decision Log (2026-09-22)" is
# a plausible entry title, and a prefix test classified it as the register
# itself — so the entry collated normally and was then shunted below the bottom
# rule on the NEXT run, long after the commit that could explain it.
# ChangelogFragmentTest rejects that heading in a fragment, so it should never
# reach here; this is the half of the guard that does not depend on the test.
REGISTER_HEADINGS = ("## Decision Log", "## Regression Notes")
REGISTER = re.compile(r"^## (Decision Log|Regression Notes)\s*$")

# A real calendar month and day, stated declaratively rather than parsed and
# range-checked afterwards — the same shape ChangelogRotationTest.ARCHIVE_NAME
# uses. `\d{2}` accepted "2026-99-99", which passed every check here, sorted
# lexically into the live file, and then crashed rotation weeks later inside
# pretty_month() — in the nightly job, on somebody else's entry.
MONTH = r"(0[1-9]|1[0-2])"
DAY = r"(0[1-9]|[12]\d|3[01])"

# The date an entry carries, in its own heading: "... (2026-09-21)".
#
# The closing parenthesis is deliberately NOT required: fourteen entries already
# in the live file and its archives are headed "(2026-07-02, session 2)" and
# "(2026-04-08 cont.)", and demanding ')' would stop split_sections recognising
# them as entries at all. (ci.yml's Changelog Discipline job no longer depends on
# this pattern: it counts every '## ' heading added to the live file, dated or not.)
DATE = re.compile(r"\((\d{4})-" + MONTH + "-" + DAY)

# Date-shaped but not a date. Matched only to tell an author that their heading
# says 2026-13-40, rather than reporting it as having no date at all.
DATE_SHAPED = re.compile(r"\(\d{4}-\d{2}-\d{2}")

# The leading Date cell of a row bound for one of the running registers.
ROW_DATE = re.compile(r"^\|\s*(\d{4}-" + MONTH + "-" + DAY + r")\s*\|")

TABLE_ROW = re.compile(r"^\|.*\|\s*$")
# A table's separator row: pipes, dashes, colons and spaces, nothing else.
SEPARATOR_ROW = re.compile(r"^\|[\s\-:|]+\|\s*$")
# A row whose every cell is blank — the placeholder that keeps an empty table's
# shape.
BLANK_ROW = re.compile(r"^\|[\s|]*\|\s*$")

# A fragment filename. The date prefix is a sort hint and a hint only — the
# heading inside is authoritative, and ChangelogFragmentTest requires the two
# to agree.
FRAGMENT_NAME = re.compile(r"^(\d{4}-" + MONTH + "-" + DAY + r")-([a-z0-9][a-z0-9._-]*)\.md$")

LINK = re.compile(r"\]\((?!https?://|#|mailto:|<http)([^)]+)\)")
# A reference-style link definition: "[label]: ../../src/Foo.java".
REF_DEF = re.compile(r"^\[[^\]]+\]:\s*\S")
# A code span, honouring the backtick-run rule: ``a `b` c`` is one span.
SPAN = re.compile(r"(`+)(?:(?!\1).)*?\1")
# A fence marker, allowing the indentation a fence inside a list item carries.
#
# Tildes as well as backticks: CommonMark allows both, and a `~~~` fence was
# invisible to every scan in this module — an example heading inside one split
# the entry in two and an example ```decision-log row inside one was filed into
# the live Decision Log.
FENCE_MARK = re.compile(r"^(`{3,}|~{3,})(.*)$")


def fence_mask(lines):
    """(one bool per line — True inside a fenced block, unterminated?).

    A fence is closed by a run of the SAME character, at least as long as the
    one that opened it, with no info string. That is what keeps a
    ```` ```decision-log ```` inside a ` ````markdown ` block that *documents*
    the fragment format part of the example, and what stops a ``` closing a
    ~~~ block.
    """
    inside = [False] * len(lines)
    opened = None  # (fence character, run length)
    for i, line in enumerate(lines):
        mark = FENCE_MARK.match(line.strip())
        if opened is None:
            if mark:
                opened = (mark.group(1)[0], len(mark.group(1)))
                inside[i] = True
        else:
            inside[i] = True
            if (mark and mark.group(1)[0] == opened[0]
                    and len(mark.group(1)) >= opened[1] and not mark.group(2).strip()):
                opened = None
    return inside, opened is not None


def closes(mark, opened):
    """True when this FENCE_MARK match closes a fence opened with `opened`."""
    return (mark.group(1)[0] == opened[0]
            and len(mark.group(1)) >= opened[1]
            and not mark.group(2).strip())


def is_real_date(text):
    """True when 'YYYY-MM-DD' is a day that exists.

    MONTH and DAY bound the fields, which is enough to keep pretty_month() from
    crashing, but they still admit 2026-02-30. Ordering survives that; a reader
    finding it in the changelog does not.
    """
    try:
        datetime.date.fromisoformat(text)
        return True
    except ValueError:
        return False


def heading_indices(lines, level="## "):
    """Line numbers of the headings that are structure rather than example."""
    inside, _ = fence_mask(lines)
    return [i for i, line in enumerate(lines) if line.startswith(level) and not inside[i]]


def _map_links(body, fix):
    """Apply `fix` to every relative link target outside fences and code spans."""
    lines = body.split("\n")
    inside, _ = fence_mask(lines)
    out = []
    for i, line in enumerate(lines):
        if inside[i]:
            out.append(line)
            continue
        # Mask code spans, rewrite what is left, then restore them.
        spans = []

        def stash(m):
            spans.append(m.group(0))
            return "\0%d\0" % (len(spans) - 1)

        masked = SPAN.sub(stash, line)
        masked = LINK.sub(fix, masked)
        out.append(re.sub(r"\0(\d+)\0", lambda m: spans[int(m.group(1))], masked))
    return "\n".join(out)


def redepth(body):
    """Add one '../' to each relative link — text moving one directory deeper."""

    def fix(m):
        target = m.group(1)
        if target.startswith("/"):
            return m.group(0)  # repo-root-relative: depth does not affect it
        return "](../" + target + ")"

    return _map_links(body, fix)


_PENDING_FRAGMENT = re.compile(r"(?:^|/)changelog\.d/\d{4}-\d{2}-\d{2}-[^/]+\.md$")


def _is_pending_fragment(target):
    """Whether a link target, once its dots and slashes are resolved, names a dated
    fragment under docs/changelog.d/ — the files collation deletes."""
    destination = target.strip()
    if destination.startswith("<") and ">" in destination:
        destination = destination[1:destination.index(">")]  # [x](<../a b.md> "title")
    else:
        destination = destination.split()[0] if destination else destination  # [x](../a.md "title")
    path = destination.split("#", 1)[0].split("?", 1)[0]
    return bool(_PENDING_FRAGMENT.search(posixpath.normpath(path)))


def undepth(body, where):
    """Remove one '../' from each relative link — text moving one directory up.

    The inverse of :func:`redepth`, and not merely its mirror image: a link can
    always gain a `../`, but one that does not start with `../` cannot lose
    one. That case is a fragment linking to a sibling inside
    ``docs/changelog.d/`` — correct where it is written, and broken the moment
    the entry is folded into ``docs/changelog.md``. DocumentationLinksTest
    checks the fragment where it lives, so it passes; the breakage would first
    appear in the collation commit, attributed to the nightly job rather than
    to the PR that wrote it. Refusing here puts the failure back on the author.
    """
    bad = []

    def fix(m):
        target = m.group(1)
        if _is_pending_fragment(target):
            # A link to another pending fragment: collation deletes its target, so the
            # link would be broken in docs/changelog.md — and a collation-only PR skips
            # the documentation-link test that would notice. Judged on the resolved path
            # (".././changelog.d/x.md" and a root-relative "/docs/changelog.d/x.md" are
            # the same file as "../changelog.d/x.md").
            bad.append(target + " (a pending fragment, which collation deletes; link the README or write the entry's title instead)")
            return m.group(0)
        if target.startswith("/"):
            return m.group(0)  # repo-root-relative: depth does not affect it
        if target == "../":
            # Would become the empty target "]()", which redepth can no longer
            # match — the one input where the two transforms are not inverses.
            bad.append(target + " (a bare '../' has nothing left to point at)")
            return m.group(0)
        if not target.startswith("../"):
            bad.append(target)
            return m.group(0)
        return "](" + target[3:] + ")"

    out = _map_links(body, fix)

    # Reference-style definitions carry a path that LINK cannot see, so they
    # would move up a directory without being re-depthed — and
    # DocumentationLinksTest only follows inline links, so nothing would catch
    # the break either.
    lines = body.split("\n")
    inside, _ = fence_mask(lines)
    for i, line in enumerate(lines):
        if not inside[i] and REF_DEF.match(line.strip()):
            bad.append(line.strip()[:60] + " (reference-style link definition)")

    if bad:
        sys.exit(
            "%s cannot be collated because of %s.\nA fragment sits one directory below "
            "docs/changelog.md, so every relative link in it needs a leading '../' — write "
            "'../../src/...' for a source file and '../architecture.md' for a neighbouring "
            "doc, and spell links inline rather than by reference."
            % (where, ", ".join(sorted(set(bad))))
        )
    return out


def read(path):
    # utf-8-sig, not utf-8: an editor-written BOM otherwise stays on the first
    # line, so the opening "## " is not at the start of it and the file is
    # rejected as "has no '## ' heading" — pointing the author at a heading
    # that is plainly there. Reading it off also strips it, since write() emits
    # plain utf-8.
    return io.open(path, encoding="utf-8-sig").read()


def write(path, text):
    io.open(path, "w", encoding="utf-8", newline="\n").write(text)


def normalised_size(path):
    """Byte length with CRLF normalised to LF — what git stores, and what
    ChangelogRotationTest measures.

    Markdown has no `eol` setting in .gitattributes, so a Windows checkout is
    CRLF and Linux is LF: about 5% apart on a file this size, for identical
    content. Measuring the working copy would make the cap and the Archive
    table's sizes differ per platform, so the table would churn on every
    rotation depending on who ran it.
    """
    return len(read(path).replace("\r\n", "\n").encode("utf-8"))


def split_sections(text):
    """(header, [(heading, body)], [(register_heading, body)])."""
    lines = text.split("\n")
    starts = heading_indices(lines)
    if not starts:
        sys.exit("docs/changelog.md has no '## ' sections — nothing to do.")

    # The header runs to the '---' that closes it, which is where entries begin.
    # Sections above that rule are header prose, not entries.
    first_entry = next(
        (i for i in starts if DATE.search(lines[i]) or REGISTER.match(lines[i])),
        None,
    )
    if first_entry is None:
        sys.exit("docs/changelog.md has no dated entries — nothing to do.")

    header = "\n".join(lines[:first_entry]).rstrip() + "\n"

    blocks = []
    tail = [i for i in starts if i >= first_entry]
    for n, start in enumerate(tail):
        end = tail[n + 1] if n + 1 < len(tail) else len(lines)
        blocks.append((lines[start], "\n".join(lines[start:end]).rstrip() + "\n"))

    entries = [b for b in blocks if not REGISTER.match(b[0])]
    registers = [b for b in blocks if REGISTER.match(b[0])]
    return header, entries, registers


def register_separator(entry_bodies):
    """The text that closes the entry list and opens the running registers.

    Entries already end with their own `---` rule, so emitting another one
    unconditionally added a rule per run — the live file gained one every night
    and never lost it, because rotation only resets the count on the runs that
    happen to move the last entry.
    """
    last = entry_bodies[-1].rstrip() if entry_bodies else ""
    return "\n" if last.endswith("---") else "\n---\n\n"


def merge_register(body, heading, rows, where):
    """Insert rows at the top of a register's table, below its separator."""
    lines = body.split("\n")
    sep = next((i for i, l in enumerate(lines) if SEPARATOR_ROW.match(l)), None)
    if sep is None:
        sys.exit("The '%s' table in %s has no |---|---| separator row, so there "
                 "is nowhere to insert below and nothing renders as a table. Add one under its "
                 "header row." % (heading, where))

    # The table runs to the last contiguous row; a trailing `---` rule and the
    # blank lines around it belong to the section, not the table, and have to
    # survive untouched.
    end = sep
    while end + 1 < len(lines) and TABLE_ROW.match(lines[end + 1]):
        end += 1

    # A trailing all-blank row is the placeholder that keeps an empty table's
    # shape. Drop it once there is real data to hold the shape.
    while end > sep and BLANK_ROW.match(lines[end]):
        lines.pop(end)
        end -= 1

    lines[sep + 1:sep + 1] = rows
    return "\n".join(lines)


def month_of(heading, fallback):
    m = DATE.search(heading)
    return (m.group(1) + "-" + m.group(2)) if m else fallback


def date_of(heading, fallback):
    """The full YYYY-MM-DD an entry is dated, for ordering."""
    m = DATE.search(heading)
    return m.group(0)[1:] if m else fallback


def pretty_month(mo):
    return datetime.date.fromisoformat(mo + "-01").strftime("%B %Y")


def require_repo_root():
    if not os.path.isfile("pom.xml"):
        sys.exit("Run this from the repository root.")
