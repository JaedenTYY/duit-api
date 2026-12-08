# Duit VM cost guard

The VM identity has the approved exact-scope role. This guest candidate awaits live qualification. The operator starts the VM manually. Keep the timer disabled through the live canary and obtain separate approval before enabling it.

## Operation

Copy [tailnet-ssh.conf.example](tailnet-ssh.conf.example) to `tailnet-ssh.conf` beside the startup wrapper. Replace the placeholder with the verified VM Tailscale IPv4. Set mode 0600. Keep the dedicated SSH identity, strict host-key checking and `HostKeyAlias 13.70.26.213`. Confirm your Mac is connected to the approved tailnet.

Manually start from any directory in the operator Terminal:

```bash
bash "/Users/jaedenting/Dev/duit-deployment/staging/vm-cost-guard/start-test-session.sh"
```

The wrapper confirms Azure for Students and `PowerState/deallocated`, writes and verifies a new `DuitAllocationLease` tag and starts the exact VM. The wrapper rejects a missing or non-Tailscale SSH destination before calling Azure. It uses the existing trusted host key and dedicated identity over Tailscale. The installed guest guard accepts the lease only when IMDS matches, the boot followed issuance and the lease has time remaining. Expect `lease_attested deadline_myt=…`. The timer stays in its existing state.

