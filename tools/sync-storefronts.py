#!/usr/bin/env python3
"""Generate SPIGOT.md (SpigotMC BBCode) from MODRINTH.md (Markdown).

Usage:
  python3 tools/sync-storefronts.py --write
  python3 tools/sync-storefronts.py --check
"""

import argparse
import difflib
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
MODRINTH_PATH = ROOT / "MODRINTH.md"
SPIGOT_PATH = ROOT / "SPIGOT.md"

SPIGOT_BANNER = "https://raw.githubusercontent.com/ESMP-FUN/BetterAntiDupe/refs/heads/master/brand/bad-banner-1280x420.png"
DIVIDER = "[SIZE=3][COLOR=#808080]\n------------------------------\n[/COLOR][/SIZE]"
FOOTER = (
    "[CENTER][SIZE=3][I]If BetterAntiDupe saved you from cleaning up a dupe wave, a positive review[/I]\n"
    "[I]on this page is the best way to support development.[/I][/SIZE][/CENTER]"
)


def convert_inline(text: str) -> str:
    text = re.sub(r"\s*<br>\s*", "\n", text.strip()).strip("\n")
    # Inline code -> [ICODE]...[/ICODE] (protect code contents from bold/italic conversion)
    code_tokens = []

    def stash_code(m):
        code_tokens.append(m.group(1))
        return f"\x00CODE{len(code_tokens) - 1}\x00"

    text = re.sub(r"`([^`]+)`", stash_code, text)

    # Links [label](url) -> [URL='url']label[/URL]
    text = re.sub(r"\[([^\]]+)\]\((https?://[^)]+)\)", r"[URL='\2']\1[/URL]", text)

    # Bold **...** -> [B]...[/B]
    text = re.sub(r"\*\*([^*]+)\*\*", r"[B]\1[/B]", text)
    # Italic *...* -> [I]...[/I]
    text = re.sub(r"(?<!\*)\*([^*]+)\*(?!\*)", r"[I]\1[/I]", text)

    for idx, content in enumerate(code_tokens):
        text = text.replace(f"\x00CODE{idx}\x00", f"[ICODE]{content}[/ICODE]")
    return text.strip()


