"""Owner-scoped voice choices, provider catalog and previews fetched with the profile's Hermes key."""
import hashlib
import json
import re
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import unicodedata

PROVIDERS = ('gemini', 'grok', 'openai')
TOKEN_PROVIDERS = ('gemini', 'grok')
GEMINI_TTS_MODEL = 'gemini-3.8-flash-lite-tts'
PREVIEW_TEXT = 'Hi, this is how I sound.'
CATALOG_REFRESH_SECONDS = 10 * 60
CATALOG_TIMEOUT_SECONDS = 15.0
PREVIEW_TIMEOUT_SECONDS = 20.0
MAX_CATALOG_BYTES = 1_000_000
MAX_PREVIEW_BYTES = 6 * 1024 * 1024
PREVIEW_CACHE_BYTES = 16 * 1024 * 1024
CATALOG_CACHE_LIMIT = 64
PREVIEW_CACHE_LIMIT = 24
_cache_lock = threading.RLock()
_catalogs = {}
_refreshing = {}
_previews = {}   # (provider, key hash, voice, language, text) -> audio bytes
_preview_bytes = 0
PERSONALITIES = {'balanced': 'Use a natural, balanced conversational tone.',
                 'concise': 'Speak concisely and directly. Prefer short answers unless detail is requested.',
                 'warm': 'Speak warmly and patiently, with a friendly conversational tone.'}


def options_key(owner, profile, provider):
    return preference_key(owner, profile) + ':' + provider


def provider_selection(mobile, owner, profile, cfg, provider, saved=None):
    if saved is None:
        saved = saved_catalog(mobile, owner, profile, provider)
    value=configuration(cfg,provider,saved)
    with mobile.connect() as conn:
        row=conn.execute('SELECT value FROM meta WHERE key=?',(options_key(owner,profile,provider),)).fetchone()
    if row:
        try: options=json.loads(row[0])
        except (TypeError,ValueError): options={}
        if isinstance(options,dict):
            for field in ('voice', 'personality'):
                if field in options:
                    try: value.update(validate_options(provider, {field: options[field]}))
                    except ValueError: pass
    value['personality_instruction']=PERSONALITIES[value['personality']]
    return value


def validate_options(provider, value):
    if provider not in PROVIDERS: raise ValueError('Unknown voice model')
    options={k:value[k] for k in ('voice','personality') if k in value}
    if 'voice' in options and not _valid_voice(options['voice']):
        raise ValueError('Unsupported provider voice')
    if 'personality' in options and (not isinstance(options['personality'],str) or options['personality'] not in PERSONALITIES): raise ValueError('Unsupported personality')
    return options



def configuration(cfg, provider='gemini', saved=None):
    if provider not in PROVIDERS:
        raise ValueError('Unknown voice model')
    if provider == 'gemini':
        seed, default_voice, voice = 'gemini-3.8-live', 'Aoede', cfg.get('voice')
        model = cfg.get('model', seed)
    elif provider == 'grok':
        seed = model = 'grok-voice-latest'
        default_voice, voice = 'eve', None
    else:
        seed, default_voice, voice = 'gpt-realtime-2.1', 'marin', cfg.get('openai_voice')
        model = cfg.get('openai_model', seed)
    if not _valid_voice(model):
        model = seed
    models = [item.removeprefix('models/') for item in live_models(provider, saved)]
    if models and (model.removeprefix('models/') == seed or model.removeprefix('models/') not in models):
        model = models[0]
    if not _valid_voice(voice):
        voices = voice_names(provider, saved)
        # Google lists "aoede" for the default "Aoede".
        voice = next((item for item in voices if item.casefold() == default_voice.casefold()), next(iter(voices), default_voice))
    return {'provider': provider, 'model': model, 'voice': voice,
            'personality': 'balanced', 'personality_instruction': PERSONALITIES['balanced'], 'transport': provider + '_live_direct', 'capabilities': {'vision': provider == 'gemini'}}


def preference_key(owner, profile):
    return 'voice-provider:' + hashlib.sha256(json.dumps([owner, profile]).encode()).hexdigest()


def selected(mobile, owner, profile, cfg):
    with mobile.connect() as conn:
        row = conn.execute('SELECT value FROM meta WHERE key=?', (preference_key(owner, profile),)).fetchone()
    return provider_selection(mobile,owner,profile,cfg,row[0] if row else 'gemini')


