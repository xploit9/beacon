"""Row 121: the plugin mints one short-lived provider voice token from the profile Hermes' own key."""
from datetime import datetime, timezone
from pathlib import Path
import threading

import pytest

from test_mobile import harness  # noqa: F401 (fixture)

HERMES_KEYS = {
    'gemini': 'GEMINI_API_KEY',
    'grok': 'XAI_API_KEY',
}
PROVIDER_KEYS = {
    'gemini': 'fixture-hermes-gemini-key',
    'grok': 'fixture-hermes-xai-key',
}
MINTED = 'fixture-ephemeral-token-0123456789'


def write_hermes_keys(tmp_path, *providers):
    lines = [f'{HERMES_KEYS[provider]}={PROVIDER_KEYS[provider]}' for provider in providers]
    (Path(tmp_path) / '.env').write_text('\n'.join(lines) + '\n', encoding='utf-8')


def fake_transport(api, monkeypatch, calls):
    def transport(url, headers, payload, timeout):
        calls.append((url, dict(headers), payload))
        token = MINTED if len(calls) == 1 else f'{MINTED}-{len(calls)}'
        if url.endswith('/v1beta/auth_tokens'):
            return {'name': token}
        return {'value': token, 'expires_at': 2000000060}

    monkeypatch.setattr(api.voice_context, 'scoped', lambda profile, fn: fn(Path(api.mobile.home())), raising=False)
    monkeypatch.setattr(api.voice_tokens, '_issuer', api.voice_tokens.VoiceTokenIssuer(transport=transport, clock=lambda: 2000000000.0))


def assert_no_secret_on_disk(root, *values, allow=()):
    allowed = {Path(item).resolve() for item in allow}
    for path in Path(root).rglob('*'):
        if not path.is_file() or path.resolve() in allowed:
            continue
        data = path.read_bytes()
        for value in values:
            assert value.encode('utf-8') not in data, f'{value} was written to {path}'


@pytest.mark.parametrize('provider', ['gemini', 'grok'])
def test_every_start_mints_with_provider_ttl_and_never_stores_or_logs_token(harness, monkeypatch, caplog, provider):
    api, client, _, tmp_path, _ = harness
    write_hermes_keys(tmp_path, provider)
    calls = []
    fake_transport(api, monkeypatch, calls)
    caplog.set_level('DEBUG')

    request = {'profile': 'default', 'voice_provider': provider, 'client_key': True, 'voice_token': True,
               'client_request_id': '0123456789abcdef0123456789abcdef'}
    response = client.post('/api/plugins/beacon/mobile/calls', json=request)

    assert response.status_code == 200, response.text
    call = response.json()
    assert call['voice_token'] == MINTED
    assert call['voice_token_expires_at'] == 2000000060
    assert 'voice_key_source' not in call
    assert len(calls) == 1
    url, headers, payload = calls[0]
    if provider == 'gemini':
        assert url == 'https://generativelanguage.googleapis.com/v1beta/auth_tokens'
        assert headers.get('x-goog-api-key') == PROVIDER_KEYS['gemini']
        assert payload['uses'] == 1
        new_session = datetime.fromisoformat(payload['newSessionExpireTime'].replace('Z', '+00:00')).astimezone(timezone.utc)
        expire = datetime.fromisoformat(payload['expireTime'].replace('Z', '+00:00')).astimezone(timezone.utc)
        assert (new_session - datetime.fromtimestamp(2000000000.0, timezone.utc)).total_seconds() == 60
        assert (expire - datetime.fromtimestamp(2000000000.0, timezone.utc)).total_seconds() == 30 * 60
    else:
        assert url == 'https://api.grok.com/v1/realtime/client_secrets'
        assert headers.get('Authorization') == 'Bearer ' + PROVIDER_KEYS['grok']
        assert payload['expires_after']['seconds'] == 300

    # A start repeated within the first token's minute is still one call, with a token of its own: Gemini takes each only once.
    again = client.post('/api/plugins/beacon/mobile/calls', json=request)
    assert again.status_code == 200, again.text
    assert again.json()['call_id'] == call['call_id']
    assert again.json()['voice_token'] == MINTED + '-2'
    assert len(calls) == 2
    with api.mobile.connect() as conn:
        assert conn.execute('SELECT COUNT(*) FROM calls').fetchone()[0] == 1

    # The stored call row, every JSON projection and every file stay free of the token and the Hermes key.
    with api.mobile.connect() as conn:
        row = api.mobile.owned(conn, call['call_id'], 'owner')
    assert 'voice_token' not in row['voice_config']
    assert MINTED not in row['voice_config']
    status = client.get(f"/api/plugins/beacon/mobile/calls/{call['call_id']}")
    assert status.status_code == 200 and MINTED not in status.text
    assert_no_secret_on_disk(tmp_path, MINTED, PROVIDER_KEYS[provider], allow=[Path(tmp_path) / '.env'])
    assert MINTED not in caplog.text
    assert PROVIDER_KEYS[provider] not in caplog.text


