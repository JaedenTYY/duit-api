from datetime import datetime
import json
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import Mock, patch

import cost_guard as guard

TARGET = ('/subscriptions/10000000-0000-0000-0000-000000000001/resourceGroups/'
          'rg-duit-stg-ea/providers/Microsoft.Compute/virtualMachines/vm-duit-stg-ea')
BASE = int(datetime(2027, 1, 5, 10, tzinfo=guard.MYT).timestamp())


def lease(start, nonce='a'):
    return f'{start}:{nonce * 32}'


class DeadlineTest(unittest.TestCase):
    def test_two_hours_across_reboot_and_fresh_allocation(self):
        earlier = lease(BASE)
        self.assertEqual(guard.reason(BASE + 7199, earlier), 'within_allowance')
        # A new Python process after reboot sees the same persisted Azure tag.
        self.assertEqual(guard.reason(BASE + 7200, earlier), 'lease_expired')
        self.assertEqual(guard.reason(BASE + 7201, lease(BASE + 7201, 'b')), 'within_allowance')

    def test_demo_and_exact_cutoff_in_malaysia(self):
        start, end = guard.DEMO_START, guard.DEMO_END
        self.assertEqual(datetime.fromtimestamp(start, guard.MYT).isoformat(), '2027-01-06T23:30:00+08:00')
        self.assertEqual(datetime.fromtimestamp(end, guard.MYT).isoformat(), '2027-01-07T18:00:00+08:00')
        earlier = lease(start - 3 * 3600)
        self.assertEqual(guard.reason(start - 1, earlier), 'lease_expired')
        self.assertEqual(guard.reason(start, earlier), 'demo_exception')
        self.assertEqual(guard.reason(end - 1, lease(end - 10)), 'demo_exception')
        self.assertEqual(guard.reason(end, lease(end - 10), end + 3600), 'demo_cutoff')
        self.assertEqual(guard.reason(end, earlier), 'demo_cutoff')
        self.assertEqual(guard.reason(end, lease(end, 'b')), 'within_allowance')
        self.assertEqual(guard.reason(end + 7200, lease(end, 'b')), 'lease_expired')

    def test_bad_or_future_tags_get_no_new_lease(self):
        for invalid in (None, 'bad', ':', lease(BASE + 1)):
            self.assertEqual(guard.reason(BASE, invalid), 'untracked_allocation')


class StateTest(unittest.TestCase):
    def setUp(self):
        self.tmp = TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.state = Path(self.tmp.name)
        self.lease = lease(BASE)
        self.due = BASE + guard.ALLOWANCE

    def check(self, now, send, allocation=None, check_only=False):
        return guard.check(self.state, now, TARGET, allocation or self.lease, send=send, check_only=check_only)

    def test_maintenance_expiry_clear_and_generation_isolation(self):
        end = self.due + 300
        guard.maintenance(self.state, BASE, self.lease, end, 'operator-approval-1')
        send = Mock(return_value=202)
        self.assertEqual(self.check(end - 1, send), 'maintenance')
        previous_expired = lease(BASE - 100, 'b')
        self.assertEqual(self.check(end - 1, send, previous_expired, True), 'lease_expired')
        self.assertEqual(self.check(end, send, check_only=True), 'lease_expired')
        send.assert_not_called()
        guard.clear_maintenance(self.state)
        self.assertIn('deallocation_accepted', self.check(end - 1, send))

    def test_maintenance_cannot_cross_hard_cutoff_or_omit_a_deadline(self):
        end = guard.DEMO_END
        with self.assertRaisesRegex(guard.GuardError, 'cannot_cross_demo_cutoff'):
            guard.maintenance(self.state, end - 100, lease(end - 100), end + 1, 'ref-1')
        with self.assertRaisesRegex(guard.GuardError, 'deadline_must_be_future'):
            guard.maintenance(self.state, BASE, self.lease, BASE, 'ref-1')

    def test_retries_are_persisted_and_new_allocation_has_its_own_budget(self):
        send = Mock(side_effect=[503, guard.GuardError('arm_transport_unavailable'), 429, 200])
        self.assertIn('retry_http_503', self.check(self.due, send))
        self.assertEqual(self.check(self.due + 59, send), 'retry_not_due')
        self.assertIn('arm_transport_unavailable', self.check(self.due + 60, send))
        self.assertIn('retry_http_429', self.check(self.due + 120, send))
        self.assertEqual(self.check(self.due + 180, send), 'retry_budget_exhausted')
        self.assertEqual(send.call_count, 3)
        self.assertIn('accepted attempt=1/3', self.check(self.due + 7300, send, lease(self.due + 100, 'b')))

    def test_denied_request_stops_and_accepted_request_retries_only_after_grace(self):
        send = Mock(return_value=403)
        self.assertIn('rejected_http_403', self.check(self.due, send))
        self.assertEqual(self.check(self.due + 100, send), 'manual_deallocation_required')
        send.assert_called_once_with(TARGET)
        with self.assertRaisesRegex(guard.GuardError, 'deallocation_already_attempted'):
            guard.maintenance(self.state, self.due, self.lease, self.due + 300, 'ref-1')
        accept = Mock(return_value=202)
        fresh = lease(self.due, 'c')
        self.assertIn('accepted', self.check(self.due + 7200, accept, fresh))
        self.assertEqual(self.check(self.due + 7319, accept, fresh), 'retry_not_due')
        self.assertIn('accepted attempt=2/3', self.check(self.due + 7320, accept, fresh))

    def test_demo_cutoff_gets_its_own_attempts_after_earlier_failure(self):
        start, end = guard.DEMO_START, guard.DEMO_END
        earlier = lease(start - 10000)
        send = Mock(side_effect=[403, 202])
        self.assertIn('rejected_http_403', self.check(start - 1, send, earlier))
        self.assertEqual(self.check(start, send, earlier), 'demo_exception')
        self.assertIn('trigger=demo_cutoff', self.check(end, send, earlier))


