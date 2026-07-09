import os
import io
import logging
from fastapi import FastAPI, UploadFile, File, HTTPException, status
from pydantic import BaseModel
from PIL import Image
import pytesseract

logging.basicConfig(level=logging.INFO)
logger = logging.getLogger("ocr-service")

app = FastAPI(title="Duit OCR Sidecar")

MAX_FILE_SIZE = 10 * 1024 * 1024  # 10 MB
ALLOWED_CONTENT_TYPES = {"image/jpeg", "image/png", "image/webp"}

OCR_ENGINE = os.getenv("OCR_ENGINE", "tesseract").lower()

class OcrResponse(BaseModel):
    text: str
    confidence: float
    provider: str

@app.get("/health")
def health():
    return {"status": "ok", "engine": OCR_ENGINE}

@app.post("/ocr", response_model=OcrResponse)
async def perform_ocr(file: UploadFile = File(...)):
    if file.content_type not in ALLOWED_CONTENT_TYPES:
        raise HTTPException(
            status_code=status.HTTP_415_UNSUPPORTED_MEDIA_TYPE,
            detail=f"Unsupported file type: {file.content_type}"
        )
    
    contents = await file.read()
    if len(contents) > MAX_FILE_SIZE:
        raise HTTPException(
            status_code=status.HTTP_413_REQUEST_ENTITY_TOO_LARGE,
            detail="File too large. Max size is 10MB."
        )
        
    logger.info(f"Received OCR request. size={len(contents)} bytes, engine={OCR_ENGINE}")

    try:
        if OCR_ENGINE == "google-vision":
            return process_with_google_vision(contents)
        else:
            return process_with_tesseract(contents)
    except Exception as e:
        logger.error(f"OCR processing failed: {str(e)}")
        raise HTTPException(
            status_code=status.HTTP_500_INTERNAL_SERVER_ERROR,
            detail="Failed to process image"
        )

def process_with_tesseract(contents: bytes) -> OcrResponse:
    try:
        image = Image.open(io.BytesIO(contents))
        text = pytesseract.image_to_string(image)
        
        data = pytesseract.image_to_data(image, output_type=pytesseract.Output.DICT)
        confidences = [int(conf) for conf in data['conf'] if str(conf) != '-1']
        avg_confidence = sum(confidences) / len(confidences) if confidences else 0.0
        
        return OcrResponse(
            text=text.strip(),
            confidence=round(avg_confidence / 100.0, 2),
            provider="tesseract"
        )
    except Exception as e:
        logger.error(f"Tesseract error: {str(e)}")
        raise

def process_with_google_vision(contents: bytes) -> OcrResponse:
    try:
        from google.cloud import vision
        client = vision.ImageAnnotatorClient()
        image = vision.Image(content=contents)
        response = client.document_text_detection(image=image)
        
        if response.error.message:
            raise Exception(response.error.message)
            
        texts = response.text_annotations
        if not texts:
            return OcrResponse(text="", confidence=0.0, provider="google-vision")
            
        full_text = texts[0].description
        
        confidence = 0.95
        if response.full_text_annotation and response.full_text_annotation.pages:
            confidence = response.full_text_annotation.pages[0].confidence
            
        return OcrResponse(
            text=full_text.strip(),
            confidence=round(confidence, 2),
            provider="google-vision"
        )
    except Exception as e:
        logger.error(f"Google Vision error: {str(e)}")
        raise
