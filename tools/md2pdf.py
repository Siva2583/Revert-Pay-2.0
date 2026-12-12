#!/usr/bin/env python3
"""
md2pdf.py — offline Markdown -> PDF converter for the RevertPay notes vault.

No network, no LaTeX, no headless browser: markdown -> HTML -> xhtml2pdf -> PDF.

Four non-obvious things this script handles, all learned the hard way
--------------------------------------------------------------------
1. FONTS. xhtml2pdf only knows the base-14 PDF fonts by name. DejaVu is the only
   family on this machine that covers the circled digits and maths glyphs the
   notes use. Verified coverage:
       DejaVuSans.ttf      missing: star, check, cross
       DejaVuSansMono.ttf  missing: circled digits, star, check, cross
       DejaVuSerif.ttf     missing most of them (so it is not used at all)
   Leftovers are substituted as text, not printed as tofu.

2. RESOURCE SANDBOX. Since 0.2.2x xhtml2pdf confines local file reads to the
   document's own directory, so `@font-face` pointing at /usr/share/fonts is
   silently refused. A ResourceAccessPolicy with allow_local_outside_base=True
   is required. Network access is disabled.

3. TABLES. `table-layout: fixed` is not implemented, and a long unbroken token
   (a Java method name) overflows its cell into the next column. Fixed with an
   explicit <colgroup> chosen by column count, plus overflow-wrap: break-word.

4. MERMAID. Rendering Mermaid needs a browser engine. Instead the diagram source
   is kept in a labelled dashed box, still copy-pasteable, and the .md renders
   the real diagram in Obsidian.

Usage:
    python3 tools/md2pdf.py <input.md> <output.pdf> [--title="..."]

Requirements:
    pip install markdown xhtml2pdf pygments
"""

from __future__ import annotations

import html
import re
import sys
from pathlib import Path

import markdown
from pygments import highlight
from pygments.formatters import HtmlFormatter
from pygments.lexers import JavaLexer, JsonLexer
from pygments.lexers.special import TextLexer
from xhtml2pdf import pisa
from xhtml2pdf.config.resources import ResourceAccessPolicy

# --------------------------------------------------------------------------- #
# Fonts
# --------------------------------------------------------------------------- #

FONT_DIR = Path("/usr/share/fonts/truetype/dejavu")

FONT_FACES = """
@font-face { font-family: "DVSans"; src: url("%(d)s/DejaVuSans.ttf"); }
@font-face { font-family: "DVSans"; src: url("%(d)s/DejaVuSans-Bold.ttf"); font-weight: bold; }
@font-face { font-family: "DVMono"; src: url("%(d)s/DejaVuSansMono.ttf"); }
@font-face { font-family: "DVMono"; src: url("%(d)s/DejaVuSansMono-Bold.ttf"); font-weight: bold; }
""" % {"d": FONT_DIR}

# Glyphs no available font can draw -> readable text.
SUBS = {
    "\u2460": "(1)", "\u2461": "(2)", "\u2462": "(3)",
    "\u2463": "(4)", "\u2464": "(5)", "\u2465": "(6)",
    "\U0001F9E0": "[mind]",
    "\u2b50": "*", "\u2705": "[ok]", "\u274C": "[x]",
    "\u26A1": "->", "\U0001F512": "[lock]", "\U0001F680": "[go]",
    "\U0001F4A1": "[idea]", "\uFE0F": "",
}


def strip_emoji(text: str) -> str:
    for bad, good in SUBS.items():
        text = text.replace(bad, good)
    return re.sub(r"[\U0001F000-\U0001FAFF]", "", text)


# --------------------------------------------------------------------------- #
# CSS
# --------------------------------------------------------------------------- #

PYGMENTS_CSS = HtmlFormatter(style="friendly").get_style_defs(".codehilite")

