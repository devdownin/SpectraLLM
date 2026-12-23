"""
Unit tests for the docparser service: Markdown cleaning + the /parse HTTP contract.

The native PDF libraries are stubbed (see conftest) so these run offline and fast.
"""
import importlib
import io
import os
import sys
import types

import pytest


# ── clean_markdown ────────────────────────────────────────────────────────────

def test_clean_markdown_strips_dotted_lines(app_module):
    text = "Real line\n..........\nAnother line"
    out = app_module.clean_markdown(text)
    assert ".........." not in out
    assert "Real line" in out
    assert "Another line" in out


def test_clean_markdown_strips_page_headers(app_module):
    out = app_module.clean_markdown("Intro\nPage 3 / 47\nBody")
    assert "Page 3 / 47" not in out
    assert "Intro" in out and "Body" in out


def test_clean_markdown_collapses_blank_runs(app_module):
    out = app_module.clean_markdown("A\n\n\n\n\nB")
    # Runs of 3+ newlines are reduced to exactly two.
    assert "\n\n\n" not in out
    assert "A\n\nB" == out


def test_clean_markdown_keeps_normal_text(app_module):
    text = "# Heading\n\nA paragraph with real content."
    assert app_module.clean_markdown(text) == text


def test_clean_markdown_preserves_numeric_facts_by_default(app_module):
    text = "Montant total\n2500\nEUR\nAnnée\n2026\nQuantité\n42\nRéférence\n12345"
    assert app_module.clean_markdown(text) == text


def test_bare_page_number_stripping_requires_explicit_opt_in(app_module, monkeypatch):
    monkeypatch.setenv("DOCPARSER_STRIP_PAGE_NUMBERS", "true")
    module = importlib.reload(app_module)
    text = "Intro\n42\n2026\n12345\nBody"
    assert module.clean_markdown(text) == "Intro\n12345\nBody"


# ── /parse validation ─────────────────────────────────────────────────────────

def test_parse_rejects_non_pdf(client):
    resp = client.post(
        "/parse",
        files={"file": ("notes.txt", io.BytesIO(b"hello"), "text/plain")},
    )
    assert resp.status_code == 400
    assert "Unsupported file type" in resp.json()["detail"]


def test_parse_rejects_empty_file(client):
    resp = client.post(
        "/parse",
        files={"file": ("empty.pdf", io.BytesIO(b""), "application/pdf")},
    )
    assert resp.status_code == 400
    assert "Empty file" in resp.json()["detail"]


# ── /parse success path (stubbed engine) ──────────────────────────────────────

def test_parse_returns_cleaned_markdown_and_metadata(client):
    resp = client.post(
        "/parse",
        files={"file": ("doc.pdf", io.BytesIO(b"%PDF-1.4 fake"), "application/pdf")},
    )
    assert resp.status_code == 200
    body = resp.json()

    # Cleaned text: real content kept, artefacts removed.
    assert "Real content line." in body["text"]
    assert "........" not in body["text"]
    assert "Page 2 / 47" not in body["text"]
    assert "42" in body["text"].splitlines()

    assert body["page_count"] == 3
    assert body["parser"] == "pymupdf4llm"
    # Empty metadata values are dropped; present ones are kept.
    assert body["metadata"]["title"] == "Sample"
    assert "subject" not in body["metadata"]


def test_health_reports_active_parser(client):
    resp = client.get("/health")
    assert resp.status_code == 200
    body = resp.json()
    assert body["status"] == "ok"
    assert body["parser"] == "pymupdf4llm"
    assert "ocr_mode" in body
    assert "ocr_engine" in body


# ── Upstream OCR for scanned PDFs ────────────────────────────────────────────

def test_needs_ocr_detects_low_text_density(app_module):
    assert app_module.needs_ocr("   ", page_count=3) is True
    assert app_module.needs_ocr("Short scan", page_count=3) is True
    assert app_module.needs_ocr("A" * 200, page_count=3) is False
    assert app_module.needs_ocr("", page_count=0) is False


