from datetime import datetime
import json
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import Mock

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
    print('test-vm-id')
elif argv[:2] == ['vm', 'get-instance-view']:
    seen = commands.read_text().count('vm get-instance-view')
    print(os.environ.get('AZ_TEST_LATE_STATE', os.environ['AZ_TEST_STATE']) if seen > 1 else os.environ['AZ_TEST_STATE'])
elif argv[:2] == ['tag', 'update']:
    Path(os.environ['AZ_TEST_TAG']).write_text(next(a.split('=', 1)[1] for a in argv if a.startswith('DuitAllocationLease=')))
elif argv[:2] == ['resource', 'show'] and not os.environ.get('AZ_TEST_BAD_TAG'):
    print(Path(os.environ['AZ_TEST_TAG']).read_text())
'''


class OperatorStartTest(unittest.TestCase):
    def simulate(self, state, **overrides):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            cli = root / 'az'
            cli.write_text(AZ_STUB)
            cli.chmod(0o700)
            log = root / 'az.log'
            result = subprocess.run(
                ['bash', str(Path(__file__).with_name('start-test-session.sh'))],
                env={**os.environ, 'PATH': f'{root}:{os.environ["PATH"]}',
                     'XDG_CACHE_HOME': str(root / 'cache'), 'AZ_TEST_STATE': state,
                     'AZ_TEST_COMMANDS': str(log), 'AZ_TEST_TAG': str(root / 'tag'), **overrides},
                capture_output=True, text=True,
            )
            return result.returncode, log.read_text().splitlines()

    def test_real_start_is_guarded_by_deallocated_state_and_verified_tag(self):
        result, calls = self.simulate('PowerState/deallocated')
        self.assertEqual(result, 0)
        self.assertTrue(any(call.startswith('tag update') for call in calls))
        self.assertTrue(calls[-1].startswith('vm start --ids test-vm-id'))

    def test_running_or_allocated_vm_never_receives_a_replacement_lease(self):
        for state in ('PowerState/running', 'PowerState/stopped', 'PowerState/starting'):
            result, calls = self.simulate(state)
            self.assertNotEqual(result, 0)
            self.assertFalse(any(call.startswith(('tag update', 'vm start')) for call in calls))

    def test_race_or_tag_mismatch_never_calls_start(self):
        for override in ({'AZ_TEST_LATE_STATE': 'PowerState/running'}, {'AZ_TEST_BAD_TAG': '1'}):
            result, calls = self.simulate('PowerState/deallocated', **override)
            self.assertNotEqual(result, 0)
            self.assertFalse(any(call.startswith('vm start') for call in calls))


if __name__ == '__main__':
    unittest.main()