def convert_markdown_to_bbcode(md: str) -> str:
    lines = md.splitlines()
    out: list[str] = []
    i = 0

    # 1. Banner image at top
    if lines and lines[0].startswith("<img "):
        out.append(f"[CENTER][IMG]{SPIGOT_BANNER}[/IMG]")
        i = 1
        while i < len(lines) and not lines[i].strip():
            i += 1
        # Intro <div align="center"> block
        if i < len(lines) and lines[i].startswith("<div align=\"center\">"):
            intro_lines = []
            first = re.sub(r'^<div align="center">\s*(?:<br>\s*)?', "", lines[i])
            if first.strip():
                intro_lines.append(convert_inline(first))
            i += 1
            while i < len(lines):
                raw = lines[i]
                if "</div>" in raw:
                    before = convert_inline(raw.replace("</div>", ""))
                    if before:
                        intro_lines.append(before)
                    i += 1
                    break
                if not raw.strip():
                    intro_lines.append("")
                else:
                    converted = convert_inline(raw)
                    if converted:
                        intro_lines.append(converted)
                i += 1
            if intro_lines:
                # First non-empty line is headline size 5
                first_idx = next((idx for idx, s in enumerate(intro_lines) if s), None)
                if first_idx is not None:
                    intro_lines[first_idx] = f"[SIZE=5]{intro_lines[first_idx]}[/SIZE]"
                out.append("")
                out.extend(intro_lines)
        # The "---" after the intro draws the divider.
        out.append("[/CENTER]")
    else:
        raise ValueError("MODRINTH.md must begin with the banner <img> tag")

    def emit_divider():
        out.append("[CENTER]" + DIVIDER + "[/CENTER]")

    while i < len(lines):
        raw = lines[i]
        stripped = raw.strip()

        if not stripped:
            i += 1
            continue

        if stripped == "---":
            emit_divider()
            i += 1
            continue

        # Picture that links somewhere
        pm = re.match(r"^\[!\[[^\]]*\]\((https?://[^)]+)\)\]\((https?://[^)]+)\)$", stripped)
        if pm:
            out.append(f"[CENTER][URL='{pm.group(2)}'][IMG]{pm.group(1)}[/IMG][/URL][/CENTER]")
            i += 1
            continue

        # Headings
        hm = re.match(r"^(#{2,3})\s+(.+)$", stripped)
        if hm:
            title = convert_inline(hm.group(2))
            if out and out[-1] != "[CENTER]" + DIVIDER + "[/CENTER]":
                out.append("")
            out.append(f"[SIZE=6][COLOR=#3b82f6][B]{title}[/B][/COLOR][/SIZE]")
            i += 1
            continue

        # <details> spoiler block
        if stripped == "<details>":
            i += 1
            summary = "Details"
            while i < len(lines) and not lines[i].strip():
                i += 1
            if i < len(lines) and lines[i].strip().startswith("<summary>"):
                sm = re.match(r"^<summary>(?:<b>)?(.+?)(?:</b>)?</summary>$", lines[i].strip())
                if sm:
                    summary = sm.group(1).strip()
                i += 1
            inner_lines = []
            while i < len(lines) and lines[i].strip() != "</details>":
                inner_lines.append(lines[i])
                i += 1
            i += 1  # consume </details>
            out.append(f'[SPOILER="{summary}"]')
            j = 0
            while j < len(inner_lines):
                s = inner_lines[j].strip()
                if not s:
                    j += 1
                    continue
                if s.startswith('<div align="center">'):
                    out.append("[CENTER]")
                    j += 1
                    while j < len(inner_lines) and "</div>" not in inner_lines[j]:
                        img_m = re.search(r'src="([^"]+)"', inner_lines[j])
                        if img_m:
                            out.append(f"[IMG]{img_m.group(1)}[/IMG]")
                        j += 1
                    out.append("[/CENTER]")
                    j += 1
                    continue
                if s.startswith("- "):
                    out.append("[LIST]")
                    while j < len(inner_lines) and inner_lines[j].strip().startswith("- "):
                        out.append(f"[*]{convert_inline(inner_lines[j].strip()[2:])}")
                        j += 1
                    out.append("[/LIST]")
                    continue
                # Collapse consecutive prose lines or keep blank separation
                if out[-1] != f'[SPOILER="{summary}"]' and out[-1] not in ("[/LIST]", "[/CENTER]"):
                    out.append("")
                out.append(convert_inline(s))
                j += 1
            out.append("[/SPOILER]")
            continue

        # Centered image gallery
        if stripped == '<div align="center">':
            out.append("[CENTER]")
            i += 1
            while i < len(lines) and "</div>" not in lines[i]:
                img_m = re.search(r'src="([^"]+)"', lines[i])
                if img_m:
                    out.append(f"[IMG]{img_m.group(1)}[/IMG]")
                i += 1
            out.append("[/CENTER]")
            i += 1
            continue

        # Markdown table
        if stripped.startswith("|"):
            table_rows = []
            while i < len(lines) and lines[i].strip().startswith("|"):
                cells = [c.strip() for c in lines[i].strip().strip("|").split("|")]
                table_rows.append(cells)
                i += 1
            # Skip header and separator rows
            data_rows = table_rows[2:]
            for row in data_rows:
                if len(row) != 2:
                    raise ValueError(f"MODRINTH.md tables need exactly two columns: {row}")
            out.append("[LIST]")
            for left, right in data_rows:
                left_clean = left.strip()
                if left_clean.startswith("**") and left_clean.endswith("**"):
                    left_bb = f"[B]{left_clean[2:-2]}:[/B]"
                    out.append(f"[*]{left_bb} {convert_inline(right)}")
                else:
                    out.append(f"[*]{convert_inline(left)} - {convert_inline(right)}")
            out.append("[/LIST]")
            continue

        # Bullet list
        if stripped.startswith("- "):
            out.append("[LIST]")
            while i < len(lines) and lines[i].strip().startswith("- "):
                out.append(f"[*]{convert_inline(lines[i].strip()[2:])}")
                i += 1
            out.append("[/LIST]")
            continue

        # Numbered list
        if re.match(r"^\d+\.\s+", stripped):
            out.append("[LIST=1]")
            while i < len(lines) and re.match(r"^\d+\.\s+", lines[i].strip()):
                item = re.sub(r"^\d+\.\s+", "", lines[i].strip())
                out.append(f"[*]{convert_inline(item)}")
                i += 1
            out.append("[/LIST]")
            continue

        # Blockquote
        if stripped.startswith("> "):
            quote_lines = []
            while i < len(lines) and lines[i].strip().startswith("> "):
                quote_lines.append(convert_inline(lines[i].strip()[2:]))
                i += 1
            out.append("[QUOTE]" + "\n".join(quote_lines) + "[/QUOTE]")
            continue

        # Paragraph
        para_lines = []
        while i < len(lines):
            cur = lines[i].strip()
            if (
                not cur
                or cur == "---"
                or cur.startswith("#")
                or cur.startswith("- ")
                or cur.startswith("|")
                or cur.startswith("> ")
                or cur.startswith("<")
                or re.match(r"^\d+\.\s+", cur)
            ):
                break
            para_lines.append(convert_inline(cur))
            i += 1
        if para_lines:
            if out and not out[-1].endswith("[/SIZE]") and not out[-1].endswith("[/LIST]") and not out[-1].endswith("[/CENTER]") and not out[-1].endswith("[/SPOILER]"):
                out.append("")
            out.extend(para_lines)
        else:
            raise ValueError(f"MODRINTH.md line {i + 1} is in a form this script cannot convert: {lines[i]!r}")

    out.append(FOOTER)
    result = "\n".join(out) + "\n"
    if "[COLOR=#0000ff]" in result:
        raise ValueError("Generated SPIGOT.md contains forbidden #0000ff color")
    if "<center>" in result.lower():
        raise ValueError("Generated SPIGOT.md contains forbidden <center> tag")
    if "\u2014" in result:
        raise ValueError("Generated SPIGOT.md contains an em-dash")
    return result


def main() -> int:
    parser = argparse.ArgumentParser(description="Sync SPIGOT.md from MODRINTH.md")
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--write", action="store_true", help="Write generated SPIGOT.md")
    group.add_argument("--check", action="store_true", help="Verify SPIGOT.md matches MODRINTH.md")
    args = parser.parse_args()

    md = MODRINTH_PATH.read_text(encoding="utf-8")
    generated = convert_markdown_to_bbcode(md)

    if args.write:
        SPIGOT_PATH.write_text(generated, encoding="utf-8")
        print(f"Wrote {SPIGOT_PATH}")
        return 0

    existing = SPIGOT_PATH.read_text(encoding="utf-8") if SPIGOT_PATH.exists() else ""
    if existing != generated:
        diff = difflib.unified_diff(
            existing.splitlines(keepends=True),
            generated.splitlines(keepends=True),
            fromfile="SPIGOT.md (existing)",
            tofile="SPIGOT.md (generated)",
        )
        sys.stdout.writelines(diff)
        print("SPIGOT.md is out of date. Run: python3 tools/sync-storefronts.py --write", file=sys.stderr)
        return 1

    print("SPIGOT.md is in sync with MODRINTH.md.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
