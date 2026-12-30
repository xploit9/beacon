"""316, owner 14 Dec 2026: after the host crashed, Hermes ran about 20 h as `gateway run --sessions-only` — no cron
ticker, no phone platform — and nothing on the phone said so. Worse, every five minutes the phone adapter refused
Hermes' own home-channel startup notice with "Beacon phone delivery accepts scheduled job results only (Hermes needs
cron.wrap_response: true)".

The status route now reports the mode, and the adapter skips anything Hermes does not mark as a cron send without an
error. Hermes puts ``job_id`` in metadata on every cron send and on nothing else (gateway/delivery.py), so a marked
send that arrives unwrapped is still refused with the one setting that fixes it.
"""
import asyncio
import sys
from types import ModuleType, SimpleNamespace

import pytest

from test_health_api import PATH, health, read
from test_mobile import harness, load_private  # noqa: F401  (fixtures)


def gateway_mode(monkeypatch, sessions_only):
    module = ModuleType('gateway.run_sessions_only')
    module.owner_is_sessions_only = lambda home, expected_pid=None: sessions_only
    monkeypatch.setitem(sys.modules, 'gateway.run_sessions_only', module)


def test_a_sessions_only_gateway_reports_scheduled_jobs_and_the_phone_off(health, monkeypatch):
    gateway_mode(monkeypatch, True)
    health.status.read_runtime_status = lambda path=None: {'gateway_state': 'running', 'active_agents': 0, 'platforms': {}}

    value = read(health)

    assert value['gateway']['sessions_only'] is True
    # Its empty platform list proves nothing: the mode installs none by design.
    assert value['gateway']['platforms'] is None
    assert value['delivery'] == {'phone': 'off', 'cron': 'off'}


def test_a_full_gateway_with_the_phone_platform_says_nothing_is_off(health, monkeypatch):
    gateway_mode(monkeypatch, False)
    health.status.read_runtime_status = lambda path=None: {'gateway_state': 'running', 'active_agents': 0,
                                                'platforms': {'phone': {'state': 'connected'}}}

    value = read(health)

    assert value['gateway']['sessions_only'] is False
    assert value['gateway']['platforms'] == {'phone': 'connected'}
    assert value['delivery'] == {'phone': 'on', 'cron': 'on'}


def test_a_full_gateway_without_the_phone_platform_reports_only_the_phone_off(health, monkeypatch):
    """A profile's platform can be listed as `profile:phone`; the phone is still on."""
    gateway_mode(monkeypatch, False)
    health.status.read_runtime_status = lambda path=None: {'gateway_state': 'running', 'active_agents': 0,
                                                'platforms': {'work:phone': {'state': 'connected'}}}
    assert read(health)['delivery'] == {'phone': 'on', 'cron': 'on'}
    health.status.read_runtime_status = lambda path=None: {'gateway_state': 'running', 'active_agents': 0, 'platforms': {}}
    assert read(health)['delivery'] == {'phone': 'off', 'cron': 'on'}


def test_an_older_hermes_that_cannot_say_reports_nothing_off(health, monkeypatch):
    monkeypatch.setitem(sys.modules, 'gateway.run_sessions_only', None)
    assert read(health)['delivery'] == {'phone': 'unknown', 'cron': 'unknown'}


def test_a_stopped_gateway_reports_nothing_off(health, monkeypatch):
    gateway_mode(monkeypatch, True)
    health.status.resolve_gateway_liveness = lambda runtime=None, profile_dir=None: SimpleNamespace(running=False, pid=None)
    assert read(health)['delivery'] == {'phone': 'unknown', 'cron': 'unknown'}


def adapter(monkeypatch):
    """The adapter's own send, without its Hermes platform registration (that needs a live platform enum)."""
    phone = load_private('phone_delivery')
    queued = []
    monkeypatch.setattr(phone, '_queue_standalone_result',
                        lambda message, job_id, name, chat_id, notify=None, session_id=None: queued.append(
                            (message, job_id, name, chat_id, notify, session_id)) or 'event-1')
    return phone, object.__new__(phone.BeaconPhoneAdapter), queued


def test_hermes_own_home_channel_notice_is_skipped_quietly(monkeypatch):
    phone, send, queued = adapter(monkeypatch)
    notice = "Beacon is back. Chats work; scheduled jobs and the phone link are off in this mode."
    result = asyncio.run(send.send('phone', notice))
    assert result.success is True and not result.error
    assert queued == [] and result.message_id == 'skipped'


def test_a_job_result_still_reaches_the_owner(monkeypatch):
    phone, send, queued = adapter(monkeypatch)
    result = asyncio.run(send.send('phone', 'Cronjob Response: Daily brief\n(job_id: daily-brief)\n---\nYour task result.'))
    assert result.success is True and result.message_id == 'event-1'
    assert queued == [('Your task result.', 'daily-brief', 'Daily brief', 'phone', None, None)]


def test_a_quiet_job_result_reaches_the_queue_quiet(monkeypatch):
    """cron.delivery.notify: false arrives as the route's `notify`, and the adapter hands it to the queue."""
    phone, send, queued = adapter(monkeypatch)
    result = asyncio.run(send.send('phone', 'Cronjob Response: Daily brief\n(job_id: daily-brief)\n---\nYour task result.',
                                   metadata={'notify': False}))
    assert result.success is True and result.message_id == 'event-1'
    assert queued == [('Your task result.', 'daily-brief', 'Daily brief', 'phone', False, None)]


def test_a_live_run_session_reaches_the_queue(monkeypatch):
    phone, send, queued = adapter(monkeypatch)
    result = asyncio.run(send.send('phone', 'Cronjob Response: Daily brief\n(job_id: daily-brief)\n---\nYour task result.',
                                   metadata={'job_id': 'daily-brief', 'session_id': 'run-1'}))
    assert result.success is True
    assert queued == [('Your task result.', 'daily-brief', 'Daily brief', 'phone', None, 'run-1')]


def test_an_unwrapped_job_result_still_names_the_cron_setting(monkeypatch):
    """A send Hermes marks with a job id is a cron delivery: unwrapped, the wrong setting is Hermes' cron config."""
    phone, send, queued = adapter(monkeypatch)
    refused = asyncio.run(send.send('phone', 'Your task result.', metadata={'job_id': 'daily-brief'}))
    assert refused.success is False and refused.retryable is False
    assert refused.error == 'Beacon phone delivery accepts scheduled job results only (Hermes needs cron.wrap_response: true)'
    assert queued == []


def test_the_refusal_no_longer_tells_the_agent_to_change_cron_config(monkeypatch):
    """A result for a thread that is gone is still an error; Hermes' own notice is not."""
    phone, send, queued = adapter(monkeypatch)
    def gone(*args):
        raise LookupError(phone.THREAD_GONE)
    monkeypatch.setattr(phone, '_queue_standalone_result', gone)
    failed = asyncio.run(send.send('phone', 'Cronjob Response: Daily brief\n(job_id: daily-brief)\n---\nYour task result.'))
    assert failed.success is False and failed.error == phone.THREAD_GONE and failed.retryable is True
    skipped = asyncio.run(send.send('phone', 'Beacon is back.'))
    assert skipped.success is True and 'cron.wrap_response' not in (skipped.error or '')
