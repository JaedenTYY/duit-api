# Azure production deployment

This runbook deploys `duit-api` to one Ubuntu 24.04 x64 VM with Docker
Compose, and deploys `duit-web` separately to Azure Static Web Apps. It does
not provision Azure resources.

## Target architecture and security boundary

- VM: Ubuntu Server 24.04 LTS x64, `Standard_B2als_v2` (2 vCPU, 4 GiB RAM),
  30 GiB Standard SSD.
- Azure NSG inbound rules: TCP 22 from an administrator source range, and TCP
  80/443 from the internet. Deny other unsolicited inbound traffic.
- Caddy is the only internet-facing container and terminates HTTPS.
- The API is additionally bound to `127.0.0.1:8080` for VM health checks and
  SSH tunnels. It is not reachable through the VM's public interface.
- PostgreSQL, Redis, and optional OCR have no host port mappings. They
  communicate over the `duit-private` Docker bridge.
- PostgreSQL data, Redis AOF data, uploaded profile assets, and Caddy
  certificate state use named volumes.

Never add NSG or host-firewall rules for 8080, 5432, 6379, 8082, or 8083.
Docker-published ports can bypass some host firewall arrangements, so the
Compose file intentionally publishes none of those ports publicly.

## 1. Create and secure the VM

Create the VM with SSH public-key authentication. Do not enable password SSH
authentication. Configure inbound NSG rules:

| Priority | Source | Protocol | Destination port | Action |
| --- | --- | --- | --- | --- |
| 100 | Your administrator IP/CIDR | TCP | 22 | Allow |
| 110 | Internet | TCP | 80 | Allow |
| 120 | Internet | TCP | 443 | Allow |
| Default | Any | Any | Any | Deny |

Use distinct rules for 80 and 443 if your Azure UI does not accept a
comma-separated destination list. Ports 80 and 443 are needed for normal HTTPS
traffic and Caddy's ACME certificate flow.

Connect:

```bash
ssh azureuser@VM_PUBLIC_IP
```

## 2. Install Docker Engine and Compose

Use Docker's official Ubuntu repository, not the older Ubuntu `docker.io`
package:

```bash
sudo apt update
sudo apt install -y ca-certificates curl
sudo install -m 0755 -d /etc/apt/keyrings
sudo curl -fsSL https://download.docker.com/linux/ubuntu/gpg \
  -o /etc/apt/keyrings/docker.asc
sudo chmod a+r /etc/apt/keyrings/docker.asc
```

Create `/etc/apt/sources.list.d/docker.sources`:

```text
Types: deb
URIs: https://download.docker.com/linux/ubuntu
Suites: noble
Components: stable
Architectures: amd64
Signed-By: /etc/apt/keyrings/docker.asc
```

Then install and verify:

```bash
sudo apt update
sudo apt install -y docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin
sudo systemctl enable --now docker
sudo usermod -aG docker azureuser
exit
```

Reconnect so the group change takes effect:

```bash
ssh azureuser@VM_PUBLIC_IP
docker version
docker compose version
```

Membership in the `docker` group is effectively root-level access. Grant it
only to trusted administrators.

## 3. Clone the private API repository with a deploy key

Generate a repository-specific, passphrase-protected deploy key on the VM:

```bash
install -d -m 700 ~/.ssh
ssh-keygen -t ed25519 -f ~/.ssh/duit_api_deploy -C "duit-api production deploy key"
chmod 600 ~/.ssh/duit_api_deploy
chmod 644 ~/.ssh/duit_api_deploy.pub
```

Add the contents of `~/.ssh/duit_api_deploy.pub` as a read-only deploy key in
the private `duit-api` repository. Configure an SSH host alias:

```text
Host github-duit-api
    HostName github.com
    User git
    IdentityFile ~/.ssh/duit_api_deploy
    IdentitiesOnly yes
```

Set safe permissions and test authentication:

```bash
chmod 600 ~/.ssh/config
ssh -T github-duit-api
git clone git@github-duit-api:GITHUB_OWNER/duit-api.git
cd duit-api
git fetch origin main
export DUIT_API_RELEASE_SHA=APPROVED_BACKEND_SHA
git merge-base --is-ancestor "$DUIT_API_RELEASE_SHA" origin/main
git switch --detach "$DUIT_API_RELEASE_SHA"
```

