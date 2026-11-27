from fastapi.testclient import TestClient
from main import app, resolve_preprocess_options
import main as ocr_main
import io
import pytest
from PIL import Image

client = TestClient(app)

@pytest.mark.parametrize("image_format,content_type", [("JPEG", "image/jpeg"), ("PNG", "image/png"), ("WEBP", "image/webp")])
def test_supported_image_decoding(image_format, content_type, monkeypatch):
    monkeypatch.setattr(ocr_main.pytesseract, "image_to_string", lambda *_args, **_kwargs: "Total 12.00")
    monkeypatch.setattr(ocr_main.pytesseract, "image_to_data", lambda *_args, **_kwargs: {"conf": ["90"]})
    image = io.BytesIO()
    Image.new("RGB", (40, 30), "white").save(image, format=image_format)

    response = client.post("/ocr?preprocess=full", files={"file": ("receipt", image.getvalue(), content_type)})

    assert response.status_code == 200
    assert response.json() == {"text": "Total 12.00", "confidence": 0.9, "provider": "tesseract"}

def test_malformed_image_returns_controlled_error():
    response = client.post("/ocr", files={"file": ("receipt.png", b"invalid image", "image/png")})
    assert response.status_code == 422
    assert response.json()["detail"] == "Invalid receipt image"

def test_oversized_upload_is_rejected_before_processing(monkeypatch):
    def unexpected_processing(*_args):
        pytest.fail("Oversized uploads must not reach the image decoder")

    monkeypatch.setattr(ocr_main, "process_with_tesseract", unexpected_processing)
    response = client.post("/ocr", files={"file": ("receipt.png", b"x" * (ocr_main.MAX_FILE_SIZE + 1), "image/png")})
    assert response.status_code == 413

def test_tesseract_timeout_returns_controlled_error(monkeypatch):
    def timeout(*_args, **_kwargs):
        raise RuntimeError("Tesseract process timeout")

    monkeypatch.setattr(ocr_main.pytesseract, "image_to_string", timeout)
    image = io.BytesIO()
    Image.new("RGB", (40, 30), "white").save(image, format="PNG")
    response = client.post("/ocr", files={"file": ("receipt.png", image.getvalue(), "image/png")})
    assert response.status_code == 500
    assert response.json()["detail"] == "Failed to process image"

def test_google_vision_rejects_missing_credentials_without_cloud_calls(monkeypatch):
    import google.auth
    from google.auth.exceptions import DefaultCredentialsError

    def missing_credentials(*_args, **_kwargs):
        raise DefaultCredentialsError("Synthetic missing credentials")

    monkeypatch.setattr(google.auth, "default", missing_credentials)
    monkeypatch.setattr(ocr_main, "OCR_ENGINE", "google-vision")
    image = io.BytesIO()
    Image.new("RGB", (40, 30), "white").save(image, format="PNG")
    response = client.post("/ocr", files={"file": ("receipt.png", image.getvalue(), "image/png")})
    assert response.status_code == 500
    assert response.json()["detail"] == "Failed to process image"

def test_health():
    response = client.get("/health")
    assert response.status_code == 200
    assert response.json()["status"] == "ok"

def test_ocr_unsupported_file():
    response = client.post("/ocr", files={"file": ("test.txt", b"hello", "text/plain")})
    assert response.status_code == 415

def test_ocr_success(monkeypatch):
    monkeypatch.setattr(
        ocr_main.pytesseract,
        "image_to_string",
        lambda *_args, **_kwargs: "Test receipt",
    )
    monkeypatch.setattr(
        ocr_main.pytesseract,
        "image_to_data",
        lambda *_args, **_kwargs: {"conf": ["92", "-1"]},
    )

    # Create a dummy image to test the endpoint
    img = Image.new('RGB', (100, 30), color = (255, 255, 255))
    img_byte_arr = io.BytesIO()
    img.save(img_byte_arr, format='JPEG')
    img_byte_arr.seek(0)
    
    response = client.post("/ocr?preprocess=none&psm=6", files={"file": ("test.jpg", img_byte_arr, "image/jpeg")})
    assert response.status_code == 200
    data = response.json()
    assert "text" in data
    assert "confidence" in data
    assert "provider" in data
    assert data["text"] == "Test receipt"
    assert data["confidence"] == 0.92

def test_preprocess_full_preset_enables_core_hardening_steps():
    options = resolve_preprocess_options("full")

    assert options.grayscale is True
    assert options.adaptive_threshold is True
    assert options.deskew is True
    assert options.upscale is True
    assert options.denoise is False

def test_preprocess_query_overrides_preset_steps():
    options = resolve_preprocess_options(
        "minimal",
        adaptive_threshold=True,
        deskew=True,
        denoise=True,
    )

    assert options.grayscale is True
    assert options.adaptive_threshold is True
    assert options.deskew is True
    assert options.upscale is True
    assert options.denoise is True

def test_provider_failure_log_does_not_include_provider_error_body(monkeypatch, caplog):
    sensitive_provider_body = "provider-body-with-account@example.test"

    def fail_ocr(*_args, **_kwargs):
        raise RuntimeError(sensitive_provider_body)

    monkeypatch.setattr(ocr_main, "process_with_tesseract", fail_ocr)
    img = Image.new("RGB", (100, 30), color=(255, 255, 255))
    image_bytes = io.BytesIO()
    img.save(image_bytes, format="JPEG")
    image_bytes.seek(0)

    response = client.post(
        "/ocr?preprocess=none",
        files={"file": ("receipt.jpg", image_bytes, "image/jpeg")},
    )

    assert response.status_code == 500
    assert sensitive_provider_body not in caplog.text


def test_malformed_image_rejected():
    response = client.post("/ocr", files={"file": ("bad.jpg", b"not-image", "image/jpeg")})
    assert response.status_code == 422
    assert "not-image" not in response.text


def test_upload_size_bound(monkeypatch):
    monkeypatch.setattr(ocr_main, "MAX_FILE_SIZE", 16)
    response = client.post("/ocr", files={"file": ("large.jpg", b"x" * 17, "image/jpeg")})
    assert response.status_code == 413


def test_blank_ocr_remains_reviewable_failure(monkeypatch):
    monkeypatch.setattr(ocr_main, "process_with_tesseract", lambda *_: ocr_main.OcrResponse(text=" ", confidence=0, provider="tesseract"))
    output = io.BytesIO()
    Image.new("RGB", (2, 2)).save(output, "PNG")
    response = client.post("/ocr", files={"file": ("receipt.png", output.getvalue(), "image/png")})
    assert response.status_code == 422


def test_image_pixel_bound(monkeypatch):
    monkeypatch.setattr(ocr_main, "MAX_IMAGE_PIXELS", 3)
    output = io.BytesIO()
    Image.new("RGB", (2, 2)).save(output, "PNG")
    response = client.post("/ocr", files={"file": ("receipt.png", output.getvalue(), "image/png")})
    assert response.status_code == 422


def test_selected_vision_requires_credentials_at_startup_without_live_request():
    import os
    import subprocess
    import sys
    from pathlib import Path
    result = subprocess.run(
        [sys.executable, "-c", "import main"],
        cwd=Path(ocr_main.__file__).parent,
        env={**os.environ, "OCR_ENGINE": "google-vision", "GOOGLE_APPLICATION_CREDENTIALS": "/nonexistent/duit-test-credentials.json"},
        capture_output=True,
        text=True,
        timeout=30,
    )
    assert result.returncode != 0
    assert "Google Vision sidecar credentials are unavailable or invalid" in result.stderr
