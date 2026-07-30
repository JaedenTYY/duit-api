from fastapi.testclient import TestClient
from main import app, resolve_preprocess_options
import main as ocr_main
import io
from PIL import Image

client = TestClient(app)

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
