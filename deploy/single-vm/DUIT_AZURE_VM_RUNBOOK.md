# Duit Azure VM runbook

Vercel remains a rollback target. During normal operation Caddy serves the frozen Vue files at `app.duit-now.my` and proxies `api.duit-now.my` on the existing East Asia VM. The apex landing page stays on Azure Static Web Apps. Keep both Vercel uploads and Azure Static Web Apps uploads disabled. Power off by deallocating after each approved session. The frontend and API are expected to be unavailable when the VM is deallocated after cutover.

## Approvals and cost

VM startup, V13 migration, live provider calls, changing DNS, and releasing public traffic are separate approvals. For the first rehearsal, propose **8 December 2026, 20:00–9 December 00:00 MYT**. Four hours of existing VM compute cost about **USD 0.21** at USD 0.0526 per hour. Use the first 30 minutes to start and identify the existing release, 90 minutes for the V11.2 backup and isolated recovery, 75 minutes for approved migration and initial verification if the backup gate passes, and 45 minutes for evidence and deallocation. Do not extend the window by default. Reserve the remaining capacity and provider tests for a separately approved window if needed.

The operator starts each approved test session manually. The VM identity has the deallocate-only role at the exact VM resource scope. Install the reviewed guest candidate disabled and keep manual deallocation in force until the supervised canary passes and the operator approves enablement. The startup wrapper automatically attests fresh allocations once the candidate is installed. After a reboot, confirm the unchanged lease and original deadline. [Cost guard procedure](cost-guard/README.md)

