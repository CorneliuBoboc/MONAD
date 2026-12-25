#!/usr/bin/env python3
"""
Document Utilities
===================
A single-file Flask app for converting and splitting documents (PDF, DOCX,
EPUB, Markdown, HTML, TXT), with optional AI-assisted chapter splitting and
table-of-contents generation (via a user-supplied Claude or Gemini API key).

Run:
    pip install -r requirements.txt
    python app.py

Then open http://127.0.0.1:5000

See README.md for configuration, limitations, and security notes.
"""

import os
import re
import io
import json
import base64
import time
import uuid
import html
import shutil
import zipfile
import tempfile
import threading
import traceback
import subprocess
from pathlib import Path
from xml.sax.saxutils import escape as xml_escape

from flask import Flask, request, jsonify, send_file, session, Response, abort
from werkzeug.utils import secure_filename

import requests

# ---------------------------------------------------------------------------
# Optional heavy dependencies. Each is imported defensively so the app still
# starts (and other formats still work) if one library isn't installed.
# ---------------------------------------------------------------------------
try:
    import pymupdf as fitz
except ImportError:
    try:
        import fitz
    except ImportError:
        fitz = None

try:
    from pypdf import PdfReader, PdfWriter
except ImportError:
    try:
        from PyPDF2 import PdfReader, PdfWriter  # legacy fallback name
    except ImportError:
        PdfReader = PdfWriter = None

try:
    import docx as docx_lib
    from docx import Document as DocxDocument
except ImportError:
    docx_lib = None
    DocxDocument = None

try:
    from ebooklib import epub
    import ebooklib
except ImportError:
    epub = None
    ebooklib = None

try:
    from bs4 import BeautifulSoup
except ImportError:
    BeautifulSoup = None

try:
    from google import genai
    from google.genai import types
except ImportError:
    genai = None
    types = None

try:
    from reportlab.lib.pagesizes import LETTER
    from reportlab.platypus import (
        SimpleDocTemplate,
        Paragraph,
        Spacer,
        Image,
        Table,
        TableStyle,
    )
    from reportlab.lib.styles import getSampleStyleSheet, ParagraphStyle
    from reportlab.lib.units import inch
except ImportError:
    SimpleDocTemplate = None


# ---------------------------------------------------------------------------
# Configuration
# ---------------------------------------------------------------------------
APP_ROOT = tempfile.gettempdir()
STORAGE_DIR = os.path.join(APP_ROOT, "docutil_storage")
os.makedirs(STORAGE_DIR, exist_ok=True)

MAX_CONTENT_LENGTH = 150 * 1024 * 1024  # 150 MB upload cap
SESSION_TTL_SECONDS = 2 * 60 * 60      # temp files older than this get swept

ALLOWED_EXTENSIONS = {"pdf", "docx", "epub", "azw3", "txt", "md", "markdown", "html", "htm"}
TARGET_FORMATS = {"pdf", "docx", "epub", "md", "html", "txt"}
KINDLEUNPACK_PATH = None
_kindleunpack_lock = threading.Lock()

DEFAULT_MODELS = {
    "claude": "claude-sonnet-5",
    "gemini": "gemini-3.5-flash-lite",
}
GEMINI_FALLBACK_MODEL = "gemini-2.5-flash"
GEMINI_MAX_ATTEMPTS = 3
GEMINI_RETRYABLE_STATUS_CODES = {429, 500, 502, 503, 504}
PDF_SPLIT_RESPONSE_SCHEMA = {
    "type": "OBJECT",
    "properties": {
        "sections": {
            "type": "ARRAY",
            "items": {
                "type": "OBJECT",
                "properties": {
                    "title": {"type": "STRING"},
                    "kind": {
                        "type": "STRING",
                        "enum": ["frontmatter", "chapter", "backmatter"],
                    },
                    "start_page_index": {"type": "INTEGER"},
                    "filename": {"type": "STRING"},
                },
                "required": ["title", "kind", "start_page_index"],
            },
        },
    },
    "required": ["sections"],
}
PDF_OCR_LANGUAGE = os.environ.get("MORPHIX_OCR_LANGUAGE", "eng").strip() or "eng"
ENV_KEYS = {
    "claude": "ANTHROPIC_API_KEY",
    "gemini": "GEMINI_API_KEY",
}

# How long an async AI job is kept in memory before being reaped.
JOB_TTL_SECONDS = 30 * 60

# How many characters of outline to send to the model. Larger = better
# accuracy on long books; smaller = faster. ~40k chars ≈ 10k tokens.
OUTLINE_MAX_CHARS = 40000

app = Flask(__name__)
app.config["MAX_CONTENT_LENGTH"] = MAX_CONTENT_LENGTH
app.secret_key = os.environ.get("DOCUTIL_SECRET_KEY") or os.urandom(32)

_ID_RE = re.compile(r"^[0-9a-f]{32}$")


# ---------------------------------------------------------------------------
# Session / storage helpers
#
# Background worker threads have no Flask request context, so `session` and
# therefore `get_sid()` would raise "Working outside of request context".
# We allow the worker to bind a thread-local sid before it starts so that
# every helper which eventually calls session_dir() works unchanged.
# ---------------------------------------------------------------------------
_ctx = threading.local()


def get_sid():
    # Background threads set _ctx.sid instead of using Flask's session.
    override = getattr(_ctx, "sid", None)
    if override:
        return override
    sid = session.get("sid")
    if not sid:
        sid = uuid.uuid4().hex
        session["sid"] = sid
    return sid


def session_dir():
    d = os.path.join(STORAGE_DIR, get_sid())
    os.makedirs(d, exist_ok=True)
    return d


def valid_id(s):
    return bool(s) and bool(_ID_RE.match(s))


def safe_stem(filename):
    stem = filename.rsplit(".", 1)[0] if "." in filename else filename
    stem = secure_filename(stem) or "document"
    return stem[:80]


def sanitize_title(title):
    t = secure_filename((title or "").strip().replace(" ", "_"))[:60]
    return t or f"part_{uuid.uuid4().hex[:6]}"


def sanitize_pdf_split_filename(name, fallback_title="section"):
    value = (name or "").strip()
    value = re.sub(r"[^\w\-. ]+", "", value, flags=re.UNICODE)
    value = re.sub(r"\s+", "_", value)
    value = value.strip("._-") or (fallback_title or "section")
    return value[:80]


_manifest_locks = {}
_manifest_locks_guard = threading.Lock()


def _get_lock(sid):
    with _manifest_locks_guard:
        if sid not in _manifest_locks:
            _manifest_locks[sid] = threading.Lock()
        return _manifest_locks[sid]


def _manifest_path():
    return os.path.join(session_dir(), "manifest.json")