CSS = """
@page {
    size: A4;
    margin: 1.6cm 1.5cm 1.7cm 1.5cm;
    @frame footer {
        -pdf-frame-content: footerContent;
        bottom: 0.8cm; margin-left: 1.5cm; margin-right: 1.5cm;
        height: 0.8cm;
    }
}

body {
    font-family: "DVSans", sans-serif;
    font-size: 9.6pt;
    line-height: 1.45;
    color: #1b1b1b;
}

h1, h2, h3, h4 {
    font-family: "DVSans", sans-serif;
    color: #14304f;
    line-height: 1.25;
}

h1 { font-size: 19pt; margin: 0 0 2mm 0; border-bottom: 2.5pt solid #14304f; padding-bottom: 2mm; }
h2 { font-size: 14pt; margin: 8mm 0 2mm 0; padding-bottom: 1.2mm; border-bottom: 0.8pt solid #b9c7d6; page-break-after: avoid; }
h3 { font-size: 11.5pt; margin: 6mm 0 1.5mm 0; page-break-after: avoid; }
h4 { font-size: 10pt; margin: 4mm 0 1mm 0; color: #2c5478; page-break-after: avoid; }

p { margin: 0 0 2.2mm 0; text-align: justify; }

ul, ol { margin: 0 0 2.5mm 0; padding-left: 5mm; }
li { margin-bottom: 1mm; }

a { color: #1a5fa8; text-decoration: none; }

strong { color: #101820; }
em { color: #2f2f2f; }

code {
    font-family: "DVMono", monospace;
    font-size: 8.2pt;
    background: #f2f4f7;
    color: #8b1e3f;
    padding: 0 1pt;
}

pre {
    font-family: "DVMono", monospace;
    font-size: 7.5pt;
    line-height: 1.32;
    background: #f7f8fa;
    border-left: 2.5pt solid #14304f;
    padding: 2.2mm 2.5mm;
    margin: 2mm 0 3mm 0;
    white-space: pre-wrap;
    overflow-wrap: break-word;
    page-break-inside: auto;
    orphans: 3;
    widows: 3;
}

pre code { background: transparent; color: #101820; font-size: 7.3pt; }

/* ---- tables ---- */
table {
    width: 100%;
    margin: 2mm 0 4mm 0;
    font-size: 8.3pt;
    font-family: "DVSans", sans-serif;
    page-break-inside: auto;
}
/* Without this a long test-method name runs through the next column. */
td, th { overflow-wrap: break-word; }

th {
    background: #14304f;
    color: #ffffff;
    text-align: left;
    padding: 1.4mm 1.8mm;
    border: 0.4pt solid #14304f;
    font-size: 8.3pt;
}
td {
    padding: 1.3mm 1.8mm;
    border: 0.4pt solid #c8d2dc;
    vertical-align: top;
}
tr:nth-child(even) td { background: #f4f7fa; }

/* ---- blockquote ---- */
blockquote {
    margin: 2.5mm 0 3mm 0;
    padding: 2mm 3mm;
    background: #fff8e6;
    border-left: 3pt solid #d9a300;
    page-break-inside: avoid;
}
blockquote p { margin: 0 0 1mm 0; }

/* ---- mermaid placeholder ---- */
.mermaid-block {
    font-family: "DVMono", monospace;
    font-size: 7.2pt;
    line-height: 1.3;
    background: #eef4f7;
    border: 0.6pt dashed #4a7f9c;
    padding: 2mm 2.5mm;
    margin: 2mm 0 3mm 0;
    white-space: pre-wrap;
    overflow-wrap: break-word;
    page-break-inside: auto;
}
.mermaid-label {
    font-family: "DVSans", sans-serif;
    font-size: 7pt;
    color: #4a7f9c;
    letter-spacing: 0.6pt;
    display: block;
    margin-bottom: 1mm;
}

hr { border: none; border-top: 0.6pt solid #c8d2dc; margin: 5mm 0; }

.footer {
    font-family: "DVSans", sans-serif;
    font-size: 7pt;
    color: #7b8794;
    text-align: center;
}
"""

# --------------------------------------------------------------------------- #
# Fenced code
# --------------------------------------------------------------------------- #

FENCE_RE = re.compile(r"^```([A-Za-z0-9_+-]*)\s*$")

JAVA_LEXER = JavaLexer()
JSON_LEXER = JsonLexer()
PLAIN_LEXER = TextLexer()
FORMATTER = HtmlFormatter(nowrap=True, style="friendly")

MERMAID_NOTE = (
    '<div class="mermaid-block">'
    '<span class="mermaid-label">MERMAID DIAGRAM '
    "&mdash; paste into Obsidian / mermaid.live to render</span>"
    "{code}</div>"
)


def _highlight(code: str, lang: str) -> str:
    try:
        if lang == "java":
            return highlight(code, JAVA_LEXER, FORMATTER)
        if lang == "json":
            return highlight(code, JSON_LEXER, FORMATTER)
    except Exception:  # never fail a build over colour
        pass
    return highlight(code, PLAIN_LEXER, FORMATTER)


