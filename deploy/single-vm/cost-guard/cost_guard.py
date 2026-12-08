"""Enforce an allocation lease on the existing Duit Azure VM."""
import argparse
from contextlib import contextmanager
from datetime import datetime
import fcntl
import json
import os
from pathlib import Path
import re
import tempfile
import time
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener
from zoneinfo import ZoneInfo

MYT = ZoneInfo('Asia/Kuala_Lumpur')
DEMO_START = int(datetime(2027, 1, 6, 23, 30, tzinfo=MYT).timestamp())
DEMO_END = int(datetime(2027, 1, 7, 18, tzinfo=MYT).timestamp())
ALLOWANCE = 2 * 60 * 60
MAX_ATTEMPTS = 3
RETRY_INTERVAL = 60
ACCEPTED_INTERVAL = 120
LEASE_TAG = 'DuitAllocationLease'
STATE_DIR = Path('/var/lib/duit-cost-guard')
RESOURCE = re.compile(
    r'/subscriptions/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}'
    r'/resourceGroups/rg-duit-stg-ea/providers/Microsoft.Compute/virtualMachines/vm-duit-stg-ea',
    re.IGNORECASE,
)
IMDS = 'http://169.254.169.254'
ARM = 'https://management.azure.com'
TOKEN_PATH = '/metadata/identity/oauth2/token?' + urlencode({
    'api-version': '2018-02-01', 'resource': ARM + '/',
})


class GuardError(Exception):
    """A sanitized operational outcome safe for the journal."""


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


HTTP = build_opener(ProxyHandler({}), NoRedirect())


def imds_json(path, category, http=HTTP):
    request = Request(IMDS + path, headers={'Metadata': 'true'})
    try:
        with http.open(request, timeout=5) as response:
            data = json.loads(response.read(256 * 1024))
            if not isinstance(data, dict):
                raise ValueError()
            return data
    except (ValueError, OSError, URLError) as error:
        raise GuardError(category) from error


def instance(http=HTTP):
    document = imds_json('/metadata/instance/compute?api-version=2021-02-01',
                         'instance_metadata_unavailable', http)
    target = document.get('resourceId', '')
    if not isinstance(target, str) or not RESOURCE.fullmatch(target):
        raise GuardError('unexpected_vm_identity')
    entries = document.get('tagsList', [])
    if not isinstance(entries, list) or any(not isinstance(t, dict) for t in entries):
        raise GuardError('instance_metadata_unavailable')
    tags = [t.get('value') for t in entries if t.get('name') == LEASE_TAG]
    return target, tags[0] if len(tags) == 1 and isinstance(tags[0], str) else None


def lease_start(lease, now):
    if not isinstance(lease, str) or not re.fullmatch(r'[0-9]{10}:[0-9a-f]{32}', lease):
        return None
    started = int(lease.split(':', 1)[0])
    return started if 0 < started <= now else None


def reason(now, lease, override_until=None):
    started = lease_start(lease, now)
    if DEMO_START <= now < DEMO_END:
        return 'demo_exception'
    if now >= DEMO_END and (started is None or started < DEMO_END):
        return 'demo_cutoff'
    if started is None:
        return 'untracked_allocation'
    if now < started + ALLOWANCE:
        return 'within_allowance'
    if override_until is not None and now < override_until:
        return 'maintenance'
    return 'lease_expired'


DUE = {'demo_cutoff', 'lease_expired'}


