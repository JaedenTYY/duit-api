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

Production receipt extraction defaults to Google Cloud Vision OCR plus Gemini structured parsing:

```bash
JWT_SECRET=dev_jwt_secret_that_is_at_least_32_chars \
OCR_PROVIDER=google-vision \
GOOGLE_APPLICATION_CREDENTIALS=/absolute/path/to/google-service-account.json \
AI_PROVIDER=gemini \
GEMINI_API_KEY=your_gemini_api_key \
GEMINI_MODEL=gemini-2.5-flash \
APP_MOCK_AI=false \
./gradlew bootRun
```

Google Vision uses the official blocking SDK, and the API isolates that call on Reactor `boundedElastic` so WebFlux request threads are not blocked. Do not log or commit the service account JSON file.

Select the OCR provider with `OCR_PROVIDER=google-vision`, `OCR_PROVIDER=sidecar`, or `OCR_PROVIDER=mock`.
Select the AI provider with `AI_PROVIDER=gemini`, `AI_PROVIDER=mock`, `AI_PROVIDER=qwen`, or `AI_PROVIDER=claude`.
`APP_MOCK_AI=true` always forces mock mode, regardless of `AI_PROVIDER`.

Gemini can be configured with:

```bash
JWT_SECRET=dev_jwt_secret_that_is_at_least_32_chars \
AI_PROVIDER=gemini \
GEMINI_API_KEY=your_gemini_api_key \
GEMINI_BASE_URL=https://generativelanguage.googleapis.com \
GEMINI_MODEL=gemini-2.5-flash \
APP_MOCK_AI=false \
./gradlew bootRun
```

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
