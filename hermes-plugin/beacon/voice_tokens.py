"""Short-lived provider voice tokens minted from the profile Hermes' own voice-provider key.

The call grant and callback answer reserve the call first and hand the token back in that one
response only: nothing here writes a key or token to disk, and no log line carries either.
"""
import datetime
import json
import logging
import sys
import time
import urllib.request

log = logging.getLogger('beacon.voice_tokens')
PROVIDERS = ('gemini', 'grok')
GEMINI_SESSION_SECONDS = 60
GEMINI_EXPIRE_SECONDS = 30 * 60
GROK_SECONDS = 300
SETUP_SECONDS = {'gemini': GEMINI_SESSION_SECONDS, 'grok': GROK_SECONDS}
TIMEOUT_SECONDS = 8.0


def _scoped(profile, fn):
    return sys.modules['beacon_voice_context'].scoped(profile, fn)


def _resolve_key(provider):
    """The key Hermes itself reads for this provider, through Hermes' helpers, inside the profile scope."""
    if provider == 'gemini':
        from tools.tool_backend_helpers import resolve_provider_secret
        return resolve_provider_secret('GEMINI_API_KEY', 'gemini') or resolve_provider_secret('GOOGLE_API_KEY', 'gemini')
    if provider == 'grok':
        from tools.tool_backend_helpers import resolve_provider_secret
        return resolve_provider_secret('XAI_API_KEY', 'xai')
    return ''


def _valid_secret(value):
    return (isinstance(value, str) and 0 < len(value) <= 8192 and
            not any(ch.isspace() or ord(ch) < 32 or ord(ch) == 127 for ch in value))


def _iso(timestamp):
    return datetime.datetime.fromtimestamp(timestamp, datetime.timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ')


def _post_json(url, headers, payload, timeout=TIMEOUT_SECONDS):
    request = urllib.request.Request(url, data=json.dumps(payload).encode('utf-8'),
                                     headers={**headers, 'Content-Type': 'application/json'}, method='POST')
    with urllib.request.urlopen(request, timeout=timeout) as response:
        if response.status != 200:
            return None
        return json.loads(response.read(131073).decode('utf-8'))


def _expires_at(body, provider, now):
    """The mint response's own expiry when it carries one, otherwise the provider's new-session TTL."""
    expires_at = body.get('expires_at') if isinstance(body, dict) else None
    if isinstance(expires_at, (int, float)) and not isinstance(expires_at, bool):
        return min(float(expires_at), now + SETUP_SECONDS[provider])
    return now + SETUP_SECONDS[provider]


class VoiceTokenIssuer:
    """Mints with an injectable transport and clock. Nothing is kept: a Gemini token opens one session, so every replay needs its own."""
    def __init__(self, *, transport=None, clock=time.time):
        self._transport = transport
        self._clock = clock

    def _send(self, url, headers, payload):
        return (self._transport or _post_json)(url, headers, payload, TIMEOUT_SECONDS)

    def _mint(self, provider, api_key, now):
        if provider == 'gemini':
            url = 'https://generativelanguage.googleapis.com/v1beta/auth_tokens'
            headers = {'x-goog-api-key': api_key}
            payload = {'uses': 1, 'expireTime': _iso(now + GEMINI_EXPIRE_SECONDS),
                       'newSessionExpireTime': _iso(now + GEMINI_SESSION_SECONDS)}
            field = 'name'
        elif provider == 'grok':
            url = 'https://api.grok.com/v1/realtime/client_secrets'
            headers = {'Authorization': 'Bearer ' + api_key}
            payload = {'expires_after': {'seconds': GROK_SECONDS}}
            field = 'value'
        else:
            return None
        body = self._send(url, headers, payload)
        token = body.get(field) if isinstance(body, dict) else None
        if not _valid_secret(token):
            return None
        return token, _expires_at(body, provider, now)

    def issue(self, provider, profile):
        """Mint one ephemeral token; None on every miss."""
        api_key = key_for(provider, profile)
        if not _valid_secret(api_key):
            return None
        try:
            return self._mint(provider, api_key, self._clock())
        except Exception as error:
            log.info('voice token mint failed for %s (%s)', provider, type(error).__name__)
            return None


_issuer = VoiceTokenIssuer()


def issue(provider, profile):
    return _issuer.issue(provider, profile)


def attach(grant, provider, profile):
    """Add the ephemeral token to one response dict only; the reserved row in SQLite is untouched."""
    if not isinstance(grant, dict) or grant.get('closed') or grant.get('ended'):
        return grant
    minted = _issuer.issue(provider, profile)
    if not minted:
        return grant
    token, valid_until = minted
    return {**grant, 'voice_token': token, 'voice_token_expires_at': int(valid_until)}


def key_for(provider, profile):
    """The profile's own Hermes key for [provider], read locally with no refresh or auth-store write."""
    if provider not in PROVIDERS:
        return ''
    try:
        key = _scoped(profile, lambda _root: _resolve_key(provider))
    except Exception:
        return ''
    return key if _valid_secret(key) else ''


def has_key(provider, profile):
    """Whether the profile's Hermes holds a usable key for a provider with a documented ephemeral-token API."""
    return bool(key_for(provider, profile))