@contextmanager
def locked_state(directory):
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    with (directory / 'guard.lock').open('a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        path = directory / 'state.json'
        try:
            state = json.loads(path.read_bytes())
        except FileNotFoundError:
            state = {}
        except (ValueError, OSError) as error:
            raise GuardError('persistent_state_unavailable') from error
        if not isinstance(state, dict):
            raise GuardError('persistent_state_unavailable')
        yield path, state


def save(path, state):
    with tempfile.NamedTemporaryFile(mode='w', dir=path.parent, delete=False) as temp:
        new = Path(temp.name)
        try:
            json.dump(state, temp)
            temp.flush()
            os.fsync(temp.fileno())
            new.replace(path)
        finally:
            new.unlink(missing_ok=True)


def boot_state():
    try:
        boot_id = Path('/proc/sys/kernel/random/boot_id').read_text().strip()
        time_lines = Path('/proc/stat').read_text().splitlines()
        for line in time_lines:
            if boot_id and line.startswith('btime '):
                return boot_id, int(line.split()[1])
    except (OSError, ValueError):
        pass
    raise GuardError('boot_identity_unavailable')


def attest(directory, now, boot_id, target, observed_lease, expected_lease):
    if not isinstance(target, str) or not RESOURCE.fullmatch(target):
        raise GuardError('unexpected_vm_identity')
    if lease_start(expected_lease, now) is None or observed_lease != expected_lease:
        raise GuardError('authoritative_lease_not_visible_in_imds')
    with locked_state(directory) as (path, state):
        proof = state.get('attestation', {})
        if proof.get('boot_id') == boot_id and proof.get('lease') != expected_lease:
            raise GuardError('lease_cannot_change_during_boot')
        state['attestation'] = {'boot_id': boot_id, 'target': target, 'lease': expected_lease}
        save(path, state)


def trusted_allocation(directory, now, boot_id, boot_started, target):
    with locked_state(directory) as (_, state):
        proof = state.get('attestation', {})
        # shortcut: IMDS cannot prove a reboot kept the same allocation, so require fresh operator confirmation.
        if proof.get('boot_id') == boot_id:
            if target is not None and target.lower() != proof['target'].lower():
                raise GuardError('attested_vm_identity_changed')
            return proof['target'], proof['lease']
    # A boot before the fixed cutoff establishes that this guest was already up
    # before 18:00, even when IMDS has not yet caught up with the tag.
    if target is not None and boot_started < DEMO_END <= now:
        return target, None
    return None


def deallocate(target, http=HTTP):
    if not isinstance(target, str) or not RESOURCE.fullmatch(target):
        raise GuardError('unexpected_vm_identity')
    token = imds_json(TOKEN_PATH, 'managed_identity_unavailable', http).get('access_token')
    if not isinstance(token, str) or not re.fullmatch(r'[!-~]+', token):
        raise GuardError('managed_identity_token_invalid')
    request = Request(
        ARM + target + '/deallocate?api-version=2024-03-01', data=b'', method='POST',
        headers={'Authorization': 'Bearer ' + token},
    )
    try:
        with http.open(request, timeout=10) as response:
            return response.status
    except HTTPError as error:
        return error.code
    except (OSError, URLError) as error:
        raise GuardError('arm_transport_unavailable') from error


def check(directory, now, target, lease, *, check_only=False, send=deallocate):
    with locked_state(directory) as (path, state):
        maintenance = state.get('maintenance', {})
        until = maintenance.get('until') if maintenance.get('lease') == lease else None
        if isinstance(until, int) and now >= until:
            state.pop('maintenance', None)
        decision = reason(now, lease, until)
        if check_only or decision not in DUE:
            return decision
        key = [lease if lease_start(lease, now) else None, decision]
        attempt = state.get('attempt', {})
        if attempt.get('key') != key:
            attempt = {'key': key, 'count': 0, 'next': 0}
        if attempt.get('permanent'):
            return 'manual_deallocation_required'
        if now < attempt['next']:
            return 'retry_not_due'
        if attempt['count'] >= MAX_ATTEMPTS:
            return 'retry_budget_exhausted'
        attempt['count'] += 1
        attempt['next'] = now + RETRY_INTERVAL
        state['attempt'] = attempt
        save(path, state)  # An interrupted call still consumes an attempt.
        try:
            status = send(target)
        except GuardError as error:
            outcome = str(error)
        else:
            if status in (200, 202, 204):
                outcome = 'deallocation_accepted'
                attempt['next'] = now + ACCEPTED_INTERVAL
            elif status in (408, 409, 429) or 500 <= status <= 599:
                outcome = f'deallocation_retry_http_{status}'
            else:
                outcome = f'deallocation_rejected_http_{status}'
                attempt['permanent'] = True
        save(path, state)
        return f'{outcome} attempt={attempt["count"]}/{MAX_ATTEMPTS} trigger={decision}'


def maintenance(directory, now, lease, until, approval):
    if lease_start(lease, now) is None:
        raise GuardError('maintenance_requires_valid_lease')
    if until <= now:
        raise GuardError('maintenance_deadline_must_be_future')
    if (now < DEMO_END < until) or reason(now, lease) == 'demo_cutoff':
        raise GuardError('maintenance_cannot_cross_demo_cutoff')
    with locked_state(directory) as (path, state):
        attempt = state.get('attempt', {})
        if attempt.get('key', [None])[0] == lease and attempt.get('count', 0):
            raise GuardError('deallocation_already_attempted')
        state['maintenance'] = {'lease': lease, 'until': until, 'approval': approval}
        save(path, state)


def clear_maintenance(directory):
    with locked_state(directory) as (path, state):
        state.pop('maintenance', None)
        save(path, state)


def main():
    parser = argparse.ArgumentParser()
    modes = parser.add_subparsers(dest='command', required=True)
    modes.add_parser('check').add_argument('--check-only', action='store_true')
    confirm = modes.add_parser('attest')
    confirm.add_argument('--expected-lease', required=True)
    confirm.add_argument('--fresh-start', action='store_true')
    hold = modes.add_parser('maintenance')
    hold.add_argument('--until', required=True, help='Approved ISO 8601 MYT deadline with +08:00')
    hold.add_argument('--approval', required=True, help='Non-secret operator approval reference')
    modes.add_parser('clear-maintenance')
    args = parser.parse_args()
    try:
        if args.command == 'clear-maintenance':
            clear_maintenance(STATE_DIR)
            print('maintenance_cleared')
            return 0
        boot_id, boot_started = boot_state()
        now = int(time.time())
        try:
            target, observed = instance()
        except GuardError as error:
            if str(error) != 'instance_metadata_unavailable' or args.command == 'attest':
                raise
            target, observed = None, None
        if args.command == 'attest':
            started = lease_start(args.expected_lease, now)
            if started is None:
                raise GuardError('invalid_expected_lease')
            if args.fresh_start and (not started <= boot_started <= now or
                                     reason(now, args.expected_lease) in DUE):
                raise GuardError('fresh_allocation_boot_or_deadline_invalid')
            attest(STATE_DIR, now, boot_id, target, observed, args.expected_lease)
            end = started + ALLOWANCE
            if started < DEMO_END and end >= DEMO_START:
                end = DEMO_END
            deadline = datetime.fromtimestamp(end, MYT)
            print('lease_attested deadline_myt=' + deadline.isoformat())
            return 0
        trusted = trusted_allocation(STATE_DIR, now, boot_id, boot_started, target)
        if trusted is None:
            if args.command == 'maintenance':
                raise GuardError('maintenance_requires_attested_boot')
            print('allocation_unconfirmed observed=' + reason(now, observed))
            return 0
        target, lease = trusted
        if args.command == 'maintenance':
            try:
                until = datetime.fromisoformat(args.until)
                if until.utcoffset() != MYT.utcoffset(until):
                    raise ValueError()
            except ValueError as error:
                raise GuardError('maintenance_use_explicit_myt_deadline') from error
            if not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9._:#/-]{0,95}', args.approval):
                raise GuardError('maintenance_approval_reference_invalid')
            maintenance(STATE_DIR, now, lease, int(until.timestamp()), args.approval)
            print('maintenance_authorized_until=' + until.isoformat())
        else:
            result = check(STATE_DIR, now, target, lease, check_only=args.check_only)
            print(result)
            if result.startswith(('manual_deallocation_required', 'retry_budget_exhausted',
                                  'deallocation_rejected_', 'deallocation_retry_',
                                  'arm_transport_', 'managed_identity_')):
                return 1
    except GuardError as error:
        print(str(error))
        if args.command == 'attest' and str(error) in (
            'instance_metadata_unavailable', 'authoritative_lease_not_visible_in_imds',
        ):
            return 75
        return 1
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
