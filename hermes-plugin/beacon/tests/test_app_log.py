"""Lane applog: the phone's own log reaches Hermes' agent.log through a device-authenticated route.

Synthetic rows only. The tests read the real Hermes logging stack (hermes_logging/setup_logging and hermes_cli.logs),
so a line the route writes is proven to be what Hermes' own Logs page and its log command show.
"""
import importlib.util
import json
import logging
import os
import re
import sys
import time
from pathlib import Path

import pytest

from test_mobile import harness, phone  # noqa: F401 -- the plugin route fixture and a linked phone

BASE = '/api/plugins/beacon/mobile'
HERMES_SOURCE = os.environ.get('HERMES_AGENT_SOURCE')
pytestmark = pytest.mark.skipif(not HERMES_SOURCE, reason='needs HERMES_AGENT_SOURCE (Hermes source)')
HERMES = Path(HERMES_SOURCE) if HERMES_SOURCE else Path('.')


def row(event='request_failed', level='info', detail='GET /api/chat 503 io 41ms', at=None, **extra):
    return {'id': '0123456789abcdef0123456789abcdef', 'event': event, 'at': int(time.time() * 1000) if at is None else at,
            'level': level, 'detail': detail, **extra}


def hermes_logs(monkeypatch):
    """Hermes' own log reader, loaded by path so the plugin tests do not need hermes_cli importable."""
    monkeypatch.syspath_prepend(str(HERMES))
    import hermes_cli.logs
    return hermes_cli.logs


@pytest.fixture
def captured(monkeypatch):
    """Records what the route hands the beacon.phone logger, in the order Hermes receives it."""
    records = []

    class Recorder(logging.Handler):
        def emit(self, record):
            records.append(record)

    logger = logging.getLogger('beacon.phone')
    handler = Recorder()
    logger.addHandler(handler)
    previous = logger.level
    logger.setLevel(logging.INFO)
    monkeypatch.setattr(logger, 'propagate', True)
    yield records
    logger.removeHandler(handler)
    logger.setLevel(previous)


def test_app_log_reaches_the_beacon_phone_logger_with_its_device_and_version(harness, captured):
    _api, client, *_ = harness
    headers = {**phone(client), 'x-beacon-app-version': '1.2.10', 'x-beacon-call-contract': '3'}
    body = {'rows': [row(event='app_start', detail='cold 1.2.10'), row(event='request_failed', level='error', detail='POST /api/chat 502 timeout 30000ms')]}
    response = client.post(f'{BASE}/app-log', json=body, headers=headers)
    assert response.status_code == 200 and response.json() == {'stored': 2}
    assert [r.name for r in captured] == ['beacon.phone'] * 2
    assert captured[0].levelno == logging.INFO
    assert captured[-1].levelno == logging.WARNING
    device = headers['x-beacon-device-id']
    assert re.fullmatch(re.escape(f'device={device[:8]} app=1.2.10 at=') + r'\d\d:\d\d:\d\d event=app_start cold 1\.2\.10',
                        captured[0].getMessage()), captured[0].getMessage()
    assert 'event=request_failed' in captured[-1].getMessage()


def test_the_phone_log_line_keeps_only_a_short_device_tag(harness, captured):
    """Root, 11 Dec: the owner tells two phones apart by a short tag; the full device id stays in authentication only."""
    _api, client, *_ = harness
    headers = [{**phone(client, 'Pixel'), 'x-beacon-app-version': '1.2.10'},
               {**phone(client, 'Fold'), 'x-beacon-app-version': '1.2.10'}]
    for entry in headers:
        assert client.post(f'{BASE}/app-log', json={'rows': [row(event='app_start', detail='cold')]}, headers=entry).status_code == 200
    lines = [r.getMessage() for r in captured]
    assert len(lines) == 2, lines
    for line, entry in zip(lines, headers):
        device = entry['x-beacon-device-id']
        assert device not in line, line
        assert line.startswith(f'device={device[:8]} app=1.2.10 at='), line
        assert not re.search(r'[0-9a-f]{9,}', line), line
    assert lines[0][:len('device=') + 8] != lines[1][:len('device=') + 8], lines