def choices(cfg, mobile=None, owner=None, profile=None):
    result = []
    for provider in PROVIDERS:
        saved = (saved_catalog(mobile, owner, profile, provider) or {}) if mobile else {}
        value = provider_selection(mobile,owner,profile,cfg,provider,saved) if mobile else configuration(cfg,provider)
        label = {'gemini': 'Gemini Live', 'grok': 'Grok Voice', 'openai': 'OpenAI Realtime'}[provider]
        choice={'id': provider, 'label': label,
                'model': value['model'], 'voice': value['voice'], 'voices': voice_names(provider, saved),
                'personality':value['personality'], 'personalities':[{'id':k,'label':k.title()} for k in PERSONALITIES], 'available': True,
                'configured': True, 'vision': value['capabilities']['vision']}
        result.append(choice)
    return result


def _valid_voice(value):
    return isinstance(value, str) and bool(value.strip()) and len(value) <= 200 and not any(unicodedata.category(ch) in ('Cc', 'Cs') for ch in value)


def _valid_language(value):
    return isinstance(value, str) and 2 <= len(value) <= 16 and all(ch.isalnum() or ch == '-' for ch in value)


def _get_json(url, headers):
    request = urllib.request.Request(url, headers=headers, method='GET')
    with urllib.request.urlopen(request, timeout=CATALOG_TIMEOUT_SECONDS) as response:
        if response.status != 200:
            return None
        data = response.read(MAX_CATALOG_BYTES + 1)
    if len(data) > MAX_CATALOG_BYTES:
        return None
    value = json.loads(data.decode('utf-8'))
    return value if isinstance(value, dict) else None


def _post_bytes(url, headers, payload):
    request = urllib.request.Request(url, data=json.dumps(payload).encode('utf-8'),
                                     headers={**headers, 'Content-Type': 'application/json'}, method='POST')
    with urllib.request.urlopen(request, timeout=PREVIEW_TIMEOUT_SECONDS) as response:
        if response.status != 200:
            return None
        data = response.read(MAX_PREVIEW_BYTES + 1)
    return data if 0 < len(data) <= MAX_PREVIEW_BYTES else None


def _key_hash(api_key):
    return hashlib.sha256(api_key.encode('utf-8')).hexdigest()


def _catalog_key(owner, profile, provider):
    return 'voice-catalog:' + options_key(owner, profile, provider)


def _saved_entry(mobile, owner, profile, provider):
    key = _catalog_key(owner, profile, provider)
    memory_key = (mobile.home(), key)
    with _cache_lock:
        cached = _catalogs.get(memory_key)
    if cached is not None:
        return cached
    with mobile.connect() as conn:
        row = conn.execute('SELECT value FROM meta WHERE key=?', (key,)).fetchone()
    try:
        entry = json.loads(row[0]) if row else None
    except (TypeError, ValueError):
        return None
    if not isinstance(entry, dict):
        return None
    with _cache_lock:
        current = _catalogs.setdefault(memory_key, entry)
        while len(_catalogs) > CATALOG_CACHE_LIMIT:
            _catalogs.pop(next(iter(_catalogs)))
        return current


def saved_catalog(mobile, owner, profile, provider):
    entry = _saved_entry(mobile, owner, profile, provider)
    return entry['payload'] if entry else None


def voice_names(provider, saved):
    rows = (saved or {}).get('voices', {}).get('voices', [])
    field = 'id' if provider == 'gemini' else 'voice_id'
    return list(dict.fromkeys(row[field] for row in rows if isinstance(row, dict) and _valid_voice(row.get(field))))


_MODEL_DATE = re.compile(r'(?<!\d)(?:(?:19|20)\d{2}-(?:0[1-9]|1[0-2])(?:-[0-3]\d)?|(?:0[1-9]|1[0-2])-(?:19|20)\d{2})(?!\d)', re.ASCII)


def _model_version(model):
    match = re.search(r'\d+(?:\.\d+)*', _MODEL_DATE.sub('', model), re.ASCII)
    return tuple(map(int, match[0].split('.'))) if match else ()


def _order_models(models, speech=False, added=(), automatic=False, special=()):
    versions = {model: _model_version(model) for model in models}
    highest = max((version for model, version in versions.items() if model not in special), default=())
    width = max((len(version) for version in versions.values()), default=0)

    def order(model):
        words = model.lower()
        version = versions[model] or (highest if model in added else ())
        descending = tuple(-value for value in version + (0,) * (width - len(version)))
        return (model in special, automatic and 'preview' in words, descending, not versions[model],
                'preview' in words, speech and 'lite' not in words, not automatic and 'latest' not in words,
                len(model), words, model)

    return sorted(versions, key=order)