class ContainerProbeTest(unittest.TestCase):
    def simulate(self, case):
        script = Path(__file__).with_name('probe-container-imds.sh')
        with TemporaryDirectory() as path:
            root = Path(path)
            tool = root / 'fake'
            tool.write_text("""#!/usr/bin/env python3
import os
from pathlib import Path
import sys

name = Path(sys.argv[0]).name
case = os.environ['DUIT_TEST_IMDS_CASE']
if name == 'curl':
    print('200', end='')
elif name == 'docker':
    print('123 host' if case == 'host_network' else '123 bridge')
elif case == 'reachable':
    print('403', end='')
else:
    print('000', end='')
    sys.exit(28)
""")
            tool.chmod(0o755)
            for executable in ('curl', 'docker', 'nsenter'):
                (root / executable).symlink_to(tool)
            return subprocess.run(
                ['bash', script, *[digit * 12 for digit in 'abcd']],
                env={**os.environ, 'PATH': f'{root}:{os.environ["PATH"]}', 'DUIT_TEST_IMDS_CASE': case},
                capture_output=True, text=True, timeout=5,
            )

    def test_isolation_requires_host_control_and_four_denied_namespaces(self):
        result = self.simulate('denied')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn('HOST_IMDS_PASS', result.stdout)
        self.assertEqual(result.stdout.count('IMDS_DENIED'), 4)

    def test_http_error_is_reachable_and_host_network_is_unsafe(self):
        result = self.simulate('reachable')
        self.assertEqual(result.returncode, 1)
        self.assertEqual(result.stdout.count('http=403'), 4)
        result = self.simulate('host_network')
        self.assertEqual(result.returncode, 2)
        self.assertIn('IMDS_NAMESPACE_UNSAFE', result.stderr)


