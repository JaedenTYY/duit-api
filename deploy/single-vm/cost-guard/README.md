# Duit VM cost guard

The offline candidate is not installed. Approve the role assignment and the supervised installation and canary before running any Azure write or systemd installation command below. The first consolidated rollout already has its own approved December window and shutdown steps.

## Operation

Manually start from the operator Terminal with `bash start-test-session.sh`. The wrapper confirms Azure for Students and `PowerState/deallocated`, records a new allocation epoch and nonce in the VM's `DuitAllocationLease` tag, verifies the tag, and starts the exact VM. Two hours run from the UTC epoch recorded immediately before the start request, conservatively including allocation/startup overhead. An existing allocation, a guest restart and an Azure reboot preserve the tag. The timer reads it through IMDS. It ignores guest uptime and application traffic.

Use this wrapper for every fresh start after installation. The portal Start button has no lease-generation hook. A direct Portal or raw CLI start may inherit an old deadline or deallocate as untracked. Avoid parallel Starts from another terminal or the Portal. Management operations other than actual start remain available. Use the existing restricted SSH access and manual Azure deallocate command whenever appropriate.

The systemd timer checks every 15 seconds. It asks ARM to deallocate the VM after two hours. It makes at most three requests per deadline and allocation. Transient responses retry after about a minute. An accepted async request gets two minutes to complete before a retry. An authorization or other permanent rejection stops further requests and requires manual deallocation. No access token, credentials or response body goes in the journal or on disk. The VM identity has no new permission to read platform logs, start or restart VMs, or change tags.

From **6 January 2027 23:30 MYT** through **7 January 2027 18:00 MYT**, suspend the two-hour check. At **18:00 MYT** request deallocation for an allocation that spans the cutoff, including one with an active maintenance override. Any new lease issued after the cutoff uses the normal policy. Keep critical work clear of that cutoff. All dates use `Asia/Kuala_Lumpur`. The VM may take time to complete Azure deallocation after accepting the request. If the guest, Azure metadata or ARM is unavailable, the timer cannot guarantee a spending ceiling. Check Azure power state at the approved stop time.

## Approve and verify the role

Run only after explicit approval. Use your existing Azure operator identity in your Terminal. The role definition is assignable within `rg-duit-stg-ea` and its **only assignment** is the exact VM resource and current system-assigned identity. It adds one management-plane action and no data actions. Preserve the existing private Blob role assignment.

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

## Install without enabling, then canary

After both approvals, transfer only the reviewed scripts and units over the existing restricted SSH connection. Install root-owned copies. Leave the timer disabled for the supervised permission test.

```bash
sudo install -d -m 0755 /opt/duit-frontend/tooling/cost-guard
sudo install -m 0644 cost_guard.py /opt/duit-frontend/tooling/cost-guard/
sudo install -m 0644 duit-cost-guard.service duit-cost-guard.timer /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl is-enabled duit-cost-guard.timer
sudo python3 /opt/duit-frontend/tooling/cost-guard/cost_guard.py check --check-only
```

Expect `disabled` for the timer and `within_allowance` for a fresh normal test session started through the wrapper. Check that the boot metadata sees the new tag before enabling the timer. Record the same tag and deadline before and after an authorized reboot. With a verified expired lease on that same supervised test session, no critical operation in progress and explicit canary deallocation approval, run `sudo systemctl start duit-cost-guard.service` while the timer remains disabled. Confirm Azure reaches `PowerState/deallocated` from the operator Terminal. This is the positive managed-identity permission test. Offline tests prove the exact action, hardcoded target boundary and no access to other VM IDs. Do not make a negative deallocation attempt on another real VM.

Start a second approved session using the wrapper. Confirm the lease changed and `check --check-only` is `within_allowance`. After the real canary and reboot checks pass, use the separate enablement approval to run:

```bash
sudo systemctl enable --now duit-cost-guard.timer
systemctl list-timers --all duit-cost-guard.timer
sudo journalctl -u duit-cost-guard.service -n 15 --no-pager
```

Check that the timer runs under the expected unit, the existing services are healthy and the previously scoped backup permissions still work. The test does not authorize an application deployment.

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
