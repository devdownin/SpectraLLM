"""
Spectra DocParser Service
Layout-aware PDF parsing microservice.
Extracts text as structured Markdown, preserving headings, tables, and column layout.

Default parser: pymupdf4llm (lightweight, no AI models required)
Optional: Docling (IBM research, higher accuracy) via USE_DOCLING=true
"""
import asyncio
import importlib.util
import io
import os
import re
import logging
import shutil
import subprocess
import tempfile
from pathlib import Path

import pymupdf
import pymupdf4llm
from fastapi import FastAPI, UploadFile, File, HTTPException
from prometheus_fastapi_instrumentator import Instrumentator

logging.basicConfig(level=logging.INFO)
log = logging.getLogger("docparser")

USE_DOCLING = os.getenv("USE_DOCLING", "false").lower() == "true"
_docling_converter = None

if USE_DOCLING:
    try:
        from docling.document_converter import DocumentConverter
        log.info("Loading Docling converter...")
        _docling_converter = DocumentConverter()
        log.info("Docling converter ready.")
    except ImportError as e:
        log.warning("Docling not installed, falling back to pymupdf4llm: %s", e)
        USE_DOCLING = False

ACTIVE_PARSER = "docling" if USE_DOCLING else "pymupdf4llm"
log.info("Active parser: %s", ACTIVE_PARSER)

DOCPARSER_OCR_ENABLED = os.getenv("DOCPARSER_OCR_ENABLED", "auto").strip().lower()
DOCPARSER_OCR_LANGUAGES = os.getenv("DOCPARSER_OCR_LANGUAGES", "fra+eng").strip() or "fra+eng"
DOCPARSER_OCR_MIN_CHARS_PER_PAGE = int(os.getenv("DOCPARSER_OCR_MIN_CHARS_PER_PAGE", "30"))
DOCPARSER_OCR_TIMEOUT_SECONDS = int(os.getenv("DOCPARSER_OCR_TIMEOUT_SECONDS", "120"))


def needs_ocr(text: str, page_count: int, min_chars_per_page: int = DOCPARSER_OCR_MIN_CHARS_PER_PAGE) -> bool:
    """Detect scanned PDFs whose extracted text density falls below the threshold."""
    if page_count <= 0:
        return False
    return (len((text or "").strip()) / page_count) < min_chars_per_page


def detect_ocr_engine() -> str | None:
    """Return the available upstream OCR engine ('ocrmypdf', 'pytesseract', or None)."""
    if shutil.which("ocrmypdf"):
        return "ocrmypdf"
    if shutil.which("tesseract") and importlib.util.find_spec("pytesseract") is not None:
        return "pytesseract"
    return None


def _run_ocrmypdf(input_path: str, languages: str) -> str:
    """Run ocrmypdf upstream to produce a searchable PDF copy (caller unlinks output)."""
    with tempfile.NamedTemporaryFile(suffix=".pdf", delete=False) as out_tmp:
        out_path = out_tmp.name
    try:
        subprocess.run(
            [
                "ocrmypdf",
                "--skip-text",
                "--language",
                languages,
                "--quiet",
                input_path,
                out_path,
            ],
            check=True,
            timeout=DOCPARSER_OCR_TIMEOUT_SECONDS,
            capture_output=True,
        )
        return out_path
    except Exception:
        if os.path.exists(out_path):
            os.unlink(out_path)
        raise


def _run_pytesseract_ocr(input_path: str, languages: str) -> str:
    """Fallback page-by-page OCR using PyMuPDF rasterization + pytesseract."""
    import pytesseract
    from PIL import Image

    pages_text: list[str] = []
    doc = pymupdf.open(input_path)
    try:
        for page in doc:
            pix = page.get_pixmap(dpi=200)
            img = Image.open(io.BytesIO(pix.tobytes("png")))
            page_txt = pytesseract.image_to_string(img, lang=languages).strip()
            if page_txt:
                pages_text.append(page_txt)
    finally:
        doc.close()
    return "\n\n".join(pages_text)


def _extract_markdown(pdf_path: str, filename: str) -> tuple[str, str]:
    """Run the active layout-aware PDF parser on pdf_path."""
    if USE_DOCLING and _docling_converter is not None:
        try:
            result = _docling_converter.convert(pdf_path)
            return result.document.export_to_markdown(), "docling"
        except Exception as e:
            log.warning("Docling failed for '%s', falling back to pymupdf4llm: %s", filename, e)
            return clean_markdown(pymupdf4llm.to_markdown(pdf_path)), "pymupdf4llm-fallback"
    return clean_markdown(pymupdf4llm.to_markdown(pdf_path)), "pymupdf4llm"

# Patterns d'artefacts générés par pymupdf4llm à éliminer
_ARTIFACT_PATTERNS = [
    re.compile(r'^\s*[\.]{5,}\s*$'),           # lignes de points : ...........
    re.compile(r'^\s*[-_]{5,}\s*$'),            # lignes de tirets/underscores
    re.compile(r'^\s*Page\s+\d+\s*/\s*\d+'),    # en-têtes de page : Page 3 / 47
]