class AttestationTest(unittest.TestCase):
    def setUp(self):
        self.tmp = TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.state = Path(self.tmp.name)

    def test_unmatched_or_missing_lease_cannot_arm(self):
        current = lease(BASE)
        for visible in (None, lease(BASE - 7200, 'b')):
            with self.assertRaisesRegex(guard.GuardError, 'not_visible_in_imds'):
                guard.attest(self.state, BASE + 1, 'fresh-boot', TARGET, visible, current)
        self.assertIsNone(guard.trusted_allocation(self.state, BASE + 1, 'fresh-boot', BASE, TARGET))

    def test_stale_lease_following_fresh_boot_never_calls_arm(self):
        old = lease(BASE)
        guard.attest(self.state, BASE, 'old-boot', TARGET, old, old)
        for visible in (None, old):
            with (
                patch.object(guard, 'STATE_DIR', self.state),
                patch.object(guard, 'boot_state', return_value=('fresh-boot', BASE + 7300)),
                patch.object(guard, 'instance', return_value=(TARGET, visible)),
                patch.object(guard.time, 'time', return_value=BASE + 7301),
                patch.object(guard, 'check') as azure_check,
                patch('sys.argv', ['cost_guard.py', 'check']),
            ):
                self.assertEqual(guard.main(), 0)
            azure_check.assert_not_called()

    def test_confirmed_reboot_keeps_deadline_and_tolerates_temporary_metadata_loss(self):
        original = lease(BASE)
        guard.attest(self.state, BASE, 'first', TARGET, original, original)
        self.assertEqual(guard.trusted_allocation(self.state, BASE + 1, 'first', BASE, None),
                         (TARGET, original))
        self.assertIsNone(guard.trusted_allocation(self.state, BASE + 7199, 'reboot', BASE + 7190, TARGET))
        guard.attest(self.state, BASE + 7199, 'reboot', TARGET, original, original)
        target, stored = guard.trusted_allocation(self.state, BASE + 7200, 'reboot', BASE + 7190, TARGET)
        self.assertEqual(guard.reason(BASE + 7200, stored), 'lease_expired')
        self.assertEqual(target, TARGET)

    def test_same_boot_cannot_replace_an_attested_deadline(self):
        original = lease(BASE)
        modified = lease(BASE + 1, 'b')
        guard.attest(self.state, BASE, 'original', TARGET, original, original)
        with self.assertRaisesRegex(guard.GuardError, 'cannot_change_during_boot'):
            guard.attest(self.state, BASE + 1, 'original', TARGET, modified, modified)

    def test_cutoff_catches_a_boot_already_up_but_not_a_new_post_cutoff_boot(self):
        end = guard.DEMO_END
        self.assertIsNone(guard.trusted_allocation(self.state, end - 1, 'already-up', end - 90, TARGET))
        self.assertEqual(guard.trusted_allocation(self.state, end, 'already-up', end - 90, TARGET),
                         (TARGET, None))
        self.assertEqual(guard.reason(end, None), 'demo_cutoff')
        self.assertIsNone(guard.trusted_allocation(self.state, end + 2, 'fresh', end + 1, TARGET))


    def run_attestation(self, expected, now, boot_started, observed=None, error=None):
        with (
            patch.object(guard, 'STATE_DIR', self.state),
            patch.object(guard, 'boot_state', return_value=('fresh-boot', boot_started)),
            patch.object(guard, 'instance', return_value=(TARGET, observed), side_effect=error),
            patch.object(guard.time, 'time', return_value=now),
            patch.object(guard, 'deallocate') as azure_action,
            patch('sys.argv', ['cost_guard.py', 'attest', '--fresh-start', '--expected-lease', expected]),
            patch('builtins.print') as output,
        ):
            status = guard.main()
        azure_action.assert_not_called()
        return status, output.call_args.args[0]

    def test_automatic_attestation_waits_for_fresh_imds_and_reports_demo_cutoff(self):
        start = guard.DEMO_START
        expected = lease(start, 'c')
        for observed in (None, lease(start - 7200)):
            status, _ = self.run_attestation(expected, start + 1, start, observed)
            self.assertEqual(status, 75)
        status, _ = self.run_attestation(expected, start + 1, start,
                                         error=guard.GuardError('instance_metadata_unavailable'))
        self.assertEqual(status, 75)
        self.assertFalse((self.state / 'state.json').exists())
        status, output = self.run_attestation(expected, start + 2, start, expected)
        self.assertEqual(status, 0)
        self.assertEqual(output, 'lease_attested deadline_myt=2027-01-07T18:00:00+08:00')

    def test_automatic_attestation_rejects_a_preexisting_boot_or_expired_lease(self):
        current = lease(BASE)
        for now, boot_started in ((BASE + 1, BASE - 1), (BASE + guard.ALLOWANCE, BASE)):
            status, output = self.run_attestation(current, now, boot_started, current)
            self.assertEqual(status, 1)
            self.assertEqual(output, 'fresh_allocation_boot_or_deadline_invalid')
        self.assertFalse((self.state / 'state.json').exists())


