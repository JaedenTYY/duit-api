# python:3.11-slim-bookworm (build-only Python distribution)
FROM python:3.11-slim-bookworm@sha256:b18992999dbe963a45a8a4da40ac2b1975be1a776d939d098c647482bcad5cba AS python-dependencies

WORKDIR /build

COPY requirements.lock .
RUN pip install --require-hashes --no-cache-dir -r requirements.lock \
    && pip check \
    && python -m pip uninstall --yes jaraco.context wheel setuptools \
    && python -m pip uninstall --yes pip

# ubuntu:24.04
FROM ubuntu:24.04@sha256:562111b88caa79c71391c0c4d3c2114a7d5c35915c20561fd893cb1e07929e6b

ENV PATH="/usr/local/bin:${PATH}" \
    PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1

RUN apt-get update && apt-get install --yes --no-install-recommends \
    ca-certificates \
    libc-bin \
    libc6 \
    libgomp1 \
    login \
    passwd \
    tesseract-ocr \
    tesseract-ocr-eng \
    tesseract-ocr-msa \
    && dpkg --compare-versions "$(dpkg-query -W -f='${Version}' login)" ge '1:4.13+dfsg1-4ubuntu3.4' \
    && dpkg --compare-versions "$(dpkg-query -W -f='${Version}' passwd)" ge '1:4.13+dfsg1-4ubuntu3.4' \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system --gid 10002 ocr \
    && useradd --system --uid 10002 --gid ocr --home-dir /app --shell /usr/sbin/nologin ocr

WORKDIR /app

COPY --from=python-dependencies /usr/local /usr/local
COPY --chown=ocr:ocr main.py .

EXPOSE 8082

USER ocr

HEALTHCHECK --interval=15s --timeout=5s --start-period=30s --retries=5 \
    CMD python -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:8082/health', timeout=3).read()"

CMD ["uvicorn", "main:app", "--host", "0.0.0.0", "--port", "8082"]
