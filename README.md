# duit-api

## Local credentials

For local development, copy `credentials.example.json` to `credentials.json` and edit the values there.
`credentials.json` is gitignored and loaded automatically when the app starts.

```bash
cp credentials.example.json credentials.json
./gradlew bootRun
```

You can use a different file path with `CREDENTIALS_FILE=/path/to/credentials.json ./gradlew bootRun`.

## Development mock receipt extraction

Set `APP_MOCK_AI=true` when running the API locally to bypass OCR/AI receipt extraction for development.

In mock mode, `POST /bills/from-receipt` still requires the normal multipart `file` upload, but returns a realistic fixed bill for `Drip & Brew Cafe` so the frontend bill-splitting flow can be tested without a Claude/Gemini subscription.

Examples:

```bash
JWT_SECRET=dev_jwt_secret_that_is_at_least_32_chars \
APP_MOCK_AI=true \
./gradlew bootRun
```

The `local` Spring profile also enables mock AI by default:

```bash
SPRING_PROFILES_ACTIVE=local ./gradlew bootRun
```

## AI receipt extraction providers

Select the provider with `AI_PROVIDER=mock`, `AI_PROVIDER=qwen`, or `AI_PROVIDER=claude`.
`APP_MOCK_AI=true` always forces mock mode, regardless of `AI_PROVIDER`.

Qwen uses its OpenAI-compatible chat completions API:

```bash
JWT_SECRET=dev_jwt_secret_that_is_at_least_32_chars \
AI_PROVIDER=qwen \
QWEN_API_KEY=your_qwen_api_key \
QWEN_BASE_URL=https://dashscope-intl.aliyuncs.com/compatible-mode/v1 \
QWEN_MODEL=qwen-plus \
APP_MOCK_AI=false \
./gradlew bootRun
```

Claude can be enabled with:

```bash
JWT_SECRET=dev_jwt_secret_that_is_at_least_32_chars \
AI_PROVIDER=claude \
CLAUDE_API_KEY=your_claude_api_key \
CLAUDE_MODEL=claude-sonnet-4-20250514 \
APP_MOCK_AI=false \
./gradlew bootRun
```
