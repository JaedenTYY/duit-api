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

Create synthetic transactions through the application using an authorized demo account.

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

## 5. Receipt OCR and Gmail

Use Google Vision and Gemini with operator-configured credentials. Gmail may be
disabled for a local demonstration or connected via Google OAuth using a synthetic
test mailbox. Use synthetic data for the demo and keep provider secrets private.