Verify GitHub's published SSH host-key fingerprints before accepting a new
host key. A read-only deploy key is sufficient for pull-based VM deployment. The API
release is pinned to an approved commit on backend `main`. The frontend
release branch is `deploy-azure-production` in the separate web repository.
Update the pinned SHA only when a new release has been approved.

## 4. Create production configuration and secrets

Create the private environment file:

```bash
cp .env.production.example .env.production
chmod 600 .env.production
```

Generate independent secrets. These commands print values to your terminal;
paste each into the appropriate line in `.env.production` and do not save them
in shell history or Git:

```bash
openssl rand -base64 48
openssl rand -base64 32
openssl rand -base64 32
openssl rand -base64 32
openssl rand -base64 32
```

Use independent values for `JWT_SECRET`, `DATABASE_PASSWORD`,
`REFRESH_SESSION_KEY_SECRET`, and `REFRESH_RETRY_ENCRYPTION_KEY`; use the final
value for `GMAIL_TOKEN_ENCRYPTION_KEY` only if Gmail OAuth is enabled. The JWT
and refresh HMAC secrets must contain at least 32 random bytes. The retry key
must be the Base64 encoding of exactly 32 random bytes. Do not reuse any value
across purposes.

Set at minimum:

```dotenv
DATABASE_USER=duit
DATABASE_PASSWORD=GENERATED_DATABASE_PASSWORD
JWT_SECRET=GENERATED_JWT_SECRET
JWT_EXPIRY=900
JWT_ISSUER=https://api.YOUR_DOMAIN
JWT_AUDIENCE=duit-web-production
JWT_ALLOWED_CLOCK_SKEW_SECONDS=30
REFRESH_SESSION_KEY_SECRET=GENERATED_REFRESH_SESSION_SECRET
REFRESH_RETRY_ENCRYPTION_KEY=GENERATED_BASE64_32_BYTE_RETRY_KEY
REFRESH_SESSION_IDLE_TIMEOUT=7d
REFRESH_SESSION_ABSOLUTE_TIMEOUT=30d
REFRESH_COOKIE_NAME=__Host-duit-refresh
REFRESH_COOKIE_SECURE=true
REFRESH_COOKIE_SAME_SITE=Lax
CORS_ALLOWED_ORIGINS=https://app.example.com
OCR_PROVIDER=google-vision
AI_PROVIDER=gemini
```

Production rejects mock OCR, AI, statements, Gmail, and embeddings. Configure
`INSIGHT_AI_PROVIDER=gemini`, `STATEMENT_PROVIDER=gemini`, `STATEMENT_AI_PROVIDER=gemini`,
`GMAIL_PROVIDER=google`, and `GMAIL_AI_PROVIDER=gemini`. Supply the Gemini key, an
approved `GEMINI_MODEL`, and the Gmail client ID,
client secret, exact callback URL, frontend URL, and a separate base64 32-byte
token encryption key. Startup validates selected providers without inference calls.

Initial staging uses `EMBEDDING_PROVIDER=disabled`. To enable merchant semantics,
use a dedicated Hugging Face Sentence Transformers endpoint
for `sentence-transformers/paraphrase-multilingual-MiniLM-L12-v2` (384 dimensions).
Set `EMBEDDING_PROVIDER=huggingface`, `HF_EMBEDDING_ENDPOINT`, and
`HF_EMBEDDING_API_KEY`. Keep `EMBEDDING_CORPUS_MODEL` empty until every existing
merchant vector is regenerated with this model; semantic use stays unavailable.
Never relabel existing mock/Qwen vectors as compatible. See
[provider correctness](PROVIDER_CORRECTNESS.md) for contracts and activation limits.

Set `PRIVACY_EXPORT_ROOT` to a dedicated non-public directory writable only by
the API container identity. Production Compose mounts the dedicated
`privacy_exports` volume at `/app/privacy-exports`; the image creates that
mountpoint as UID/GID 10001 with mode 0700. Ensure the Docker host has free
disk for the configured 500 MiB single global export plus overhead. Do not
mount a shared document directory at this path. Successful, failed, cancelled,
shutdown, and stale cleanup remove owned export files; the volume exists only
to make crash recovery cleanup possible. Monitor stale cleanup and deletion
session failures. Account deletion affects the online PostgreSQL database and
Redis session state; it does not rewrite the backup files described below.

