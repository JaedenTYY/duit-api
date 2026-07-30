# python:3.11-slim
FROM python:3.11-slim@sha256:db3ff2e1800a8581e2c48a27c3995339d47bdf046da21c7627accd3d51053a93

RUN apt-get update && apt-get install --yes --no-install-recommends \
    tesseract-ocr \
    tesseract-ocr-eng \
    tesseract-ocr-msa \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system --gid 10002 ocr \
    && useradd --system --uid 10002 --gid ocr --home-dir /app --shell /usr/sbin/nologin ocr

WORKDIR /app

COPY requirements.lock .
RUN pip install --require-hashes --no-cache-dir -r requirements.lock \
    && pip check

COPY --chown=ocr:ocr main.py .

EXPOSE 8082

USER ocr

HEALTHCHECK --interval=15s --timeout=5s --start-period=30s --retries=5 \
    CMD python -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:8082/health', timeout=3).read()"

CMD ["uvicorn", "main:app", "--host", "0.0.0.0", "--port", "8082"]
