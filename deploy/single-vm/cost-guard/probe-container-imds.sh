#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 4 ]]; then
  printf '%s\n' 'Pass the four running container IDs in API, Caddy, PostgreSQL, Redis order.' >&2
  exit 2
fi
roles=(api caddy postgres redis)
metadata=(curl --noproxy '*' --silent --output /dev/null --write-out '%{http_code}'
  --connect-timeout 2 --max-time 4 -H 'Metadata: true'
  'http://169.254.169.254/metadata/instance/compute?api-version=2021-02-01')
host_status="$("${metadata[@]}")" || exit 1
if [[ "$host_status" != 200 ]]; then
  printf '%s\n' 'Host IMDS check failed. Container isolation is unconfirmed.' >&2
  exit 1
fi
printf '%s\n' 'HOST_IMDS_PASS'

all_denied=true
index=0
for container in "$@"; do
  role="${roles[index]}"
  if [[ ! "$container" =~ ^[a-f0-9]{12,64}$ ]]; then
    printf '%s\n' "IMDS_CONTAINER_INVALID service=$role" >&2
    exit 2
  fi
  runtime="$(docker inspect --format '{{.State.Pid}} {{.HostConfig.NetworkMode}}' "$container")"
  read -r pid network <<< "$runtime"
  if [[ ! "$pid" =~ ^[1-9][0-9]*$ || "$network" == host || "$network" == container:* ]]; then
    printf '%s\n' "IMDS_NAMESPACE_UNSAFE service=$role" >&2
    exit 2
  fi
  result=0
  http="$(nsenter -t "$pid" -n -- "${metadata[@]}")" || result=$?
  if [[ "$result" == 0 ]]; then
    printf '%s\n' "IMDS_REACHABLE service=$role http=$http"
    all_denied=false
  elif [[ "$http" == 000 && ( "$result" == 7 || "$result" == 28 ) ]]; then
    printf '%s\n' "IMDS_DENIED service=$role"
  else
    printf '%s\n' "IMDS_INCONCLUSIVE service=$role probe_exit=$result"
    all_denied=false
  fi
  index=$((index + 1))
done
[[ "$all_denied" == true ]]