def test_phone_key_grants_never_mint_or_attach_a_token(harness, monkeypatch):
    api, client, _, tmp_path, _ = harness
    write_hermes_keys(tmp_path, 'gemini', 'grok')
    calls = []
    fake_transport(api, monkeypatch, calls)

    for provider in ('gemini', 'grok'):
        response = client.post('/api/plugins/beacon/mobile/calls', json={
            'profile': 'default', 'voice_provider': provider, 'client_key': True,
        })
        assert response.status_code == 200, response.text
        assert 'voice_token' not in response.json()
        client.delete(f"/api/plugins/beacon/mobile/calls/{response.json()['call_id']}")
    assert calls == []

    invitation = api.mobile.invitation('owner', 'default', 'native-stored')
    answer = client.post(f'/api/plugins/beacon/mobile/callbacks/{invitation}/answer', json={
        'voice_provider': 'grok', 'client_key': True,
    })
    assert answer.status_code == 200, answer.text
    assert 'voice_token' not in answer.json()
    assert calls == []


def test_callback_answer_remints_on_the_open_call_and_stops_once_closed(harness, monkeypatch, caplog):
    api, client, _, tmp_path, _ = harness
    write_hermes_keys(tmp_path, 'grok')
    calls = []
    fake_transport(api, monkeypatch, calls)
    caplog.set_level('DEBUG')
    invitation = api.mobile.invitation('owner', 'default', 'native-stored')
    request = {'voice_provider': 'grok', 'client_key': True, 'voice_token': True,
               'client_request_id': '0123456789abcdef0123456789abcdef'}

    response = client.post(f'/api/plugins/beacon/mobile/callbacks/{invitation}/answer', json=request)
    assert response.status_code == 200, response.text
    call = response.json()
    assert call['voice_token'] == MINTED
    assert len(calls) == 1
    with api.mobile.connect() as conn:
        row = api.mobile.owned(conn, call['call_id'], 'owner')
    assert MINTED not in row['voice_config']

    # Replaying the same answer while the call is open re-mints a fresh token for this same call.
    replay = client.post(f'/api/plugins/beacon/mobile/callbacks/{invitation}/answer', json=request)
    assert replay.status_code == 200, replay.text
    assert replay.json()['call_id'] == call['call_id']
    assert replay.json()['voice_token'] == MINTED + '-2'
    assert len(calls) == 2

    assert client.delete(f"/api/plugins/beacon/mobile/calls/{call['call_id']}").status_code == 200
    closed = client.post(f'/api/plugins/beacon/mobile/callbacks/{invitation}/answer', json=request)
    assert closed.status_code == 200, closed.text
    assert closed.json()['call_id'] == call['call_id']
    assert 'voice_token' not in closed.json()
    assert len(calls) == 2
    assert MINTED not in caplog.text
    assert_no_secret_on_disk(tmp_path, MINTED, PROVIDER_KEYS['grok'], allow=[Path(tmp_path) / '.env'])


