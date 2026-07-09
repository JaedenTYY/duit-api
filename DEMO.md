# Duit FYP Demo Guide

This guide explains how to spin up the entire Duit application (Frontend, Backend, and Databases) reliably for your Final Year Project demonstration.

The demo environment is intentionally configured with mock providers for external services (OCR, Gmail, Bank Statements, AI) to ensure a deterministic, fast, and fail-safe presentation without relying on external API rate limits or network stability.

## Prerequisites
- Docker & Docker Compose
- Java 21 & Gradle
- Node.js 20+

## 1. Start the Demo Environment

We have provided a unified startup script that will:
1. Boot PostgreSQL and Redis via Docker Compose.
2. Wait for the databases to become healthy.
3. Start the Spring Boot backend with all demo environment variables (`mock` providers).
4. Start the Vue 3 Vite frontend server.

Open your terminal and run:

```bash
cd duit-api
./scripts/start-demo.sh
```

*Note: This script runs the servers in the background and will pipe their logs to `app.log` and `frontend.log` respectively. The script will remain attached to your terminal.*

## 2. Seed the Demo Data

Once the environment says **"🎉 DEMO ENVIRONMENT IS FULLY RUNNING! 🎉"**, you need to populate the database with the Malaysian demo profile (which includes merchants, transactions, and anomalies).

Open a **new terminal tab** and run:

```bash
cd duit-api
./scripts/seed-demo.sh
```

You should see a `{"status":"success"}` response.

## 3. Run the Smoke Tests (Optional)

Before stepping into your FYP presentation, you can verify the entire flow works using Playwright E2E tests:

```bash
cd ../duit-web
npm run test:e2e
```

## 4. Stop the Environment

When you are done with the demo, simply go back to the terminal tab running `start-demo.sh` and press **`Ctrl+C`**. 

The script will cleanly catch the interrupt signal, kill the Java and Node processes, and gracefully stop the Docker containers.

Alternatively, if you closed the tab, you can manually stop everything by running:

```bash
cd duit-api
./scripts/stop-demo.sh
```

## 5. OCR Configuration Modes (For CP2 Hosting)

For the demonstration script, we default to `OCR_PROVIDER=mock`. If you want to process real images, you can enable the OCR Sidecar.

### 5.1 Using the Real OCR Sidecar
Duit includes a Python FastAPI sidecar that leverages Tesseract OCR by default (with optional Google Cloud Vision support). 

**Step 1: Start the OCR Sidecar**
```bash
cd duit-api
docker compose up -d ocr
```

**Step 2: Update your Backend configuration**
In your `.env` or run profile, ensure you set:
```bash
OCR_PROVIDER=sidecar
OCR_SERVICE_URL=http://localhost:8082
```
If you are running the backend inside docker as well, use `OCR_SERVICE_URL=http://ocr:8082`.

### 5.2 Manual Sidecar Testing
You can verify the OCR engine directly using cURL:
```bash
# Check health
curl http://localhost:8082/health

# Upload an image
curl -X POST http://localhost:8082/ocr \
  -H "accept: application/json" \
  -H "Content-Type: multipart/form-data" \
  -F "file=@/path/to/your/receipt.jpg"
```

### 5.3 Troubleshooting OCR
*   **Unsupported Media Type (HTTP 415):** The sidecar strictly only allows `image/jpeg`, `image/png`, and `image/webp`.
*   **Payload Too Large (HTTP 413):** Images are strictly capped at 10MB to prevent memory exhaustion.
*   **Google Vision Engine:** If you wish to use Google Cloud Vision instead of Tesseract, set the environment variable `OCR_ENGINE=google-vision` on the docker container and ensure Google credentials are bound to the container.