`JWT_EXPIRY` is the short access-token lifetime in seconds and must be positive;
900 seconds is the reviewed default. `JWT_ISSUER` and `JWT_AUDIENCE` are exact
validated claims, not display labels.
`JWT_ALLOWED_CLOCK_SKEW_SECONDS` controls validation tolerance and must be
between 0 and 300. The API fails at startup if the JWT secret is shorter than
32 UTF-8 bytes or these values are invalid. Set `REFRESH_COOKIE_SAME_SITE=Lax`
explicitly for sibling HTTPS domains. The refresh cookie is `Secure`,
`HttpOnly` and host-only with `Path=/` and the `__Host-` prefix. Leave
`Domain` absent. Keep credentialed CORS and CSRF protections in place.
See `docs/SESSION_SECURITY.md` for the cookie and OAuth callback contracts.

### Google service account

From your trusted local workstation, upload the service-account file directly
to the ignored runtime path:

```bash
scp /secure/local/path/google-service-account.json \
  azureuser@VM_PUBLIC_IP:~/duit-api/secrets/google-service-account.json
```

On the VM:

```bash
sudo chown 10001:10001 ~/duit-api/secrets/google-service-account.json
sudo chmod 600 ~/duit-api/secrets/google-service-account.json
git -C ~/duit-api status --short --ignored secrets/
```

The file is mounted read-only at
`/run/secrets/google-service-account.json`. Never rename it to a tracked
location, print it in logs, or commit it. UID/GID `10001` is the non-root
identity built into the API image; ownership lets that process read a
mode-`600` file without making the credential readable to other VM users.

## 5. Start the internal stack before DNS is ready

Leave `API_DOMAIN` and `ACME_EMAIL` blank initially. Validate the resolved
Compose model without printing it, because rendered Compose output contains
secret values:

```bash
cd ~/duit-api
docker compose --env-file .env.production -f docker-compose.prod.yml config --quiet
docker compose --env-file .env.production -f docker-compose.prod.yml build api
docker compose --env-file .env.production -f docker-compose.prod.yml \
  up -d postgres redis api
docker compose --env-file .env.production -f docker-compose.prod.yml ps
```

Test from the VM loopback interface:

```bash
curl --fail http://127.0.0.1:8080/actuator/health
```

Expected production output is a minimal `UP` status without component details.
Do not add an NSG rule for port 8080.

For temporary testing from your workstation, use an SSH tunnel:

```bash
ssh -L 8080:127.0.0.1:8080 azureuser@VM_PUBLIC_IP
```

Then, in a second local terminal:

```bash
curl --fail http://127.0.0.1:8080/actuator/health
```

The tunnel is temporary and authenticated through SSH; it does not expose 8080
to the internet.

## 6. Configure DNS and start Caddy

Create an `A` record for the chosen API hostname pointing to the VM's static
public IPv4 address. Set the exact values in `.env.production`:

```dotenv
API_DOMAIN=api.example.com
ACME_EMAIL=operations@example.com
```

Do not include `https://` or a path in `API_DOMAIN`. Confirm public DNS from a
separate machine:

```bash
dig +short "$API_DOMAIN"
```

After the record resolves to the VM and NSG ports 80/443 are open:

```bash
docker compose --env-file .env.production -f docker-compose.prod.yml \
  --profile edge up -d caddy
docker compose --env-file .env.production -f docker-compose.prod.yml \
  --profile edge ps
curl --fail "https://${API_DOMAIN}/actuator/health"
```

Caddy automatically obtains and renews certificates and stores them in named
volumes. The upstream connection is private HTTP to `api:8080`; clients only
receive public HTTPS.

## 7. Optional OCR sidecar

Google Vision runs through the Java SDK and does not require the Python OCR
container. Only if intentionally using Tesseract:

```dotenv
OCR_PROVIDER=sidecar
OCR_SERVICE_URL=http://ocr:8082
GOOGLE_CREDENTIALS_HOST_PATH=./secrets/README.md
```

Then start the `ocr` profile:

```bash
docker compose --env-file .env.production -f docker-compose.prod.yml \
  --profile ocr --profile edge up -d
```

The OCR service remains private because it has no `ports` mapping.

