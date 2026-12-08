#!/usr/bin/env bash
set -euo pipefail

[[ "$(az account show --query name -o tsv --only-show-errors)" == "Azure for Students" ]] || {
  printf '%s\n' 'Select the Azure for Students subscription first.' >&2
  exit 1
}
cache="${XDG_CACHE_HOME:-$HOME/.cache}/duit-cost-guard"
mkdir -p -m 0700 "$cache"
lock="$cache/start.lock"
mkdir "$lock" || { printf '%s\n' 'A VM startup is already being handled on this machine.' >&2; exit 1; }
trap 'rmdir "$lock"' EXIT

vm_id="$(az vm show -g rg-duit-stg-ea -n vm-duit-stg-ea --query id -o tsv --only-show-errors)"
power_state() {
  az vm get-instance-view --ids "$vm_id" --query "instanceView.statuses[?starts_with(code, 'PowerState/')].code | [0]" -o tsv --only-show-errors
}
[[ "$(power_state)" == PowerState/deallocated ]] || {
  printf '%s\n' 'Start requires PowerState/deallocated. The current lease was preserved.' >&2
  exit 1
}
vm_user="$(az vm show --ids "$vm_id" --query osProfile.adminUsername -o tsv --only-show-errors)"
[[ "$vm_user" =~ ^[a-zA-Z_][a-zA-Z0-9_-]{0,31}$ ]] || {
  printf '%s\n' 'Azure did not return a valid SSH username. VM start was skipped.' >&2
  exit 1
}
lease="$(python3 -c 'import time, uuid; print(f"{int(time.time())}:{uuid.uuid4().hex}")')"
[[ "$lease" =~ ^[0-9]{10}:[0-9a-f]{32}$ ]] || exit 1
az tag update --resource-id "$vm_id" --operation Merge --tags "DuitAllocationLease=$lease" --only-show-errors -o none
[[ "$(az resource show --ids "$vm_id" --query tags.DuitAllocationLease -o tsv --only-show-errors)" == "$lease" ]] || {
  printf '%s\n' 'The allocation lease could not be verified. VM start was skipped.' >&2
  exit 1
}
[[ "$(power_state)" == PowerState/deallocated ]] || {
  printf '%s\n' 'The power state changed during startup. Check the VM manually.' >&2
  exit 1
}
az vm start --ids "$vm_id" --only-show-errors -o none
printf '%s\n' 'VM start accepted with a new two-hour allocation lease.'

guard=/opt/duit-frontend/tooling/cost-guard/cost_guard.py
ssh_options=(-nT -o BatchMode=yes -o StrictHostKeyChecking=yes -o IdentitiesOnly=yes
  -o ForwardAgent=no -o ClearAllForwardings=yes -o ControlPath=none
  -o ConnectTimeout=5 -o ServerAliveInterval=5 -o ServerAliveCountMax=2
  -i "$HOME/.ssh/duit-azure-staging")
remote_attest="test -f $guard || { echo guard_install_required >&2; exit 3; }; exec sudo -n /usr/bin/timeout 15s /usr/bin/python3 $guard attest --fresh-start --expected-lease $lease"

# The lease is from this start, so a still-visible tag from a previous boot cannot match it.
for attempt in {1..12}; do
  status=0
  ssh "${ssh_options[@]}" "$vm_user@13.70.26.213" "$remote_attest" || status=$?
  case "$status" in
    0) exit 0 ;;
    75|124|255)
      if (( attempt < 12 )); then
        printf 'Waiting for SSH or the current lease in IMDS (%s/12).\n' "$attempt" >&2
        sleep 5
      fi
      ;;
    *) break ;;
  esac
done
printf '%s\n' 'VM start succeeded, but the cost guard is unconfirmed. Keep the approved manual deallocation deadline. Do not start again.' >&2
exit 1