Allow up to 12 bounded attempts for SSH or IMDS to become ready. If the wrapper reports an unconfirmed guard, the VM may already be running. Keep the approved manual stop time and check Azure instead of running a second start. On the first qualification boot, `guard_install_required` is expected until the candidate is installed disabled. An ordinary lease runs two hours from the epoch recorded just before the start request, including startup overhead. A reboot preserves that epoch and needs reconfirmation of the same lease because the guest cannot identify a new allocation from a reboot alone. Normal enforcement ignores application traffic. [Azure IMDS](https://learn.microsoft.com/en-us/azure/virtual-machines/instance-metadata-service) · [OpenSSH host-key checks](https://man.openbsd.org/ssh_config.5)

Use this wrapper for every fresh start. A direct Azure Portal or CLI start can retain an old tag. Keep start operations in one operator session. Management operations other than actual start remain available. Use the restricted tailnet connection for operator access. Keep the public SSH rule restricted until the effective tailnet rule and a cold startup over private SSH have passed. Manual Azure deallocation remains available.

The systemd timer checks every 15 seconds. It asks ARM to deallocate the VM after two hours. It makes at most three requests per deadline and allocation. Transient responses retry after about a minute. An accepted async request gets two minutes to complete before a retry. An authorization or other permanent rejection stops further requests and requires manual deallocation. No access token, credentials or response body goes in the journal or on disk. The VM identity has no new permission to read platform logs, start or restart VMs, or change tags.

From **6 January 2027 23:30 MYT** through **7 January 2027 18:00 MYT**, suspend the two-hour check. At **18:00 MYT** request deallocation for an allocation that spans the cutoff, including one with an active maintenance override. Any new lease issued after the cutoff uses the normal policy. Keep critical work clear of that cutoff. All dates use `Asia/Kuala_Lumpur`. The VM may take time to complete Azure deallocation after accepting the request. If the guest, Azure metadata or ARM is unavailable, the timer cannot guarantee a spending ceiling. Check Azure power state at the approved stop time. Reconfirm promptly after a reboot. If a reboot at or after 18:00 has no trusted lease, use manual deallocation for the demo allocation.

## Verify the scoped role

The role and assignment already exist. Use the creation steps only for recovery after separate approval. Use your existing Azure operator identity in your Terminal. The role definition is assignable within `rg-duit-stg-ea` and its **only assignment** is the exact VM resource and current system-assigned identity. It adds one management-plane action and no data actions. Preserve the existing private Blob role assignment.

```bash
az account set --subscription "Azure for Students" || exit 1
[[ "$(az account show --query name -o tsv --only-show-errors)" == "Azure for Students" ]] || exit 1
sub_id="$(az account show --query id -o tsv --only-show-errors)" || exit 1
vm_id="$(az vm show -g rg-duit-stg-ea -n vm-duit-stg-ea --query id -o tsv --only-show-errors)" || exit 1
role_name="Duit Staging VM Deallocator"
group_scope="/subscriptions/$sub_id/resourceGroups/rg-duit-stg-ea"
[[ "$vm_id" == "$group_scope/providers/Microsoft.Compute/virtualMachines/vm-duit-stg-ea" ]] || exit 1
principal_id="$(az vm show --ids "$vm_id" --query identity.principalId -o tsv --only-show-errors)" || exit 1
[[ -n "$principal_id" ]] || exit 1
set -o pipefail
role_count="$(az role definition list --name "$role_name" --scope "$group_scope" --query 'length(@)' -o tsv)"
case "$role_count" in
  0)
    umask 077
    role_file="$(mktemp)"
    jq --arg scope "$group_scope" '.AssignableScopes = [$scope]' deallocate-role.json > "$role_file" || exit 1
    az role definition create --role-definition "$role_file" --only-show-errors -o none || exit 1
    rm "$role_file"
    ;;
  1) ;;
  *) exit 1 ;;
esac
role_json="$(az role definition list --name "$role_name" --scope "$group_scope" -o json --only-show-errors)" || exit 1
jq -e --arg scope "$group_scope" '
  length==1 and .[0].assignableScopes==[$scope]
  and (.[0].permissions | length==1 and
    (.[0] | .actions==["Microsoft.Compute/virtualMachines/deallocate/action"]
      and (.notActions // [])==[] and (.dataActions // [])==[] and (.notDataActions // [])==[]))
' <<< "$role_json" || exit 1
role_id="$(jq -er '.[0].id' <<< "$role_json")" || exit 1
assignments="$(az role assignment list --scope "$vm_id" --assignee-object-id "$principal_id" \
  --only-show-errors -o json)" || exit 1
assignment_id="$(jq -r --arg scope "$vm_id" --arg role "$role_name" '
  [.[] | select((.scope|ascii_downcase)==($scope|ascii_downcase) and .roleDefinitionName==$role) | .id][0] // ""
' <<< "$assignments")" || exit 1
if [[ -z "$assignment_id" ]]; then
  assignment_id="$(az role assignment create --assignee-object-id "$principal_id" \
    --assignee-principal-type ServicePrincipal --role "$role_id" --scope "$vm_id" \
    --query id -o tsv --only-show-errors)" || exit 1
fi
```

Record the exact new assignment ID privately. List assignments at the exact VM scope and inherited levels using the operator identity. Match the one new role to the exact principal and resource. Preserve the existing storage contributor assignment and check that the VM identity still has no other compute privileges. The role's `AssignableScopes` merely limits where it can be assigned. The actual assignment must never target the group.

## Install disabled and qualify in a user-started session

During the approved live session, transfer the reviewed scripts and units with `scp -F` using the same operator configuration as the startup wrapper. From the transferred cost-guard directory on the VM, install root-owned copies and confirm the timer is disabled and inactive.

```bash
sudo install -d -m 0755 /opt/duit-frontend/tooling/cost-guard
sudo install -m 0644 cost_guard.py /opt/duit-frontend/tooling/cost-guard/
sudo install -m 0755 probe-container-imds.sh /opt/duit-frontend/tooling/cost-guard/
sudo install -m 0644 duit-cost-guard.service duit-cost-guard.timer /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl disable --now duit-cost-guard.timer
sudo systemctl is-enabled duit-cost-guard.timer
sudo systemctl is-active duit-cost-guard.timer
```

Expect `disabled` and `inactive`. Those two status commands can return a nonzero shell exit status for the expected result.

1. Use the active Compose array from the VM runbook to verify the host reaches IMDS and each application container cannot. The probe discards the metadata response and never requests an identity token.

   ```bash
   sudo /opt/duit-frontend/tooling/cost-guard/probe-container-imds.sh \
     "$("${compose[@]}" ps -q api)" "$("${compose[@]}" ps -q caddy)" \
     "$("${compose[@]}" ps -q postgres)" "$("${compose[@]}" ps -q redis)"
   ```

   Require `HOST_IMDS_PASS` and four `IMDS_DENIED` lines. Any reachable or inconclusive result blocks the canary. Restrict forwarding from the application networks to 169.254.169.254 with a persistent host rule, then retest host backup access and all four namespaces. An Azure NSG does not provide guest-local IMDS isolation. [Azure IMDS](https://learn.microsoft.com/en-us/azure/virtual-machines/instance-metadata-service) · [Docker firewall and forwarding](https://docs.docker.com/engine/network/firewall-iptables/)

2. Start with the wrapper. After one-time disabled installation or a supervised reboot of that same allocation, read the non-secret lease from Azure in the operator Terminal.

   ```bash
   expected_lease="$(az vm show -g rg-duit-stg-ea -n vm-duit-stg-ea \
     --query tags.DuitAllocationLease -o tsv --only-show-errors)"
   ```

   In the strict Tailscale SSH session opened using `ssh -F`, set `expected_lease` from the current wrapper-issued allocation. After a reboot verify the lease still matches the one recorded before reboot. Use manual deallocation if allocation provenance is uncertain.

   ```bash
   guard=/opt/duit-frontend/tooling/cost-guard/cost_guard.py
   sudo python3 "$guard" check --check-only
   sudo python3 "$guard" attest --expected-lease "$expected_lease"
   sudo python3 "$guard" check --check-only
   ```

   Before attestation, expect `allocation_unconfirmed` even when IMDS exposes a missing or expired lease. The wrapper detects a stale value and retries without arming the guard. Confirm automatic attestation on a subsequent wrapper cold start and record both allocation deadlines. Exercise missing and stale cases offline if live IMDS does not produce them. After an approved reboot, compare the deadline after reconfirming and rerun the container isolation probe. During qualification, deallocate manually if any assertion fails or the approved cost window ends.

3. During one of those approved allocations, wait for the recorded two-hour deadline. Verify `lease_expired` using `check --check-only` and confirm critical work is finished and canary deallocation is authorized. With the timer disabled, issue one supervised service invocation. This exercises the assigned identity against the actual ARM action.

   ```bash
   sudo systemctl start duit-cost-guard.service
   ```

   From the operator Terminal, confirm Azure reaches `PowerState/deallocated`. If the request fails, record the sanitized category and deallocate manually. Use the scope and action checks to verify the permission boundary. Avoid deallocation attempts against other VMs.

Only after the live checks and separate enablement approval, run:

```bash
sudo systemctl enable --now duit-cost-guard.timer
systemctl list-timers --all duit-cost-guard.timer
sudo journalctl -u duit-cost-guard.service -n 15 --no-pager
```

Check that the timer runs under the expected unit, the existing services are healthy and the scoped backup permissions still work. Qualify the guard separately from application deployment.

## Maintenance, manual stop and undo

Before a critical backup or migration, obtain approval for a concrete MYT deadline and record the approval reference. Set the override before touching the database. It is scoped to the current lease, survives reboot, and expires automatically. It cannot extend the demonstration cutoff or cancel a deallocation already requested. Use a deadline that includes safe time to finish or stop the operation.

```bash
# Set these two values from a real operation approval.
sudo python3 /opt/duit-frontend/tooling/cost-guard/cost_guard.py maintenance \
  --until "$approved_maintenance_end_myt" --approval "$approved_operation_ref"
sudo python3 /opt/duit-frontend/tooling/cost-guard/cost_guard.py check --check-only
# Only after the operation finishes safely, clear the hold.
sudo python3 /opt/duit-frontend/tooling/cost-guard/cost_guard.py clear-maintenance
```

For a manual stop in Azure, use the existing deallocate command. An expired session may already be deallocating. Always verify the final power state. Azure guest shutdown or a stopped allocated VM can retain compute charges.

```bash
az vm deallocate -g rg-duit-stg-ea -n vm-duit-stg-ea --only-show-errors
az vm get-instance-view -g rg-duit-stg-ea -n vm-duit-stg-ea \
  --query "instanceView.statuses[?starts_with(code, 'PowerState/')].code | [0]" -o tsv --only-show-errors
```

If the guard has to be withdrawn after approval, disable its timer with `sudo systemctl disable --now duit-cost-guard.timer` and confirm the timer is inactive. With authorization, remove only the recorded newly created role assignment by ID, preserving backups and all pre-existing access. Resume manual deallocation with the same power-state proof. A timer call already accepted by Azure is still in flight.

## Cost

At USD 0.0526 per hour, a full two-hour session is about USD 0.11 compute. The demo exception is 18.5 hours and about USD 0.97 of compute if continuously allocated for that whole exception. An ordinary lease used immediately beforehand adds up to USD 0.11. After the demo cutoff, normal sessions resume. Typical retained resources are about USD 6.10 per 30 days. The 60-day estimate using the demo exception plus four two-hour sessions is about USD 13.58, excluding extra storage operations, egress, provider calls and tax. Keep the Azure for Students spending limit and USD 20 alert. The 96-hour continuous estimate is historical and is superseded by this cap and demo exception. [Azure VM billing](https://learn.microsoft.com/en-us/azure/virtual-machines/states-billing) · [Azure retail prices](https://learn.microsoft.com/en-us/rest/api/cost-management/retail-prices/azure-retail-prices)