def test_a_real_java_io_crash_row_is_accepted(harness):
    api, _client, *_ = harness
    crash = row(event='crash', level='error',
                detail='crash java.io.IOException at dev.hermes.android.data.AppLog.open AppLog.kt:37')
    assert api.mobile._app_log_row(crash) == crash


def test_a_fold_row_says_what_drove_the_book(harness, captured):
    """Lane fold-book: one row per fold or unfold, naming the hinge range or the posture, so Root can read the owner's phone."""
    _api, client, *_ = harness
    now = int(time.time() * 1000)
    rows = [row(id='a' * 32, event='fold', detail='unfold hinge 34-180', at=now - 4000),
            row(id='b' * 32, event='fold', detail='fold posture, no hinge sensor', at=now)]
    assert client.post(f'{BASE}/app-log', json={'rows': rows}, headers=phone(client)).status_code == 200
    assert [record.getMessage().split('event=', 1)[1] for record in captured] == [
        'fold unfold hinge 34-180', 'fold fold posture, no hinge sensor']


def test_an_unlinked_phone_or_a_wrong_device_id_is_refused(harness, captured):
    _api, client, *_ = harness
    assert client.post(f'{BASE}/app-log', json={'rows': [row()]}).status_code == 403
    assert client.post(f'{BASE}/app-log', json={'rows': [row()]}, headers={'x-beacon-device-id': 'f' * 32}).status_code == 403
    assert client.post(f'{BASE}/app-log', json={'rows': [row()]}, headers={'x-beacon-device-id': 'not a device'}).status_code == 403
    other = {**phone(client), 'x-beacon-device-id': 'f' * 32}
    assert client.post(f'{BASE}/app-log', json={'rows': [row()]}, headers=other).status_code == 403
    assert captured == []


def test_a_removed_phone_stops_logging(harness, captured):
    api, client, *_ = harness
    headers = phone(client)
    assert api.mobile.remove_device('owner', headers['x-beacon-device-id']) is True
    assert client.post(f'{BASE}/app-log', json={'rows': [row()]}, headers=headers).status_code == 403
    assert captured == []


@pytest.mark.parametrize('broken', [
    {}, {'rows': []}, {'rows': [row()] * 41}, {'rows': 'text'}, {'rows': [row()], 'extra': 1},
    {'rows': [row(event='draft')]}, {'rows': [row(level='debug')]}, {'rows': [row(id='short')]},
    {'rows': [row(detail='hello ' + 'x' * 200)]}, {'rows': [row(detail='line\nbreak')]},
    {'rows': [row(detail='mail me at a' + '@' + 'b.co')]}, {'rows': [row(detail='see https://example.test/x')]},
    {'rows': [row(message='secret')]}, {'rows': [row(at='now')]}, {'rows': [row(at=True)]},
    {'rows': [row(at=int(time.time() * 1000) + 3 * 86400_000)]}, {'rows': [row(at=int(time.time() * 1000) - 40 * 86400_000)]},
])
def test_rows_outside_the_strict_shape_are_refused_whole(harness, captured, broken):
    _api, client, *_ = harness
    headers = phone(client)
    before = len(captured)
    refused = client.post(f'{BASE}/app-log', json=broken, headers=headers)
    assert refused.status_code in (400, 413), (refused.status_code, refused.text)
    assert refused.json()['error_code'] == 'invalid_request'
    assert len(captured) == before


def test_a_body_over_the_cap_is_refused_before_anything_is_written(harness, captured):
    _api, client, *_ = harness
    padding = {'note': 'x' * 16500}
    refused = client.post(f'{BASE}/app-log', json=padding, headers=phone(client))
    assert refused.status_code == 413
    assert captured == []


