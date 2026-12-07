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
lease="$(python3 -c 'import time, uuid; print(f"{int(time.time())}:{uuid.uuid4().hex}")')"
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