## 8. Azure Static Web Apps frontend

Use sibling HTTPS production names such as `app.example.com` and
`api.example.com` under the same registrable domain. These are examples. Use
the approved domain for the environment. Configure the frontend subdomain in
Static Web Apps, complete the domain validation records Azure requests, and
point its DNS alias at the service. Point the API subdomain at the VM's public
endpoint and set `API_DOMAIN` to that name so Caddy can obtain its certificate.
Verify DNS and the public certificate chain for both hostnames. Confirm the
API edge serves HTTPS on 443 with the ACME ingress required by the runbook.

The sibling hosts are distinct origins. Use the custom app origin for all
authenticated browser entry points, including Gmail completion. Keep the
generated `azurestaticapps.net` hostname out of the credentialed API
allowlist. An unrelated frontend site relies on third-party refresh cookies
and can lose the session in browsers that block them.

Build from an approved frontend commit on `deploy-azure-production`. The
frontend CI workflows verify the release branch. A staging operator publishes
the approved output in a separate Azure release step:

```bash
git fetch origin deploy-azure-production
git merge-base --is-ancestor "$DUIT_WEB_RELEASE_SHA" origin/deploy-azure-production
git switch --detach "$DUIT_WEB_RELEASE_SHA"
test "$(git rev-parse HEAD)" = "$DUIT_WEB_RELEASE_SHA"
npm ci
npm run type-check
VITE_API_BASE_URL="https://${API_DOMAIN}" npm run build
```

