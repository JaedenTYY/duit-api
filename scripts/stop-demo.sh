#!/usr/bin/env bash

# Duit FYP Demo Stop Script
# Run from duit-api folder

cd "$(dirname "$0")/.."

echo "🛑 Stopping Duit Demo Environment..."

# Kill backend (gradle/java) on 8080
if lsof -i :8080 > /dev/null; then
    lsof -i :8080 | awk 'NR!=1 {print $2}' | xargs -r kill -9
    echo "✅ Backend stopped"
else
    echo "⚠️ Backend not running"
fi

# Kill frontend (node/vite) on 5173
if lsof -i :5173 > /dev/null; then
    lsof -i :5173 | awk 'NR!=1 {print $2}' | xargs -r kill -9
    echo "✅ Frontend stopped"
else
    echo "⚠️ Frontend not running"
fi

# Stop docker
docker compose stop postgres redis
echo "✅ Docker containers stopped"