class AzureBoundaryTest(unittest.TestCase):
    def test_role_contains_only_the_one_management_action(self):
        role = json.loads(Path(__file__).with_name('deallocate-role.json').read_bytes())
        self.assertEqual(role['Actions'], ['Microsoft.Compute/virtualMachines/deallocate/action'])
        self.assertEqual(role['AssignableScopes'], ['/subscriptions/SUBSCRIPTION_ID/resourceGroups/rg-duit-stg-ea'])
        self.assertFalse(role['DataActions'] or role['NotActions'] or role['NotDataActions'])

    def test_identity_and_http_request_can_only_target_dedicated_vm(self):
        http = Mock()
        reply = Mock()
        reply.status = 202
        reply.read.return_value = b'{"access_token":"test-token-only"}'
        http.open.return_value.__enter__ = Mock(return_value=reply)
        http.open.return_value.__exit__ = Mock()
        self.assertEqual(guard.deallocate(TARGET, http), 202)
        identity, action = [call.args[0] for call in http.open.call_args_list]
        self.assertTrue(identity.full_url.startswith(guard.IMDS + '/metadata/identity/'))
        self.assertEqual(identity.get_header('Metadata'), 'true')
        self.assertEqual(action.method, 'POST')
        self.assertEqual(action.full_url, guard.ARM + TARGET + '/deallocate?api-version=2024-03-01')
        self.assertEqual(action.get_header('Authorization'), 'Bearer test-token-only')
        http.reset_mock()
        with self.assertRaisesRegex(guard.GuardError, 'unexpected_vm_identity'):
            guard.deallocate(TARGET.replace('vm-duit-stg-ea', 'vm-other'), http)
        http.open.assert_not_called()

    def test_metadata_does_not_need_arm_read_permissions(self):
        http = Mock()
        value = lease(BASE)
        document = {'resourceId': TARGET, 'tagsList': [{'name': guard.LEASE_TAG, 'value': value}]}
        reply = Mock()
        reply.read.return_value = json.dumps(document).encode()
        http.open.return_value.__enter__ = Mock(return_value=reply)
        http.open.return_value.__exit__ = Mock()
        self.assertEqual(guard.instance(http), (TARGET, value))
        http.open.assert_called_once()
        self.assertIn('/metadata/instance/compute?', http.open.call_args.args[0].full_url)


AZ_STUB = '''#!/usr/bin/env python3
import os
from pathlib import Path
import sys

argv = sys.argv[1:]
commands = Path(os.environ['AZ_TEST_COMMANDS'])
with commands.open('a') as log:
    log.write(' '.join(argv) + '\\n')
if argv[:2] == ['account', 'show']:
    print('Azure for Students')
elif argv[:2] == ['vm', 'show']:
    print('staging-operator' if 'osProfile.adminUsername' in argv else 'test-vm-id')
elif argv[:2] == ['vm', 'get-instance-view']:
    seen = commands.read_text().count('vm get-instance-view')
    print(os.environ.get('AZ_TEST_LATE_STATE', os.environ['AZ_TEST_STATE']) if seen > 1 else os.environ['AZ_TEST_STATE'])
elif argv[:2] == ['tag', 'update']:
    Path(os.environ['AZ_TEST_TAG']).write_text(next(a.split('=', 1)[1] for a in argv if a.startswith('DuitAllocationLease=')))
elif argv[:2] == ['resource', 'show'] and not os.environ.get('AZ_TEST_BAD_TAG'):
    print(Path(os.environ['AZ_TEST_TAG']).read_text())
'''


SSH_STUB = '''#!/usr/bin/env python3
import os
from pathlib import Path
import json
import sys

if '-G' in sys.argv:
    config = Path(sys.argv[sys.argv.index('-F') + 1]).read_text()
    print('hostname ' + next(line.split()[1] for line in config.splitlines() if line.strip().startswith('HostName ')))
    sys.exit(0)
log = Path(os.environ['SSH_TEST_COMMANDS'])
with log.open('a') as file:
    file.write(json.dumps(sys.argv[1:]) + '\\n')
codes = os.environ.get('SSH_TEST_STATUS', '0').split(',')
sys.exit(int(codes[min(len(log.read_text().splitlines()) - 1, len(codes) - 1)]))
'''


