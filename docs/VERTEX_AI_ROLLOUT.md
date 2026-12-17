# Gemini on Vertex AI from Azure East Asia

## Decision and evidence

Retain Azure East Asia and hold the Malaysia West move. On 13 December 2026 MYT the operator reported one authenticated `gemini-3.5-flash-lite` generation from `vm-duit-stg-ea` through the global Vertex endpoint in `duit-fyp`. HTTP 200 took 1,058.1 ms. Merchant, MYR and total matched the fixture. The model stopped normally with 23 input tokens and 33 output tokens. Request SHA-256 was `b8bc2d16f6e09d22bf038f37b866697f21b55faf482bc3605800ef6fdbc949d2`. Azure confirms both East Asia VMs were deallocated. The one-shot probe used a short-lived operator token. Automated federation and application acceptance remain pending.

[OCR #47](https://github.com/JaedenTYY/duit-api/issues/47#issuecomment-7666798587) · [Gmail #48](https://github.com/JaedenTYY/duit-api/issues/48#issuecomment-7666798838) · [Rollout #21](https://github.com/JaedenTYY/duit-web/issues/21#issuecomment-7666799096)

## Approval and read-only preflight

Staging already has a system-assigned Azure identity for existing infrastructure operations. The other East Asia VM has no identity. The Google project was readable, WIF pool listing succeeded and the Vertex and IAM APIs are enabled. Security Token Service and Cloud Resource Manager were absent from the enabled-services result for this project. These checks leave provisioning privileges, service policies and the new identity binding unverified.

An approved administrator should run these commands locally. Share success or failure only.

```sh
az account show --query '{state:state,cloud:environmentName}' -o json
az vm show -g RG-DUIT-STG-EA -n vm-duit-stg-ea --query identity.type -o tsv
gcloud projects describe duit-fyp --format='value(lifecycleState)'
gcloud services list --enabled --project=duit-fyp \
  --filter='config.name:(aiplatform.googleapis.com iam.googleapis.com iamcredentials.googleapis.com sts.googleapis.com cloudresourcemanager.googleapis.com)' \
  --format='value(config.name)'
gcloud iam workload-identity-pools list --project=duit-fyp --location=global --format='value(state)'
```

Obtain separate approval for new Azure and Google IAM objects, the allocation window, credential installation, live provider calls and any deployment. Ask the corresponding administrators to confirm authorization to create and attach the Azure identity, register an Entra app, create Google federation resources and make the proposed Google IAM grant. Preserve organization policy and existing Azure role assignments.

## Create environment-scoped federation after IAM approval

Before provisioning federation, have a separately authorized Service Usage administrator enable the required APIs that the read-only preflight showed missing. Recheck service enablement before proceeding. This is a project change. [Google federation API prerequisites](https://docs.cloud.google.com/iam/docs/workload-identity-federation-with-other-clouds)

```sh
gcloud services enable sts.googleapis.com cloudresourcemanager.googleapis.com --project=duit-fyp --quiet
```

Use a **dedicated user-assigned managed identity per environment** with zero Azure management-plane role grants. Leave the system-assigned staging identity and its Blob and deallocation grants intact. Use separate Entra audience apps and Google pools for staging and production, or bind each environment to a different Google project. The commands below are for staging only. Production requires independent approval and identifiers.

1. Create the approved identity and get its identifiers. Attach it without replacing the current VM identities and confirm the VM retains its existing system-assigned identity.

   ```sh
   RG=RG-DUIT-STG-EA
   VM=vm-duit-stg-ea
   IDENTITY='<approved-staging-identity-name>'
   PROJECT=duit-fyp
   POOL='<approved-staging-pool-id>'
   PROVIDER='<approved-azure-provider-id>'
   TENANT="$(az account show --query tenantId -o tsv)"
   az identity create -g "$RG" --name "$IDENTITY" --location eastasia -o none
   AZ_IDENTITY="$(az identity show -g "$RG" -n "$IDENTITY" --query id -o tsv)"
   AZ_CLIENT="$(az identity show -g "$RG" -n "$IDENTITY" --query clientId -o tsv)"
   AZ_PRINCIPAL="$(az identity show -g "$RG" -n "$IDENTITY" --query principalId -o tsv)"
   az vm identity assign -g "$RG" -n "$VM" --identities '[system]' "$AZ_IDENTITY" -o none
   az vm show -g "$RG" -n "$VM" --query identity.type -o tsv
   ```

2. Have the Entra administrator create a single-tenant app registration for the staging federation audience (no client secret). In **Expose an API**, configure its Application ID URI (for example `api://<app-client-id>`). Keep the app issuing v1 access tokens for the documented `https://sts.windows.net/<tenant>/` issuer. Agree on the exact issuer and audience values with the administrator. Require assignment and assign an application role on that audience only to the dedicated managed identity if required by tenant policy. WIF independently restricts the exact tenant and principal. Set `APP_URI` locally to the approved URI. [Microsoft VM managed identity token endpoint](https://learn.microsoft.com/en-us/entra/identity/managed-identities-azure-resources/how-to-use-vm-token) · [Google setup for Azure](https://docs.cloud.google.com/iam/docs/workload-identity-federation-with-other-clouds)

3. Create the Google pool and Azure OIDC provider. Keep the audience, issuer and conditions exact, with no shared defaults.

   ```sh
   APP_URI='<approved-application-id-uri>'
   gcloud iam workload-identity-pools create "$POOL" --project="$PROJECT" --location=global
   gcloud iam workload-identity-pools providers create-oidc "$PROVIDER" --project="$PROJECT" \
     --location=global --workload-identity-pool="$POOL" \
     --issuer-uri="https://sts.windows.net/${TENANT}/" --allowed-audiences="$APP_URI" \
     --attribute-mapping='google.subject=assertion.oid' \
     --attribute-condition="assertion.tid == '${TENANT}' && assertion.oid == '${AZ_PRINCIPAL}'"
   PROJECT_NUMBER="$(gcloud projects describe "$PROJECT" --format='value(projectNumber)')"
   FEDERATED_PRINCIPAL="principal://iam.googleapis.com/projects/$PROJECT_NUMBER/locations/global/workloadIdentityPools/$POOL/subject/$AZ_PRINCIPAL"
   ROLE='<approved-custom-vertex-prediction-role-id>'
   gcloud iam roles create "$ROLE" --project="$PROJECT" --title='Duit Vertex prediction' \
     --permissions=aiplatform.endpoints.predict --stage=GA
   gcloud projects add-iam-policy-binding "$PROJECT" --member="$FEDERATED_PRINCIPAL" \
     --role="projects/$PROJECT/roles/$ROLE" --condition=None --quiet >/dev/null
   ```

   First qualify that direct binding. If the API rejects an otherwise valid federated principal on a supported API surface, seek separate approval for impersonation of a dedicated Google service account. Bind `roles/iam.workloadIdentityUser` on that account to the exact `FEDERATED_PRINCIPAL`, grant the prediction role to that account instead and add `--service-account=<approved-account-email>` when generating the credential configuration. Do not add a service account key or grant broad administrative roles. [GenerateContent IAM permission](https://docs.cloud.google.com/gemini-enterprise-agent-platform/reference/rest/v1/projects.locations.endpoints/generateContent) · [Workload federation security practices](https://docs.cloud.google.com/iam/docs/best-practices-for-using-workload-identity-federation)

4. Generate the container credential description with a file-sourced JWT. The configuration contains trust metadata. Keep it environment-specific and outside Git.

   ```sh
   umask 077
   mkdir -p "$HOME/.config/duit/staging"
   gcloud iam workload-identity-pools create-cred-config \
     "projects/$PROJECT_NUMBER/locations/global/workloadIdentityPools/$POOL/providers/$PROVIDER" \
     --credential-source-file=/run/secrets/vertex-subject/azure.jwt --credential-source-type=text \
     --output-file="$HOME/.config/duit/staging/vertex-wif.json"
   ```

## Install and activate after deployment approval

Use the approved allocation wrapper and private Tailscale SSH with the existing strict host-key alias. Install the checked-out candidate's publisher and service files on the VM. Prepare `/etc/duit/vertex-subject.env` as root, mode 0600, with four non-secret identifiers:

```dotenv
VERTEX_AZURE_TENANT_ID=<approved-tenant-id>
VERTEX_AZURE_PRINCIPAL_ID=<dedicated-identity-principal-id>
VERTEX_AZURE_CLIENT_ID=<dedicated-identity-client-id>
VERTEX_AZURE_APP_ID_URI=<approved-application-id-uri>
```

Use `sudoedit /etc/duit/vertex-subject.env` after creating the file with `sudo install -m 0600 /dev/null /etc/duit/vertex-subject.env` on first installation. After secure transfer of the approved WIF configuration into the operator's protected staging directory on the VM, install it with `sudo install -o root -g 10001 -m 0640 <protected-source> /etc/duit/vertex-wif.json`. UID/GID 10001 belongs to the container's API user.

```sh
sudo install -D -m 0755 scripts/publish-vertex-subject.py /usr/local/lib/duit/publish-vertex-subject.py
sudo install -m 0644 ops/systemd/duit-vertex-subject.service ops/systemd/duit-vertex-subject.timer /etc/systemd/system/
sudo install -m 0644 ops/systemd/duit-vertex-subject.conf /etc/tmpfiles.d/
sudo systemd-tmpfiles --create /etc/tmpfiles.d/duit-vertex-subject.conf
sudo systemctl daemon-reload
sudo systemctl start duit-vertex-subject.service
sudo test -s /run/duit-vertex-subject/azure.jwt
sudo stat -c '%a %u %g' /run/duit-vertex-subject/azure.jwt
sudo systemctl enable --now duit-vertex-subject.timer
```

Expect file metadata `640 0 10001` and only status markers from the service. The host requests IMDS for the explicit identity and checks the returned assertion's tenant, principal, audience and expiry before an atomic rename. The API container gets a read-only directory mount. Google verifies the signed assertion. The application refreshes Google tokens through the existing Google auth SDK, off the reactive request threads. Verify ordinary application containers still lack access to IMDS, for example with a bounded probe to the IMDS instance metadata endpoint without requesting tokens. The tmpfiles rule creates the empty bind directory before Docker restores containers. During boot, inference fails closed until the host publishes its first assertion. Exercise cold start, timer recovery and application availability across that gap.

Set the candidate's protected backend environment as follows. Supply the Compose interpolation value through the same protected environment file.

```dotenv
GEMINI_TRANSPORT=vertex
VERTEX_PROJECT=duit-fyp
VERTEX_LOCATION=global
VERTEX_MODEL=gemini-3.5-flash-lite
VERTEX_EXTERNAL_ACCOUNT_FILE=/run/secrets/vertex-wif.json
VERTEX_WIF_HOST_PATH=/etc/duit/vertex-wif.json
```

Append `-f docker-compose.vertex.yml` after `-f docker-compose.prod.yml` in the selected deployment commands. Validate without printing the rendered environment.

```sh
docker compose --env-file "$APPROVED_ENV_FILE" -f docker-compose.prod.yml -f docker-compose.vertex.yml config --quiet
```

Local development uses `GEMINI_TRANSPORT=developer`, `GEMINI_API_KEY`, `GEMINI_BASE_URL` and `GEMINI_MODEL`. Vertex does not require the Developer API key. Leave `GOOGLE_APPLICATION_CREDENTIALS` pointed at the Vision JSON and preserve the Gmail OAuth client and encryption config. Embeddings remain independently disabled. Global Vertex is distinct from a regional data-residency guarantee. [Gemini model guide](https://docs.cloud.google.com/gemini/platform/models/guides/gemini-3-5-flash-lite)

## Live acceptance and rollback

- Start in an approved isolated synthetic database with the preserved migration history. Any shared staging database changes remain behind signed encrypted backup, private Blob read-back, isolated recovery and explicit V13 approval. Prepare an independent candidate artifact and checksum before any activation.
- Check one successful inference, then verify identity expiry and refresh without a personal login. Verify a removed or unauthorized principal cannot invoke Vertex, a failed refresh returns the public sanitized error, and no API secrets or financial content are recorded.
- Use identical labelled MYR fixtures for Vision and bill receipt extraction, Gmail OAuth and ingestion, statements and insights. Record sample count, field correctness, p50/p95 latency and input/output/total token counts. Verify bill guest permissions, Gmail repeated-sync deduplication, statement import persistence and plain provider failure UX.
- Compare Vertex and Developer API quality and latency on the same fixtures from each transport's supported runtime. Keep East Asia requests on Vertex. Record the transport, model, region, network path, and sample size so a transport comparison is not mistaken for a controlled geography comparison.
- Two historical statement 503s near 18 seconds and one successful 201 in 2.238 seconds do not establish an upstream cause. Use the existing `duit.provider.duration` timer and `duit.gemini.failures` counters (operation, transport, outcome, HTTP status) and `duit.gemini.tokens` (input, output, thinking, total) to investigate recurrences. Preserve deadlines, structured output and financial validation.
- Restore the previous approved application artifact and matching operator configuration if qualification fails. Disable the new timer only after removing the dependent Compose mount. Revoke the dedicated Google IAM binding, disable the WIF provider, and remove the dedicated Azure identity assignment only with approval. Leave the Vision credentials, prior artifacts, backup/cost-guard identity, DNS and database volumes intact. Never restore over subsequent valid writes or deletes.
