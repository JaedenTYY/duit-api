from __future__ import annotations

import os
import io
import logging
import math
from starlette.concurrency import run_in_threadpool
from typing import Literal, Optional

import cv2
import numpy as np
from fastapi import FastAPI, UploadFile, File, HTTPException, Query, status
from pydantic import BaseModel
from PIL import Image
import pytesseract

logging.basicConfig(level=logging.INFO)
logger = logging.getLogger("ocr-service")

app = FastAPI(title="Duit OCR Sidecar")

MAX_FILE_SIZE = 10 * 1024 * 1024  # 10 MB
MAX_IMAGE_PIXELS = 16_000_000
Image.MAX_IMAGE_PIXELS = MAX_IMAGE_PIXELS
ALLOWED_CONTENT_TYPES = {"image/jpeg", "image/png", "image/webp"}

OCR_ENGINE = os.getenv("OCR_ENGINE", "tesseract").strip().lower()
if OCR_ENGINE not in {"tesseract", "google-vision"}:
    raise ValueError("Unsupported OCR_ENGINE")
VISION_CREDENTIALS = None
if OCR_ENGINE == "google-vision":
    try:
        from google.oauth2 import service_account
        VISION_CREDENTIALS = service_account.Credentials.from_service_account_file(
            os.getenv("GOOGLE_APPLICATION_CREDENTIALS", "")
        )
    except Exception:
        raise ValueError("Google Vision sidecar credentials are unavailable or invalid") from None
TESSERACT_LANG = os.getenv("TESSERACT_LANG", "eng")
DEFAULT_TESSERACT_PSM = int(os.getenv("TESSERACT_PSM", "4"))
DEFAULT_TESSERACT_OEM = int(os.getenv("TESSERACT_OEM", "3"))
MIN_SHORT_EDGE_PX = int(os.getenv("OCR_MIN_SHORT_EDGE_PX", "1000"))
DESKEW_MIN_ANGLE_DEGREES = float(os.getenv("OCR_DESKEW_MIN_ANGLE_DEGREES", "2.0"))

PreprocessMode = Literal["none", "minimal", "full"]

class OcrResponse(BaseModel):
    text: str
    confidence: float
    provider: str

class PreprocessOptions(BaseModel):
    grayscale: bool
    adaptive_threshold: bool
    deskew: bool
    upscale: bool
    denoise: bool

@app.get("/health")
def health():
    return {"status": "ok", "engine": OCR_ENGINE}

@app.post("/ocr", response_model=OcrResponse)
async def perform_ocr(
    file: UploadFile = File(...),
    preprocess: PreprocessMode = Query("full"),
    grayscale: Optional[bool] = Query(None),
    adaptive_threshold: Optional[bool] = Query(None),
    deskew: Optional[bool] = Query(None),
    upscale: Optional[bool] = Query(None),
    denoise: Optional[bool] = Query(None),
    psm: int = Query(DEFAULT_TESSERACT_PSM, ge=3, le=13),
):
    if file.content_type not in ALLOWED_CONTENT_TYPES:
        raise HTTPException(
            status_code=status.HTTP_415_UNSUPPORTED_MEDIA_TYPE,
            detail=f"Unsupported file type: {file.content_type}"
        )
    
    contents = await file.read(MAX_FILE_SIZE + 1)
    if len(contents) > MAX_FILE_SIZE:
        raise HTTPException(
            status_code=status.HTTP_413_REQUEST_ENTITY_TOO_LARGE,
            detail="File too large. Max size is 10MB."
        )
        
    options = resolve_preprocess_options(
        preprocess=preprocess,
        grayscale=grayscale,
        adaptive_threshold=adaptive_threshold,
        deskew=deskew,
        upscale=upscale,
        denoise=denoise,
    )

    logger.info(
        "Received OCR request. size=%s bytes, engine=%s, preprocess=%s, options=%s, psm=%s",
        len(contents),
        OCR_ENGINE,
        preprocess,
        options.model_dump(),
        psm,
    )

    try:
        await run_in_threadpool(validate_image, contents)
        if OCR_ENGINE == "google-vision":
            result = await run_in_threadpool(process_with_google_vision, contents)
        else:
            result = await run_in_threadpool(process_with_tesseract, contents, options, psm)
        if not result.text.strip():
            raise HTTPException(status_code=422, detail="No readable text detected")
        if len(result.text) > 12000 or not math.isfinite(result.confidence) or not 0 <= result.confidence <= 1:
            raise RuntimeError("Invalid OCR output")
        return result
    except HTTPException:
        raise
    except Exception:
        logger.error("OCR processing failed engine=%s reason=provider_error", OCR_ENGINE)
        raise HTTPException(
            status_code=status.HTTP_500_INTERNAL_SERVER_ERROR,
            detail="Failed to process image"
        )

def validate_image(contents: bytes):
    try:
        with Image.open(io.BytesIO(contents)) as image:
            if image.width * image.height > MAX_IMAGE_PIXELS:
                raise ValueError("Image too large")
            image.verify()
    except Exception:
        raise HTTPException(status_code=422, detail="Invalid receipt image")