`VITE_API_BASE_URL` is public build-time configuration. Record the frontend
commit, API origin, and SHA-256 of the staged `dist` artifact. If publishing
with Azure's GitHub action, use the prebuilt `dist` as `app_location`, set
`skip_app_build: true`, and use an empty `output_location` and
`api_location`. Use the approved staging deployment token. [Azure build
configuration](https://learn.microsoft.com/en-us/azure/static-web-apps/build-configuration)

The Vite build copies `staticwebapp.config.json` to the artifact root so Vue
Router paths such as `/login`, `/transactions`, `/insights`,
`/split-bill/:id`, and `/guest/bills/:shareToken` fall back to `index.html`
without rewriting real static assets.

Set the API allowlist to the exact frontend HTTPS origin and configure Gmail
with the exact callback and frontend completion URLs.

```dotenv
CORS_ALLOWED_ORIGINS=https://app.example.com
FRONTEND_URL=https://app.example.com
API_DOMAIN=api.example.com
GMAIL_REDIRECT_URI=https://api.example.com/gmail/callback
GMAIL_FRONTEND_URL=https://app.example.com/gmail
REFRESH_COOKIE_SAME_SITE=Lax
```

Keep the CSRF bootstrap and exact `Origin` checks for cookie-authenticated
operations. Confirm one trusted credentialed preflight and one rejected
untrusted origin after restarting the API. Caddy reaches the API on the
private Compose network. PostgreSQL, Redis and optional OCR stay private.

### Account emails

Create an Azure Communication Services resource with a verified, linked email
domain, then add its endpoint, access key and sender. With all four blank, the
password reset endpoint answers `503`, addresses are not confirmed, and
everything else works. The confirmation, approval and request pages use the site
in `PASSWORD_RESET_URL`.

```dotenv
AZURE_EMAIL_ENDPOINT=https://NAME.asiapacific.communication.azure.com
AZURE_EMAIL_ACCESS_KEY=ACCESS_KEY_FROM_THE_RESOURCE
AZURE_EMAIL_SENDER=DoNotReply@example.com
PASSWORD_RESET_URL=https://app.example.com/reset-password
```

See [Browser session security](SESSION_SECURITY.md#password-reset).

### Who can join

Sign-up is a request to join. The person confirms their email address, then an
approver lets them in or turns them down on `/admin`, with the email and password they
already use. The page also shows request counts and errors. The app never links to it, and
anyone else gets "not found".

```dotenv
BETA_INVITE_ONLY=true
BETA_APPROVER_EMAILS=owner@example.com
```

An approver needs an account that is already let in. `V28__invite_only_sign_up.sql`
lets in every account that exists when it runs, so on an existing deployment the
owner only sets the address. On an empty one, sign up, then let yourself in once:

```sql
UPDATE users SET approved_at = NOW() WHERE email = 'owner@example.com';
```

`BETA_INVITE_ONLY=false` opens sign-up to everyone: a confirmed address is then
enough. See [Joining](SESSION_SECURITY.md#joining).

### Terms, Privacy Notice and permissions

`V23__legal_documents_and_consent.sql` publishes version 1.0 of both documents,
`V25__privacy_notice_1_1.sql` publishes Privacy Notice 1.1,
`V26__one_split_payer_qr.sql` publishes 1.2, and
`V28__invite_only_sign_up.sql` publishes 1.3. After each release with a new notice, every
signed-in person is asked once to read it.
Set who runs this copy of Duit; the pages show it to everyone:

```dotenv
LEGAL_OPERATOR_NAME=THE_PERSON_OR_ORGANISATION_RESPONSIBLE
LEGAL_CONTACT_EMAIL=privacy@example.com
```

Release the API and web app together. An older web app cannot register new
accounts, because the API now requires both confirmations. Existing accounts are
asked once. Gmail and Drive connections made before this release send nothing
until their owner gives permission.

The Privacy Notice describes Google Vision and Gemini through Vertex AI, with
embeddings off. Changing `OCR_PROVIDER`, an AI provider or `EMBEDDING_PROVIDER`
makes the notice wrong: publish a new version first. See
[Legal document versioning](LEGAL_DOCUMENT_VERSIONING.md).

### Rate limiting and Caddy proxy trust

Production enables Redis-backed abuse controls. Generate a distinct secret (do
not reuse `JWT_SECRET`) and add it to `.env.production`:

```dotenv
RATE_LIMIT_ENABLED=true
RATE_LIMIT_KEY_SECRET=GENERATED_INDEPENDENT_32_BYTE_SECRET
RATE_LIMIT_TRUSTED_PROXIES=172.30.0.0/24,127.0.0.1/32,::1/128
```

Compose fixes the private application network to `172.30.0.0/24`; Caddy is
trusted only as an immediate peer on that network (or loopback). Public clients
cannot select their limiter identity with a forged forwarding header. If the
Compose subnet changes, update both values together and never trust a public
CIDR. See [Rate limiting and abuse protection](RATE_LIMITING_AND_ABUSE_PROTECTION.md).

## 9. Routine operations

Before changing an existing installation, archive the deployed release record
and run the existing backup service. Require successful encrypted verification,
off-site read-back and the completion marker before starting the update. A
fresh staging installation should prove the backup path with synthetic data.

```bash
sudo systemctl start duit-postgres-backup.service
sudo systemctl show duit-postgres-backup.service -p Result -p ExecMainStatus
```

Use the safe deployment script for normal updates:

```bash
cd ~/duit-api
git fetch origin main
export DUIT_API_RELEASE_SHA=APPROVED_BACKEND_SHA
git merge-base --is-ancestor "$DUIT_API_RELEASE_SHA" origin/main
git switch --detach "$DUIT_API_RELEASE_SHA"
test "$(git rev-parse HEAD)" = "$DUIT_API_RELEASE_SHA"
./scripts/deploy-production.sh
```

The deploy script requires a clean checkout matching `DUIT_API_RELEASE_SHA`,
prints that commit, validates Compose, pulls pinned third-party images, builds
the application images and starts the selected profiles. It waits for loopback
health. On failure it exits nonzero and prints service status. Review API logs
locally and redact sensitive fields before sharing them. Set `APP_COMMIT` in
the API environment and `BACKUP_APPLICATION_COMMIT` in the backup service
environment to the approved release SHA before the new release's first backup.

Each staging release must record the running API, OCR (when used), PostgreSQL,
Redis and Caddy image IDs or registry digests alongside the source commit and
frontend artifact SHA-256. The deploy script builds updated images. Retain the
approved images and static artifact for rollback, then use those exact images
and artifact for a rollback instead of rebuilding a mutable tag. Verify the
prior API is compatible with the current Flyway schema before switching it in.

View status and logs:

```bash
docker compose --env-file .env.production -f docker-compose.prod.yml \
  --profile edge ps
docker compose --env-file .env.production -f docker-compose.prod.yml \
  --profile edge logs --tail 200 api
docker compose --env-file .env.production -f docker-compose.prod.yml \
  --profile edge logs --tail 200 caddy
```

Follow logs only while actively diagnosing:

```bash
docker compose --env-file .env.production -f docker-compose.prod.yml \
  --profile edge logs --follow api
```

Restart without deleting containers or volumes:

```bash
docker compose --env-file .env.production -f docker-compose.prod.yml \
  --profile edge restart api caddy
```

## 10. Backups and restore

Do not run ad hoc `pg_restore --clean` against the live database. Follow
[`BACKUP_AND_DISASTER_RECOVERY.md`](BACKUP_AND_DISASTER_RECOVERY.md) for the
checksummed tool installation, age X25519 encryption, Ed25519 manifest
signature, Azure managed-identity upload/read-back, marker-last protocol,
retention, isolated restore state machine, Redis/session invalidation and
privacy exposure gate. Follow [`INCIDENT_RESPONSE.md`](INCIDENT_RESPONSE.md)
during an incident.

Set `BACKUP_STAGING_ROOT=/run/duit-backup/plaintext-staging` for the hardened
timer. Its persistent regular lock file is not stale state; kernel ownership
automatically releases after process or host failure. Upload retries reuse
identical objects, reject conflicts and perform no remote rollback deletion.

Azure Blob Storage, managed identity/RBAC, immutability, soft delete,
lifecycle policy, alert routing, key custody and systemd template installation
remain manual infrastructure prerequisites. A local backup on this VM is not
off-site and does not satisfy disaster recovery.

## 11. Rollback

Record the running application image ID and frontend artifact digest before an
update. Keep the previous compatible configuration and images until staging
acceptance completes. Keep the Compose project and volume identity stable.

For an application-only rollback, confirm the previous API supports the active
schema and secret versions. Restore the earlier reviewed configuration, tag the
retained image for Compose, and replace only the API. If sidecar OCR changed,
restore its retained image together with the API. Republish the earlier verified
frontend artifact with the same API origin. The commands below use the default
Compose project and assume API-only rollback.

```bash
docker image inspect "$PREVIOUS_API_IMAGE_ID" --format '{{.Id}}'
docker image tag "$PREVIOUS_API_IMAGE_ID" duit-api:production
docker compose --env-file .env.production -f docker-compose.prod.yml \
  up --detach --no-build --pull never --no-deps api
curl --fail http://127.0.0.1:8080/actuator/health
```

Require loopback and public HTTPS health, then run login, refresh, logout and
a protected request before reopening traffic. For an incompatible database,
restore to an isolated target using the verified pre-change backup. Enforce
the privacy gate and validate Flyway history and data before a supervised switch.

Return to the authoritative backend branch when reviewing the next release:

```bash
git switch main
```

Flyway migrations are forward-only. Refuse an image rollback that is not
compatible with the installed schema or current secret/configuration versions.
Never edit Flyway history or use a database restore as an implicit schema
rollback. The pinned backend uses V1–V11.2. See the recovery
runbook for the full rollback decision gate.

## 12. Disk, memory, and log maintenance

Inspect resources regularly:

```bash
df -h
free -h
docker stats --no-stream
docker system df
docker volume ls
```

Configure Docker log rotation in `/etc/docker/daemon.json`:

```json
{
  "log-driver": "json-file",
  "log-opts": {
    "max-size": "10m",
    "max-file": "3"
  }
}
```

Apply it during a maintenance window:

```bash
sudo systemctl restart docker
```

The setting applies to newly created containers; redeploy the stack afterward.
Remove only unused images after reviewing disk usage:

```bash
docker image prune -f
```

Never run `docker system prune --volumes` on this VM. It can remove persistent
data. Monitor backup growth separately and move retained backups off the OS
disk.

## 13. Final verification checklist

```bash
docker compose --env-file .env.production -f docker-compose.prod.yml \
  --profile edge config --quiet
docker compose --env-file .env.production -f docker-compose.prod.yml \
  --profile edge ps
docker compose --env-file .env.production -f docker-compose.prod.yml \
  --profile edge port api 8080
curl --fail http://127.0.0.1:8080/actuator/health
curl --fail "https://${API_DOMAIN}/actuator/health"
```

`port api 8080` must report `127.0.0.1:8080`. PostgreSQL, Redis, and OCR must
show no published ports. Caddy must be the only service bound to public
interfaces, on 80 and 443.