def test_parse_runs_upstream_ocrmypdf_for_scanned_pdf(app_module, client, monkeypatch, tmp_path):
    ocr_pdf = tmp_path / "ocr-out.pdf"
    ocr_pdf.write_bytes(b"%PDF-1.4 ocr")

    calls = {"n": 0}

    def fake_to_markdown(path):
        calls["n"] += 1
        if str(path) == str(ocr_pdf):
            return "# Scanned Report\n\nExtracted text from upstream OCR pass."
        return "   "

    monkeypatch.setattr(app_module.pymupdf4llm, "to_markdown", fake_to_markdown)
    monkeypatch.setattr(app_module, "detect_ocr_engine", lambda: "ocrmypdf")
    monkeypatch.setattr(app_module, "_run_ocrmypdf", lambda _in, _lang: str(ocr_pdf))

    resp = client.post(
        "/parse",
        files={"file": ("scan.pdf", io.BytesIO(b"%PDF-1.4 scan"), "application/pdf")},
    )
    assert resp.status_code == 200
    body = resp.json()
    assert body["ocr_applied"] is True
    assert body["parser"] == "pymupdf4llm+ocr"
    assert "Extracted text from upstream OCR pass." in body["text"]
    assert calls["n"] == 2


def test_parse_falls_back_gracefully_when_ocr_disabled_or_missing(app_module, client, monkeypatch):
    monkeypatch.setattr(app_module.pymupdf4llm, "to_markdown", lambda _path: "")
    monkeypatch.setattr(app_module, "detect_ocr_engine", lambda: None)

    resp = client.post(
        "/parse",
        files={"file": ("scan.pdf", io.BytesIO(b"%PDF-1.4 scan"), "application/pdf")},
    )
    assert resp.status_code == 200
    body = resp.json()
    assert body["ocr_applied"] is False
    assert body["parser"] == "pymupdf4llm"


def _parse_scan(client):
    resp = client.post(
        "/parse",
        files={"file": ("scan.pdf", io.BytesIO(b"%PDF-1.4 scan"), "application/pdf")},
    )
    assert resp.status_code == 200
    return resp.json()


def test_detect_ocr_engine_prefers_ocrmypdf_then_pytesseract(app_module, monkeypatch):
    installed = {"ocrmypdf", "tesseract"}
    monkeypatch.setattr(app_module.shutil, "which", lambda name: name if name in installed else None)
    monkeypatch.setattr(app_module.importlib.util, "find_spec", lambda _name: object())
    assert app_module.detect_ocr_engine() == "ocrmypdf"

    installed.discard("ocrmypdf")
    assert app_module.detect_ocr_engine() == "pytesseract"

    # The tesseract binary alone is not usable without its Python binding.
    monkeypatch.setattr(app_module.importlib.util, "find_spec", lambda _name: None)
    assert app_module.detect_ocr_engine() is None


def test_run_ocrmypdf_returns_the_searchable_copy(app_module, monkeypatch):
    seen = {}

    def fake_run(cmd, **kwargs):
        seen["cmd"], seen["kwargs"] = cmd, kwargs

    monkeypatch.setattr(app_module.subprocess, "run", fake_run)
    out = app_module._run_ocrmypdf("in.pdf", "fra+eng")
    try:
        assert seen["cmd"][-2:] == ["in.pdf", out]
        assert "--skip-text" in seen["cmd"] and "fra+eng" in seen["cmd"]
        assert seen["kwargs"]["check"] is True
        assert seen["kwargs"]["timeout"] == app_module.DOCPARSER_OCR_TIMEOUT_SECONDS
    finally:
        os.unlink(out)