def resolve_preprocess_options(
    preprocess: PreprocessMode,
    grayscale: Optional[bool] = None,
    adaptive_threshold: Optional[bool] = None,
    deskew: Optional[bool] = None,
    upscale: Optional[bool] = None,
    denoise: Optional[bool] = None,
) -> PreprocessOptions:
    presets = {
        "none": PreprocessOptions(
            grayscale=False,
            adaptive_threshold=False,
            deskew=False,
            upscale=False,
            denoise=False,
        ),
        "minimal": PreprocessOptions(
            grayscale=True,
            adaptive_threshold=False,
            deskew=False,
            upscale=True,
            denoise=False,
        ),
        "full": PreprocessOptions(
            grayscale=True,
            adaptive_threshold=True,
            deskew=True,
            upscale=True,
            denoise=False,
        ),
    }

    options = presets[preprocess].model_copy()
    overrides = {
        "grayscale": grayscale,
        "adaptive_threshold": adaptive_threshold,
        "deskew": deskew,
        "upscale": upscale,
        "denoise": denoise,
    }
    for field_name, value in overrides.items():
        if value is not None:
            setattr(options, field_name, value)
    return options

def process_with_tesseract(contents: bytes, options: PreprocessOptions, psm: int) -> OcrResponse:
    try:
        image = Image.open(io.BytesIO(contents))
        processed_image = preprocess_image(image, options)
        config = f"--oem {DEFAULT_TESSERACT_OEM} --psm {psm}"
        text = pytesseract.image_to_string(processed_image, lang=TESSERACT_LANG, config=config, timeout=10)
        
        data = pytesseract.image_to_data(
            processed_image,
            lang=TESSERACT_LANG,
            config=config,
            output_type=pytesseract.Output.DICT,
            timeout=10,
        )
        confidences = [float(conf) for conf in data['conf'] if str(conf) != '-1']
        avg_confidence = sum(confidences) / len(confidences) if confidences else 0.0
        
        return OcrResponse(
            text=text.strip(),
            confidence=round(avg_confidence / 100.0, 2),
            provider="tesseract"
        )
    except Exception:
        logger.error("Tesseract processing failed reason=engine_error")
        raise

def preprocess_image(image: Image.Image, options: PreprocessOptions) -> Image.Image:
    image_array = np.array(image.convert("RGB"))

    if options.grayscale or options.adaptive_threshold or options.denoise:
        image_array = cv2.cvtColor(image_array, cv2.COLOR_RGB2GRAY)

    if options.upscale:
        image_array = upscale_if_needed(image_array)

    if options.denoise:
        image_array = cv2.fastNlMeansDenoising(image_array, None, h=10, templateWindowSize=7, searchWindowSize=21)

    if options.adaptive_threshold:
        grayscale_image = image_array if len(image_array.shape) == 2 else cv2.cvtColor(image_array, cv2.COLOR_RGB2GRAY)
        image_array = cv2.adaptiveThreshold(
            grayscale_image,
            255,
            cv2.ADAPTIVE_THRESH_GAUSSIAN_C,
            cv2.THRESH_BINARY,
            31,
            11,
        )

    if options.deskew:
        image_array = deskew_image(image_array)

    return Image.fromarray(image_array)

def upscale_if_needed(image_array: np.ndarray) -> np.ndarray:
    height, width = image_array.shape[:2]
    short_edge = min(height, width)
    if short_edge >= MIN_SHORT_EDGE_PX:
        return image_array

    scale = MIN_SHORT_EDGE_PX / short_edge
    target_size = (int(width * scale), int(height * scale))
    if target_size[0] * target_size[1] > MAX_IMAGE_PIXELS:
        raise ValueError("Upscaled image exceeds limit")
    return cv2.resize(image_array, target_size, interpolation=cv2.INTER_CUBIC)

def deskew_image(image_array: np.ndarray) -> np.ndarray:
    grayscale_image = image_array if len(image_array.shape) == 2 else cv2.cvtColor(image_array, cv2.COLOR_RGB2GRAY)
    non_background_points = cv2.findNonZero(cv2.bitwise_not(grayscale_image))
    if non_background_points is None:
        return image_array

    angle = cv2.minAreaRect(non_background_points)[-1]
    if angle < -45:
        angle = 90 + angle
    elif angle > 45:
        angle = angle - 90

    if abs(angle) < DESKEW_MIN_ANGLE_DEGREES:
        return image_array

    height, width = image_array.shape[:2]
    center = (width // 2, height // 2)
    rotation_matrix = cv2.getRotationMatrix2D(center, angle, 1.0)
    return cv2.warpAffine(
        image_array,
        rotation_matrix,
        (width, height),
        flags=cv2.INTER_CUBIC,
        borderMode=cv2.BORDER_REPLICATE,
    )

def process_with_google_vision(contents: bytes) -> OcrResponse:
    try:
        from google.cloud import vision
        client = vision.ImageAnnotatorClient(credentials=VISION_CREDENTIALS)
        image = vision.Image(content=contents)
        try:
            response = client.document_text_detection(image=image, timeout=20, retry=None)
        finally:
            client.transport.close()
        
        if response.error.message:
            raise RuntimeError("Google Vision returned an OCR error")
            
        texts = response.text_annotations
        if not texts:
            return OcrResponse(text="", confidence=0.0, provider="google-vision")
            
        full_text = texts[0].description
        
        confidence = 0.0
        if response.full_text_annotation and response.full_text_annotation.pages:
            confidence = response.full_text_annotation.pages[0].confidence
            
        return OcrResponse(
            text=full_text.strip(),
            confidence=round(confidence, 2),
            provider="google-vision"
        )
    except Exception:
        logger.error("Google Vision processing failed reason=provider_error")
        raise