def convert_fences(text: str) -> str:
    out: list[str] = []
    buf: list[str] = []
    lang = ""
    inside = False

    for line in text.split("\n"):
        m = FENCE_RE.match(line)
        if m and not inside:
            inside, lang, buf = True, (m.group(1) or "").lower(), []
            continue
        if line.strip() == "```" and inside:
            code = "\n".join(buf)
            if lang == "mermaid":
                out.append(MERMAID_NOTE.format(code=html.escape(code)))
            else:
                out.append(f"<pre><code>{_highlight(code, lang)}</code></pre>")
            inside, lang, buf = False, "", []
            continue
        if inside:
            buf.append(line)
        else:
            out.append(line)

    if inside:  # unterminated fence: keep the text rather than dropping it
        out.append(f"<pre><code>{_highlight(chr(10).join(buf), lang)}</code></pre>")

    return "\n".join(out)


# --------------------------------------------------------------------------- #
# Table column widths
# --------------------------------------------------------------------------- #

TABLE_RE = re.compile(r"<table>(.*?)</table>", re.DOTALL)
TH_RE = re.compile(r"<th[ >]", re.IGNORECASE)

# Proportions per table width. The notes use 2-, 3- and 4-column tables; a
# hard-coded 3-column colgroup would add a phantom column to the others.
WIDTHS = {
    1: (100,),
    2: (32, 68),
    3: (7, 46, 47),
    4: (6, 22, 22, 50),
    5: (6, 18, 18, 29, 29),
}


def _colgroup(ncols: int) -> str:
    widths = WIDTHS.get(ncols) or tuple(round(100 / ncols, 2) for _ in range(ncols))
    return "<colgroup>" + "".join(
        f'<col style="width:{w}%"/>' for w in widths
    ) + "</colgroup>"


def add_colgroups(body_html: str) -> str:
    def repl(match: re.Match[str]) -> str:
        inner = match.group(1)
        ncols = max(1, len(TH_RE.findall(inner)))
        return f"<table>{_colgroup(ncols)}{inner}</table>"

    return TABLE_RE.sub(repl, body_html)


# --------------------------------------------------------------------------- #
# Build
# --------------------------------------------------------------------------- #

FOOTER_HTML = """
<html><body>
<div id="footerContent" class="footer">
    RevertPay 2.0 &middot; Testing notes &middot; page
    <pdf:pagenumber/> of <pdf:totalpages/>
</div>
</body></html>
"""


def build(src: Path, dest: Path, title: str | None = None) -> None:
    raw = src.read_text(encoding="utf-8")

    if raw.startswith("---"):  # drop YAML front-matter
        parts = raw.split("---", 2)
        if len(parts) == 3:
            raw = parts[2]

    body_md = convert_fences(strip_emoji(raw))

    body_html = markdown.markdown(
        body_md,
        extensions=["tables", "fenced_code", "sane_lists", "attr_list", "md_in_html"],
        output_format="xhtml",
    )
    body_html = add_colgroups(body_html)

    document = f"""<!DOCTYPE html>
<html>
<head>
<meta charset="utf-8"/>
<title>{html.escape(title or src.stem)}</title>
<style>{FONT_FACES}\n{CSS}\n{PYGMENTS_CSS}</style>
</head>
<body>
{body_html}
</body>
</html>
"""

    dest.parent.mkdir(parents=True, exist_ok=True)

    # Only the operator's own trusted Markdown is ever rendered here: allow the
    # system font directory, forbid the network.
    policy = ResourceAccessPolicy(
        allow_remote=False,
        allow_local_outside_base=True,
        base_dir=src.parent.resolve(),
    )

    with dest.open("wb") as fh:
        status = pisa.CreatePDF(
            src=document.encode("utf-8"),
            dest=fh,
            encoding="utf-8",
            default_css=None,
            link_callback=None,
            resource_policy=policy,
        )

    if status.err:
        raise SystemExit(f"PDF generation reported {status.err} error(s)")

    print(f"wrote {dest}  ({dest.stat().st_size / 1024:,.1f} KiB)")


def main() -> None:
    plain = [a for a in sys.argv[1:] if not a.startswith("--")]
    title = next(
        (a.split("=", 1)[1] for a in sys.argv[1:] if a.startswith("--title=")), None
    )
    if len(plain) < 2:
        raise SystemExit("usage: md2pdf.py <input.md> <output.pdf> [--title=...]")
    build(Path(plain[0]), Path(plain[1]), title)


if __name__ == "__main__":
    main()