def test_rows_come_out_in_time_order_and_a_marker_survives_with_them(harness, captured):
    _api, client, *_ = harness
    now = int(time.time() * 1000)
    rows = [row(id='a' * 32, event='send_now', detail='sent at 20:41', at=now),
            row(id='b' * 32, event='chat_open', detail='ok 120ms', at=now - 5000),
            row(id='c' * 32, event='link', detail='linked', at=now - 9000)]
    assert client.post(f'{BASE}/app-log', json={'rows': rows}, headers=phone(client)).status_code == 200
    assert [record.getMessage().split('event=', 1)[1] for record in captured] == [
        'link linked', 'chat_open ok 120ms', 'send_now sent at 20:41']


def test_a_device_cannot_write_more_than_its_minute_budget(harness, captured, monkeypatch):
    api, client, *_ = harness
    monkeypatch.setattr(api, 'APP_LOG_RATE_ROWS', 2)
    api.APP_LOG_RATE.clear()
    headers = phone(client)
    first = client.post(f'{BASE}/app-log', json={'rows': [row(id='a' * 32), row(id='b' * 32)]}, headers=headers)
    assert first.status_code == 200 and first.json() == {'stored': 2}
    refused = client.post(f'{BASE}/app-log', json={'rows': [row(id='c' * 32)]}, headers=headers)
    assert refused.status_code == 429
    assert len(captured) == 2
    api.APP_LOG_RATE.clear()


def test_the_dashboard_logs_warnings_and_errors_into_hermes_own_files(tmp_path, monkeypatch):
    """A line from the route reaches agent.log through the real Hermes setup; errors also reach errors.log; Hermes' reader sees it."""
    if not (HERMES / 'hermes_logging.py').is_file():
        pytest.skip('Hermes source is not available to read its log contract')
    monkeypatch.setenv('HERMES_HOME', str(tmp_path))
    monkeypatch.syspath_prepend(str(HERMES))
    import hermes_logging
    hermes_logging.setup_logging(hermes_home=tmp_path, mode='gui', force=True)
    try:
        logger = logging.getLogger('beacon.phone')
        logger.info('device=abc app=1.2.10 event=app_start cold')
        logger.warning('device=abc app=1.2.10 event=crash IllegalStateException at BeaconActivity.kt:12')
        hermes_logging.flush_log_queue()
    finally:
        hermes_logging._reset_queued_handlers()
    for name in ('agent.log', 'errors.log'):
        assert (tmp_path / 'logs' / name).is_file(), name
    agent = (tmp_path / 'logs' / 'agent.log').read_text(encoding='utf-8')
    errors = (tmp_path / 'logs' / 'errors.log').read_text(encoding='utf-8')
    assert 'beacon.phone: device=abc app=1.2.10 event=app_start cold' in agent
    assert 'beacon.phone: device=abc app=1.2.10 event=crash' in agent
    assert 'event=app_start' not in errors, 'routine rows stay out of the error file'
    assert 'event=crash IllegalStateException' in errors
    logs = hermes_logs(monkeypatch)
    path = logs.log_file_path('agent')
    assert path == tmp_path / 'logs' / 'agent.log'
    lines = logs._read_tail(path, 5, level='WARNING')
    assert any('beacon.phone' in line and 'event=crash' in line for line in lines)
    assert logs._line_matches_component('2026-12-08 20:41:00,000 INFO beacon.phone: x', ('beacon',))


def test_the_endpoint_is_mounted_beside_call_diagnostics_and_advertised(harness):
    api, client, *_ = harness
    paths = {route.path for route in api.router.routes} | {getattr(route, 'path_format', '') for route in api.router.routes}
    assert '/mobile/app-log' in paths and '/mobile/call-diagnostics' in paths
    assert client.get(f'{BASE}/bootstrap').json()['capabilities']['app_log'] is True


def test_an_older_phone_body_is_refused_without_a_traceback_in_the_log(harness, caplog):
    _api, client, *_ = harness
    with caplog.at_level(logging.WARNING, logger='beacon.phone'):
        refused = client.post(f'{BASE}/app-log', json={'diagnostics': []}, headers=phone(client))
    assert refused.status_code == 400
    assert not any(record.exc_info for record in caplog.records)