def _model_inventory(provider, saved):
    data = (saved or {}).get('models', {})
    if provider == 'gemini':
        models = [row['name'] for row in data.get('models', []) if isinstance(row, dict) and
                  _valid_voice(row.get('name')) and 'bidiGenerateContent' in (row.get('supportedGenerationMethods') or [])]
    else:
        models, other = [], []
        for row in data.get('data', data.get('models', [])):
            if not isinstance(row, dict):
                continue
            aliases = row.get('aliases')
            ids = [model for model in [row.get('id'), *(aliases if isinstance(aliases, list) else [])] if _valid_voice(model)]
            if any('voice' in model.lower() or 'realtime' in model.lower() for model in ids):
                models.extend(ids)
            else:
                other.extend(ids)
        other = set(other) - set(models)
        models += sorted(other)
    names = {row['name']: row.get('displayName', '') for row in data.get('models', [])
             if isinstance(row, dict) and _valid_voice(row.get('name'))} if provider == 'gemini' else {}
    special = {model for model in models if re.search('transcri|translat|robotics', model + str(names.get(model, '')), re.I)}
    return models, special | (other if provider != 'gemini' else set())


def live_models(provider, saved):
    models, special = _model_inventory(provider, saved)
    now = time.time()
    added = [model for model, found in (saved or {}).get('added_models', {}).items() if 0 <= now - found < 14 * 86400]
    return _order_models((model for model in models if model not in special), added=added, automatic=True)


def _pages(url, headers, field, token_field, param):
    first = _get_json(url, headers)
    if first is None or not isinstance(first.get(field), list):
        return first
    rows = list(first[field])
    token = first.get(token_field)
    seen = set()
    while isinstance(token, str) and token:
        if token in seen:
            return None
        seen.add(token)
        page = _get_json(url + '&' + urllib.parse.urlencode({param: token}), headers)
        if page is None or not isinstance(page.get(field), list):
            return None
        rows.extend(page[field])
        token = page.get(token_field)
    return dict(first, **{field: rows, token_field: None}) if seen else first


def _fetch_voices(provider, headers, all_voices=False):
    if provider == 'gemini':
        url = 'https://generativelanguage.googleapis.com/v1beta/voices?type=prebuilt&page_size=1000'
        return _pages(url + ('' if all_voices else '&language_code=en-US'), headers, 'voices', 'next_page_token', 'page_token')
    return _get_json('https://api.grok.com/v1/tts/voices', headers)


def _fetch_catalog(provider, api_key, all_voices=False):
    if provider == 'gemini':
        headers = {'x-goog-api-key': api_key}
        base = 'https://generativelanguage.googleapis.com/v1beta/'
        models = {} if all_voices else _pages(base + 'models?pageSize=1000', headers, 'models', 'nextPageToken', 'pageToken')
    else:
        headers = {'Authorization': 'Bearer ' + api_key}
        models = {} if all_voices else _get_json('https://api.grok.com/v1/models', headers)
    voices = _fetch_voices(provider, headers, all_voices)
    result = {'models': models or {}, 'voices': voices or {}}
    if not voice_names(provider, result) or not all_voices and not _model_inventory(provider, result)[0]:
        return None
    if all_voices:
        fields = {'id': 200, 'voice_id': 200, 'name': 200, 'display_name': 200, 'language_code': 35, 'gender': 40, 'description': 1500}
        id_field = 'id' if provider == 'gemini' else 'voice_id'
        result['voices'] = {'voices': [{field: row[field][:limit] for field, limit in fields.items() if isinstance(row.get(field), str)}
                                       for row in voices['voices'] if isinstance(row, dict) and _valid_voice(row.get(id_field))]}
    return result


