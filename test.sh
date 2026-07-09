#!/bin/bash
TOKEN=$(curl -s -X POST http://localhost:8080/auth/register \
  -H "Content-Type: application/json" \
  -d '{"email":"test2@example.com","password":"password123","fullName":"Test User"}' | jq -r .data.token)

echo "Token: $TOKEN"

curl -s -X POST http://localhost:8080/bills/from-receipt \
  -H "Authorization: Bearer $TOKEN" \
  -F "file=@src/test/resources/sample_receipt.jpg" -v
