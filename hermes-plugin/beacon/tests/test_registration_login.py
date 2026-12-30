"""A registration is saved under the login that proves it, or not saved at all (Root's pass-5 review, finding (b)).

`register_assistant_conversation` saved whatever login its request brought — often none — and every later registration rewrote the
saved chat's login with its own. Background work (`native.verify_saved`) proves a saved chat with that login, and the phone's own call
list drops every row it cannot prove (`call_history_api`), so a chat saved without the login it needs is a ring that never arrives, and
the claim flips back to it mid-run.

Evidence for the red run on this lane's base `f8936997`: the same file against the base plugin registers a chat nothing can prove, and
deletes the login of a chat that had one (see TRUST-CALLS-S2-REPORT.md).
"""
import pytest

from test_mobile import harness  # noqa: F401  (fixture)
from test_owner_claim import _native_profiles, _use_real_settings, _write_config

LOGIN = 'auth:v1:["basic","","owner"]'
PATH = '/api/plugins/beacon/mobile/assistant-conversation'


def _owner_request(harness_api, monkeypatch, login, verify):
    """A claimed owner whose chats are proved by [login] alone (or by no login when it is None)."""
    api, client, _, home, _ = harness_api
    _write_config(home, {})
    _use_real_settings(api, monkeypatch)
    _native_profiles(monkeypatch, ['default'])
    monkeypatch.setattr(api, 'voice_principal', lambda request, owner, provider: login)
    monkeypatch.setattr(api.native, 'verify', verify)
    # No binding of the plugin's own unless a test says so, and no saved login unless a registration wrote one.
    monkeypatch.setattr(api.mobile, 'native_conversation', lambda *args: None)
    assert api.mobile.claim_owner('owner', 'basic')
    return api, client


def _only_login_proves(login):
    def verify(owner, provider, profile, stored, runtime=None, history=True, principal=None):
        if principal != login:
            raise LookupError('Native stored conversation not owned')
        return {'id': stored}

    return verify


def test_a_newer_registration_gives_way_to_the_saved_chat_the_rule_proves(harness, monkeypatch):
    """Two phones on one account: the second open adopts the chat the first saved instead of replacing it and flipping the claim."""
    api, client = _owner_request(harness, monkeypatch, LOGIN, _only_login_proves(LOGIN))

    first = client.put(PATH, json={'profile': 'default', 'session_id': 'chat-one'})
    second = client.put(PATH, json={'profile': 'default', 'session_id': 'chat-two'})

    assert first.json() == {'registered': True, 'conversation_id': 'chat-one'}
    assert second.json() == {'registered': True, 'conversation_id': 'chat-one'}
    assert api.mobile.settings(profile='default').get('scheduled_callback_conversation_id') == 'chat-one'
    assert api.mobile.scheduled_callback_principal('owner', 'basic', 'default', 'chat-one') == LOGIN
    assert api.native.verify_saved('owner', 'basic', 'default', 'chat-one') == LOGIN


def test_registering_the_saved_chat_again_leaves_its_login_alone(harness, monkeypatch):
    """The scheduler's own write of the same chat brings no login; forgetting the chat's login there is what un-proved a saved chat."""
    api, client = _owner_request(harness, monkeypatch, LOGIN, _only_login_proves(LOGIN))
    assert client.put(PATH, json={'profile': 'default', 'session_id': 'beacon-chat'}).status_code == 200

    saved = api.mobile.register_assistant_conversation('owner', 'basic', 'default', 'beacon-chat', api.native.verify_saved)

    assert saved == 'beacon-chat'
    assert api.mobile.scheduled_callback_principal('owner', 'basic', 'default', 'beacon-chat') == LOGIN
    assert api.native.verify_saved('owner', 'basic', 'default', 'beacon-chat') == LOGIN


def test_a_registration_the_background_rule_cannot_prove_is_not_kept(harness, monkeypatch):
    """The chat needs no login, but the plugin's own binding for it names a stamp no login parses: background work refuses it."""
    def verify(owner, provider, profile, stored, runtime=None, history=True, principal=None):
        if principal is not None:
            raise LookupError('Native verified principal unavailable')
        return {'id': stored}

    api, client = _owner_request(harness, monkeypatch, None, verify)
    monkeypatch.setattr(api.mobile, 'native_conversation',
                        lambda *args: {'principal': 'sid:S-1-5-21-legacy', 'execution': 'sid:S-1-5-21-legacy', 'kind': 'canonical'})

    refused = client.put(PATH, json={'profile': 'default', 'session_id': 'unprovable-chat'})

    assert refused.status_code in (404, 409), refused.text
    assert api.mobile.settings(profile='default').get('scheduled_callback_conversation_id') is None
    with pytest.raises(LookupError):
        api.native.verify_saved('owner', 'basic', 'default', 'unprovable-chat')


def test_a_chat_that_needs_no_login_still_registers(harness, monkeypatch):
    """Fail open where every login is unknown (an older Hermes, a request with no login): a host-owned chat registers and proves itself."""
    def verify(owner, provider, profile, stored, runtime=None, history=True, principal=None):
        if principal is not None:
            raise LookupError('Native stored conversation not owned')
        return {'id': stored}

    api, client = _owner_request(harness, monkeypatch, None, verify)

    registered = client.put(PATH, json={'profile': 'default', 'session_id': 'host-owned-chat'})

    assert registered.status_code == 200, registered.text
    assert registered.json() == {'registered': True, 'conversation_id': 'host-owned-chat'}
    assert api.mobile.scheduled_callback_principal('owner', 'basic', 'default', 'host-owned-chat') == ''
    assert api.native.verify_saved('owner', 'basic', 'default', 'host-owned-chat') is None