The demo exception runs **6 January 2027 23:30 through 7 January 18:00 MYT**, with a hard deallocation request at the end. A typical full test session costs USD 0.11 of compute. Continuous use for the 18.5-hour exception costs USD 0.97, before any preceding normal session. The retained disk, static IPv4 and light backup usage are about USD 6.10 every 30 days. Verify credits and expiry before startup. Preserve the spending limit and USD 20 alert. [Azure retail rates](https://learn.microsoft.com/en-us/rest/api/cost-management/retail-prices/azure-retail-prices) · [Azure VM billing states](https://learn.microsoft.com/en-us/azure/virtual-machines/states-billing)

## Start and verify the existing VM

Run from your normal Terminal. The absolute wrapper path works from any Terminal directory. It starts the existing VM and attests the verified lease over strict SSH when the guest candidate is installed. Expect the original MYT deadline. Before the one-time disabled install, keep the manual stop deadline. If attestation fails after a successful start, verify the VM state and use the manual stop procedure. The wrapper reads the operator's private Tailscale SSH configuration. Use the existing dedicated identity and trusted public-IP host-key alias. If connectivity fails, check Azure power state and Tailscale connectivity on both devices. Preserve the restricted public SSH rule until the tailnet rule and a post-install cold startup have been verified.

```bash
az login --use-device-code
az account set --subscription "Azure for Students"
az account show --query '{subscription:name,state:state}' -o table
bash "/Users/jaedenting/Dev/duit-deployment/staging/vm-cost-guard/start-test-session.sh"
az vm get-instance-view -g rg-duit-stg-ea -n vm-duit-stg-ea \
  --query "instanceView.statuses[?starts_with(code, 'PowerState/')].code | [0]" -o tsv
duit_ssh_user="$(az vm show -g rg-duit-stg-ea -n vm-duit-stg-ea --query osProfile.adminUsername -o tsv)"
duit_ssh_config="/Users/jaedenting/Dev/duit-deployment/staging/vm-cost-guard/tailnet-ssh.conf"
duit_ssh_target="$duit_ssh_user@duit-azure-staging"
ssh -F "$duit_ssh_config" "$duit_ssh_target"
```

Create `tailnet-ssh.conf` from the [operator template](cost-guard/tailnet-ssh.conf.example) with the verified VM tailnet IPv4 and mode 0600. Test strict SSH and `sudo -n id -u` before release work. The public IP remains the known-hosts alias and the address used for HTTPS and DNS verification. Confirm that the effective tailnet policy allows TCP 22 from the approved operator device only, then repeat SSH and SCP on the first operator-started boot after deallocation. Keep the Azure NSG and application traffic unchanged during qualification.

On the VM, use the exact Compose project and protected configuration paths from the previous deployment record. For the consolidated stack, set `DUIT_API_RELEASE_DIR`, `DUIT_IMAGE_OVERRIDE`, `PRODUCTION_ENV_FILE` and `COMPOSE_PROJECT_NAME` privately. `DUIT_FRONTEND_ROOT=/opt/duit-frontend` and `DUIT_TOOL_DIR=/opt/duit-frontend/tooling` are fixed. These values are names and paths. Keep all provider values in the existing protected environment file.

```bash
sudo systemctl is-active docker
sudo systemctl is-enabled docker
sudo systemctl is-active duit-single-vm.service
cd "$DUIT_API_RELEASE_DIR"
export DUIT_FRONTEND_ROOT=/opt/duit-frontend PRODUCTION_ENV_FILE
DUIT_TOOL_DIR=/opt/duit-frontend/tooling
compose=(docker compose -p "$COMPOSE_PROJECT_NAME" --env-file "$PRODUCTION_ENV_FILE"
  -f docker-compose.prod.yml -f "$DUIT_IMAGE_OVERRIDE"
  -f "$DUIT_TOOL_DIR/caddy.compose.yml" --profile edge)
"${compose[@]}" config --quiet
"${compose[@]}" ps postgres redis api caddy
"${compose[@]}" exec -T postgres sh -eu -c \
  'exec psql -X -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" -Atc "SELECT 1"'
"${compose[@]}" exec -T redis redis-cli ping
set -o pipefail
curl -fsS --max-time 10 http://127.0.0.1:8080/actuator/health | jq -e '.status=="UP"'
curl -fsS --max-time 10 https://api.duit-now.my/api/ping |
  jq -e '.data.status=="ok" and .data.service=="duit-backend"'
```

Expected results are running Docker, three healthy application dependencies and a running Caddy. PostgreSQL returns `1` and Redis `PONG`. Both API checks return `true`. After cutover, verify the frontend as well.

```bash
frontend_sha=38384b85e57e7582496fe68f9a58a396d69b4c09
python3 "$DUIT_TOOL_DIR/verify-site.py" https://app.duit-now.my \
  "$DUIT_FRONTEND_ROOT/manifests/$frontend_sha.json"
```

Check the exact running API identity using formatted output only.

```bash
api_id="$("${compose[@]}" ps -q api)"
docker inspect --format 'running={{.State.Running}} health={{.State.Health.Status}} image={{.Image}} restart={{.HostConfig.RestartPolicy.Name}}' "$api_id"
docker image inspect "$(docker inspect --format '{{.Image}}' "$api_id")" \
  --format 'id={{.Id}} revision={{index .Config.Labels "org.opencontainers.image.revision"}} arch={{.Architecture}} user={{.Config.User}}'
"${compose[@]}" logs --since 15m --tail 200 --no-color api caddy |
  awk '/[Ee]rror|[Ee]xception|failed/ { errors++ } END { printf "recent_error_indicators=%d\n", errors }'
```

Use raw logs privately if needed. Share statuses and sanitized error categories only. For the initial pre-migration startup, use the existing base Compose file and installed release tooling until the steps below explicitly authorize changing them.

## Verify and stage the frozen release

The manual GitHub workflow `Duit Azure VM release preparation` validates the exact seven application runs, OpenAPI and the combined Caddy configuration. Once its tooling PR is approved and merged, dispatch it from backend `main` with these two reviewed pins. The workflow exports checksum-verified operator tooling. It has read-only GitHub permissions, no Azure credentials and no path to the VM. Start/installation stays in the operator Terminal over the verified Tailscale SSH connection. Avoid widening the NSG or keeping an Actions runner on the VM. [GitHub runner IP guidance](https://docs.github.com/en/actions/reference/runners/github-hosted-runners#ip-addresses)

```bash
gh workflow run azure-vm-release.yml -R JaedenTYY/duit-api --ref main \
  -f frontend=38384b85e57e7582496fe68f9a58a396d69b4c09 \
  -f backend=4901a297d3089472de0b28e46b1bcf3b04409824
```

Use the successful run's tooling archive and checksum, plus the existing frozen ZIP, original manifest and backend OCI export in the local release evidence. Verify both archives before transfer. Keep the backend file separate from Caddy's static root.

```bash
shasum -a 256 -c duit-azure-vm-tooling.sha256
tool=deploy/single-vm/release.py
python3 "$tool" verify-oci "$backend_oci_archive"
python3 "$tool" stage "$disposable_frontend_root" "$frontend_zip" "$frontend_manifest"
python3 "$tool" config Caddyfile "$disposable_frontend_root/edge/Caddyfile"
```

Use the same SSH configuration for artifact transfers. Create a private scratch directory in a filesystem with enough space for the OCI archive.

```bash
remote_stage="$(ssh -nT -F "$duit_ssh_config" "$duit_ssh_target" \
  'umask 077; mktemp -d /var/tmp/duit-stage.XXXXXXXX')"
[[ "$remote_stage" =~ ^/var/tmp/duit-stage\.[a-zA-Z0-9]{8}$ ]] || exit 1
scp -F "$duit_ssh_config" "$backend_oci_archive" "$frontend_zip" "$frontend_manifest" \
  "$duit_ssh_target:$remote_stage/"
```

Reverify the transferred checksums before using the files. Keep signing custody and age recovery identities with the operator. Blob upload and read-back still use the scoped Azure identities.

On the VM, after approval, copy the verified operator scripts into `/opt/duit-frontend/tooling` using the private SSH configuration and root-owned installations. Create the stage with the verified ZIP and manifest. Keep the package, API archive, protected config, logs and backup material outside every served directory.

```bash
sudo install -d -m 0755 /opt/duit-frontend /opt/duit-frontend/tooling
sudo install -m 0644 deploy/single-vm/{release.py,release.json,frontend.caddy,caddy.compose.yml,verify-site.py} /opt/duit-frontend/tooling/
sudo install -m 0755 deploy/single-vm/start-installed-stack.sh /opt/duit-frontend/tooling/
sudo install -m 0644 deploy/single-vm/duit-single-vm.service /etc/systemd/system/
sudo python3 /opt/duit-frontend/tooling/release.py stage /opt/duit-frontend "$frontend_zip" "$frontend_manifest"
sudo python3 /opt/duit-frontend/tooling/release.py activate /opt/duit-frontend "$frontend_manifest"
sudo python3 /opt/duit-frontend/tooling/release.py config "$DUIT_API_RELEASE_DIR/Caddyfile" \
  /opt/duit-frontend/edge/Caddyfile.acme
```

The frontend mount is the stable parent, read-only in Caddy. `current` is a relative symlink that switches atomically. Verified release directories are retained. Publishing files and selecting them do not change DNS or the API. First deployment has no previous local release.

## Signed backup and V13 rollout

Follow the qualified signed V11.2 backup and V13 rollout procedure in the local release evidence, `fyp-final-release/azure-v13-backup-rollout.md`. Check exactly the V11.2 history before any write or migration. Freeze writes, sign and encrypt, read back from the existing private Blob container and verify integrity. Restore into a separate synthetic recovery target and validate the restored content and schema. Stop on any failed gate. Obtain explicit V13 approval before starting the new API image. After `docker load` compare the image identity, architecture, revision and runtime user with the verified OCI record. Preserve the original Postgres, Redis and Caddy volumes. Confirm exactly V13 was added.

Set up the boot unit before enabling the consolidated stack. The operator-managed `/etc/duit/single-vm-boot.env` supplies the six path/project variables from the Startup section and contains no provider values. Install the verified unit as `/etc/systemd/system/duit-single-vm.service`. After the backend migration and edge configuration below are verified, run `sudo systemctl enable docker`, `sudo systemctl daemon-reload` and `sudo systemctl enable --now duit-single-vm.service`. The Compose override sets API restart policy to `on-failure:5` so Docker does not launch it at daemon restart. The unit starts existing Postgres and Redis first and waits for health, then starts the existing API and Caddy. The service does not pull or build images or recreate containers. Confirm the live restart policy and service readiness after an approved reboot. [Docker restart policy behavior](https://docs.docker.com/engine/containers/start-containers-automatically/)

## Controlled HTTPS before DNS

Keep the public hostname on Vercel. Generate a short-lived test CA and SAN leaf for `app.duit-now.my` in your private Terminal with `umask 077`. Use OpenSSL. Transfer only the leaf certificate and its private key to the VM once authorized. Keep the CA private key on your machine. Trust only the public test CA in a disposable local browser profile or container for the pre-cutover test. Keep the `api.duit-now.my` public certificate and the browser's usual verification. The temporary CA never becomes a production trust dependency.

```bash
umask 077
probe="$(mktemp -d)"
openssl req -x509 -newkey rsa:3072 -nodes -sha256 -days 2 -subj "/CN=Duit pre-cutover test CA" \
  -addext "basicConstraints=critical,CA:TRUE" -addext "keyUsage=critical,keyCertSign,cRLSign" \
  -keyout "$probe/ca.key" -out "$probe/ca.crt"
openssl req -new -newkey rsa:2048 -nodes -subj "/CN=app.duit-now.my" \
  -keyout "$probe/app.key" -out "$probe/app.csr"
printf '%s\n' 'subjectAltName=DNS:app.duit-now.my' 'extendedKeyUsage=serverAuth' > "$probe/leaf.ext"
openssl x509 -req -in "$probe/app.csr" -CA "$probe/ca.crt" -CAkey "$probe/ca.key" -CAcreateserial \
  -days 1 -sha256 -extfile "$probe/leaf.ext" -out "$probe/app.crt"
```

Under the root-owned edge directory on the VM install the leaf key with mode `0600` as `preflight/app.key` and the leaf certificate as `preflight/app.crt`. Use the existing restricted SSH connection for transfer. Add the temporary `tls` directive only to the frontend site. Validate and then recreate **only Caddy** with the verified mount and keep its existing volumes.

```bash
edge="$DUIT_FRONTEND_ROOT/edge"
sudo awk '/^app[.]duit-now[.]my [{]$/ {
  print
  print "\ttls /srv/duit/edge/preflight/app.crt /srv/duit/edge/preflight/app.key"
  next
} { print }' "$edge/Caddyfile.acme" | sudo tee "$edge/Caddyfile" >/dev/null
"${compose[@]}" config --quiet
"${compose[@]}" run --rm --no-deps -T --pull never caddy \
  caddy validate --config /srv/duit/edge/Caddyfile --adapter caddyfile
"${compose[@]}" up -d --no-deps --no-build --pull never caddy
```

From the operator machine run `verify-site.py` on the operator machine using `--resolve-to 13.70.26.213 --ca "$probe/ca.crt"` and the verified 46-file public manifest. In Chromium with an isolated trusted CA and a fresh profile, map only `app.duit-now.my` to `13.70.26.213` with `--host-resolver-rules="MAP app.duit-now.my 13.70.26.213"`. The URL and origin remain the real hostname. Verify landing, login, Vue deep links, both mobile and desktop, real API requests, exact CORS and protected operations. Keep certificate validation enabled. Perform physical Safari/iOS final-host tests after public TLS.

## Hostinger cutover and rollback

After separately approved production cutover and DNS changes, open Hostinger → Domains → duit-now.my → DNS / Nameservers. Replace only `app` CNAME `6f54254c48c4dc51.vercel-dns-017.com.` TTL 300 with `app` A `13.70.26.213` TTL 300. Avoid conflicting CNAME/A records. Preserve apex, API, nameservers, Google TXT and the Gmail callback. Confirm the VM still owns the static IP.

Switch the existing Caddy to the verified public certificate configuration. Drop the temporary leaf directive by using the exact combined `Caddyfile.acme`, and reload only after validation. Leave 80 and 443 publicly reachable, and keep `/data` and `/config` backed by the existing volumes. Caddy manages issuance and renewal. HTTP or TLS-ALPN validation can only complete after public DNS points to Azure. [Caddy automatic HTTPS](https://caddyserver.com/docs/automatic-https)

```bash
sudo install -m 0644 "$edge/Caddyfile.acme" "$edge/Caddyfile.next"
sudo mv -f "$edge/Caddyfile.next" "$edge/Caddyfile"
"${compose[@]}" exec -T caddy caddy validate --config /srv/duit/edge/Caddyfile --adapter caddyfile
"${compose[@]}" exec -T caddy caddy reload --config /srv/duit/edge/Caddyfile --adapter caddyfile
for resolver in atlas.dns-parking.com hyperion.dns-parking.com 1.1.1.1 8.8.8.8; do
  dig @"$resolver" app.duit-now.my A +short
  dig @"$resolver" app.duit-now.my CNAME +short
done
curl -fsS --max-time 10 https://app.duit-now.my/ -o /dev/null
openssl s_client -connect app.duit-now.my:443 -servername app.duit-now.my \
  -verify_return_error </dev/null 2>/dev/null | openssl x509 -noout -issuer -dates -ext subjectAltName
```

Expect A `13.70.26.213` and an empty CNAME answer. Run the complete hosted asset/route checker with normal TLS trust and repeat after an approved restart. Keep staging acceptance blocked on any certificate mismatch or unexpected browser/API result. Remove the obsolete temporary test leaf/key and local trust only after confirming the public certificate.

For a frontend-only rollback with a previously verified local release, run `sudo python3 "$DUIT_TOOL_DIR/release.py" rollback "$DUIT_FRONTEND_ROOT"` and verify the restored artifact and routes. For the first migration, obtain DNS rollback approval and restore only the `app` CNAME and TTL to the Vercel value above. Confirm immutable Vercel deployment `dpl_AqeRPpyH8kXbMmywj2JT1yPp3XtM` and its earlier qualified frontend. The earlier Azure landing alias `ashy-field-0378c5600.4.azurestaticapps.net.` remains available as a separate contingency. Keep all bindings and the apex intact.

For backend rollback before V13, use the preserved prior release and exact image on the untouched V11.2 volume. After V13, do not overwrite the current database or edit Flyway history. Prefer a reviewed roll-forward or first prove schema compatibility of the older binary on an isolated V13 copy. Any recovery of a V11.2 backup must stay isolated until reconciliation of later writes and deletions and separate promotion approval. If switching back to the backend-only setup, restore its previous Compose configuration and disarm the consolidated boot unit under the rollback approval.

## Capacity and acceptance

Measure both configurations on the same VM, with the same backend image and synthetic dataset. Start with concurrency 1, then 3, then 5. Keep duration, request mix and measurement locations equal. For the backend-only baseline, exercise API health and authenticated read/list traffic. For combined hosting, repeat the API load while desktop and mobile browsers request the landing, login and lazy chunks. Compare cold and cached runs. Keep provider calls out of load tests and count separate authorized provider checks.

Collect request counts, error rate, requests per second and API p50/p95/p99. In Azure Monitor select the VM's `Percentage CPU`, CPU credits consumed/remaining, disk throughput/IOPS and network in/out, using a one-minute cadence. On the VM record `free -m`, `df -h`, `vmstat 1 10` and `docker stats --no-stream` with container restart/OOM inspection. Sample PostgreSQL counts from `pg_stat_activity` and `redis-cli INFO memory`/`INFO stats` locally. R2DBC acquisition telemetry may be unavailable on the live production profile. Record it as unavailable unless existing approved private instrumentation exposes it. Preserve health-only actuator exposure. Use browser navigation `responseStart - requestStart` for TTFB and a buffered `largest-contentful-paint` observer for LCP. Record whether each run used a fresh browser profile. Stop on any OOM/restart, sustained CPU saturation or credit depletion, low free RAM, or a repeatable 5xx/timeouts increase. Compare headroom before claiming suitability. No resizing is included.

Run the full staged checklist for Chromium, Firefox, Playwright WebKit, and physical desktop Safari and iPhone Safari. Use real Vision, Gemini and Gmail only after approval with synthetic data. Register, authenticate, refresh and logout; verify financial habits, tour, device-local avatar, transactions, receipt OCR, statement import, Gmail, insights, bills, anomalies, export, deletion, isolation, CORS/CSRF and honest timeouts. Keep embeddings disabled pending issue #53. Repeat startup checks and preserve recovery evidence before authorizing the demonstration.

## Deallocate

Finish approved recovery or migrations and stop test traffic. Deallocate from the operator machine at the end of the session, including failures. Keep persistent volumes and existing backups.

```bash
az vm deallocate -g rg-duit-stg-ea -n vm-duit-stg-ea --only-show-errors
az vm get-instance-view -g rg-duit-stg-ea -n vm-duit-stg-ea \
  --query "instanceView.statuses[?starts_with(code, 'PowerState/')].code | [0]" -o tsv
```

Expect `PowerState/deallocated`. A guest shutdown or `PowerState/stopped` can retain compute billing. Record release IDs, tested devices, timing, gate results and final VM state on the existing issues. No hosting, DNS or infrastructure changes are part of an ordinary test-session shutdown.
