#!/usr/bin/env bash

# Duit FYP Demo Startup Script
# Run from duit-api folder

# Ensure we are in duit-api directory
cd "$(dirname "$0")/.."

echo "======================================"
echo "🚀 Starting Duit Demo Environment..."
echo "======================================"

echo "📦 Starting PostgreSQL and Redis..."
docker compose up -d postgres redis

echo "⏳ Waiting for PostgreSQL to be ready..."
until docker exec duit-postgres pg_isready -U duit > /dev/null 2>&1; do
  sleep 1
done
echo "✅ PostgreSQL is ready!"

echo "⚙️ Starting Backend (Spring Boot)..."
export SPRING_PROFILES_ACTIVE="dev,demo"
: "${GOOGLE_APPLICATION_CREDENTIALS:?Configure Google Vision in your local environment first}"
: "${GEMINI_API_KEY:?Configure Gemini in your local environment first}"
export OCR_PROVIDER=google-vision AI_PROVIDER=gemini INSIGHT_AI_PROVIDER=gemini
export STATEMENT_PROVIDER=gemini
export GMAIL_PROVIDER="${GMAIL_PROVIDER:-disabled}"

./gradlew bootRun > app.log 2>&1 &
BACKEND_PID=$!

echo "⏳ Waiting for Backend to be healthy on port 8080..."
until curl -s http://localhost:8080/actuator/health | grep -q '"status":"UP"'; do
  if ! kill -0 $BACKEND_PID 2>/dev/null; then
    echo "❌ Backend failed to start. Check duit-api/app.log"
    exit 1
  fi
  sleep 2
done
echo "✅ Backend is healthy!"

echo "🖥️ Starting Frontend (Vite)..."
cd ../duit-web
npm run dev > frontend.log 2>&1 &
FRONTEND_PID=$!

echo "⏳ Waiting for Frontend to be reachable on port 5173..."
until curl -s http://localhost:5173 > /dev/null; do
  if ! kill -0 $FRONTEND_PID 2>/dev/null; then
    echo "❌ Frontend failed to start. Check duit-web/frontend.log"
    exit 1
  fi
  sleep 2
done
echo "✅ Frontend is ready!"

echo ""
echo "🎉 DEMO ENVIRONMENT IS FULLY RUNNING! 🎉"
echo "👉 Application URL: http://localhost:5173"
echo "👉 Backend API: http://localhost:8080"
echo ""
echo "Use an authorized synthetic account and create sample transactions through Duit."
echo ""
echo "Press Ctrl+C to stop all services."

trap "echo -e '\n🛑 Stopping services...'; kill -9 $BACKEND_PID 2>/dev/null; kill -9 $FRONTEND_PID 2>/dev/null; cd ../duit-api && docker compose stop postgres redis; echo '✅ All services stopped.'; exit 0" INT TERM
wait