# Une ligne numérique peut être un montant, une année ou une quantité : la conserver
# par défaut. Le retrait heuristique reste un choix explicite pour les corpus dont
# les nombres isolés sont connus comme des numéros de page (1 à 4 chiffres).
if os.getenv("DOCPARSER_STRIP_PAGE_NUMBERS", "false").lower() == "true":
    _ARTIFACT_PATTERNS.append(re.compile(r'^\s*\d{1,4}\s*$'))


def clean_markdown(text: str) -> str:
    """Supprime les artefacts courants du Markdown généré par pymupdf4llm."""
    lines = text.split('\n')
    cleaned = [line for line in lines
               if not any(p.match(line) for p in _ARTIFACT_PATTERNS)]
    # Réduire les blocs de lignes vides consécutives (> 2) à deux sauts de ligne
    return re.sub(r'\n{3,}', '\n\n', '\n'.join(cleaned))


app = FastAPI(title="Spectra DocParser", version="1.0.0")

# Setup Prometheus metrics
instrumentator = Instrumentator()
instrumentator.instrument(app).expose(app)

@app.post("/parse")
async def parse_document(file: UploadFile = File(...)):
    """
    Parse a PDF file and return structured Markdown text.

    Returns:
        text       — Markdown with headings (#, ##), tables (| col |), code blocks
        page_count — number of pages
        metadata   — title, author, subject, creationDate extracted from PDF metadata
        parser     — which parser was used
    """
    filename = file.filename or "document.pdf"
    suffix = Path(filename).suffix.lower()
    if suffix not in (".pdf",):
        raise HTTPException(status_code=400, detail=f"Unsupported file type: {suffix}. Only PDF is supported.")

    content = await file.read()
    if not content:
        raise HTTPException(status_code=400, detail="Empty file")

    # Le parsing (pymupdf4llm / docling) est bloquant et peut durer plusieurs minutes ;
    # l'exécuter dans un thread pour ne pas geler l'event loop (santé, requêtes concurrentes).
    return await asyncio.get_running_loop().run_in_executor(
        None, _parse_pdf_blocking, content, suffix, filename)


def _parse_pdf_blocking(content: bytes, suffix: str, filename: str) -> dict:
    """Traitement synchrone (CPU-bound), exécuté hors de l'event loop."""
    tmp_path = None
    ocr_tmp_path = None
    try:
        with tempfile.NamedTemporaryFile(suffix=suffix, delete=False) as tmp:
            tmp.write(content)
            tmp_path = tmp.name

        # --- Extract text as Markdown ---
        text, parser_used = _extract_markdown(tmp_path, filename)

        # --- Extract PDF metadata via PyMuPDF ---
        doc = pymupdf.open(tmp_path)
        page_count = len(doc)
        raw_meta = doc.metadata or {}
        doc.close()

        # --- Optional upstream OCR for scanned PDFs ---
        ocr_applied = False
        if DOCPARSER_OCR_ENABLED != "false" and needs_ocr(text, page_count, DOCPARSER_OCR_MIN_CHARS_PER_PAGE):
            engine = detect_ocr_engine()
            if engine == "ocrmypdf":
                try:
                    ocr_tmp_path = _run_ocrmypdf(tmp_path, DOCPARSER_OCR_LANGUAGES)
                    ocr_text, ocr_parser = _extract_markdown(ocr_tmp_path, filename)
                    if len(ocr_text.strip()) > len(text.strip()):
                        text = ocr_text
                        parser_used = f"{ocr_parser}+ocr"
                        ocr_applied = True
                except Exception as e:
                    log.warning("Upstream ocrmypdf failed for '%s', keeping original text: %s", filename, e)
            elif engine == "pytesseract":
                try:
                    ocr_text = clean_markdown(_run_pytesseract_ocr(tmp_path, DOCPARSER_OCR_LANGUAGES))
                    if len(ocr_text.strip()) > len(text.strip()):
                        text = ocr_text
                        parser_used = "pytesseract-ocr"
                        ocr_applied = True
                except Exception as e:
                    log.warning("Fallback pytesseract OCR failed for '%s', keeping original text: %s", filename, e)
            else:
                log.warning(
                    "Scanned PDF detected for '%s' (%d chars / %d pages), but no OCR engine (ocrmypdf/tesseract) is installed.",
                    filename, len(text.strip()), page_count,
                )

        metadata = {}
        for key in ("title", "author", "subject", "creationDate"):
            val = raw_meta.get(key, "")
            if val:
                metadata[key] = str(val).strip()

        log.info("Parsed '%s': %d pages, %d chars, parser=%s, ocr=%s",
                 filename, page_count, len(text), parser_used, ocr_applied)

        return {
            "text": text,
            "page_count": page_count,
            "metadata": metadata,
            "parser": parser_used,
            "ocr_applied": ocr_applied,
        }

    except Exception as e:
        log.error("Parsing error for '%s': %s", filename, e, exc_info=True)
        raise HTTPException(status_code=500, detail=f"Parsing error: {e}")
    finally:
        if ocr_tmp_path and os.path.exists(ocr_tmp_path):
            os.unlink(ocr_tmp_path)
        if tmp_path and os.path.exists(tmp_path):
            os.unlink(tmp_path)


@app.get("/health")
def health():
    return {
        "status": "ok",
        "parser": ACTIVE_PARSER,
        "ocr_mode": DOCPARSER_OCR_ENABLED,
        "ocr_engine": detect_ocr_engine(),
    }