def test_voice_settings_reports_the_key_source_for_the_next_call(harness, monkeypatch):
    api, client, _, tmp_path, _ = harness
    write_hermes_keys(tmp_path, 'gemini', 'grok')
    monkeypatch.setattr(api.voice_context, 'scoped', lambda profile, fn: fn(Path(api.mobile.home())), raising=False)

    response = client.get('/api/plugins/beacon/mobile/voice-settings?profile=default')

    assert response.status_code == 200, response.text
    body = response.json()
    sources = {row['id']: row['key_source'] for row in body['providers']}
    assert sources == {'gemini': 'hermes', 'grok': 'hermes', 'openai': 'phone'}
    assert all(value not in response.text for value in PROVIDER_KEYS.values())

    # Without any key in Hermes the next call uses the phone's saved key.
    (Path(tmp_path) / '.env').write_text('', encoding='utf-8')
    for name in HERMES_KEYS.values():
        monkeypatch.delenv(name, raising=False)
    response = client.get('/api/plugins/beacon/mobile/voice-settings?profile=default')
    assert {row['id']: row['key_source'] for row in response.json()['providers']} == {
        'gemini': 'phone', 'grok': 'phone', 'openai': 'phone'}


def test_openai_has_no_token_path(harness, monkeypatch):
    api, client, _, tmp_path, _ = harness
    monkeypatch.setenv('OPENAI_API_KEY', 'fixture-hermes-openai-key')
    monkeypatch.setattr(api.voice_context, 'scoped', lambda profile, fn: fn(Path(api.mobile.home())), raising=False)
    assert api.voice_tokens.PROVIDERS == ('gemini', 'grok')
    assert api.voice_tokens.has_key('openai', 'default') is False
    calls = []
    monkeypatch.setattr(api.voice_tokens, '_post_json', lambda *args: calls.append(args) or {'value': MINTED})
    response = client.post('/api/plugins/beacon/mobile/calls', json={
        'profile': 'default', 'voice_provider': 'openai', 'client_key': True, 'voice_token': True,
    })
    assert response.status_code == 200, response.text
    assert 'voice_token' not in response.json()
    assert calls == []


def test_grok_key_lookup_is_the_local_explicit_read(harness, monkeypatch):
    api, _, _, tmp_path, _ = harness
    seen = []
    import tools.tool_backend_helpers as helpers

    def resolve(env_var, provider_id, *args, **kwargs):
        seen.append((env_var, provider_id))
        return 'fixture-hermes-xai-key' if (env_var, provider_id) == ('XAI_API_KEY', 'xai') else ''

    monkeypatch.setattr(api.voice_context, 'scoped', lambda profile, fn: fn(Path(api.mobile.home())), raising=False)
    monkeypatch.setattr(helpers, 'resolve_provider_secret', resolve)
    assert api.voice_tokens.has_key('grok', 'default') is True
    assert seen == [('XAI_API_KEY', 'xai')]


def test_profile_b_never_mints_with_profile_a_key(harness, monkeypatch):
    api, client, cfg, tmp_path, _ = harness
    cfg['profiles'].append('work')
    seen = []
    active = {'profile': None}
    import tools.tool_backend_helpers as helpers

    def scoped(profile, fn):
        previous = active['profile']
        active['profile'] = profile
        try:
            return fn(Path(api.mobile.home()) / profile)
        finally:
            active['profile'] = previous

    def resolve(env_var, provider_id, *args, **kwargs):
        seen.append((active['profile'], env_var, provider_id))
        return 'fixture-hermes-gemini-key' if active['profile'] == 'default' and provider_id == 'gemini' else ''

    monkeypatch.setattr(api.voice_context, 'scoped', scoped)
    monkeypatch.setattr(helpers, 'resolve_provider_secret', resolve)
    assert api.voice_tokens.has_key('gemini', 'default') is True
    assert api.voice_tokens.has_key('gemini', 'work') is False
    assert api.voice_tokens.issue('gemini', 'work') is None
    calls = []
    monkeypatch.setattr(api.voice_tokens, '_post_json', lambda *args: calls.append(args) or {'name': MINTED})
    response = client.post('/api/plugins/beacon/mobile/calls', json={
        'profile': 'work', 'voice_provider': 'gemini', 'client_key': True, 'voice_token': True,
    })
    assert response.status_code == 200, response.text
    assert 'voice_token' not in response.json()
    assert calls == []
    assert seen and all(profile == 'work' for profile, _, _ in seen[-2:])


