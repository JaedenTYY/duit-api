from fastapi.testclient import TestClient
from main import app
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

def test_ocr_success():
    # Create a dummy image to test the endpoint
    img = Image.new('RGB', (100, 30), color = (255, 255, 255))
    img_byte_arr = io.BytesIO()
    img.save(img_byte_arr, format='JPEG')
    img_byte_arr.seek(0)
    
    response = client.post("/ocr", files={"file": ("test.jpg", img_byte_arr, "image/jpeg")})
    assert response.status_code == 200
    data = response.json()
    assert "text" in data
    assert "confidence" in data
    assert "provider" in data