def test_run_ocrmypdf_removes_its_output_when_it_fails(app_module, monkeypatch):
    outputs = []

    def failing_run(cmd, **_kwargs):
        outputs.append(cmd[-1])
        assert os.path.exists(cmd[-1])
        raise app_module.subprocess.CalledProcessError(1, cmd)

    monkeypatch.setattr(app_module.subprocess, "run", failing_run)
    with pytest.raises(app_module.subprocess.CalledProcessError):
        app_module._run_ocrmypdf("in.pdf", "fra")
    assert not os.path.exists(outputs[0])


def test_parse_keeps_the_original_text_when_ocrmypdf_fails(app_module, client, monkeypatch):
    def boom(_path, _languages):
        raise RuntimeError("ocrmypdf crashed")

    monkeypatch.setattr(app_module.pymupdf4llm, "to_markdown", lambda _path: "mince")
    monkeypatch.setattr(app_module, "detect_ocr_engine", lambda: "ocrmypdf")
    monkeypatch.setattr(app_module, "_run_ocrmypdf", boom)

    body = _parse_scan(client)
    assert body["text"] == "mince"
    assert body["ocr_applied"] is False


def test_parse_uses_pytesseract_page_by_page(app_module, client, monkeypatch):
    pages = iter(["Première page numérisée", "  ", "Troisième page numérisée"])

    class Page:
        def get_pixmap(self, dpi):
            return types.SimpleNamespace(tobytes=lambda _fmt: b"png")

    class Doc:
        metadata = {}

        def __len__(self):
            return 3

        def __iter__(self):
            return iter([Page(), Page(), Page()])

        def close(self):
            pass

    image = types.ModuleType("PIL.Image")
    image.open = lambda stream: stream
    pil = types.ModuleType("PIL")
    pil.Image = image
    tesseract = types.ModuleType("pytesseract")
    tesseract.image_to_string = lambda _img, lang: next(pages)
    monkeypatch.setitem(sys.modules, "PIL", pil)
    monkeypatch.setitem(sys.modules, "PIL.Image", image)
    monkeypatch.setitem(sys.modules, "pytesseract", tesseract)
    monkeypatch.setattr(app_module.pymupdf, "open", lambda _path: Doc())
    monkeypatch.setattr(app_module.pymupdf4llm, "to_markdown", lambda _path: "")
    monkeypatch.setattr(app_module, "detect_ocr_engine", lambda: "pytesseract")

    body = _parse_scan(client)
    assert body["text"] == "Première page numérisée\n\nTroisième page numérisée"
    assert body["parser"] == "pytesseract-ocr"
    assert body["ocr_applied"] is True


def test_parse_keeps_the_original_text_when_pytesseract_fails(app_module, client, monkeypatch):
    def boom(_path, _languages):
        raise RuntimeError("missing language data")

    monkeypatch.setattr(app_module.pymupdf4llm, "to_markdown", lambda _path: "mince")
    monkeypatch.setattr(app_module, "detect_ocr_engine", lambda: "pytesseract")
    monkeypatch.setattr(app_module, "_run_pytesseract_ocr", boom)

    body = _parse_scan(client)
    assert body["text"] == "mince"
    assert body["ocr_applied"] is False


def test_docling_failure_falls_back_to_pymupdf4llm(app_module, monkeypatch):
    class Converter:
        def __init__(self, fail):
            self.fail = fail

        def convert(self, _path):
            if self.fail:
                raise RuntimeError("docling crashed")
            document = types.SimpleNamespace(export_to_markdown=lambda: "# Docling")
            return types.SimpleNamespace(document=document)

    monkeypatch.setattr(app_module, "USE_DOCLING", True)
    monkeypatch.setattr(app_module, "_docling_converter", Converter(fail=False), raising=False)
    assert app_module._extract_markdown("in.pdf", "in.pdf") == ("# Docling", "docling")

    monkeypatch.setattr(app_module, "_docling_converter", Converter(fail=True))
    monkeypatch.setattr(app_module.pymupdf4llm, "to_markdown", lambda _path: "texte")
    assert app_module._extract_markdown("in.pdf", "in.pdf") == ("texte", "pymupdf4llm-fallback")