def catalog(provider, api_key, mobile, owner, profile, *, force=False, wait=False, all_voices=False):
    if provider not in TOKEN_PROVIDERS:
        raise ValueError('Unknown voice model')
    empty = {'models': {}, 'voices': {}}
    if not api_key:
        return empty
    key = _catalog_key(owner, profile, provider)
    memory_key = (mobile.home(), key + ':all' if all_voices else key)
    fingerprint = _key_hash(api_key)
    with _cache_lock:
        saved = _catalogs.get(memory_key) if all_voices else None
    if not all_voices:
        saved = _saved_entry(mobile, owner, profile, provider)
    cached = saved if saved and saved['key'] == fingerprint else None
    remembered = cached['payload'] if cached else empty
    def refresh():
        try:
            payload = _fetch_catalog(provider, api_key, all_voices)
            if payload is None:
                return
            now = time.time()
            if not all_voices and cached:
                previous_models = set(_model_inventory(provider, remembered)[0])
                added = remembered.get('added_models', {})
                payload['added_models'] = {model: added.get(model, now) for model in _model_inventory(provider, payload)[0]
                                           if model not in previous_models or 0 <= now - added.get(model, 0) < 14 * 86400}
            entry = {'key': fingerprint, 'time': now, 'payload': payload}
            with _cache_lock:
                if _refreshing.get(memory_key, (None, None))[1] is threading.current_thread():
                    if not all_voices:
                        with mobile.connect() as conn:
                            conn.execute('INSERT OR REPLACE INTO meta(key,value) VALUES(?,?)', (key, json.dumps(entry)))
                    _catalogs[memory_key] = entry
                    while len(_catalogs) > CATALOG_CACHE_LIMIT:
                        _catalogs.pop(next(iter(_catalogs)))
        except Exception:
            pass
        finally:
            with _cache_lock:
                if _refreshing.get(memory_key, (None, None))[1] is threading.current_thread():
                    _refreshing.pop(memory_key)

    with _cache_lock:
        latest = _catalogs.get(memory_key, cached)
        if not force and latest and latest['key'] == fingerprint and 0 <= time.time() - latest['time'] < CATALOG_REFRESH_SECONDS:
            return latest['payload']
        pending = _refreshing.get(memory_key)
        if pending and pending[0] == fingerprint:
            reader = pending[1]
        else:
            reader = threading.Thread(target=refresh, daemon=True)
            _refreshing[memory_key] = (fingerprint, reader)
            reader.start()
    if force or wait or cached is None:
        reader.join(CATALOG_TIMEOUT_SECONDS * 2)
        with _cache_lock:
            updated = _catalogs.get(memory_key)
        if not all_voices and updated is None:
            updated = _saved_entry(mobile, owner, profile, provider)
        if updated and updated['key'] == fingerprint:
            return updated['payload']
    return remembered


def preview(provider, api_key, voice, language, text, mobile, owner, profile):
    """One provider TTS response fetched with [api_key], cached in process memory; None on every miss."""
    global _preview_bytes
    if provider not in TOKEN_PROVIDERS:
        raise ValueError('Unknown voice model')
    if not isinstance(api_key, str) or not api_key or not _valid_voice(voice):
        raise ValueError('Invalid preview request')
    if not _valid_language(language):
        language = 'en'
    if not isinstance(text, str) or not 0 < len(text) <= 200 or any(ord(ch) < 32 for ch in text):
        text = PREVIEW_TEXT
    cache_key = (provider, _key_hash(api_key), voice, language, text)
    with _cache_lock:
        cached = _previews.get(cache_key)
        if cached is not None:
            return cached
    if provider == 'gemini':
        def speech_url(saved):
            rows = saved.get('models', {}).get('models', [])
            models = _order_models((row['name'].removeprefix('models/') for row in rows if isinstance(row, dict)
                                    and _valid_voice(row.get('name')) and 'tts' in row['name'].lower()
                                    and 'generateContent' in (row.get('supportedGenerationMethods') or [])
                                    ), speech=True)
            model = urllib.parse.quote(models[0] if models else GEMINI_TTS_MODEL, safe='')
            return f'https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent'

        saved = _saved_entry(mobile, owner, profile, provider)
        url = speech_url(saved['payload'] if saved and saved['key'] == _key_hash(api_key) else {})
        headers = {'x-goog-api-key': api_key}
        payload = {
            'contents': [{'role': 'user', 'parts': [{'text': text, 'speech_metadata': {'style': 'natural'}}]}],
            'generationConfig': {
                'responseModalities': ['AUDIO'],
                'responseFormat': {'audio': {'mimeType': 'AUDIO_L16', 'sampleRate': 24000}},
                'speechConfig': {'voiceConfig': {'voice': voice}},
            },
        }
    else:
        url = 'https://api.grok.com/v1/tts'
        headers = {'Authorization': 'Bearer ' + api_key}
        payload = {'text': text, 'voice_id': voice, 'language': language}
    try:
        data = _post_bytes(url, headers, payload)
    except urllib.error.HTTPError as error:
        if provider != 'gemini' or error.code != 404:
            return None
        try:
            data = _post_bytes(speech_url(catalog(provider, api_key, mobile, owner, profile, force=True)), headers, payload)
        except urllib.error.HTTPError:
            return None
    if not data:
        return None
    with _cache_lock:
        if cache_key not in _previews:
            _previews[cache_key] = data
            _preview_bytes += len(data)
        while len(_previews) > PREVIEW_CACHE_LIMIT or (_preview_bytes > PREVIEW_CACHE_BYTES and len(_previews) > 1):
            dropped = _previews.pop(next(iter(_previews)))
            _preview_bytes -= len(dropped)
    return data