def load_manifest():
    p = _manifest_path()
    if not os.path.exists(p):
        return {"files": {}, "outputs": {}}
    try:
        with open(p, "r", encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return {"files": {}, "outputs": {}}


def save_manifest(m):
    p = _manifest_path()
    tmp = p + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(m, f)
    os.replace(tmp, p)


def ensure_kindleunpack():
    """Download the KindleUnpack script used by ate-bfc when needed."""
    global KINDLEUNPACK_PATH
    with _kindleunpack_lock:
        if KINDLEUNPACK_PATH and os.path.exists(KINDLEUNPACK_PATH):
            return KINDLEUNPACK_PATH

        repo_path = Path(tempfile.gettempdir()) / "KindleUnpack"
        script = repo_path / "lib" / "kindleunpack.py"
        if not script.exists():
            if repo_path.exists():
                shutil.rmtree(repo_path)
            response = requests.get(
                "https://github.com/kevinhendricks/KindleUnpack/archive/refs/heads/master.zip",
                timeout=30,
            )
            response.raise_for_status()
            with zipfile.ZipFile(io.BytesIO(response.content)) as archive:
                with tempfile.TemporaryDirectory() as temp_dir:
                    archive.extractall(temp_dir)
                    extracted = [p for p in Path(temp_dir).iterdir() if p.is_dir()]
                    if not extracted:
                        raise RuntimeError("KindleUnpack archive contained no directory.")
                    shutil.move(str(extracted[0]), str(repo_path))
            script = repo_path / "lib" / "kindleunpack.py"
            if not script.exists():
                raise RuntimeError("kindleunpack.py was not found after download.")
            script.chmod(0o755)

        KINDLEUNPACK_PATH = str(script)
        return KINDLEUNPACK_PATH


def convert_azw3_to_epub(input_path, original_filename, output_path):
    """Convert AZW3 using the same KindleUnpack flow as ate-bfc."""
    temp_outdir = Path(tempfile.mkdtemp(dir=tempfile.gettempdir()))
    try:
        unpack_dir = temp_outdir / "unpacked"
        unpack_dir.mkdir(parents=True)
        result = subprocess.run(
            [
                "python3",
                ensure_kindleunpack(),
                "--epub_version=2",
                str(input_path),
                str(unpack_dir),
            ],
            capture_output=True,
            text=True,
            timeout=300,
        )
        if result.returncode != 0:
            raise RuntimeError(f"KindleUnpack failed: {result.stderr.strip()}")

        mobi8_dir = unpack_dir / "mobi8"
        if mobi8_dir.exists():
            epub_source = mobi8_dir / (Path(original_filename).stem + ".epub")
            if not epub_source.exists():
                epub_files = list(mobi8_dir.glob("*.epub"))
                if epub_files:
                    epub_source = epub_files[0]
                else:
                    raise RuntimeError(f"No EPUB file found in {mobi8_dir}")
        else:
            epub_files = list(unpack_dir.rglob("*.epub"))
            if not epub_files:
                raise RuntimeError(f"No EPUB file found in {unpack_dir}")
            epub_source = epub_files[0]
        shutil.copy2(str(epub_source), output_path)
    finally:
        shutil.rmtree(temp_outdir, ignore_errors=True)


def register_file(file_id, filename, ext, stored_name, meta):
    sid = get_sid()
    with _get_lock(sid):
        m = load_manifest()
        m["files"][file_id] = {
            "filename": filename, "ext": ext, "stored_name": stored_name,
            "meta": meta, "created": time.time(),
        }
        save_manifest(m)


def register_output(output_id, filename, ext, stored_name):
    sid = get_sid()
    with _get_lock(sid):
        m = load_manifest()
        m["outputs"][output_id] = {
            "filename": filename, "ext": ext, "stored_name": stored_name,
            "created": time.time(),
        }
        save_manifest(m)


def get_file_record(file_id):
    m = load_manifest()
    rec = m["files"].get(file_id)
    if not rec:
        return None
    rec = dict(rec)
    rec["abs_path"] = os.path.join(session_dir(), rec["stored_name"])
    if not os.path.exists(rec["abs_path"]):
        return None
    return rec


def get_output_record(output_id):
    m = load_manifest()
    rec = m["outputs"].get(output_id)
    if not rec:
        return None
    rec = dict(rec)
    rec["abs_path"] = os.path.join(session_dir(), rec["stored_name"])
    if not os.path.exists(rec["abs_path"]):
        return None
    return rec


def cleanup_loop():
    while True:
        try:
            now = time.time()
            if os.path.isdir(STORAGE_DIR):
                for name in os.listdir(STORAGE_DIR):
                    p = os.path.join(STORAGE_DIR, name)
                    try:
                        if os.path.isdir(p) and (now - os.path.getmtime(p)) > SESSION_TTL_SECONDS:
                            shutil.rmtree(p, ignore_errors=True)
                    except Exception:
                        pass
            # Reap finished AI jobs that have been idle past the TTL.
            _reap_jobs(now)
        except Exception:
            pass
        time.sleep(900)


threading.Thread(target=cleanup_loop, daemon=True).start()


# ---------------------------------------------------------------------------
# Block cache
#
# extract_blocks() is the single hottest path in every operation (convert,
# split, AI split, AI TOC). Parsing a PDF can take time, especially when OCR is
# needed. Cache the result next to the source so repeated operations are fast.
# Cache files are session-scoped and removed by cleanup_loop.
# ---------------------------------------------------------------------------
BLOCK_CACHE_VERSION = 2


def _cache_path(rec):
    return rec["abs_path"] + ".blocks.json"


def get_blocks(rec):
    """Return (blocks, prominence) for a file record, using the on-disk cache.

    ``prominence`` is only populated for PDFs and maps a page index to the
    normalized text of prominent (bold / larger) spans found on that page.
    It powers align_pdf_section_starts() without reopening the PDF.
    """
    cache = _cache_path(rec)
    if os.path.exists(cache):
        try:
            with open(cache, "r", encoding="utf-8") as f:
                data = json.load(f)
            if data.get("version") == BLOCK_CACHE_VERSION:
                return data.get("blocks", []), data.get("prominence", {})
        except Exception:
            # Corrupt cache: fall through and rebuild.
            pass

    blocks, prominence = _extract_blocks_with_prominence(rec["abs_path"], rec["ext"])
    try:
        with open(cache, "w", encoding="utf-8") as f:
            json.dump({
                "version": BLOCK_CACHE_VERSION,
                "blocks": blocks,
                "prominence": prominence,
            }, f)
    except Exception:
        # Cache write failure is not fatal; we just reparse next time.
        pass
    return blocks, prominence


def _extract_blocks_with_prominence(path, ext):
    """extract_blocks() wrapper that also returns PDF prominence data."""
    if ext == "pdf" and fitz is not None:
        return _extract_pdf_fitz_with_prominence(path)
    return extract_blocks(path, ext), {}


def _extract_pdf_fitz_with_prominence(path):
    doc = fitz.open(path)
    sizes = []
    raw_blocks = []
    preserved_blocks = []
    prominence = {}
    try:
        for pno in range(len(doc)):
            page = doc[pno]
            d, used_ocr = _pdf_page_text_dict(page)
            for block in d.get("blocks", []):
                if block.get("type") != 0:
                    continue
                parts = []
                max_size = 0.0
                bold = False
                for line in block.get("lines", []):
                    for span in line.get("spans", []):
                        t = span.get("text", "")
                        if t.strip():
                            parts.append(t)
                        max_size = max(max_size, span.get("size", 0) or 0)
                        if "bold" in (span.get("font", "") or "").lower():
                            bold = True
                text = re.sub(r"\s+", " ", " ".join(parts)).strip()
                if not text:
                    continue
                sizes.append(max_size)
                raw_blocks.append({
                    "page": pno,
                    "text": text,
                    "size": max_size,
                    "bold": bold,
                    "ocr": used_ocr,
                })
            # Preserve tables and embedded pictures. Text extraction remains
            # available for headings and paragraphs, while these structures are
            # carried separately to the target renderers.
            try:
                finder = getattr(page, "find_tables", None)
                if finder:
                    tables = finder()
                    for table in getattr(tables, "tables", []):
                        try:
                            rows = table.extract()
                            if rows:
                                preserved_blocks.append({
                                    "type": "table",
                                    "rows": [[str(cell or "") for cell in row] for row in rows],
                                    "page": pno,
                                })
                        except Exception:
                            pass
            except Exception:
                pass
            try:
                for image_info in page.get_images(full=True):
                    xref = image_info[0]
                    pix = fitz.Pixmap(doc, xref)
                    if pix.alpha:
                        pix = fitz.Pixmap(fitz.csRGB, pix)
                    image_bytes = pix.tobytes("png")
                    preserved_blocks.append({
                        "type": "image",
                        "data": base64.b64encode(image_bytes).decode("ascii"),
                        "mime": "image/png",
                        "filename": f"page_{pno + 1}_image_{xref}.png",
                        "page": pno,
                    })
                    pix = None
            except Exception:
                pass
    finally:
        doc.close()
    if not sizes:
        return preserved_blocks, {}

    sizes_sorted = sorted(sizes)
    body_size = sizes_sorted[len(sizes_sorted) // 2] or 1.0

    blocks = []
    for b in raw_blocks:
        ratio = b["size"] / body_size
        prominent = ratio >= 1.2 or b["bold"]
        if prominent:
            normalized = _normalized_boundary_text(b["text"])
            if normalized:
                prominence.setdefault(str(b["page"]), []).append(normalized)

        if ratio >= 1.45:
            level = 1
        elif ratio >= 1.2:
            level = 2
        elif ratio >= 1.08 or (b["bold"] and len(b["text"]) < 90):
            level = 3
        else:
            level = None
        if level:
            blocks.append({
                "type": "heading",
                "level": level,
                "text": b["text"],
                "page": b["page"],
                "ocr": b["ocr"],
            })
        else:
            blocks.append({
                "type": "para",
                "text": b["text"],
                "page": b["page"],
                "ocr": b["ocr"],
            })
    blocks.extend(preserved_blocks)
    return blocks, prominence


def _pdf_page_text_dict(page):
    """Extract page text, using OCR only for image pages with almost no text."""
    data = page.get_text("dict")
    text_length = sum(
        len(span.get("text", ""))
        for block in data.get("blocks", [])
        if block.get("type") == 0
        for line in block.get("lines", [])
        for span in line.get("spans", [])
    )
    if text_length >= 40 or not page.get_images():
        return data, False

    try:
        textpage = page.get_textpage_ocr(language=PDF_OCR_LANGUAGE, dpi=90)
    except Exception as exc:
        raise RuntimeError(
            "This scanned PDF needs OCR. Install Tesseract with the configured language data "
            "to split it by chapters."
        ) from exc
    return page.get_text("dict", textpage=textpage), True


# ---------------------------------------------------------------------------
# Async AI job runner
#
# AI requests take tens of seconds. Rather than make the browser wait on a
# single blocking fetch, /api/ai/split/start kicks off a worker thread and
# returns a job_id; the frontend polls /api/jobs/<id> for progress. Job state
# lives in memory, which is fine for a single-process dev app; behind a real
# WSGI server with multiple workers you'd want a shared store (Redis etc.).
# ---------------------------------------------------------------------------
_jobs = {}
_jobs_guard = threading.Lock()


def _set_job(job_id, **fields):
    with _jobs_guard:
        job = _jobs.get(job_id)
        if job is None:
            return
        job.update(fields)
        job["updated"] = time.time()


def _get_job(job_id):
    with _jobs_guard:
        job = _jobs.get(job_id)
        return dict(job) if job else None


def _reap_jobs(now):
    with _jobs_guard:
        dead = [jid for jid, j in _jobs.items()
                if now - j.get("updated", now) > JOB_TTL_SECONDS]
        for jid in dead:
            _jobs.pop(jid, None)


def _spawn_job(fn, *args):
    sid = get_sid()  # captured in the request context, before thread creation
    job_id = uuid.uuid4().hex
    with _jobs_guard:
        _jobs[job_id] = {
            "status": "queued", "phase": "starting", "pct": 0,
            "created": time.time(), "updated": time.time(), "sid": sid,
        }

    def runner():
        _ctx.sid = sid  # bind the session for session_dir()/register_output()
        try:
            fn(job_id, *args)
        except Exception as e:
            traceback.print_exc()
            _set_job(job_id, status="error", error=f"Smart split failed: {e}", pct=100)

    threading.Thread(target=runner, daemon=True).start()
    return job_id


# ---------------------------------------------------------------------------
# Document model: every source format is parsed into a flat list of "blocks"
#   {'type': 'heading', 'level': 1..6, 'text': str, 'page'/'chapter': int}
#   {'type': 'para', 'text': str, 'page'/'chapter': int}
#   {'type': 'table', 'rows': list[list[str]], 'page'/'chapter': int}
#   {'type': 'image', 'data': base64, 'mime': str, 'page'/'chapter': int}
# which every target renderer consumes. This keeps the N-format conversion
# matrix to N extractors + N renderers instead of N^2 converters. Fidelity is
# primarily structure-level (headings + paragraphs), but tables and embedded
# images are retained as explicit block types. Exact layout and typography are
# not guaranteed. See README for details.
# ---------------------------------------------------------------------------

# ---- Extractors -------------------------------------------------------

def extract_blocks(path, ext):
    ext = ext.lower()
    if ext == "pdf":
        return extract_pdf(path)
    if ext == "docx":
        return extract_docx(path)
    if ext == "epub":
        return extract_epub(path)
    if ext == "txt":
        return extract_txt(path)
    if ext in ("md", "markdown"):
        return extract_md(path)
    if ext in ("html", "htm"):
        return extract_html(path)
    raise ValueError(f"Unsupported source format: .{ext}")


def extract_pdf(path):
    if fitz is not None:
        return _extract_pdf_fitz(path)
    if PdfReader is not None:
        return _extract_pdf_pypdf(path)
    raise RuntimeError(
        "Reading PDF files requires PyMuPDF or pypdf. Install with: "
        "pip install PyMuPDF pypdf"
    )


def _extract_pdf_fitz(path):
    blocks, _ = _extract_pdf_fitz_with_prominence(path)
    return blocks


def _extract_pdf_pypdf(path):
    reader = PdfReader(path)
    blocks = []
    for pno, page in enumerate(reader.pages):
        text = page.extract_text() or ""
        for para in re.split(r"\n\s*\n", text):
            para = re.sub(r"\s+", " ", para).strip()
            if para:
                blocks.append({"type": "para", "text": para, "page": pno})
    return blocks


def extract_docx(path):
    if DocxDocument is None:
        raise RuntimeError("python-docx is required to read DOCX files. Install with: pip install python-docx")
    d = DocxDocument(path)
    blocks = []
    body = d.element.body
    for child in body.iterchildren():
        tag = child.tag.rsplit("}", 1)[-1]
        if tag == "tbl":
            table = docx_lib.table.Table(child, d)
            rows = []
            for row in table.rows:
                rows.append([re.sub(r"\s+", " ", cell.text).strip() for cell in row.cells])
            if rows:
                blocks.append({"type": "table", "rows": rows})
            continue
        if tag != "p":
            continue

        from docx.text.paragraph import Paragraph
        p = Paragraph(child, d)
        text = p.text.strip()
        if text:
            style = (p.style.name or "") if p.style else ""
            m = re.match(r"Heading\s*(\d+)", style, re.I)
            if m:
                blocks.append({"type": "heading", "level": min(int(m.group(1)), 6), "text": text})
            elif style.lower() == "title":
                blocks.append({"type": "heading", "level": 1, "text": text})
            else:
                blocks.append({"type": "para", "text": text})

        # Preserve pictures stored as DrawingML blips. Keeping the original
        # relationship data lets every renderer embed or package the image.
        for blip in p._p.xpath(".//a:blip"):
            rid = blip.get("{http://schemas.openxmlformats.org/officeDocument/2006/relationships}embed")
            if not rid:
                continue
            try:
                part = p.part.related_parts[rid]
                image_bytes = part.blob
                content_type = getattr(part, "content_type", "image/png")
                partname = getattr(part, "partname", None)
                image_name = getattr(partname, "name", str(partname or "image"))
                blocks.append({
                    "type": "image",
                    "data": base64.b64encode(image_bytes).decode("ascii"),
                    "mime": content_type,
                    "filename": image_name,
                })
            except Exception:
                continue
    return blocks


def extract_epub(path):
    if epub is None or BeautifulSoup is None:
        raise RuntimeError(
            "EbookLib and beautifulsoup4 are required to read EPUB files. "
            "Install with: pip install EbookLib beautifulsoup4 lxml"
        )
    book = epub.read_epub(path)
    spine_ids = [i[0] for i in book.spine if i[0] != "nav"]
    id_to_item = {item.get_id(): item for item in book.get_items_of_type(ebooklib.ITEM_DOCUMENT)}
    blocks = []
    for chapter_idx, item_id in enumerate(spine_ids):
        item = id_to_item.get(item_id)
        if item is None:
            continue
        try:
            soup = BeautifulSoup(item.get_content(), "lxml")
        except Exception:
            soup = BeautifulSoup(item.get_content(), "html.parser")
        body = soup.body or soup

        def process_node(tag):
            if tag.name in ("script", "style"):
                return
            if tag.name and re.match(r"h[1-6]", tag.name):
                text = re.sub(r"\s+", " ", tag.get_text(" ", strip=True))
                if text:
                    blocks.append({
                        "type": "heading",
                        "level": int(tag.name[1]),
                        "text": text,
                        "chapter": chapter_idx,
                    })
            elif tag.name == "p":
                text = re.sub(r"\s+", " ", tag.get_text(" ", strip=True))
                if text:
                    blocks.append({"type": "para", "text": text, "chapter": chapter_idx})
                for img in tag.find_all("img"):
                    process_image(img)
            elif tag.name == "table":
                rows = []
                for tr in tag.find_all("tr"):
                    cells = tr.find_all(["th", "td"], recursive=False)
                    if not cells:
                        continue
                    rows.append([
                        re.sub(r"\s+", " ", cell.get_text(" ", strip=True)).strip()
                        for cell in cells
                    ])
                if rows:
                    blocks.append({"type": "table", "rows": rows, "chapter": chapter_idx})
            elif tag.name == "img":
                process_image(tag)

        def process_image(tag):
            src = (tag.get("src") or "").strip()
            if not src:
                return
            image_bytes = None
            mime = "image/png"
            try:
                item_dir = os.path.dirname(getattr(item, "file_name", "") or "")
                href = os.path.normpath(os.path.join(item_dir, src)).replace("\\", "/")
                image_item = book.get_item_with_href(href)
                if image_item is None:
                    image_item = book.get_item_with_href(src)
                if image_item is not None:
                    image_bytes = image_item.get_content()
                    mime = getattr(image_item, "media_type", None) or mime
            except Exception:
                pass
            if image_bytes:
                blocks.append({
                    "type": "image",
                    "data": base64.b64encode(image_bytes).decode("ascii"),
                    "mime": mime,
                    "filename": os.path.basename(src),
                    "chapter": chapter_idx,
                })

        for tag in body.find_all(["h1", "h2", "h3", "h4", "h5", "h6", "p", "table", "img"], recursive=True):
            if tag.name == "img" and tag.find_parent(["p", "table"]):
                continue
            process_node(tag)
    return blocks


def extract_txt(path):
    with open(path, "r", encoding="utf-8", errors="ignore") as f:
        content = f.read()
    blocks = []
    for para in re.split(r"\n\s*\n", content):
        para = para.strip()
        if not para:
            continue
        single_line = "\n" not in para
        if single_line and (para.isupper() and len(para) < 100):
            blocks.append({"type": "heading", "level": 1, "text": para.strip()})
        else:
            blocks.append({"type": "para", "text": re.sub(r"\s+", " ", para)})
    return blocks


def extract_md(path):
    with open(path, "r", encoding="utf-8", errors="ignore") as f:
        content = f.read()
    blocks = []
    buf = []

    def flush():
        if buf:
            text = re.sub(r"\s+", " ", " ".join(buf)).strip()
            if text:
                image_match = re.search(r"!\[([^\]]*)\]\(([^)]+)\)", text)
                if image_match:
                    image_src = image_match.group(2)
                    image_data = None
                    image_mime = "image/png"
                    try:
                        candidate = Path(path).parent / image_src
                        if candidate.is_file():
                            image_data = base64.b64encode(candidate.read_bytes()).decode("ascii")
                    except Exception:
                        pass
                    blocks.append({
                        "type": "image",
                        "filename": os.path.basename(image_match.group(2)),
                        "src": image_match.group(2),
                        "data": image_data,
                        "mime": image_mime,
                    })
                else:
                    blocks.append({"type": "para", "text": text})
            buf.clear()

    lines = content.splitlines()
    i = 0
    while i < len(lines):
        line = lines[i]
        stripped = line.strip()
        m = re.match(r"^(#{1,6})\s+(.*)$", stripped)
        if m:
            flush()
            level = len(m.group(1))
            text = m.group(2).strip()
            if text:
                blocks.append({"type": "heading", "level": level, "text": text})
        elif "|" in stripped and i + 1 < len(lines) and re.match(r"^\s*\|?\s*:?-+:?\s*(\|\s*:?-+:?\s*)+\|?\s*$", lines[i + 1].strip()):
            flush()
            def split_md_row(row):
                row = row.strip().strip("|")
                return [cell.strip() for cell in row.split("|")]
            header = split_md_row(stripped)
            i += 2
            rows = [header]
            while i < len(lines) and "|" in lines[i] and lines[i].strip():
                rows.append(split_md_row(lines[i]))
                i += 1
            blocks.append({"type": "table", "rows": rows})
            continue
        elif not stripped:
            flush()
        else:
            buf.append(stripped)
        i += 1
    flush()
    return blocks


def extract_html(path):
    if BeautifulSoup is None:
        raise RuntimeError("beautifulsoup4 is required to read HTML files. Install with: pip install beautifulsoup4 lxml")
    with open(path, "r", encoding="utf-8", errors="ignore") as f:
        content = f.read()
    try:
        soup = BeautifulSoup(content, "lxml")
    except Exception:
        soup = BeautifulSoup(content, "html.parser")
    for tag in soup(["script", "style"]):
        tag.decompose()
    blocks = []
    body = soup.body or soup
    for tag in body.find_all(["h1", "h2", "h3", "h4", "h5", "h6", "p", "table", "img"], recursive=True):
        if tag.name in ("h1", "h2", "h3", "h4", "h5", "h6"):
            text = re.sub(r"\s+", " ", tag.get_text(" ", strip=True))
            if text:
                blocks.append({"type": "heading", "level": int(tag.name[1]), "text": text})
        elif tag.name == "p":
            text = re.sub(r"\s+", " ", tag.get_text(" ", strip=True))
            if text:
                blocks.append({"type": "para", "text": text})
        elif tag.name == "table":
            rows = []
            for tr in tag.find_all("tr"):
                cells = tr.find_all(["th", "td"], recursive=False)
                if cells:
                    rows.append([
                        re.sub(r"\s+", " ", cell.get_text(" ", strip=True)).strip()
                        for cell in cells
                    ])
            if rows:
                blocks.append({"type": "table", "rows": rows})
        elif tag.name == "img":
            if tag.find_parent(["p", "table"]):
                continue
            src = (tag.get("src") or "").strip()
            if not src:
                continue
            image_bytes = None
            mime = "image/png"
            if src.startswith("data:image/"):
                try:
                    header, payload = src.split(",", 1)
                    mime = header.split(";")[0].split(":", 1)[1]
                    image_bytes = base64.b64decode(payload)
                except Exception:
                    image_bytes = None
            else:
                try:
                    image_path = (Path(path).parent / src).resolve()
                    if image_path.is_file():
                        image_bytes = image_path.read_bytes()
                except Exception:
                    image_bytes = None
            if image_bytes:
                blocks.append({
                    "type": "image",
                    "data": base64.b64encode(image_bytes).decode("ascii"),
                    "mime": mime,
                    "filename": os.path.basename(src.split("?", 1)[0]),
                })
    return blocks


# ---- Renderers ----------------------------------------------------------

def render_blocks(blocks, ext, path):
    ext = ext.lower()
    if ext == "pdf":
        return render_pdf(blocks, path)
    if ext == "docx":
        return render_docx(blocks, path)
    if ext == "epub":
        return render_epub(blocks, path)
    if ext in ("md", "markdown"):
        return render_md(blocks, path)
    if ext in ("html", "htm"):
        return render_html(blocks, path)
    if ext == "txt":
        return render_txt(blocks, path)
    raise ValueError(f"Unsupported target format: .{ext}")


def render_txt(blocks, path):
    out = []
    for b in blocks:
        if b["type"] == "heading":
            text = b["text"]
            out.append("")
            if b["level"] == 1:
                out.append(text.upper())
                out.append("=" * max(3, len(text)))
            else:
                out.append(text)
                out.append("-" * max(3, len(text)))
            out.append("")
        elif b["type"] == "table":
            for row in b["rows"]:
                out.append(" | ".join(row))
            out.append("")
        elif b["type"] == "image":
            out.append("[Image: " + (b.get("filename") or b.get("src") or "picture") + "]")
            out.append("")
        else:
            out.append(b["text"])
            out.append("")
    content = "\n".join(out).strip() + "\n"
    with open(path, "w", encoding="utf-8") as f:
        f.write(content if content.strip() else "(empty document)\n")


def render_md(blocks, path):
    out = []
    for b in blocks:
        if b["type"] == "heading":
            out.append("#" * min(max(b["level"], 1), 6) + " " + b["text"])
            out.append("")
        elif b["type"] == "table":
            rows = b["rows"]
            if rows:
                out.append("| " + " | ".join(rows[0]) + " |")
                out.append("| " + " | ".join(["---"] * len(rows[0])) + " |")
                for row in rows[1:]:
                    out.append("| " + " | ".join(row) + " |")
                out.append("")
        elif b["type"] == "image":
            name = b.get("filename") or b.get("src") or "picture"
            src = b.get("src") or name
            out.append(f"![{name}]({src})")
            out.append("")
        else:
            out.append(b["text"])
            out.append("")
    content = "\n".join(out).strip() + "\n"
    with open(path, "w", encoding="utf-8") as f:
        f.write(content if content.strip() else "*(empty document)*\n")


def render_html(blocks, path, title="Converted Document"):
    parts = [
        "<!DOCTYPE html>",
        "<html lang='en'><head><meta charset='utf-8'>",
        f"<title>{html.escape(title)}</title>",
        "<style>body{font-family:Georgia,'Iowan Old Style',serif;max-width:760px;margin:40px auto;"
        "padding:0 20px;line-height:1.65;color:#222}"
        "h1,h2,h3,h4,h5,h6{font-family:-apple-system,'Segoe UI',sans-serif;color:#111;"
        "margin-top:1.4em}</style></head><body>",
    ]
    any_content = False
    for b in blocks:
        any_content = True
        if b["type"] == "heading":
            lvl = min(max(b["level"], 1), 6)
            parts.append(f"<h{lvl}>{html.escape(b['text'])}</h{lvl}>")
        elif b["type"] == "table":
            rows = []
            for row in b["rows"]:
                cells = "".join(f"<td>{html.escape(str(cell))}</td>" for cell in row)
                rows.append(f"<tr>{cells}</tr>")
            parts.append("<table border='1'>" + "".join(rows) + "</table>")
        elif b["type"] == "image":
            src = b.get("src")
            if not src and b.get("data"):
                src = f"data:{b.get('mime', 'image/png')};base64,{b['data']}"
            if src:
                alt = html.escape(b.get("filename") or "Image")
                parts.append(f"<img src='{html.escape(src, quote=True)}' alt='{alt}'>")
        else:
            parts.append(f"<p>{html.escape(b['text'])}</p>")
    if not any_content:
        parts.append("<p><em>(empty document)</em></p>")
    parts.append("</body></html>")
    with open(path, "w", encoding="utf-8") as f:
        f.write("\n".join(parts))


def render_docx(blocks, path):
    if docx_lib is None or DocxDocument is None:
        raise RuntimeError("python-docx is required to create DOCX files. Install with: pip install python-docx")
    d = DocxDocument()
    if not blocks:
        d.add_paragraph("(empty document)")
    for b in blocks:
        if b["type"] == "heading":
            d.add_heading(b["text"], level=min(max(b["level"], 1), 9))
        elif b["type"] == "table":
            rows = b["rows"]
            if rows:
                table = d.add_table(rows=len(rows), cols=max(len(row) for row in rows))
                table.style = "Table Grid"
                for i, row in enumerate(rows):
                    for j, value in enumerate(row):
                        if j < len(table.rows[i].cells):
                            table.rows[i].cells[j].text = str(value)
        elif b["type"] == "image":
            image_bytes = None
            if b.get("data"):
                try:
                    image_bytes = base64.b64decode(b["data"])
                except Exception:
                    image_bytes = None
            elif b.get("src"):
                try:
                    image_path = Path(b["src"])
                    if not image_path.is_absolute() and os.path.isfile(image_path):
                        image_bytes = image_path.read_bytes()
                except Exception:
                    image_bytes = None
            if image_bytes:
                d.add_picture(io.BytesIO(image_bytes))
            else:
                d.add_paragraph("[Image: " + (b.get("filename") or b.get("src") or "picture") + "]")
        else:
            d.add_paragraph(b["text"])
    d.save(path)


def add_hidden_ocr_text_layer(src_path, dst_path, language=None):
    """Create a PDF copy with OCR words as an invisible text layer.

    The original PDF page content and images are never redrawn or removed.
    PyMuPDF places OCR words at their detected coordinates with PDF text
    rendering mode 3 (neither fill nor stroke), so the visible layout stays
    unchanged while the PDF gains a searchable/selectable text layer.
    """
    if fitz is None:
        raise RuntimeError("PyMuPDF is required to OCR PDF files.")
    language = language or PDF_OCR_LANGUAGE
    doc = fitz.open(src_path)
    try:
        for page in doc:
            text_length = len(page.get_text("text") or "")
            if text_length >= 40 or not page.get_images():
                continue
            try:
                textpage = page.get_textpage_ocr(language=language, dpi=300)
                data = page.get_text("dict", textpage=textpage)
            except Exception as exc:
                raise RuntimeError(
                    "This scanned PDF needs OCR. Install Tesseract with the configured language data."
                ) from exc
            for block in data.get("blocks", []):
                if block.get("type") != 0:
                    continue
                for line in block.get("lines", []):
                    line_text = re.sub(r"\s+", " ", "".join(
                        span.get("text", "") for span in line.get("spans", [])
                    ).strip())
                    if not line_text:
                        continue
                    bbox = line.get("bbox")
                    if not bbox:
                        continue
                    x0, y0, x1, y1 = bbox
                    height = max(1.0, y1 - y0)
                    try:
                        page.insert_text(
                            (x0, y0 + height * 0.82),
                            line_text,
                            fontsize=max(1.0, height * 0.85),
                            fontname="helv",
                            text_color=(0, 0, 0),
                            render_mode=3,
                        )
                    except TypeError:
                        # Kept for narrow PyMuPDF compatibility: OCR text may
                        # still be inserted as a normally rendered line.
                        page.insert_text(
                            (x0, y0 + height * 0.82),
                            line_text,
                            fontsize=max(1.0, height * 0.85),
                            fontname="helv",
                            text_color=(0, 0, 0),
                        )
        doc.save(dst_path, garbage=4, deflate=True)
    finally:
        doc.close()


def render_pdf(blocks, path):
    if SimpleDocTemplate is None:
        raise RuntimeError("reportlab is required to create PDF files. Install with: pip install reportlab")
    doc = SimpleDocTemplate(
        path, pagesize=LETTER,
        leftMargin=0.9 * inch, rightMargin=0.9 * inch,
        topMargin=0.9 * inch, bottomMargin=0.9 * inch,
    )
    styles = getSampleStyleSheet()
    h_styles = {
        1: ParagraphStyle("H1", parent=styles["Heading1"], spaceBefore=18, spaceAfter=8),
        2: ParagraphStyle("H2", parent=styles["Heading2"], spaceBefore=14, spaceAfter=6),
        3: ParagraphStyle("H3", parent=styles["Heading3"], spaceBefore=10, spaceAfter=4),
    }
    body_style = styles["BodyText"]
    story = []
    for b in blocks:
        if b["type"] == "table":
            rows = [[Paragraph(xml_escape(str(cell)), body_style) for cell in row] for row in b["rows"]]
            if rows:
                story.append(Table(rows, repeatRows=1, hAlign="LEFT"))
                story.append(Spacer(1, 8))
            continue
        if b["type"] == "image":
            image_bytes = None
            if b.get("data"):
                try:
                    image_bytes = base64.b64decode(b["data"])
                except Exception:
                    image_bytes = None
            elif b.get("src"):
                try:
                    image_path = Path(b["src"])
                    if image_path.is_file():
                        image_bytes = image_path.read_bytes()
                except Exception:
                    image_bytes = None
            if image_bytes:
                try:
                    pic = Image(io.BytesIO(image_bytes))
                    pic.drawWidth = min(pic.imageWidth, 6 * inch)
                    pic.drawHeight = pic.drawWidth * pic.imageHeight / max(pic.imageWidth, 1)
                    story.append(pic)
                    story.append(Spacer(1, 8))
                except Exception:
                    story.append(Paragraph("[Image]", body_style))
            else:
                story.append(Paragraph("[Image: " + xml_escape(b.get("filename") or b.get("src") or "picture") + "]", body_style))
            continue
        text = xml_escape(b["text"])
        if b["type"] == "heading":
            lvl = min(b["level"], 3)
            story.append(Paragraph(text, h_styles.get(lvl, h_styles[3])))
        else:
            story.append(Paragraph(text, body_style))
            story.append(Spacer(1, 6))
    if not story:
        story.append(Paragraph("(empty document)", body_style))
    doc.build(story)


def render_epub(blocks, path, book_title="Converted Document"):
    if epub is None:
        raise RuntimeError("EbookLib is required to create EPUB files. Install with: pip install EbookLib")
    book = epub.EpubBook()
    book.set_identifier(str(uuid.uuid4()))
    book.set_title(book_title)
    book.set_language("en")

    chapters_blocks = []
    current = []
    for b in blocks:
        if b["type"] == "heading" and b["level"] == 1 and current:
            chapters_blocks.append(current)
            current = [b]
        else:
            current.append(b)
    if current:
        chapters_blocks.append(current)
    if not chapters_blocks:
        chapters_blocks = [[{"type": "para", "text": "(empty document)"}]]

    epub_items = []
    image_items = []
    for i, chap_blocks in enumerate(chapters_blocks):
        title = next((b["text"] for b in chap_blocks if b["type"] == "heading"), f"Chapter {i + 1}")
        html_parts = []
        for b in chap_blocks:
            safe = html.escape(b["text"])
            if b["type"] == "heading":
                lvl = min(max(b["level"], 1), 6)
                html_parts.append(f"<h{lvl}>{safe}</h{lvl}>")
            elif b["type"] == "table":
                rows = []
                for row in b["rows"]:
                    cells = "".join(f"<td>{html.escape(str(cell))}</td>" for cell in row)
                    rows.append(f"<tr>{cells}</tr>")
                html_parts.append("<table border='1'>" + "".join(rows) + "</table>")
            elif b["type"] == "image":
                image_bytes = None
                if b.get("data"):
                    try:
                        image_bytes = base64.b64decode(b["data"])
                    except Exception:
                        pass
                if image_bytes:
                    mime = b.get("mime", "image/png")
                    ext = mime.rsplit("/", 1)[-1].lower()
                    if ext == "jpeg":
                        ext = "jpg"
                    filename = f"images/image_{len(image_items) + 1}.{ext}"
                    item = epub.EpubItem(
                        uid=f"image_{len(image_items) + 1}",
                        file_name=filename,
                        media_type=mime,
                        content=image_bytes,
                    )
                    image_items.append(item)
                    alt = html.escape(b.get("filename") or "Image")
                    html_parts.append(f"<img src='{html.escape(filename)}' alt='{alt}'>")
                else:
                    html_parts.append(f"<p>[Image: {html.escape(b.get('filename') or b.get('src') or 'picture')}]</p>")
            else:
                html_parts.append(f"<p>{safe}</p>")
        content = f"<html><head><title>{html.escape(title)}</title></head><body>{''.join(html_parts)}</body></html>"
        c = epub.EpubHtml(title=title, file_name=f"chap_{i + 1}.xhtml", lang="en")
        c.set_content(content)
        book.add_item(c)
        epub_items.append(c)

    for image_item in image_items:
        book.add_item(image_item)

    book.toc = epub_items
    book.add_item(epub.EpubNcx())
    book.add_item(epub.EpubNav())
    book.spine = ["nav"] + epub_items
    epub.write_epub(path, book)


# ---- Splitting ------------------------------------------------------------

def parse_ranges(spec, total):
    spec = (spec or "").strip()
    if not spec:
        raise ValueError("No range specified.")
    groups = []
    for token in spec.split(","):
        token = token.strip()
        if not token:
            continue
        if "-" in token:
            a_s, b_s = token.split("-", 1)
            a, b = int(a_s), int(b_s)
        else:
            a = b = int(token)
        if a < 1 or b < a or b > total:
            raise ValueError(f"Invalid range '{token}' for a document with {total} unit(s).")
        groups.append((a - 1, b - 1))
    if not groups:
        raise ValueError("No valid ranges found.")
    return groups


def group_blocks_into_sections(blocks):
    sections = []
    current = []
    for b in blocks:
        if b["type"] == "heading" and b["level"] == 1 and current:
            sections.append(current)
            current = [b]
        else:
            current.append(b)
    if current:
        sections.append(current)
    return sections


def _split_pdf(src_path, ranges, out_dir):
    if fitz is not None:
        src = fitz.open(src_path)
        total = len(src)
        outs = []
        for a, b in ranges:
            a = max(0, min(int(a), total - 1)) if total else 0
            b = max(a, min(int(b), total - 1)) if total else 0
            nd = fitz.open()
            nd.insert_pdf(src, from_page=a, to_page=b)
            p = os.path.join(out_dir, f"tmp_{uuid.uuid4().hex}.pdf")
            nd.save(p)
            nd.close()
            outs.append(p)
        src.close()
        return outs
    if PdfReader is not None and PdfWriter is not None:
        reader = PdfReader(src_path)
        total = len(reader.pages)
        outs = []
        for a, b in ranges:
            a = max(0, min(int(a), total - 1)) if total else 0
            b = max(a, min(int(b), total - 1)) if total else 0
            writer = PdfWriter()
            for i in range(a, b + 1):
                writer.add_page(reader.pages[i])
            p = os.path.join(out_dir, f"tmp_{uuid.uuid4().hex}.pdf")
            with open(p, "wb") as f:
                writer.write(f)
            outs.append(p)
        return outs
    raise RuntimeError("Splitting PDF files requires PyMuPDF or pypdf.")


def split_epub(src_path, ranges, out_dir):
    if epub is None:
        raise RuntimeError("EbookLib is required to split EPUB files.")
    book = epub.read_epub(src_path)
    spine_ids = [i[0] for i in book.spine if i[0] != "nav"]
    doc_items = {item.get_id(): item for item in book.get_items_of_type(ebooklib.ITEM_DOCUMENT)}
    resource_items = [item for item in book.get_items() if item.get_type() != ebooklib.ITEM_DOCUMENT]
    total = len(spine_ids)
    outs = []
    for a, b in ranges:
        if b >= total:
            raise ValueError(f"Chapter range out of bounds (document has {total} chapter(s)).")
        new_book = epub.EpubBook()
        new_book.set_identifier(str(uuid.uuid4()))
        title_meta = book.get_metadata("DC", "title")
        base_title = title_meta[0][0] if title_meta else "Untitled"
        new_book.set_title(f"{base_title} (part)")
        lang_meta = book.get_metadata("DC", "language")
        new_book.set_language(lang_meta[0][0] if lang_meta else "en")
        chapters = []
        for rid in spine_ids[a:b + 1]:
            src_item = doc_items.get(rid)
            if src_item is None:
                continue
            new_item = epub.EpubHtml(title=src_item.get_name(), file_name=src_item.get_name(), lang="en")
            new_item.set_content(src_item.get_content())
            new_book.add_item(new_item)
            chapters.append(new_item)
        for res in resource_items:
            try:
                new_book.add_item(res)
            except Exception:
                pass
        new_book.toc = chapters
        new_book.add_item(epub.EpubNcx())
        new_book.add_item(epub.EpubNav())
        new_book.spine = ["nav"] + chapters
        p = os.path.join(out_dir, f"tmp_{uuid.uuid4().hex}.epub")
        epub.write_epub(p, new_book)
        outs.append(p)
    return outs


def split_document(src_path, ext, ranges, target_ext, out_dir):
    """Splits a PDF or EPUB by page/chapter ranges, optionally converting each part."""
    target_ext = target_ext or ext
    if ext == "pdf":
        intermediate = _split_pdf(src_path, ranges, out_dir)
    elif ext == "epub":
        intermediate = split_epub(src_path, ranges, out_dir)
    else:
        raise ValueError("split_document only supports pdf/epub; use block-based splitting for other formats.")
    if target_ext == ext:
        if ext == "pdf" and fitz is not None:
            ocr_outputs = []
            for p in intermediate:
                ocr_path = os.path.join(out_dir, f"ocr_{uuid.uuid4().hex}.pdf")
                add_hidden_ocr_text_layer(p, ocr_path)
                try:
                    os.unlink(p)
                except Exception:
                    pass
                ocr_outputs.append(ocr_path)
            return ocr_outputs
        return intermediate
    outputs = []
    for p in intermediate:
        blocks = extract_blocks(p, ext)
        newp = os.path.join(out_dir, f"tmp_{uuid.uuid4().hex}.{target_ext}")
        render_blocks(blocks, target_ext, newp)
        outputs.append(newp)
        try:
            os.remove(p)
        except OSError:
            pass
    return outputs


# ---- AI helpers -----------------------------------------------------------

SPLIT_SYSTEM_PROMPT = (
    "You analyze document structure and follow the requested output schema exactly."
)
TOC_SYSTEM_PROMPT = (
    "You are an expert technical editor who writes exceptionally detailed, "
    "well-organized tables of contents in Markdown."
)
TOC_PROMPT_TEMPLATE = (
    "Create an extremely {depth} table of contents for the document below. "
    "Use nested Markdown headings/bullets that reflect the document's real structure, "
    "including sub-points and key ideas within each section where evident from the text. "
    "Respond with the table of contents only, in Markdown, and nothing else.\n\n"
    "DOCUMENT:\n{content}"
)


def resolve_api_key(provider, user_key):
    if user_key:
        return user_key.strip() or None
    return os.environ.get(ENV_KEYS.get(provider, ""), "").strip() or None


def call_claude(api_key, model, system, prompt, max_tokens=4000, temperature=None):
    try:
        resp = requests.post(
            "https://api.anthropic.com/v1/messages",
            headers={
                "x-api-key": api_key,
                "anthropic-version": "2023-06-01",
                "content-type": "application/json",
            },
            json={
                "model": model, "max_tokens": max_tokens, "system": system,
                "messages": [{"role": "user", "content": prompt}],
                **({"temperature": temperature} if temperature is not None else {}),
            },
            timeout=120,
        )
    except requests.RequestException as e:
        raise RuntimeError(f"Could not reach the Claude API: {e}")
    if resp.status_code != 200:
        raise RuntimeError(f"Claude API error ({resp.status_code}): {resp.text[:300]}")
    data = resp.json()
    return "".join(b.get("text", "") for b in data.get("content", []) if b.get("type") == "text")


def _post_gemini_with_retries(url, payload):
    for attempt in range(GEMINI_MAX_ATTEMPTS):
        try:
            resp = requests.post(url, json=payload, timeout=120)
        except requests.RequestException as e:
            if attempt == GEMINI_MAX_ATTEMPTS - 1:
                raise RuntimeError(f"Could not reach the Gemini API: {e}") from e
            time.sleep(2 ** (attempt + 1))
            continue

        if (
            resp.status_code not in GEMINI_RETRYABLE_STATUS_CODES
            or attempt == GEMINI_MAX_ATTEMPTS - 1
        ):
            break
        try:
            retry_after = float(resp.headers.get("Retry-After", ""))
        except (TypeError, ValueError):
            retry_after = 0
        time.sleep(min(retry_after, 30) if retry_after > 0 else 2 ** (attempt + 1))
    return resp


def call_gemini(
    api_key, model, system, prompt, max_tokens=4000, temperature=None,
    response_mime_type=None, response_schema=None,
):
    base_url = "https://generativelanguage.googleapis.com/v1beta/models"
    payload = {
        "contents": [{"role": "user", "parts": [{"text": prompt}]}],
        "systemInstruction": {"parts": [{"text": system}]},
        "generationConfig": {
            "maxOutputTokens": max_tokens,
            **({"temperature": temperature} if temperature is not None else {}),
            **({"responseMimeType": response_mime_type} if response_mime_type else {}),
            **({"responseSchema": response_schema} if response_schema else {}),
        },
    }

    def payload_for_model(request_payload, request_model):
        if (
            response_mime_type == "application/json"
            and request_model.startswith("gemini-2.5")
        ):
            return {
                **request_payload,
                "generationConfig": {
                    **request_payload["generationConfig"],
                    "thinkingConfig": {"thinkingBudget": 1024},
                },
            }
        return request_payload

    for generation_attempt in range(2):
        request_payload = payload
        if generation_attempt:
            request_payload = {
                **payload,
                "contents": [{
                    "role": "user",
                    "parts": [{
                        "text": (
                            prompt
                            + "\n\nReturn one complete, syntactically valid JSON object. "
                            "Do not stop until all sections and closing brackets are included."
                        )
                    }],
                }],
                "generationConfig": {
                    **payload["generationConfig"],
                    "maxOutputTokens": min(max_tokens * 2, 8192),
                },
            }
        request_payload = payload_for_model(request_payload, model)

        url = f"{base_url}/{model}:generateContent?key={api_key}"
        resp = _post_gemini_with_retries(url, request_payload)
        if resp.status_code == 503 and model == DEFAULT_MODELS["gemini"]:
            fallback_url = f"{base_url}/{GEMINI_FALLBACK_MODEL}:generateContent?key={api_key}"
            fallback_payload = payload_for_model(request_payload, GEMINI_FALLBACK_MODEL)
            resp = _post_gemini_with_retries(fallback_url, fallback_payload)

        if resp.status_code != 200:
            raise RuntimeError(f"Gemini API error ({resp.status_code}): {resp.text[:300]}")
        data = resp.json()
        candidates = data.get("candidates") or []
        if not candidates:
            raise RuntimeError("Gemini API returned no candidates (the request may have been blocked by safety filters).")
        candidate = candidates[0]
        parts = candidate.get("content", {}).get("parts", [])
        text = "".join(p.get("text", "") for p in parts)
        finish_reason = candidate.get("finishReason", "unknown")
        if response_mime_type == "application/json":
            try:
                json.loads(text)
            except json.JSONDecodeError as exc:
                if generation_attempt == 0:
                    continue
                raise RuntimeError(
                    f"Gemini returned invalid JSON at line {exc.lineno}, column {exc.colno} "
                    f"(finish reason: {finish_reason})."
                ) from exc
            if finish_reason not in ("STOP", "unknown"):
                raise RuntimeError(
                    f"Gemini stopped before completing its JSON response ({finish_reason})."
                )
        return text


def call_ai(
    provider, key, model, system, prompt, max_tokens=4000, temperature=None,
    response_mime_type=None, response_schema=None,
):
    if provider == "claude":
        return call_claude(key, model, system, prompt, max_tokens, temperature)
    if provider == "gemini":
        return call_gemini(
            key, model, system, prompt, max_tokens, temperature,
            response_mime_type, response_schema,
        )
    raise ValueError("Unknown AI provider.")


def truncate_text(s, n):
    if len(s) <= n:
        return s, False
    return s[:n] + "\n...[truncated for length]", True


def truncate_outline_lines(lines, max_chars):
    """Keep the beginning and end, sampling the middle across the document."""
    text = "\n".join(lines)
    if len(text) <= max_chars:
        return text, False

    marker = "[Outline sampled evenly across the document due to length.]"
    budget = max_chars - len(marker) - 1
    if budget <= 0 or len(lines) < 2:
        return truncate_text(text, max_chars)

    count = min(len(lines), max(2, int(len(lines) * budget / max(1, len(text)))))
    while count >= 2:
        edge_count = min(max(1, count // 10), len(lines) // 3)
        middle_start = edge_count
        middle_end = len(lines) - edge_count
        middle_count = count - edge_count * 2
        if middle_count <= 0:
            middle_indexes = []
        elif middle_count == 1:
            middle_indexes = [(middle_start + middle_end - 1) // 2]
        else:
            middle_indexes = [
                middle_start + round(i * (middle_end - middle_start - 1) / (middle_count - 1))
                for i in range(middle_count)
            ]
        indexes = (
            list(range(edge_count))
            + middle_indexes
            + list(range(len(lines) - edge_count, len(lines)))
        )
        sampled = "\n".join(lines[i] for i in indexes)
        if len(sampled) <= budget:
            return marker + "\n" + sampled, True
        if count == 2:
            break
        count = max(2, min(count - 1, int(count * budget / len(sampled))))

    return truncate_text(text, max_chars)


def build_outline_units(blocks, ext, total_units=None):
    """Returns (outline_lines, total_units, unit_kind) where unit_kind is
    'page' (pdf), 'chapter' (epub), or 'block' (everything else)."""
    if ext == "pdf":
        pages = {}
        for b in blocks:
            pages.setdefault(b["page"], []).append(b)
        total = max((max(pages.keys()) + 1) if pages else 0, int(total_units or 0))
        lines = []
        for i in range(total):
            pblocks = pages.get(i, [])
            heads = [x["text"] for x in pblocks if x["type"] == "heading"]
            page_text = " ".join(block["text"] for block in pblocks)
            section_heads = [
                text for text in heads
                if re.match(r"^\s*\d{1,2}(?=[A-Z“])", text)
                or re.match(r"^\s*Appendix\s+\d+(?:\b|(?=[A-Z]))", text, re.I)
            ]
            heads = list(dict.fromkeys(heads[:2] + section_heads))
            first_block = next(
                (block for block in pblocks if block["text"].strip()), None
            )
            first_text = first_block["text"] if first_block else ""
            compact_first = re.sub(r"\s+", "", first_text).lower()
            is_contents_page = (
                len(compact_first) <= 20
                and re.search(r"(?:contents|cuprins)", compact_first)
            )
            if is_contents_page:
                contents_blocks = [
                    block["text"].strip() for block in pblocks if block["text"].strip()
                ]
                desc = "; ".join(contents_blocks)
            elif any(block.get("ocr") for block in pblocks):
                ocr_heads = [
                    block["text"] for block in pblocks
                    if _is_ocr_heading(block["text"])
                ]
                desc = "; ".join(dict.fromkeys(ocr_heads[:4]))
                if not desc:
                    desc = page_text[:180]
            else:
                desc = "; ".join(heads)[:140]
            lines.append(f"[{i}] {desc}")
        return lines, total, "page"
    if ext == "epub":
        chapters = {}
        for b in blocks:
            chapters.setdefault(b.get("chapter", 0), []).append(b)
        total = (max(chapters.keys()) + 1) if chapters else 0
        lines = []
        for i in range(total):
            cb = chapters.get(i, [])
            heads = [x["text"] for x in cb if x["type"] == "heading"]
            snippet = next((x["text"] for x in cb if x["type"] == "para"), "")
            desc = "; ".join(heads[:2]) if heads else snippet[:100]
            lines.append(f"[{i}] {desc}")
        return lines, total, "chapter"
    lines = []
    for i, b in enumerate(blocks):
        tag = f"H{b['level']}" if b["type"] == "heading" else "P"
        lines.append(f"[{i}] ({tag}) {b['text'][:100]}")
    return lines, len(blocks), "block"


def _is_ocr_heading(text):
    """Keep short all-caps OCR blocks visible in scanned-PDF outlines."""
    letters = [char for char in text if char.isalpha()]
    return (
        4 <= len(text.strip()) <= 100
        and len(letters) >= 4
        and sum(char.isupper() for char in letters) / len(letters) >= 0.65
    )


def _build_ocr_heading_outline(blocks):
    headings_by_page = {}
    for block in blocks:
        page = block.get("page")
        if not block.get("ocr") and page != 0:
            continue
        if _is_ocr_heading(block["text"]):
            headings_by_page.setdefault(page, []).append(block["text"].strip())
    return "\n".join(
        f"[{page}] {'; '.join(dict.fromkeys(headings))}"
        for page, headings in sorted(headings_by_page.items())
    )


def build_split_prompt(outline_text, unit_kind, total_units, ext=None):
    if ext == "pdf":
        return (
            f"The PDF has {total_units} physical pages indexed from 0. "
            "Split the book at chapter level so each chapter becomes its own standalone PDF.\n\n"
            "CRITICAL: Do NOT group all front matter into one section, and do NOT group all back matter into one. Each distinct front-matter or back-matter item must be its OWN section with its OWN filename. Examples of separate front-matter sections: cover, copyright page, dedication, table of contents, foreword, preface, acknowledgements. Examples of separate back-matter sections: appendix A, appendix B, glossary, bibliography, index, colophon, about the author.\n\n"
            "CHAPTER-LEVEL SPLITTING: Each numbered chapter must be its own section, even when "
            "several chapters are grouped under a Part heading. Do NOT group all chapters in a "
            "Part into one section. If a Part heading immediately precedes its first chapter, "
            "include that Part page with that chapter rather than creating a separate Part file. "
            "Do not split on subheadings, running headers, or entries that appear only in the "
            "table of contents. For proper chapters, use the chapter NUMBER shown in the document "
            "(not a running index).\n\n"
            "Use headings in the page outline and chapter titles from the contents; do not infer "
            "section boundaries from ordinary body paragraphs.\n\n"
            "Group continuation pages of the same front/back-matter item together (for example, "
            "Foreword Page 2 is still part of the Foreword). A blank page is never its own section; "
            "keep it with an adjacent item. Use chapter titles and numbers from the table of contents "
            "to identify chapters, but use the physical page where each chapter actually begins.\n\n"
            "BOUNDARY COORDINATES ARE ZERO-BASED PHYSICAL PDF PAGE INDICES, NOT PRINTED PAGE NUMBERS. "
            "Use the bracketed index in the outline; [0] means the first PDF page. Ignore Roman-numeral "
            "folios, printed page numbers, and page references in the contents. Copy the physical index "
            "of each section's first page into start_page_index.\n\n"
            "Return STRICT JSON, no prose, matching this schema:\n"
            '{\n  "sections": [\n    {\n      "title": "Human readable title as it appears in the document",\n      "number": 7,\n      "kind": "frontmatter" | "chapter" | "backmatter",\n      "start_page_index": 11,\n      "filename": "07_The_Chapter_Title"\n    }\n  ]\n}\n\n'
            "Rules:\n"
            "- start_page_index must be an integer from 0 to "
            f"{total_units - 1} copied from the bracketed physical PDF page index.\n"
            "- Starts must be strictly increasing and the first section must start at index 0. "
            "Each section ends immediately before the next starts; the last ends on the final PDF page.\n"
            "- Every distinct front/back-matter item is its own section.\n"
            "- Front/back matter use number=null and filename prefixed with 00_ or 99_.\n"
            "- Filenames: ASCII letters/digits/underscore only, <=80 chars, no extension.\n"
            "- Do not invent content not present in the PDF.\n\n"
            "Use this page-indexed outline. The physical PDF page indices are authoritative "
            "even when printed page numbers differ.\n"
            f"OUTLINE:\n{outline_text}"
        )

    return (
        f"Below is an outline of a document broken into {total_units} {unit_kind}s, numbered from 0.\n"
        "Identify natural section boundaries and return the start location of each section.\n"
        "Return ONLY valid JSON of this exact form: "
        '{"sections": [{"title": "string", "start_unit": integer}, ...]}\n'
        f"Rules: start_unit values must be strictly increasing integers between 0 and {total_units - 1}. "
        "The first section must have start_unit = 0. Do not include any text outside the JSON.\n\n"
        f"OUTLINE:\n{outline_text}"
    )


def _coerce_start_unit(item, total_units):
    for key in ("start_page_index", "start_unit", "start", "start_index", "index"):
        if key not in item:
            continue
        try:
            value = int(item[key])
        except (TypeError, ValueError):
            continue
        return max(0, min(value, total_units - 1))
    return None


def _coerce_start_page(item, total_units):
    for key in ("start_page", "page_start", "start"):
        if key not in item:
            continue
        try:
            value = int(item[key])
        except (TypeError, ValueError):
            continue
        if value <= 0:
            return 0
        return max(0, min(value - 1, total_units - 1))
    return None


def parse_split_response(raw, total_units, require_pdf_page_indexes=False):
    text = raw.strip()
    text = re.sub(r"^```(?:json)?\s*|\s*```$", "", text, flags=re.S).strip()
    try:
        data = json.loads(text)
    except json.JSONDecodeError as exc:
        m = re.search(r"\{.*\}", text, re.S)
        if not m:
            raise RuntimeError(
                f"The AI response was not valid JSON at line {exc.lineno}, column {exc.colno}."
            ) from exc
        try:
            data = json.loads(m.group(0))
        except json.JSONDecodeError as nested:
            fragment = m.group(0)
            start = max(0, nested.pos - 40)
            end = min(len(fragment), nested.pos + 40)
            raise RuntimeError(
                f"The AI response was malformed near {fragment[start:end]!r}."
            ) from nested
    if not isinstance(data, dict):
        raise RuntimeError("The AI response did not contain a usable section list.")

    items = data.get("sections")
    if items is None:
        items = data.get("chapters")
    if not isinstance(items, list) or not items:
        raise RuntimeError("The AI response did not contain a usable section list.")

    cleaned = []
    seen = set()
    for item in items:
        if not isinstance(item, dict):
            continue

        has_page_index = False
        page_index = None
        if "start_page_index" in item:
            try:
                page_index = int(item["start_page_index"])
                has_page_index = True
            except (TypeError, ValueError):
                if require_pdf_page_indexes:
                    raise RuntimeError("The AI response did not contain a valid physical PDF page index.")
        if require_pdf_page_indexes and not has_page_index:
            raise RuntimeError("The AI response omitted a physical PDF page index.")
        if require_pdf_page_indexes and not 0 <= page_index < total_units:
            raise RuntimeError("The AI response contained a physical PDF page index outside the document.")

        start_page = None if has_page_index else _coerce_start_page(item, total_units)
        start_unit = _coerce_start_unit(item, total_units)
        start_value = start_page if start_page is not None else start_unit
        if start_value is None:
            continue
        if start_value in seen:
            if require_pdf_page_indexes:
                raise RuntimeError("The AI response assigned multiple sections to the same PDF page.")
            continue
        seen.add(start_value)
        title = str(item.get("title") or item.get("name") or item.get("filename") or "").strip()[:120]
        filename = item.get("filename")
        entry = {"title": title or f"Part {len(cleaned) + 1}", "start_unit": start_value}
        kind = str(item.get("kind") or "").strip().lower()
        if kind in {"frontmatter", "chapter", "backmatter"}:
            entry["kind"] = kind
        if filename is not None and str(filename).strip():
            entry["filename"] = sanitize_pdf_split_filename(str(filename), title or f"Part {len(cleaned) + 1}")
        if not has_page_index and "start_page" in item:
            start_page = max(1, int(item.get("start_page", 1)))
            end_page = max(start_page, int(item.get("end_page", start_page)))
            entry["start_page"] = min(start_page, total_units)
            entry["end_page"] = min(end_page, total_units)
        cleaned.append(entry)
    cleaned.sort(key=lambda x: x["start_unit"])
    if not cleaned:
        raise RuntimeError("The AI response did not contain any valid section boundaries.")
    if cleaned[0]["start_unit"] != 0:
        if require_pdf_page_indexes:
            raise RuntimeError("The AI response did not start the first section on the first PDF page.")
        cleaned.insert(0, {"title": "Introduction", "start_unit": 0})
    return cleaned


def _normalized_boundary_text(text):
    return "".join(char.casefold() for char in text if char.isalnum())


def align_pdf_section_starts(chapters, prominence):
    """Move a split back when its title heading is on the prior physical page.

    ``prominence`` is the cached mapping produced by the block extractor:
    { "page_index": [normalized prominent text, ...] }. This avoids reopening
    the PDF just to nudge boundaries.
    """
    if not prominence:
        return chapters

    aligned = [dict(chapter) for chapter in chapters]
    for index in range(1, len(aligned)):
        chapter = aligned[index]
        start = int(chapter["start_unit"])
        title = _normalized_boundary_text(chapter.get("title", ""))
        if start <= int(aligned[index - 1]["start_unit"]) + 1 or len(title) < 12:
            continue

        prev_texts = prominence.get(str(start - 1), [])
        if not prev_texts:
            continue
        for text in prev_texts:
            if title in text:
                chapter["start_unit"] = start - 1
                break
    return aligned


def normalize_pdf_split_sections(chapters):
    normalized = []
    for chapter in chapters:
        title = str(chapter.get("title", "")).strip()
        if _normalized_boundary_text(title) in {
            "blankpage",
            "thispageintentionallyleftblank",
        }:
            continue

        continuation = re.match(
            r"^(.*?)\s+(?:page\s+\d+|continued(?:\s+\d+)?)$", title, re.I
        )
        if (
            continuation
            and normalized
            and _normalized_boundary_text(continuation.group(1))
            == _normalized_boundary_text(normalized[-1].get("title", ""))
        ):
            continue
        normalized.append(dict(chapter))

    if not normalized:
        return []
    normalized[0]["start_unit"] = 0

    index = 0
    while index < len(normalized) - 1:
        section = normalized[index]
        following = normalized[index + 1]
        current_start = int(section["start_unit"])
        following_start = int(following["start_unit"])
        next_is_numbered_chapter = bool(
            re.match(
                r"^\s*(?:(?:chapter)\s+)?\d{1,2}[.:)]?\s+",
                following.get("title", ""),
                re.I,
            )
        )
        is_part_heading = bool(
            re.match(r"^\s*(?:part|section)\s+", section.get("title", ""), re.I)
        )
        is_nearby_part_title = (
            section.get("kind") == "chapter"
            and following.get("kind") == "chapter"
            and next_is_numbered_chapter
            and 0 < following_start - current_start <= 2
        )
        if is_part_heading or is_nearby_part_title:
            following["start_unit"] = current_start
            normalized.pop(index)
            continue
        index += 1
    return normalized


def chapters_to_ranges(chapters, total_units):
    total_units = max(0, int(total_units or 0))
    if total_units <= 0:
        return []

    ranges = []
    for i, c in enumerate(chapters):
        if "start_page" in c and "end_page" in c:
            start = max(0, min(int(c["start_page"]) - 1, total_units - 1))
            end = max(start, min(int(c["end_page"]) - 1, total_units - 1))
            ranges.append((start, end))
            continue

        start = max(0, min(int(c["start_unit"]), total_units - 1))
        end = (chapters[i + 1]["start_unit"] - 1) if i + 1 < len(chapters) else total_units - 1
        end = max(start, min(end, total_units - 1))
        ranges.append((start, end))
    return ranges


def build_full_text(blocks, max_chars):
    parts = []
    for b in blocks:
        if b["type"] == "heading":
            parts.append(("#" * min(b["level"], 6)) + " " + b["text"])
        else:
            parts.append(b["text"])
    return truncate_text("\n".join(parts), max_chars)


# ---- File analysis ----------------------------------------------------------

def analyze_file(path, ext):
    meta = {}
    try:
        if ext == "pdf":
            if fitz is not None:
                d = fitz.open(path)
                n = len(d)
                d.close()
            elif PdfReader is not None:
                n = len(PdfReader(path).pages)
            else:
                n = None
            meta["unit_kind"] = "page"
            meta["units"] = n
        elif ext == "epub":
            if epub is not None:
                book = epub.read_epub(path)
                n = len([i for i in book.spine if i[0] != "nav"])
            else:
                n = None
            meta["unit_kind"] = "chapter"
            meta["units"] = n
        else:
            blocks = extract_blocks(path, ext)
            sections = sum(1 for b in blocks if b["type"] == "heading" and b["level"] == 1)
            meta["unit_kind"] = "section"
            meta["units"] = sections
            meta["blocks"] = len(blocks)
    except Exception as e:
        meta["analyze_error"] = str(e)
    return meta


# ---------------------------------------------------------------------------
# AI smart-split worker
#
# Extracted from api_ai_split so it can run in a background thread. It reports
# progress via the job dict at each stage. It returns the list of finished
# chapter dicts ({output_id, filename, title}) or raises.
#
# NOTE: the caller must have bound _ctx.sid on the current thread; the worker
# relies on session_dir() working via that override.
# ---------------------------------------------------------------------------
def pdf_split_filename(chapter, first_page, last_page, total_pages, chapter_number, target):
    kind = chapter.get("kind")
    if kind == "frontmatter":
        chapter_no = 0
    elif kind == "backmatter":
        chapter_no = 99
    else:
        chapter_number += 1
        chapter_no = chapter_number

    page_width = 4 if total_pages >= 1000 else 3
    title = sanitize_title(chapter["title"])
    filename = (
        f"pages_{first_page + 1:0{page_width}d}_"
        f"{last_page + 1:0{page_width}d}_{chapter_no:02d}_{title}.{target}"
    )
    return filename, chapter_number


def run_ai_split_job(job_id, rec, provider, key, model, target):
    """Worker for /api/ai/split/start. Rec and key are already resolved."""
    _set_job(job_id, status="running", phase="reading document", pct=5)

    blocks, prominence = get_blocks(rec)
    _set_job(job_id, phase="building outline", pct=15)

    lines, total_units, unit_kind = build_outline_units(
        blocks, rec["ext"], rec["meta"].get("units")
    )
    if total_units < 2:
        raise RuntimeError("Document is too short to split into chapters.")

    ocr_headings = (
        _build_ocr_heading_outline(blocks)
        if rec["ext"] == "pdf" and any(block.get("ocr") for block in blocks)
        else ""
    )
    outline_budget = max(1000, OUTLINE_MAX_CHARS - len(ocr_headings) - 64)
    outline_text, truncated = truncate_outline_lines(lines, outline_budget)
    if ocr_headings:
        outline_text = (
            "OCR-RECOGNIZED UPPERCASE HEADING CANDIDATES:\n"
            f"{ocr_headings}\n\nPAGE OUTLINE:\n{outline_text}"
        )

    prompt = build_split_prompt(outline_text, unit_kind, total_units, rec["ext"])
    _set_job(job_id, phase=f"asking {provider}", pct=30)

    # Both providers now get the text outline. This removes the multi-second
    # (sometimes minute-long) Gemini file-upload + ingest round-trip and makes
    # the two providers behave identically.
    raw = call_ai(
        provider, key, model or DEFAULT_MODELS[provider],
        SPLIT_SYSTEM_PROMPT, prompt, temperature=0.1,
        response_mime_type="application/json" if provider == "gemini" else None,
        response_schema=(
            PDF_SPLIT_RESPONSE_SCHEMA
            if provider == "gemini" and rec["ext"] == "pdf"
            else None
        ),
    )

    _set_job(job_id, phase="parsing boundaries", pct=65)
    chapters = parse_split_response(
        raw, total_units, require_pdf_page_indexes=(rec["ext"] == "pdf")
    )
    if rec["ext"] == "pdf":
        chapters = align_pdf_section_starts(chapters, prominence)
        chapters = normalize_pdf_split_sections(chapters)

    ranges = chapters_to_ranges(chapters, total_units)
    _set_job(job_id, phase="writing files", pct=80)

    if rec["ext"] == "pdf":
        if target == "pdf":
            tmp_paths = _split_pdf(rec["abs_path"], ranges, session_dir())
        else:
            tmp_paths = []
            for a, b in ranges:
                sub = [blk for blk in blocks if a <= blk.get("page", -1) <= b]
                p = os.path.join(session_dir(), f"tmp_{uuid.uuid4().hex}.{target}")
                render_blocks(sub, target, p)
                tmp_paths.append(p)
    elif rec["ext"] == "epub":
        tmp_paths = split_document(rec["abs_path"], rec["ext"], ranges, target_ext=target, out_dir=session_dir())
    else:
        tmp_paths = []
        for a, b in ranges:
            sub = blocks[a:b + 1]
            p = os.path.join(session_dir(), f"tmp_{uuid.uuid4().hex}.{target}")
            render_blocks(sub, target, p)
            tmp_paths.append(p)

    _set_job(job_id, phase="finalizing", pct=95)
    results = []
    chapter_number = 0
    for i, p in enumerate(tmp_paths):
        oid = uuid.uuid4().hex
        stored_name = f"{oid}.{target}"
        final_path = os.path.join(session_dir(), stored_name)
        shutil.move(p, final_path)
        title = chapters[i]["title"] if i < len(chapters) else f"Part {i + 1}"
        chapter_name = chapters[i].get("filename") if i < len(chapters) else None
        if rec["ext"] == "pdf":
            chapter = chapters[i] if i < len(chapters) else {}
            first_page, last_page = ranges[i]
            fname, chapter_number = pdf_split_filename(
                {**chapter, "title": title}, first_page, last_page, total_units,
                chapter_number, target,
            )
        elif chapter_name:
            fname = f"{chapter_name}.{target}"
        else:
            fname = f"{sanitize_title(title)}.{target}"
        register_output(oid, fname, target, stored_name)
        results.append({"output_id": oid, "filename": fname, "title": title})

    _set_job(job_id, status="done", phase="complete", pct=100,
             chapters=results, truncated_outline=truncated)


# ---------------------------------------------------------------------------
# Routes
# ---------------------------------------------------------------------------

@app.route("/")
def index():
    return Response(PAGE_HTML, mimetype="text/html")


@app.route("/api/upload-batch", methods=["POST"])
def api_upload_batch():
    files = request.files.getlist("files")
    if not files:
        return jsonify(error="No files in the request."), 400

    results = []
    errors = []
    for f in files:
        if not f or f.filename == "":
            continue
        filename = secure_filename(f.filename)
        if not filename or "." not in filename:
            errors.append({"filename": f.filename, "error": "Invalid filename."})
            continue
        ext = filename.rsplit(".", 1)[-1].lower()
        if ext not in ALLOWED_EXTENSIONS:
            errors.append({"filename": filename, "error": f"Unsupported type '.{ext}'."})
            continue

        file_id = uuid.uuid4().hex
        stored_name = f"{file_id}.{ext}"
        dest = os.path.join(session_dir(), stored_name)
        try:
            f.save(dest)
        except Exception as e:
            errors.append({"filename": filename, "error": f"Save failed: {e}"})
            continue

        meta = analyze_file(dest, ext)
        register_file(file_id, filename, ext, stored_name, meta)
        results.append({
            "file_id": file_id,
            "filename": filename,
            "ext": ext,
            "meta": meta,
        })

    return jsonify({"files": results, "errors": errors})


@app.route("/api/convert-batch", methods=["POST"])
def api_convert_batch():
    data = request.get_json(force=True, silent=True) or {}
    file_ids = data.get("file_ids") or []
    target = (data.get("target_format") or "").lower()

    if target not in TARGET_FORMATS:
        return jsonify(error="Unsupported target format."), 400
    if not file_ids:
        return jsonify(error="No files provided."), 400

    outputs = []
    errors = []
    for file_id in file_ids:
        if not valid_id(file_id):
            errors.append({"file_id": file_id, "error": "Invalid file reference."})
            continue
        rec = get_file_record(file_id)
        if not rec:
            errors.append({"file_id": file_id, "error": "File not found or expired."})
            continue
        try:
            out_id = uuid.uuid4().hex
            stored_name = f"{out_id}.{target}"
            out_path = os.path.join(session_dir(), stored_name)
            if rec["ext"] == "azw3":
                if target != "epub":
                    raise ValueError("AZW3 files can only be converted to EPUB.")
                convert_azw3_to_epub(rec["abs_path"], rec["filename"], out_path)
            else:
                if rec["ext"] == "pdf" and target == "pdf":
                    add_hidden_ocr_text_layer(rec["abs_path"], out_path)
                else:
                    blocks, _ = get_blocks(rec)
                    render_blocks(blocks, target, out_path)
            fname = f"{safe_stem(rec['filename'])}.{target}"
            register_output(out_id, fname, target, stored_name)
            outputs.append({"output_id": out_id, "filename": fname})
        except Exception as e:
            errors.append({"file_id": file_id, "filename": rec["filename"], "error": str(e)})

    return jsonify({"outputs": outputs, "errors": errors})


@app.route("/api/upload", methods=["POST"])
def api_upload():
    if "file" not in request.files:
        return jsonify(error="No file part in the request."), 400
    f = request.files["file"]
    if not f or f.filename == "":
        return jsonify(error="No file selected."), 400
    filename = secure_filename(f.filename)
    if not filename or "." not in filename:
        return jsonify(error="File must have a valid extension."), 400
    ext = filename.rsplit(".", 1)[-1].lower()
    if ext not in ALLOWED_EXTENSIONS:
        return jsonify(error=f"Unsupported file type '.{ext}'. Allowed: {', '.join(sorted(ALLOWED_EXTENSIONS))}"), 400
    file_id = uuid.uuid4().hex
    stored_name = f"{file_id}.{ext}"
    dest = os.path.join(session_dir(), stored_name)
    try:
        f.save(dest)
    except Exception as e:
        return jsonify(error=f"Could not save upload: {e}"), 500
    meta = analyze_file(dest, ext)
    register_file(file_id, filename, ext, stored_name, meta)
    return jsonify({"file_id": file_id, "filename": filename, "ext": ext, "meta": meta})


@app.route("/api/convert", methods=["POST"])
def api_convert():
    data = request.get_json(force=True, silent=True) or {}
    file_id = data.get("file_id", "")
    target = (data.get("target_format") or "").lower()
    if not valid_id(file_id):
        return jsonify(error="Invalid file reference."), 400
    if target not in TARGET_FORMATS:
        return jsonify(error="Unsupported target format."), 400
    rec = get_file_record(file_id)
    if not rec:
        return jsonify(error="File not found or session expired. Please re-upload."), 404
    out_id = uuid.uuid4().hex
    stored_name = f"{out_id}.{target}"
    out_path = os.path.join(session_dir(), stored_name)
    try:
        if rec["ext"] == "azw3":
            if target != "epub":
                return jsonify(error="AZW3 files can only be converted to EPUB."), 400
            convert_azw3_to_epub(rec["abs_path"], rec["filename"], out_path)
        else:
            if rec["ext"] == "pdf" and target == "pdf":
                add_hidden_ocr_text_layer(rec["abs_path"], out_path)
            else:
                blocks, _ = get_blocks(rec)
                render_blocks(blocks, target, out_path)
    except ValueError as e:
        return jsonify(error=str(e)), 400
    except Exception as e:
        return jsonify(error=f"Conversion failed: {e}"), 500
    fname = f"{safe_stem(rec['filename'])}.{target}"
    register_output(out_id, fname, target, stored_name)
    return jsonify({"output_id": out_id, "filename": fname})


@app.route("/api/split", methods=["POST"])
def api_split():
    data = request.get_json(force=True, silent=True) or {}
    file_id = data.get("file_id", "")
    spec = data.get("spec", "")
    target = (data.get("target_format") or "").lower()
    if not valid_id(file_id):
        return jsonify(error="Invalid file reference."), 400
    rec = get_file_record(file_id)
    if not rec:
        return jsonify(error="File not found or session expired. Please re-upload."), 404
    if rec["ext"] == "azw3":
        return jsonify(error="AZW3 files can only be converted to EPUB before splitting."), 400
    if target and target not in TARGET_FORMATS:
        return jsonify(error="Unsupported target format."), 400
    target = target or rec["ext"]

    try:
        if rec["ext"] in ("pdf", "epub"):
            total = rec["meta"].get("units")
            if not total:
                return jsonify(error="Could not determine page/chapter count for this document."), 400
            ranges = parse_ranges(spec, total)
            tmp_paths = split_document(rec["abs_path"], rec["ext"], ranges, target_ext=target, out_dir=session_dir())
        else:
            blocks, _ = get_blocks(rec)
            units = group_blocks_into_sections(blocks)
            if len(units) < 2:
                return jsonify(error="No top-level headings found to split by. Try 'Split smart by chapters (AI)' instead."), 400
            ranges = parse_ranges(spec, len(units))
            tmp_paths = []
            for a, b in ranges:
                sub = []
                for u in units[a:b + 1]:
                    sub.extend(u)
                p = os.path.join(session_dir(), f"tmp_{uuid.uuid4().hex}.{target}")
                render_blocks(sub, target, p)
                tmp_paths.append(p)
    except ValueError as e:
        return jsonify(error=str(e)), 400
    except Exception as e:
        return jsonify(error=f"Split failed: {e}"), 500

    results = []
    for i, p in enumerate(tmp_paths):
        oid = uuid.uuid4().hex
        stored_name = f"{oid}.{target}"
        final_path = os.path.join(session_dir(), stored_name)
        shutil.move(p, final_path)
        fname = f"{safe_stem(rec['filename'])}_part{i + 1}.{target}"
        register_output(oid, fname, target, stored_name)
        results.append({"output_id": oid, "filename": fname})
    return jsonify({"parts": results})


@app.route("/api/ai/split/start", methods=["POST"])
def api_ai_split_start():
    """Kick off an async AI split. Returns {job_id} immediately."""
    data = request.get_json(force=True, silent=True) or {}
    file_id = data.get("file_id", "")
    provider = data.get("provider", "")
    api_key = data.get("api_key") or None
    model = (data.get("model") or "").strip() or None
    target = (data.get("target_format") or "").lower()

    if not valid_id(file_id):
        return jsonify(error="Invalid file reference."), 400
    if provider not in ("claude", "gemini"):
        return jsonify(error="Unknown AI provider."), 400
    rec = get_file_record(file_id)
    if not rec:
        return jsonify(error="File not found or session expired. Please re-upload."), 404
    if rec["ext"] == "azw3":
        return jsonify(error="AZW3 files must be converted to EPUB before AI operations."), 400
    if target and target not in TARGET_FORMATS:
        return jsonify(error="Unsupported target format."), 400
    target = target or rec["ext"]

    key = resolve_api_key(provider, api_key)
    if not key:
        return jsonify(error=(
            f"No API key available for {provider}. Enter your own key, or set the "
            f"{ENV_KEYS[provider]} environment variable on the server."
        )), 400

    job_id = _spawn_job(run_ai_split_job, rec, provider, key, model, target)
    return jsonify({"job_id": job_id})


@app.route("/api/jobs/<job_id>", methods=["GET"])
def api_job_status(job_id):
    if not valid_id(job_id):
        return jsonify(error="Invalid job id."), 400
    job = _get_job(job_id)
    if job is None:
        return jsonify(error="Job not found or expired."), 404
    return jsonify(job)


# Backwards-compatible synchronous endpoint. Internally it does the same work
# as the async path but blocks. Prefer /api/ai/split/start from the UI.
@app.route("/api/ai/split", methods=["POST"])
def api_ai_split():
    data = request.get_json(force=True, silent=True) or {}
    file_id = data.get("file_id", "")
    provider = data.get("provider", "")
    api_key = data.get("api_key") or None
    model = (data.get("model") or "").strip() or None
    target = (data.get("target_format") or "").lower()

    if not valid_id(file_id):
        return jsonify(error="Invalid file reference."), 400
    if provider not in ("claude", "gemini"):
        return jsonify(error="Unknown AI provider."), 400
    rec = get_file_record(file_id)
    if not rec:
        return jsonify(error="File not found or session expired. Please re-upload."), 404
    if rec["ext"] == "azw3":
        return jsonify(error="AZW3 files must be converted to EPUB before AI operations."), 400
    if target and target not in TARGET_FORMATS:
        return jsonify(error="Unsupported target format."), 400
    target = target or rec["ext"]

    key = resolve_api_key(provider, api_key)
    if not key:
        return jsonify(error=(
            f"No API key available for {provider}. Enter your own key, or set the "
            f"{ENV_KEYS[provider]} environment variable on the server."
        )), 400

    # Run synchronously using a temp job so we reuse one code path.
    job_id = uuid.uuid4().hex
    sid = get_sid()
    with _jobs_guard:
        _jobs[job_id] = {
            "status": "running", "phase": "starting", "pct": 0,
            "created": time.time(), "updated": time.time(), "sid": sid,
        }
    _ctx.sid = sid
    try:
        run_ai_split_job(job_id, rec, provider, key, model, target)
    except RuntimeError as e:
        with _jobs_guard:
            _jobs.pop(job_id, None)
        return jsonify(error=str(e)), 502
    except ValueError as e:
        with _jobs_guard:
            _jobs.pop(job_id, None)
        return jsonify(error=str(e)), 400
    except Exception as e:
        traceback.print_exc()
        with _jobs_guard:
            _jobs.pop(job_id, None)
        return jsonify(error=f"Smart split failed: {e}"), 500
    finally:
        _ctx.sid = None

    with _jobs_guard:
        job = _jobs.pop(job_id, {})
    return jsonify({
        "chapters": job.get("chapters", []),
        "truncated_outline": job.get("truncated_outline", False),
    })


@app.route("/api/ai/toc", methods=["POST"])
def api_ai_toc():
    data = request.get_json(force=True, silent=True) or {}
    file_id = data.get("file_id", "")
    provider = data.get("provider", "")
    api_key = data.get("api_key") or None
    model = (data.get("model") or "").strip() or None
    depth = data.get("depth") or "detailed, with subsections and key topics"

    if not valid_id(file_id):
        return jsonify(error="Invalid file reference."), 400
    if provider not in ("claude", "gemini"):
        return jsonify(error="Unknown AI provider."), 400
    rec = get_file_record(file_id)
    if not rec:
        return jsonify(error="File not found or session expired. Please re-upload."), 404
    if rec["ext"] == "azw3":
        return jsonify(error="AZW3 files must be converted to EPUB before AI operations."), 400

    key = resolve_api_key(provider, api_key)
    if not key:
        return jsonify(error=(
            f"No API key available for {provider}. Enter your own key, or set the "
            f"{ENV_KEYS[provider]} environment variable on the server."
        )), 400

    try:
        blocks, _ = get_blocks(rec)
        content_text, truncated = build_full_text(blocks, 100000)
        prompt = TOC_PROMPT_TEMPLATE.format(depth=depth, content=content_text)
        raw = call_ai(provider, key, model or DEFAULT_MODELS[provider], TOC_SYSTEM_PROMPT, prompt, max_tokens=4000)
    except RuntimeError as e:
        return jsonify(error=str(e)), 502
    except Exception as e:
        traceback.print_exc()
        return jsonify(error=f"TOC generation failed: {e}"), 500

    out_id = uuid.uuid4().hex
    stored_name = f"{out_id}.md"
    out_path = os.path.join(session_dir(), stored_name)
    with open(out_path, "w", encoding="utf-8") as f:
        f.write(raw)
    fname = f"{safe_stem(rec['filename'])}_TOC.md"
    register_output(out_id, fname, "md", stored_name)
    return jsonify({"toc_text": raw, "output_id": out_id, "filename": fname, "truncated": truncated})


@app.route("/api/download/<kind>/<fid>")
def api_download(kind, fid):
    if not valid_id(fid):
        abort(404)
    if kind == "output":
        rec = get_output_record(fid)
    elif kind == "source":
        rec = get_file_record(fid)
    else:
        abort(404)
    if not rec:
        abort(404)
    return send_file(rec["abs_path"], as_attachment=True, download_name=rec["filename"])


@app.route("/api/download-all", methods=["POST"])
def api_download_all():
    data = request.get_json(force=True, silent=True) or {}
    ids = data.get("output_ids") or []
    buf = io.BytesIO()
    added = 0
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as zf:
        used_names = set()
        for oid in ids:
            if not valid_id(oid):
                continue
            rec = get_output_record(oid)
            if not rec:
                continue
            name = rec["filename"]
            n = name
            i = 2
            while n in used_names:
                stem, dot, extn = name.rpartition(".")
                n = f"{stem}_{i}.{extn}" if dot else f"{name}_{i}"
                i += 1
            used_names.add(n)
            zf.write(rec["abs_path"], arcname=n)
            added += 1
    if added == 0:
        return jsonify(error="No valid files to package."), 400
    buf.seek(0)
    return send_file(buf, as_attachment=True, download_name="documents.zip", mimetype="application/zip")


@app.errorhandler(413)
def too_large(e):
    return jsonify(error="File is too large (150 MB limit)."), 413


@app.errorhandler(500)
def server_error(e):
    return jsonify(error="Internal server error."), 500


# ---------------------------------------------------------------------------
# Frontend (single embedded HTML page: CSS + JS inline, no external assets)
# ---------------------------------------------------------------------------
PAGE_HTML = r"""<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Document Utilities</title>
<style>
  :root{
    --bg:#E7EAEE; --bg-panel:#F4F5F3; --ink:#1B2430; --ink-soft:#4B5563;
    --line:#C7CDD6; --accent:#8A6A2F; --accent-ink:#5C4720; --accent-soft:#EFE6D2;
    --danger:#9A3B2E; --danger-bg:#F6E4E0; --radius:10px;
    --serif:'Iowan Old Style','Palatino Linotype',Palatino,Georgia,serif;
    --sans:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,Helvetica,Arial,sans-serif;
    --mono:ui-monospace,SFMono-Regular,Consolas,Menlo,monospace;
  }
  *{box-sizing:border-box}
  body{margin:0;background:var(--bg);color:var(--ink);font-family:var(--sans);
       -webkit-font-smoothing:antialiased;}
  .shell{max-width:880px;margin:0 auto;padding:28px 20px 60px}
  header.site{display:flex;align-items:baseline;justify-content:space-between;
       border-bottom:2px solid var(--ink);padding-bottom:14px;margin-bottom:22px}
  header.site h2{font-family:var(--serif);font-weight:600;font-size:1.7rem;margin:0;
       letter-spacing:.2px}
  header.site .kicker{font-family:var(--mono);font-size:.72rem;letter-spacing:.08em;
       text-transform:uppercase;color:var(--ink-soft)}
  .tab-bar{display:flex;gap:2px;margin-bottom:0;flex-wrap:wrap}
  .tab-btn{font-family:var(--mono);font-size:.78rem;letter-spacing:.03em;
       background:var(--bg);border:1px solid var(--line);border-bottom:none;
       color:var(--ink-soft);padding:10px 16px;cursor:pointer;border-radius:8px 8px 0 0;
       display:flex;align-items:center;gap:8px;transition:background .15s,color .15s}
  .tab-btn .n{display:inline-flex;align-items:center;justify-content:center;
       width:18px;height:18px;border-radius:50%;border:1px solid currentColor;font-size:.68rem}
  .tab-btn.active{background:var(--bg-panel);color:var(--ink);border-color:var(--ink);
       font-weight:600}
  .tab-btn:disabled{opacity:.4;cursor:not-allowed}
  .tab-btn:not(.active):not(:disabled):hover{color:var(--ink)}
  .panel{background:var(--bg-panel);border:1px solid var(--ink);border-radius:0 8px 8px 8px;
       padding:26px;min-height:220px}
  .tab-panel{display:none}
  .tab-panel.active{display:block}
  h3.panel-title{font-family:var(--serif);margin:0 0 6px;font-size:1.2rem}
  p.hint{color:var(--ink-soft);font-size:.88rem;margin:0 0 18px;line-height:1.5}
  .dropzone{border:2px dashed var(--line);border-radius:var(--radius);padding:38px 20px;
       text-align:center;cursor:pointer;transition:border-color .15s,background .15s;background:#FBFBF9}
  .dropzone.drag{border-color:var(--accent);background:var(--accent-soft)}
  .dropzone .big{font-family:var(--serif);font-size:1.05rem;margin-bottom:6px}
  .dropzone .small{font-family:var(--mono);font-size:.72rem;color:var(--ink-soft)}
  input[type=file]{display:none}
  .file-card{margin-top:16px;border:1px solid var(--line);border-radius:var(--radius);
       padding:14px 16px;display:flex;justify-content:space-between;align-items:center;
       background:#fff}
  .file-card .name{font-weight:600}
  .file-card .meta{font-family:var(--mono);font-size:.76rem;color:var(--ink-soft);margin-top:2px}
  select, input[type=text], input[type=password], textarea{
       font-family:var(--sans);font-size:.92rem;padding:9px 11px;border:1px solid var(--line);
       border-radius:7px;background:#fff;color:var(--ink);width:100%}
  select{font-family:var(--sans)}
  label.field{display:block;font-size:.78rem;color:var(--ink-soft);margin:14px 0 5px;
       font-family:var(--mono);text-transform:uppercase;letter-spacing:.04em}
  .op-list{display:flex;flex-direction:column;gap:8px;margin-top:6px}
  .op-item{border:1px solid var(--line);border-radius:var(--radius);padding:12px 14px;
       cursor:pointer;background:#fff;display:flex;align-items:center;gap:10px}
  .op-item input{margin:0}
  .op-item.selected{border-color:var(--accent);background:var(--accent-soft)}
  .op-item .lbl{font-weight:600;font-size:.94rem}
  .op-item .desc{font-size:.8rem;color:var(--ink-soft);margin-top:2px}
  .op-item.disabled-op{opacity:.45;cursor:not-allowed;background:#EFEFEF}
  .op-item.disabled-op .lbl{color:var(--ink-soft)}
  .ctrl-block{display:none}
  .ctrl-block.active{display:block}
  .api-box{margin-top:18px;border:1px dashed var(--accent);border-radius:var(--radius);
       padding:14px 16px;background:var(--accent-soft)}
  .api-box .row{display:flex;gap:14px;align-items:center;flex-wrap:wrap;margin-bottom:8px}
  .api-box label.inline{display:flex;align-items:center;gap:7px;font-size:.86rem;cursor:pointer}
  .radio-row{display:flex;gap:16px;flex-wrap:wrap;margin-top:6px}
  .radio-row label{display:flex;align-items:center;gap:6px;font-size:.88rem;cursor:pointer}
  .btn{font-family:var(--mono);font-size:.82rem;letter-spacing:.03em;text-transform:uppercase;
       background:var(--ink);color:#fff;border:none;border-radius:7px;padding:11px 18px;
       cursor:pointer;transition:opacity .15s}
  .btn:hover{opacity:.85}
  .btn:disabled{opacity:.4;cursor:not-allowed}
  .btn.secondary{background:#fff;color:var(--ink);border:1px solid var(--ink)}
  .btn.accent{background:var(--accent);}
  .actions{margin-top:20px;display:flex;gap:10px;align-items:center;flex-wrap:wrap}
  .status{font-size:.85rem;margin-top:10px;min-height:1.2em}
  .status.err{color:var(--danger);background:var(--danger-bg);padding:8px 12px;border-radius:7px}
  .status.ok{color:#1E5C34}
  .status.busy{color:var(--ink-soft)}
  .status .phase{font-family:var(--mono);font-size:.76rem;letter-spacing:.03em;
       text-transform:uppercase;color:var(--ink-soft);margin-left:8px}
  .progress{height:4px;background:var(--line);border-radius:2px;overflow:hidden;margin-top:8px}
  .progress .bar{height:100%;background:var(--accent);width:0%;
       transition:width .3s ease}
  textarea{min-height:220px;font-family:var(--mono);font-size:.84rem;line-height:1.5;resize:vertical}
  .results-grid{display:flex;flex-direction:column;gap:10px;margin-top:14px}
  .ticket{display:flex;justify-content:space-between;align-items:center;background:#fff;
       border:1px solid var(--line);border-left:3px dashed var(--accent);border-radius:6px;
       padding:11px 14px}
  .ticket .fname{font-family:var(--mono);font-size:.86rem}
  .ticket .title{font-size:.78rem;color:var(--ink-soft);margin-top:2px}
  .ticket a.dl{font-family:var(--mono);font-size:.76rem;text-decoration:none;color:var(--accent-ink);
       border:1px solid var(--accent);border-radius:6px;padding:6px 10px;white-space:nowrap}
  .ticket a.dl:hover{background:var(--accent-soft)}
  .empty-note{color:var(--ink-soft);font-size:.88rem;font-style:italic}
  .file-list{margin-top:8px;display:flex;flex-direction:column;gap:4px}
  .file-list .row{font-family:var(--mono);font-size:.78rem;color:var(--ink-soft);
       display:flex;justify-content:space-between;gap:12px}
  .file-list .row .nm{overflow:hidden;text-overflow:ellipsis;white-space:nowrap;max-width:400px}
  footer.site{margin-top:36px;padding-top:14px;border-top:1px solid var(--line);
       font-family:var(--mono);font-size:.72rem;color:var(--ink-soft);text-align:center}
  @media (max-width:600px){.panel{padding:18px}}
  :focus-visible{outline:2px solid var(--accent);outline-offset:2px}
</style>
</head>
<body>
<div class="shell">
  <header class="site">
    <h2>Document Utilities</h2>
    <span class="kicker">convert &middot; split &middot; outline</span>
  </header>

  <nav class="tab-bar">
    <button class="tab-btn active" data-tab="document"><span class="n">1</span>Document</button>
    <button class="tab-btn" data-tab="operation" disabled><span class="n">2</span>Operation</button>
    <button class="tab-btn" data-tab="controls" disabled><span class="n">3</span>Configure</button>
    <button class="tab-btn" data-tab="results" disabled><span class="n">4</span>Results</button>
  </nav>

  <main class="panel">

    <!-- TAB 1: DOCUMENT -->
    <section class="tab-panel active" id="tab-document">
      <h3 class="panel-title">Upload document(s)</h3>
      <p class="hint">Supports PDF, DOCX, AZW3, EPUB, Markdown, HTML and TXT &mdash; up to 150&nbsp;MB per upload. Add files from several folders; the pool stays open until you choose an operation.</p>
      <div class="dropzone" id="dropzone" tabindex="0" role="button" aria-label="Upload files">
        <div class="big">Drop files here, or click to choose one or more</div>
        <div class="small">.pdf &nbsp;.docx &nbsp;.azw3 &nbsp;.epub &nbsp;.md &nbsp;.html &nbsp;.txt</div>
      </div>
      <input type="file" id="fileInput" multiple accept=".pdf,.docx,.azw3,.epub,.md,.markdown,.html,.htm,.txt">
      <div id="fileCard" style="display:none" class="file-card">
        <div style="flex:1;min-width:0">
          <div class="name" id="fileName"></div>
          <div class="meta" id="fileMeta"></div>
          <div class="file-list" id="fileList"></div>
        </div>
        <button class="btn secondary" id="changeFileBtn" type="button">Clear file pool</button>
      </div>
      <div class="status" id="uploadStatus"></div>
      <div class="actions">
        <button class="btn" id="toOperationBtn" disabled type="button">Choose operation &rarr;</button>
      </div>
    </section>

    <!-- TAB 2: OPERATION -->
    <section class="tab-panel" id="tab-operation">
      <h3 class="panel-title">Choose an operation</h3>
      <p class="hint">What would you like to do with this document?</p>
      <div class="op-list" id="opList">
        <label class="op-item" data-op="convert">
          <input type="radio" name="op" value="convert">
          <div><div class="lbl">Convert to another format</div>
          <div class="desc">Re-render headings and paragraphs into PDF, DOCX, EPUB, Markdown, HTML or TXT. Works on one or many files.</div></div>
        </label>
        <label class="op-item" data-op="split">
          <input type="radio" name="op" value="split">
          <div><div class="lbl">Split by page / range</div>
          <div class="desc">Cut a PDF by page ranges, an EPUB by chapter, or another format by top-level sections. (Single file only.)</div></div>
        </label>
        <label class="op-item" data-op="ai-split">
          <input type="radio" name="op" value="ai-split">
          <div><div class="lbl">Split smart by chapters (AI)</div>
          <div class="desc">Let Claude or Gemini find natural chapter boundaries and split accordingly. (Single file only.)</div></div>
        </label>
        <label class="op-item" data-op="ai-toc">
          <input type="radio" name="op" value="ai-toc">
          <div><div class="lbl">Make an extremely detailed TOC (AI)</div>
          <div class="desc">Ask Claude or Gemini to generate a deeply nested table of contents. (Single file only.)</div></div>
        </label>
      </div>
      <div class="actions">
        <button class="btn secondary" data-tab="document" type="button">&larr; Back</button>
        <button class="btn" id="toControlsBtn" disabled type="button">Configure &rarr;</button>
      </div>
    </section>

    <!-- TAB 3: CONTROLS -->
    <section class="tab-panel" id="tab-controls">
      <h3 class="panel-title" id="controlsTitle">Configure</h3>
      <p class="hint" id="controlsHint"></p>

      <div class="ctrl-block" id="ctrl-convert">
        <label class="field">Target format</label>
        <select id="convertTarget">
          <option value="pdf">PDF</option>
          <option value="docx">DOCX (Word)</option>
          <option value="epub">EPUB</option>
          <option value="md">Markdown</option>
          <option value="html">HTML</option>
          <option value="txt">Plain text</option>
        </select>
        <div class="actions"><button class="btn accent" id="runConvertBtn" type="button">Convert</button></div>
        <div class="status" id="convertStatus"></div>
      </div>

      <div class="ctrl-block" id="ctrl-split">
        <label class="field" id="splitUnitLabel">Pages</label>
        <div class="radio-row">
          <label><input type="radio" name="splitMode" value="each" checked> Each unit as its own file</label>
          <label><input type="radio" name="splitMode" value="everyn"> Every N units</label>
          <label><input type="radio" name="splitMode" value="custom"> Custom ranges</label>
        </div>
        <div id="everyNWrap" style="display:none">
          <label class="field">N</label>
          <input type="text" id="everyN" value="1">
        </div>
        <div id="customWrap" style="display:none">
          <label class="field">Ranges (e.g. 1-3,5,7-9)</label>
          <input type="text" id="customRanges" placeholder="1-3,5,7-9">
        </div>
        <label class="field">Output format</label>
        <select id="splitTarget"></select>
        <div class="actions"><button class="btn accent" id="runSplitBtn" type="button">Split document</button></div>
        <div class="status" id="splitStatus"></div>
      </div>

      <div class="ctrl-block" id="ctrl-ai-split">
        <label class="field">Output format for each chapter</label>
        <select id="aiSplitTarget"></select>
        <div id="apiBoxSplit"></div>
        <div class="actions"><button class="btn accent" id="runAiSplitBtn" type="button">Analyze &amp; split</button></div>
        <div class="status" id="aiSplitStatus"></div>
        <div class="progress" id="aiSplitProgressWrap" style="display:none">
          <div class="bar" id="aiSplitProgressBar"></div>
        </div>
      </div>

      <div class="ctrl-block" id="ctrl-ai-toc">
        <label class="field">Detail level</label>
        <select id="tocDepth">
          <option value="detailed, with subsections and key topics" selected>Detailed</option>
          <option value="extremely detailed and exhaustive, with sub-subsections and key topics per section">Extremely detailed</option>
          <option value="concise, top-level only">Concise (top level only)</option>
        </select>
        <div id="apiBoxToc"></div>
        <div class="actions"><button class="btn accent" id="runAiTocBtn" type="button">Generate TOC</button></div>
        <div class="status" id="aiTocStatus"></div>
      </div>

      <div class="actions">
        <button class="btn secondary" data-tab="operation" type="button">&larr; Back</button>
      </div>
    </section>

    <!-- TAB 4: RESULTS -->
    <section class="tab-panel" id="tab-results">
      <h3 class="panel-title">Results</h3>
      <div id="tocPreviewWrap" style="display:none">
        <label class="field">Preview</label>
        <textarea id="tocPreview" readonly></textarea>
        <div class="actions"><button class="btn secondary" id="copyTocBtn" type="button">Copy text</button></div>
      </div>
      <label class="field" style="margin-top:22px">Downloadable files</label>
      <div class="results-grid" id="resultsGrid">
        <div class="empty-note">Nothing produced yet.</div>
      </div>
      <div class="actions">
        <button class="btn" id="downloadAllBtn" disabled type="button">Download all (.zip)</button>
        <button class="btn secondary" data-tab="operation" type="button">Run another operation</button>
      </div>
    </section>

  </main>

  <footer class="site">&copy; <span id="year"></span> &mdash; Document Utilities. Local processing utility; API keys are never stored.</footer>
</div>

<template id="apiBoxTemplate">
  <div class="api-box">
    <div class="row">
      <label class="inline"><input type="checkbox" class="use-api" checked disabled> Use AI API</label>
      <select class="provider">
        <option value="gemini">Gemini (Google)</option>
        <option value="claude">Claude (Anthropic)</option>
      </select>
    </div>
    <div class="row">
      <label class="inline"><input type="checkbox" class="enter-key"> Enter my own API key</label>
    </div>
    <div class="key-wrap" style="display:none">
      <label class="field">API key</label>
      <input type="password" class="api-key" autocomplete="off" placeholder="sk-... / AIza...">
      <label class="field">Model (optional override)</label>
      <input type="text" class="model" placeholder="e.g. claude-sonnet-5">
    </div>
    <p class="hint" style="margin:8px 0 0">If left unchecked, the server's own API key (environment variable) is used, if configured.</p>
  </div>
</template>

<script>
(function(){
  "use strict";
  document.getElementById('year').textContent = new Date().getFullYear();

  var state = { files: [], op: null, outputs: [] };

  function $(sel, root){ return (root||document).querySelector(sel); }
  function $all(sel, root){ return Array.prototype.slice.call((root||document).querySelectorAll(sel)); }

  // ---- Tabs ----------------------------------------------------------
  function activateTab(name){
    $all('.tab-btn').forEach(function(b){ b.classList.toggle('active', b.dataset.tab===name); });
    $all('.tab-panel').forEach(function(p){ p.classList.toggle('active', p.id==='tab-'+name); });
  }
  $all('[data-tab]').forEach(function(el){
    el.addEventListener('click', function(){
      if (el.disabled) return;
      activateTab(el.dataset.tab);
    });
  });

  function unlockTab(name){
    var btn = $all('.tab-btn').filter(function(b){ return b.dataset.tab===name; })[0];
    if (btn) btn.disabled = false;
  }

  // ---- Status helpers --------------------------------------------------
  function setStatus(el, msg, kind, phase){
    el.innerHTML = '';
    if (msg) {
      var span = document.createElement('span');
      span.textContent = msg;
      el.appendChild(span);
    }
    if (phase) {
      var ph = document.createElement('span');
      ph.className = 'phase';
      ph.textContent = phase;
      el.appendChild(ph);
    }
    el.className = 'status' + (kind ? ' ' + kind : '');
  }

  // ---- Upload ------------------------------------------------------------
  var dropzone = $('#dropzone'), fileInput = $('#fileInput');
  dropzone.addEventListener('click', function(){ fileInput.click(); });
  dropzone.addEventListener('keydown', function(e){ if(e.key==='Enter'||e.key===' ') fileInput.click(); });
  ['dragenter','dragover'].forEach(function(ev){
    dropzone.addEventListener(ev, function(e){ e.preventDefault(); dropzone.classList.add('drag'); });
  });
  ['dragleave','drop'].forEach(function(ev){
    dropzone.addEventListener(ev, function(e){ e.preventDefault(); dropzone.classList.remove('drag'); });
  });
  dropzone.addEventListener('drop', function(e){
    var fs = Array.prototype.slice.call(e.dataTransfer.files);
    if (fs.length) uploadFiles(fs);
  });
  fileInput.addEventListener('change', function(){
    var fs = Array.prototype.slice.call(fileInput.files);
    if (fs.length) uploadFiles(fs);
  });
  $('#changeFileBtn').addEventListener('click', function(){
    fileInput.value = '';
    $('#fileCard').style.display = 'none';
    dropzone.style.display = 'block';
    $('#toOperationBtn').disabled = true;
    state.files = [];
    refreshOpAvailability();
  });

  function unitLabel(meta){
    if (!meta || meta.units == null) return 'Could not determine document structure.';
    var kind = meta.unit_kind === 'page' ? 'page' : (meta.unit_kind === 'chapter' ? 'chapter' : 'top-level section');
    var n = meta.units;
    return n + ' ' + kind + (n===1 ? '' : 's') + ' detected.';
  }

  function uploadFiles(fileList){
    var statusEl = $('#uploadStatus');
    setStatus(statusEl, 'Uploading ' + fileList.length + ' file(s) & analyzing\u2026', 'busy');
    var fd = new FormData();
    fileList.forEach(function(f){ fd.append('files', f); });
    fetch('/api/upload-batch', { method:'POST', body: fd })
      .then(function(r){ return r.json().then(function(j){ return {ok:r.ok, body:j}; }); })
      .then(function(res){
        if (!res.ok) { setStatus(statusEl, res.body.error || 'Upload failed.', 'err'); return; }
        var uploaded = res.body.files || [];
        if (!uploaded.length && !state.files.length) {
          setStatus(statusEl, 'No usable files uploaded.', 'err');
          return;
        }
        state.files = state.files.concat(uploaded);
        $('#fileCard').style.display = state.files.length ? 'flex' : 'none';
        renderFileCard();
        var errs = res.body.errors || [];
        if (errs.length) {
          setStatus(statusEl,
            errs.length + ' file(s) rejected: ' +
            errs.map(function(e){ return e.filename + ' (' + e.error + ')'; }).join('; '),
            'err');
        } else {
          setStatus(statusEl, state.files.length + ' file(s) ready. Add more or choose an operation.', 'ok');
        }
        $('#toOperationBtn').disabled = false;
        unlockTab('operation');
        refreshOpAvailability();
      })
      .catch(function(e){ setStatus(statusEl, 'Upload failed: ' + e, 'err'); });
  }

  function renderFileCard(){
    if (state.files.length === 1) {
      var f = state.files[0];
      $('#fileName').textContent = f.filename;
      $('#fileMeta').textContent = f.ext.toUpperCase() + '  \u00b7  ' + unitLabel(f.meta);
      $('#fileList').innerHTML = '';
    } else {
      $('#fileName').textContent = state.files.length + ' files selected';
      var detected = state.files.filter(function(f){ return f.meta && f.meta.units != null; }).length;
      $('#fileMeta').textContent = 'Batch convert supported \u00b7 ' + detected + '/' + state.files.length + ' analyzed';
      var listEl = $('#fileList');
      listEl.innerHTML = '';
      state.files.forEach(function(f){
        var row = document.createElement('div');
        row.className = 'row';
        row.innerHTML = '<span class="nm">' + escapeHtml(f.filename) + '</span>' +
                        '<span>' + f.ext.toUpperCase() + '</span>';
        listEl.appendChild(row);
      });
    }
  }

  $('#toOperationBtn').addEventListener('click', function(){ activateTab('operation'); });

  // ---- Operation selection --------------------------------------------
  $all('.op-item').forEach(function(item){
    item.addEventListener('click', function(e){
      if (item.classList.contains('disabled-op')) { e.preventDefault(); return; }
      $all('.op-item').forEach(function(o){ o.classList.remove('selected'); });
      item.classList.add('selected');
      item.querySelector('input').checked = true;
      state.op = item.dataset.op;
      $('#toControlsBtn').disabled = false;
    });
  });

  function refreshOpAvailability(){
    var multi = state.files.length > 1;
    var hasAzw3 = state.files.some(function(f){ return f.ext === 'azw3'; });
    $all('.op-item').forEach(function(o){
      var singleOnly = o.dataset.op !== 'convert';
      var blocked = (multi || hasAzw3) && singleOnly;
      o.classList.toggle('disabled-op', blocked);
      if (blocked && o.querySelector('input').checked) {
        o.querySelector('input').checked = false;
        o.classList.remove('selected');
        state.op = null;
        $('#toControlsBtn').disabled = true;
      }
    });
  }

  $('#toControlsBtn').addEventListener('click', function(){
    renderControls();
    activateTab('controls');
  });

  // ---- Controls panel ---------------------------------------------------
  var TITLES = {
    convert: ['Convert to another format', 'Pick the target format. All uploaded files will be converted.'],
    split: ['Split by page / range', 'Choose how to divide the document.'],
    'ai-split': ['Split smart by chapters', 'An AI model proposes chapter boundaries, then the document is split accordingly.'],
    'ai-toc': ['Make a detailed table of contents', 'An AI model reads the document and drafts a nested table of contents.']
  };

  function populateFormatSelect(sel, excludeCurrent){
    sel.innerHTML = '';
    var formats = [['pdf','PDF'],['docx','DOCX (Word)'],['epub','EPUB'],['md','Markdown'],['html','HTML'],['txt','Plain text']];
    formats.forEach(function(pair){
      var opt = document.createElement('option');
      opt.value = pair[0]; opt.textContent = pair[1];
      sel.appendChild(opt);
    });
    var f = state.files[0];
    if (f && excludeCurrent) sel.value = f.ext === 'markdown' ? 'md' : f.ext;
  }

  function buildApiBox(container){
    var tpl = $('#apiBoxTemplate');
    container.innerHTML = '';
    var node = tpl.content.cloneNode(true);
    container.appendChild(node);
    var box = container.querySelector('.api-box');
    var enterKey = box.querySelector('.enter-key');
    var keyWrap = box.querySelector('.key-wrap');
    var providerSel = box.querySelector('.provider');
    var modelInput = box.querySelector('.model');
    enterKey.addEventListener('change', function(){
      keyWrap.style.display = enterKey.checked ? 'block' : 'none';
    });
    function updateModelPlaceholder(){
      modelInput.placeholder = providerSel.value === 'claude' ? 'e.g. claude-sonnet-5' : 'e.g. gemini-3.5-flash-lite';
    }
    providerSel.addEventListener('change', updateModelPlaceholder);
    updateModelPlaceholder();
    return box;
  }

  function readApiBox(box){
    return {
      provider: box.querySelector('.provider').value,
      api_key: box.querySelector('.enter-key').checked ? box.querySelector('.api-key').value.trim() : '',
      model: box.querySelector('.model').value.trim()
    };
  }

  var aiSplitBox = null, aiTocBox = null;

  function renderControls(){
    var op = state.op;
    $('#controlsTitle').textContent = TITLES[op][0];
    $('#controlsHint').textContent = TITLES[op][1];
    $all('.ctrl-block').forEach(function(b){ b.classList.remove('active'); });
    $('#ctrl-' + op).classList.add('active');

    if (op === 'convert') {
      var hasAzw3 = state.files.some(function(f){ return f.ext === 'azw3'; });
      populateFormatSelect($('#convertTarget'), false);
      $all('#convertTarget option').forEach(function(option){
        option.disabled = hasAzw3 && option.value !== 'epub';
      });
      if (hasAzw3) $('#convertTarget').value = 'epub';
    }
    if (op === 'split') {
      var meta = (state.files[0] && state.files[0].meta) || {};
      var kindLabel = meta.unit_kind === 'page' ? 'Pages' : (meta.unit_kind === 'chapter' ? 'Chapters' : 'Sections');
      $('#splitUnitLabel').textContent = kindLabel + ' \u2014 ' + unitLabel(meta);
      populateFormatSelect($('#splitTarget'), true);
    }
    if (op === 'ai-split') {
      populateFormatSelect($('#aiSplitTarget'), true);
      aiSplitBox = buildApiBox($('#apiBoxSplit'));
    }
    if (op === 'ai-toc') {
      aiTocBox = buildApiBox($('#apiBoxToc'));
    }
  }

  $all('input[name=splitMode]').forEach(function(r){
    r.addEventListener('change', function(){
      $('#everyNWrap').style.display = (r.value === 'everyn' && r.checked) ? 'block' : 'none';
      $('#customWrap').style.display = (r.value === 'custom' && r.checked) ? 'block' : 'none';
    });
  });

  function computeSplitSpec(){
    var mode = $all('input[name=splitMode]').filter(function(r){ return r.checked; })[0].value;
    var total = (state.files[0] && state.files[0].meta ? state.files[0].meta.units : 0) || 0;
    if (mode === 'each') {
      var arr = [];
      for (var i=1;i<=total;i++) arr.push(i);
      return arr.join(',');
    }
    if (mode === 'everyn') {
      var n = parseInt($('#everyN').value, 10) || 1;
      var parts = [];
      for (var s=1; s<=total; s+=n) {
        var e = Math.min(s+n-1, total);
        parts.push(s===e ? (''+s) : (s+'-'+e));
      }
      return parts.join(',');
    }
    return $('#customRanges').value.trim();
  }

  // ---- Results rendering -------------------------------------------------
  function addResults(items){
    items.forEach(function(it){ state.outputs.push(it); });
    renderResultsGrid();
    unlockTab('results');
  }

  function renderResultsGrid(){
    var grid = $('#resultsGrid');
    if (state.outputs.length === 0) {
      grid.innerHTML = '<div class="empty-note">Nothing produced yet.</div>';
      $('#downloadAllBtn').disabled = true;
      return;
    }
    grid.innerHTML = '';
    state.outputs.forEach(function(it){
      var row = document.createElement('div');
      row.className = 'ticket';
      var left = document.createElement('div');
      left.innerHTML = '<div class="fname">' + escapeHtml(it.filename) + '</div>' +
        (it.title ? '<div class="title">' + escapeHtml(it.title) + '</div>' : '');
      var a = document.createElement('a');
      a.className = 'dl';
      a.href = '/api/download/output/' + it.output_id;
      a.textContent = 'Download';
      row.appendChild(left);
      row.appendChild(a);
      grid.appendChild(row);
    });
    $('#downloadAllBtn').disabled = false;
  }

  function escapeHtml(s){
    var d = document.createElement('div');
    d.textContent = s;
    return d.innerHTML;
  }

  $('#downloadAllBtn').addEventListener('click', function(){
    var ids = state.outputs.map(function(o){ return o.output_id; });
    fetch('/api/download-all', {
      method:'POST', headers:{'Content-Type':'application/json'},
      body: JSON.stringify({ output_ids: ids })
    }).then(function(r){
      if (!r.ok) return r.json().then(function(j){ throw new Error(j.error || 'Download failed'); });
      return r.blob();
    }).then(function(blob){
      var url = URL.createObjectURL(blob);
      var a = document.createElement('a');
      a.href = url; a.download = 'documents.zip';
      document.body.appendChild(a); a.click(); a.remove();
      URL.revokeObjectURL(url);
    }).catch(function(e){ alert(e.message || e); });
  });

  // ---- Action buttons -----------------------------------------------------

  // Convert: batch endpoint, sends every uploaded file_id.
  $('#runConvertBtn').addEventListener('click', function(){
    var btn = this, statusEl = $('#convertStatus');
    var ids = state.files.map(function(f){ return f.file_id; });
    if (!ids.length) { setStatus(statusEl, 'No files uploaded.', 'err'); return; }
    btn.disabled = true;
    setStatus(statusEl, 'Converting ' + ids.length + ' file(s)\u2026', 'busy');
    fetch('/api/convert-batch', {
      method:'POST', headers:{'Content-Type':'application/json'},
      body: JSON.stringify({ file_ids: ids, target_format: $('#convertTarget').value })
    }).then(function(r){ return r.json().then(function(j){ return {ok:r.ok, body:j}; }); })
      .then(function(res){
        btn.disabled = false;
        if (!res.ok) { setStatus(statusEl, res.body.error, 'err'); return; }
        var outs = res.body.outputs || [];
        var errs = res.body.errors || [];
        var msg = outs.length + ' file(s) converted.';
        if (errs.length) {
          msg += ' ' + errs.length + ' failed: ' + errs.map(function(e){
            return (e.filename || e.file_id) + ' (' + e.error + ')';
          }).join('; ');
          setStatus(statusEl, msg, 'err');
        } else {
          setStatus(statusEl, msg, 'ok');
        }
        if (outs.length) {
          addResults(outs);
          activateTab('results');
        }
      }).catch(function(e){ btn.disabled=false; setStatus(statusEl, ''+e, 'err'); });
  });

  $('#runSplitBtn').addEventListener('click', function(){
    var btn = this, statusEl = $('#splitStatus');
    if (!state.files.length) { setStatus(statusEl, 'No file uploaded.', 'err'); return; }
    var spec;
    try { spec = computeSplitSpec(); } catch(e){ setStatus(statusEl, 'Invalid range.', 'err'); return; }
    if (!spec) { setStatus(statusEl, 'Please provide a range.', 'err'); return; }
    btn.disabled = true;
    setStatus(statusEl, 'Splitting\u2026', 'busy');
    fetch('/api/split', {
      method:'POST', headers:{'Content-Type':'application/json'},
      body: JSON.stringify({ file_id: state.files[0].file_id, spec: spec, target_format: $('#splitTarget').value })
    }).then(function(r){ return r.json().then(function(j){ return {ok:r.ok, body:j}; }); })
      .then(function(res){
        btn.disabled = false;
        if (!res.ok) { setStatus(statusEl, res.body.error, 'err'); return; }
        setStatus(statusEl, res.body.parts.length + ' file(s) created.', 'ok');
        addResults(res.body.parts);
        activateTab('results');
      }).catch(function(e){ btn.disabled=false; setStatus(statusEl, ''+e, 'err'); });
  });

  // ---- AI split (async, with polling) -----------------------------------
  var aiSplitPollTimer = null;

  function showAiSplitProgress(show){
    $('#aiSplitProgressWrap').style.display = show ? 'block' : 'none';
    if (!show) $('#aiSplitProgressBar').style.width = '0%';
  }

  function pollAiSplit(jobId, statusEl, btn){
    fetch('/api/jobs/' + jobId)
      .then(function(r){ return r.json().then(function(j){ return {ok:r.ok, body:j}; }); })
      .then(function(res){
        if (!res.ok) {
          btn.disabled = false;
          showAiSplitProgress(false);
          setStatus(statusEl, res.body.error || 'Job not found.', 'err');
          return;
        }
        var job = res.body;
        if (job.status === 'error') {
          btn.disabled = false;
          showAiSplitProgress(false);
          setStatus(statusEl, job.error || 'Smart split failed.', 'err');
          return;
        }
        if (job.status === 'done') {
          btn.disabled = false;
          showAiSplitProgress(false);
          var chapters = job.chapters || [];
          setStatus(statusEl, chapters.length + ' chapter(s) created.' +
            (job.truncated_outline ? ' (outline sampled for a very long document)' : ''),
            'ok');
          if (chapters.length) {
            addResults(chapters);
            activateTab('results');
          }
          return;
        }
        // still running
        var pct = Math.max(0, Math.min(100, job.pct || 0));
        $('#aiSplitProgressBar').style.width = pct + '%';
        setStatus(statusEl, 'Working\u2026', 'busy', (job.phase || 'running') + ' \u00b7 ' + pct + '%');
        aiSplitPollTimer = setTimeout(function(){ pollAiSplit(jobId, statusEl, btn); }, 1200);
      })
      .catch(function(e){
        btn.disabled = false;
        showAiSplitProgress(false);
        setStatus(statusEl, 'Polling failed: ' + e, 'err');
      });
  }

  $('#runAiSplitBtn').addEventListener('click', function(){
    var btn = this, statusEl = $('#aiSplitStatus');
    if (!state.files.length) { setStatus(statusEl, 'No file uploaded.', 'err'); return; }
    if (aiSplitPollTimer) { clearTimeout(aiSplitPollTimer); aiSplitPollTimer = null; }
    var api = readApiBox(aiSplitBox);
    btn.disabled = true;
    showAiSplitProgress(true);
    setStatus(statusEl, 'Starting\u2026', 'busy', 'queued \u00b7 0%');
    fetch('/api/ai/split/start', {
      method:'POST', headers:{'Content-Type':'application/json'},
      body: JSON.stringify({
        file_id: state.files[0].file_id, provider: api.provider, api_key: api.api_key,
        model: api.model, target_format: $('#aiSplitTarget').value
      })
    }).then(function(r){ return r.json().then(function(j){ return {ok:r.ok, body:j}; }); })
      .then(function(res){
        if (!res.ok) {
          btn.disabled = false;
          showAiSplitProgress(false);
          setStatus(statusEl, res.body.error || 'Could not start job.', 'err');
          return;
        }
        pollAiSplit(res.body.job_id, statusEl, btn);
      }).catch(function(e){
        btn.disabled = false;
        showAiSplitProgress(false);
        setStatus(statusEl, 'Could not start job: ' + e, 'err');
      });
  });

  $('#runAiTocBtn').addEventListener('click', function(){
    var btn = this, statusEl = $('#aiTocStatus');
    if (!state.files.length) { setStatus(statusEl, 'No file uploaded.', 'err'); return; }
    var api = readApiBox(aiTocBox);
    btn.disabled = true;
    setStatus(statusEl, 'Asking ' + api.provider + ' to draft a table of contents\u2026', 'busy');
    fetch('/api/ai/toc', {
      method:'POST', headers:{'Content-Type':'application/json'},
      body: JSON.stringify({
        file_id: state.files[0].file_id, provider: api.provider, api_key: api.api_key,
        model: api.model, depth: $('#tocDepth').value
      })
    }).then(function(r){ return r.json().then(function(j){ return {ok:r.ok, body:j}; }); })
      .then(function(res){
        btn.disabled = false;
        if (!res.ok) { setStatus(statusEl, res.body.error, 'err'); return; }
        setStatus(statusEl, 'Done.' + (res.body.truncated ? ' (document truncated for length)' : ''), 'ok');
        $('#tocPreviewWrap').style.display = 'block';
        $('#tocPreview').value = res.body.toc_text;
        addResults([{ output_id: res.body.output_id, filename: res.body.filename }]);
        activateTab('results');
      }).catch(function(e){ btn.disabled=false; setStatus(statusEl, ''+e, 'err'); });
  });

  $('#copyTocBtn').addEventListener('click', function(){
    var ta = $('#tocPreview');
    ta.select();
    navigator.clipboard && navigator.clipboard.writeText(ta.value).catch(function(){ document.execCommand('copy'); });
  });

})();
</script>
</body>
</html>
"""


if __name__ == "__main__":
    port = int(os.environ.get("PORT", 5034))
    debug = os.environ.get("FLASK_DEBUG", "0") == "1"
    app.run(host="0.0.0.0", port=port, debug=debug)