class OperatorStartTest(unittest.TestCase):
    def simulate(self, state, target='100.64.23.17', **overrides):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            for name, source in {'az': AZ_STUB, 'ssh': SSH_STUB, 'sleep': '#!/bin/bash\nexit 0\n'}.items():
                cli = root / name
                cli.write_text(source)
                cli.chmod(0o700)
            tooling = root / 'operator'
            tooling.mkdir()
            source = Path(__file__).resolve().parent
            start = tooling / 'start-test-session.sh'
            start.write_bytes((source / start.name).read_bytes())
            if target is not None:
                template = (source / 'tailnet-ssh.conf.example').read_text()
                (tooling / 'tailnet-ssh.conf').write_text(
                    template.replace('replace-with-vm-tailnet-ip.invalid', target))
            log = root / 'az.log'
            ssh_log = root / 'ssh.log'
            result = subprocess.run(
                ['bash', str(start)],
                env={**os.environ, 'PATH': f'{root}:{os.environ["PATH"]}',
                     'XDG_CACHE_HOME': str(root / 'cache'), 'AZ_TEST_STATE': state,
                     'AZ_TEST_COMMANDS': str(log), 'AZ_TEST_TAG': str(root / 'tag'),
                     'SSH_TEST_COMMANDS': str(ssh_log), **overrides},
                cwd=root, capture_output=True, text=True, timeout=15,
            )
            ssh_calls = [json.loads(line) for line in ssh_log.read_text().splitlines()] if ssh_log.exists() else []
            return result, log.read_text().splitlines() if log.exists() else [], ssh_calls

    def test_starts_once_and_passes_verified_lease_over_strict_ssh(self):
        result, calls, ssh = self.simulate('PowerState/deallocated', SSH_TEST_STATUS='255,75,0')
        self.assertEqual(result.returncode, 0)
        tag = next(call.split('DuitAllocationLease=')[1].split()[0] for call in calls if call.startswith('tag update'))
        self.assertEqual(sum(call.startswith('vm start --ids test-vm-id') for call in calls), 1)
        self.assertEqual(len(ssh), 3)
        for args in ssh:
            for option in ('StrictHostKeyChecking=yes', 'HostKeyAlias=13.70.26.213'):
                self.assertIn(option, args)
            self.assertEqual(Path(args[args.index('-F') + 1]).name, 'tailnet-ssh.conf')
            self.assertEqual(args[-2], 'staging-operator@duit-azure-staging')
            self.assertTrue(args[-1].endswith('attest --fresh-start --expected-lease ' + tag))

    def test_missing_unconfigured_or_public_target_never_calls_azure(self):
        for target in (None, 'replace-with-vm-tailnet-ip.invalid', '13.70.26.213'):
            result, calls, ssh = self.simulate('PowerState/deallocated', target=target)
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse(calls)
            self.assertFalse(ssh)

    def test_running_or_allocated_vm_never_receives_a_replacement_lease(self):
        for state in ('PowerState/running', 'PowerState/stopped', 'PowerState/starting'):
            result, calls, ssh = self.simulate(state)
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse(any(call.startswith(('tag update', 'vm start')) for call in calls))
            self.assertFalse(ssh)

    def test_race_or_tag_mismatch_never_calls_start(self):
        for override in ({'AZ_TEST_LATE_STATE': 'PowerState/running'}, {'AZ_TEST_BAD_TAG': '1'}):
            result, calls, ssh = self.simulate('PowerState/deallocated', **override)
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse(any(call.startswith('vm start') for call in calls))
            self.assertFalse(ssh)

    def test_unconfirmed_or_missing_guard_preserves_the_single_start_and_reports_manual_stop(self):
        for exit_code, attempts in (('75', 12), ('3', 1), ('1', 1)):
            result, calls, ssh = self.simulate('PowerState/deallocated', SSH_TEST_STATUS=exit_code)
            self.assertEqual(result.returncode, 1)
            self.assertEqual(len(ssh), attempts)
            self.assertIn('Keep the approved manual deallocation deadline', result.stderr)
            self.assertEqual(sum(call.startswith('vm start') for call in calls), 1)
            self.assertFalse(any(call.startswith('vm deallocate') for call in calls))


if __name__ == '__main__':
    unittest.main()
