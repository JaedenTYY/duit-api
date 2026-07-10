#!/usr/bin/env bash

# Duit FYP Demo Seed Script

echo "🌱 Seeding Duit Demo Database..."
RESPONSE=$(curl -s -X POST http://localhost:8080/api/demo/seed)

if echo "$RESPONSE" | grep -q "success"; then
    echo "✅ Seed successful!"
    echo "Details: $RESPONSE"
else
    echo "❌ Seed failed or returned unexpected response:"
    echo "$RESPONSE"
fi