@pytest.mark.parametrize('provider', ['gemini', 'grok'])
def test_replay_after_hangup_is_refused_in_token_mode(harness, monkeypatch, provider):
    api, client, _, tmp_path, _ = harness
    write_hermes_keys(tmp_path, provider)
    calls = []
    fake_transport(api, monkeypatch, calls)
    request = {'profile': 'default', 'voice_provider': provider, 'client_key': True, 'voice_token': True,
               'client_request_id': '0123456789abcdef0123456789abcdef'}
    started = client.post('/api/plugins/beacon/mobile/calls', json=request)
    assert started.status_code == 200, started.text
    call = started.json()
    assert call['voice_token'] == MINTED
    assert client.delete(f"/api/plugins/beacon/mobile/calls/{call['call_id']}").status_code == 200
    replay = client.post('/api/plugins/beacon/mobile/calls', json=request)
    assert replay.status_code == 409, replay.text
    assert 'voice_token' not in replay.text
    assert len(calls) == 1


def test_a_slow_mint_does_not_block_another_calls_mint(harness, monkeypatch):
    api, client, _, tmp_path, _ = harness
    write_hermes_keys(tmp_path, 'grok')
    started = threading.Event()
    release = threading.Event()
    finished = threading.Event()
    calls = []

    def transport(url, headers, payload, timeout):
        calls.append(url)
        if len(calls) == 1:
            started.set()
            assert release.wait(5)
            return {'value': 'fixture-ephemeral-token-a', 'expires_at': 2000000060}
        finished.set()
        return {'value': 'fixture-ephemeral-token-b', 'expires_at': 2000000060}

    monkeypatch.setattr(api.voice_context, 'scoped', lambda profile, fn: fn(Path(api.mobile.home())), raising=False)
    monkeypatch.setattr(api.voice_tokens, '_issuer', api.voice_tokens.VoiceTokenIssuer(transport=transport, clock=lambda: 2000000000.0))
    results = {}
    first = threading.Thread(target=lambda: results.setdefault('a', api.voice_tokens.attach({'call_id': 'call-a'}, 'grok', 'default')))
    second = threading.Thread(target=lambda: results.setdefault('b', api.voice_tokens.attach({'call_id': 'call-b'}, 'grok', 'default')))
    first.start()
    assert started.wait(5)
    second.start()
    try:
        assert finished.wait(2), 'a slow provider mint must not block another call'
    finally:
        release.set()
        first.join(5)
        second.join(5)
    assert results['a']['voice_token'] == 'fixture-ephemeral-token-a'
    assert results['b']['voice_token'] == 'fixture-ephemeral-token-b'
    assert not first.is_alive() and not second.is_alive()


@pytest.mark.parametrize('provider', ['gemini', 'grok'])
def test_mint_miss_fails_open_to_phone_key(harness, monkeypatch, provider):
    api, client, _, tmp_path, _ = harness
    calls = []
    fake_transport(api, monkeypatch, calls)

    # No key in Hermes: no provider request, and the call still starts without a server-issued token.
    response = client.post('/api/plugins/beacon/mobile/calls', json={
        'profile': 'default', 'voice_provider': provider, 'client_key': True, 'voice_token': True,
    })
    assert response.status_code == 200, response.text
    assert 'voice_token' not in response.json()
    assert 'voice_token_expires_at' not in response.json()
    assert calls == []

    # A Hermes key that cannot mint (provider error): still no block and no token in the answer.
    write_hermes_keys(tmp_path, provider)

    def fail(url, headers, payload, timeout):
        calls.append((url, dict(headers), payload))
        raise RuntimeError('synthetic provider outage')

    monkeypatch.setattr(api.voice_tokens, '_issuer', api.voice_tokens.VoiceTokenIssuer(transport=fail, clock=lambda: 2000000000.0))
    response = client.post('/api/plugins/beacon/mobile/calls', json={
        'profile': 'default', 'voice_provider': provider, 'client_key': True, 'voice_token': True,
    })
    assert response.status_code == 200, response.text
    assert 'voice_token' not in response.json()
    assert len(calls) == 1
    assert PROVIDER_KEYS[provider] not in response.text

    # A provider without a documented ephemeral-token API reports a miss rather than guessing.
    assert api.voice_tokens.issue('unknown-provider', 'default') is None
