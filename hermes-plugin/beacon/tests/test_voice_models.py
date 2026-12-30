import json
import base64
from pathlib import Path
import threading
from urllib.error import HTTPError
import pytest
from test_mobile import harness, reserve


def test_newest_stays_usable_on_empty_and_text_only_catalogs(harness):
    api, _, _, _, _ = harness
    models = api.voice_models
    grok = {'models': {'data': [{'id': 'grok-text'}]}, 'voices': {'voices': [{'voice_id': 'ara'}]}}
    assert models.configuration({}, 'grok', grok)['model'] == 'grok-voice-latest'
    assert models.configuration({'model': ''}, 'gemini')['model'] == 'gemini-3.8-live'
    gemini = {'models': {'models': [{'name': f'models/gemini-{version}-live',
                'supportedGenerationMethods': ['bidiGenerateContent']} for version in ('3.8', '4')]}}
    assert models.configuration({}, 'gemini', gemini)['model'] == 'gemini-4-live'


def test_untouched_voice_follows_the_first_offer_but_explicit_voice_does_not(harness):
    api, client, cfg, _, _ = harness
    saved = {'voices': {'voices': [{'id': 'Puck'}, {'id': 'Kore'}]}}
    def pick():
        return api.voice_models.provider_selection(api.mobile, 'owner', 'default', cfg, 'gemini', saved)['voice']
    assert pick() == 'Puck'
    saved['voices']['voices'] = [{'id': 'achernar'}, {'id': 'aoede'}]
    assert pick() == 'aoede'
    assert client.put('/api/plugins/beacon/mobile/voice-settings', json={'provider': 'gemini', 'voice': 'Aoede'}).status_code == 200
    assert pick() == 'Aoede'


def test_choice_is_scoped_and_call_binding_is_immutable(harness):
    api, client, cfg, _, _ = harness
    cfg['profiles'].append('academic')
    base = '/api/plugins/beacon/mobile/voice-settings'
    first = reserve(client)
    assert client.put(base+'?profile=default', json={'provider':'grok'}).status_code == 200
    assert client.get(base+'?profile=default').json()['selected_provider'] == 'grok'
    assert client.get(base+'?profile=academic').json()['selected_provider'] == 'gemini'
    second = reserve(client)
    with api.mobile.connect() as conn:
        before = api.mobile.owned(conn, first, 'owner')
        after = api.mobile.owned(conn, second, 'owner')
    assert json.loads(before['voice_config'])['provider'] == 'gemini'
    assert json.loads(after['voice_config'])['provider'] == 'grok'
    assert client.put(base+'?profile=default', json={'provider':'gemini'}).status_code == 200
    assert json.loads(after['voice_config'])['provider'] == 'grok'
    client.headers['x-fixture-owner'] = 'other'
    assert client.get(base+'?profile=default').status_code == 403


def test_choice_rejects_unknown_and_overposting_but_accepts_phone_key_providers(harness):
    api, client, _, _, _ = harness
    base='/api/plugins/beacon/mobile/voice-settings'
    for value in ({'provider':'unknown'}, {'provider':'grok','key':'private'}, {'provider':[]}, {'provider':None}):
        assert client.put(base,json=value).status_code == 400
    assert client.put(base,json={'provider':'gemini'}).status_code == 200
    assert client.get(base).json()['selected_provider'] == 'gemini'


def test_voice_settings_lists_phone_key_providers_without_server_credentials(harness):
    _, client, _, _, _ = harness

    response = client.get('/api/plugins/beacon/mobile/voice-settings')

    assert response.status_code == 200, response.text
    providers = {item['id']: item for item in response.json()['providers']}
    assert set(providers) == {'gemini', 'grok', 'openai'}
    required = {'id', 'label', 'model', 'voice', 'voices', 'personality', 'personalities', 'vision', 'available', 'configured'}
    for provider in providers.values():
        assert required <= provider.keys()
        assert provider['available'] is True
        assert provider['configured'] is True
        assert 'configuration_error' not in provider


def test_explicit_call_override_does_not_replace_profile_preference(harness):
    api,c,cfg,_,_=harness
    base='/api/plugins/beacon/mobile'
    assert c.put(base+'/voice-settings',json={'provider':'grok'}).status_code==200
    result=c.post(base+'/calls',json={'profile':'default','voice_provider':'gemini','client_key':True})
    assert result.status_code==200 and result.json()['provider']=='gemini'
    assert c.get(base+'/voice-settings').json()['selected_provider']=='grok'
    assert c.post(base+'/calls',json={'profile':'default','voice_provider':'unknown','client_key':True}).status_code==400


def test_provider_options_apply_to_next_admission_and_handoff(harness):
    api,c,cfg,_,_=harness
    url='/api/plugins/beacon/mobile/voice-settings'
    first=reserve(c)
    assert c.put(url,json={'provider':'grok','voice':'ara','personality':'warm'}).status_code==200
    second=reserve(c)
    assert c.put(url,json={'provider':'gemini','voice':'Kore','personality':'concise'}).status_code==200
    handoff=c.post('/api/plugins/beacon/mobile/calls',json={'voice_provider':'gemini','client_key':True}).json()
    assert handoff['voice']=='Kore' and handoff['personality']=='concise'
    with api.mobile.connect() as conn:
        before=json.loads(api.mobile.owned(conn,first,'owner')['voice_config'])
        after=json.loads(api.mobile.owned(conn,second,'owner')['voice_config'])
    assert before['voice']=='Aoede' and before['personality']=='balanced'
    assert after['voice']=='ara' and after['personality']=='warm'
    assert 'warmly' in after['personality_instruction']
    assert c.put(url,json={'provider':'grok'}).status_code==200
    row=next(row for row in c.get(url).json()['providers'] if row['id']=='grok')
    assert row['voice']=='ara' and row['personality']=='warm'
    cfg['profiles'].append('academic')
    other=c.get(url+'?profile=academic').json()
    assert next(row for row in other['providers'] if row['id']=='grok')['voice']=='eve'


def test_options_reject_malformed_values(harness):
    api,c,_,_,_=harness
    for value in ({'voice':'white\nspace'}, {'voice':[]}, {'personality':[]}, {'personality':'invented'}, {'pitch':1}):
        result=c.put('/api/plugins/beacon/mobile/voice-settings',json={'provider':'grok',**value})
        assert result.status_code in (400,409),result.text

def test_malformed_voice_preference_does_not_break_provider_listing(harness):
    api,c,_,_,_=harness
    key=api.voice_models.options_key('owner','default','grok')
    with api.mobile.connect() as conn:conn.execute('INSERT OR REPLACE INTO meta(key,value) VALUES(?,?)',(key,b'{'))
    response=c.get('/api/plugins/beacon/mobile/voice-settings')
    assert response.status_code==200
    grok=next(item for item in response.json()['providers'] if item['id']=='grok')
    assert grok['voice']=='eve' and grok['personality']=='balanced'

def test_voice_preference_only_overrides_valid_voice_and_personality(harness):
    api,c,cfg,_,_=harness
    key=api.voice_models.options_key('owner','default','grok')
    saved={'voice':'ara','personality':'warm','provider':'gemini','model':'attacker-model',
           'personality_instruction':'attacker','transport':'attacker','capabilities':{'vision':True}}
    with api.mobile.connect() as conn:
        conn.execute('INSERT OR REPLACE INTO meta(key,value) VALUES(?,?)',(key,json.dumps(saved)))
    selection=api.voice_models.provider_selection(api.mobile,'owner','default',cfg,'grok')
    assert selection['provider']=='grok' and selection['model']=='grok-voice-latest'
    assert selection['voice']=='ara' and selection['personality']=='warm'
    assert selection['personality_instruction']==api.voice_models.PERSONALITIES['warm']
    assert selection['transport']=='grok_live_direct' and selection['capabilities']=={'vision':False}

def test_invalid_stored_voice_options_fall_back_to_provider_defaults(harness):
    api,_,cfg,_,_=harness
    key=api.voice_models.options_key('owner','default','grok')
    saved={'voice':'white\nspace','personality':'unknown'}
    with api.mobile.connect() as conn:
        conn.execute('INSERT OR REPLACE INTO meta(key,value) VALUES(?,?)',(key,json.dumps(saved)))
    selection=api.voice_models.provider_selection(api.mobile,'owner','default',cfg,'grok')
    assert selection['voice']=='eve' and selection['personality']=='balanced'

def test_validate_options_rejects_unknown_provider(harness):
    api,_,_,_,_=harness
    with pytest.raises(ValueError,match='Unknown voice model'):
        api.voice_models.validate_options('unknown',{'voice':'arbitrary'})


def test_voice_ids_with_spaces_and_accents_are_valid(harness):
    _, client, _, _, _ = harness
    result = client.put('/api/plugins/beacon/mobile/voice-settings', json={'provider': 'gemini', 'voice': 'Auróra + 2'})
    assert result.status_code == 200, result.text


def test_a_date_suffix_is_not_a_model_version(harness):
    api, _, _, _, _ = harness
    assert api.voice_models._order_models(['gemini-live-2027-03', 'gemini-5-live'])[0] == 'gemini-5-live'


def test_shared_model_order(harness):
    api, _, _, _, _ = harness
    rows = [line.split('\t') for line in (Path(__file__).parent / 'fixtures' / 'voice-model-order.tsv').read_text().splitlines()]
    assert api.voice_models._order_models((row[0] for row in reversed(rows)), added={r[0] for r in rows if r[1] == '1'},
                                         special={r[0] for r in rows if r[2] == '1'}) == [row[0] for row in rows]


def test_old_client_can_save_a_new_voice_before_first_catalogue(harness):
    _, client, _, _, _ = harness
    url = '/api/plugins/beacon/mobile/voice-settings'
    response = client.put(url, json={'provider':'gemini','voice':'Achernar','personality':'balanced'})
    assert response.status_code == 200, response.text
    assert next(row for row in response.json()['providers'] if row['id'] == 'gemini')['voice'] == 'Achernar'


def test_voice_catalogue_survives_a_process_restart(harness, monkeypatch):
    api, client, _, tmp_path, _ = harness
    _write_keys(tmp_path, 'gemini')
    monkeypatch.setattr(api.voice_context, 'scoped', lambda profile, fn: fn(Path(api.mobile.home())), raising=False)
    api.voice_models._catalogs.clear()
    calls = []

    def get(url, headers):
        calls.append(url)
        if '/voices?' in url:
            return {'voices': [{'id': 'Achernar', 'description': 'Soft, relaxed'}]}
        return {'models': [{'name': 'models/gemini-4-live', 'supportedGenerationMethods': ['bidiGenerateContent']}]}

    monkeypatch.setattr(api.voice_models, '_get_json', get)
    url = '/api/plugins/beacon/mobile/voice-catalog?provider=gemini'
    first = client.get(url).json()
    api.voice_models._catalogs.clear()
    assert client.get(url).json() == first
    assert len(calls) == 2
    assert 'language_code=en-US' in calls[1]
    settings = '/api/plugins/beacon/mobile/voice-settings'
    row = next(row for row in client.get(settings).json()['providers'] if row['id'] == 'gemini')
    assert row['voices'] == ['Achernar'] and row['model'] == 'gemini-4-live'
    assert client.put(settings, json={'provider':'gemini','voice':'Achernar'}).status_code == 200
    assert client.put(settings, json={'provider':'gemini','voice':'Puck'}).status_code == 200


def test_stale_catalogue_returns_before_one_refresh_and_keeps_all_pages(harness, monkeypatch):
    api, client, _, tmp_path, _ = harness
    _write_keys(tmp_path, 'gemini')
    monkeypatch.setattr(api.voice_context, 'scoped', lambda profile, fn: fn(Path(api.mobile.home())), raising=False)
    voice = api.voice_models
    catalogue_url = '/api/plugins/beacon/mobile/voice-catalog?provider=gemini'
    ready, unblock = threading.Event(), threading.Event()
    requests = []
    results = []
    newer = False

    def get(url, headers):
        requests.append(url)
        if '/models?' in url:
            if newer:
                ready.set()
                assert unblock.wait(2)
            return {'models': [{'name': 'models/gemini-5-live' if newer else 'models/gemini-4-live',
                                'supportedGenerationMethods': ['bidiGenerateContent']}]}
        if 'page_token=more' in url:
            return {'voices': [{'id': 'Achernar'}]}
        return {'voices': [{'id': 'Aoede'}], 'next_page_token': 'more'}

    monkeypatch.setattr(voice, '_get_json', get)
    first = client.get(catalogue_url).json()
    assert [row['id'] for row in first['voices']['voices']] == ['Aoede', 'Achernar']
    entry = voice._saved_entry(api.mobile, 'owner', 'default', 'gemini')
    entry['time'] -= 601
    newer = True
    assert client.get(catalogue_url).json() == first
    newest = threading.Thread(target=lambda: results.append(client.get(catalogue_url + '&wait=1').json()))
    try:
        assert ready.wait(2)
        assert client.get(catalogue_url).json() == first
        assert len(requests) == 4
        newest.start()
    finally:
        unblock.set()
        if newest.ident is not None:
            newest.join(3)
    assert results[0]['models']['models'][0]['name'] == 'models/gemini-5-live'
    assert client.get(catalogue_url).json()['models']['models'][0]['name'] == 'models/gemini-5-live'
    assert len(requests) == 6


def test_preview_uses_latest_speech_and_refreshes_once_on_model_404(harness, monkeypatch):
    api, client, _, tmp_path, _ = harness
    _write_keys(tmp_path, 'gemini')
    monkeypatch.setattr(api.voice_context, 'scoped', lambda profile, fn: fn(Path(api.mobile.home())), raising=False)
    version = 4
    tried = []

    def get(url, headers):
        if '/voices?' in url:
            return {'voices': [{'id': 'Achernar'}]}
        return {'models': [
            {'name': 'models/gemini-4-live', 'supportedGenerationMethods': ['bidiGenerateContent']},
            {'name': f'models/gemini-{version}-flash-tts', 'supportedGenerationMethods': ['generateContent']},
            {'name': f'models/gemini-{version}-flash-lite-tts', 'supportedGenerationMethods': ['generateContent']},
        ]}

    def post(url, headers, payload):
        nonlocal version
        tried.append(url.rsplit('/', 1)[-1])
        if len(tried) == 1:
            version = 5
            raise HTTPError(url, 404, 'missing model', None, None)
        return b'fixture audio'

    monkeypatch.setattr(api.voice_models, '_get_json', get)
    monkeypatch.setattr(api.voice_models, '_post_bytes', post)
    assert client.get('/api/plugins/beacon/mobile/voice-catalog?provider=gemini').status_code == 200
    assert client.post('/api/plugins/beacon/mobile/voice-preview', json={'provider':'gemini','voice':'Achernar'}).status_code == 200
    assert tried == ['gemini-4-flash-lite-tts:generateContent', 'gemini-5-flash-lite-tts:generateContent']


def _write_keys(tmp_path, *providers):
    names={'gemini':'GEMINI_API_KEY','grok':'XAI_API_KEY'}
    keys={'gemini':'fixture-hermes-gemini-key','grok':'fixture-hermes-xai-key'}
    (Path(tmp_path)/'.env').write_text('\n'.join(f'{names[p]}={keys[p]}' for p in providers)+'\n',encoding='utf-8')
    return keys


@pytest.mark.parametrize('provider',['gemini','grok'])
def test_voice_catalog_uses_the_profile_hermes_key_and_caches(harness,monkeypatch,provider):
    api,client,_,tmp_path,_=harness
    keys=_write_keys(tmp_path,provider)
    monkeypatch.setattr(api.voice_context,'scoped',lambda profile,fn:fn(Path(api.mobile.home())),raising=False)
    api.voice_models._catalogs.clear()
    seen=[]
    def get(url,headers):
        seen.append((url,dict(headers)))
        if provider == 'gemini':
            return {'voices': [{'id': 'Puck'}, {'id': 'puck'}]} if '/voices?' in url else {'models': [
                {'name': 'models/gemini-4-live', 'supportedGenerationMethods': ['bidiGenerateContent']}]}
        return {'voices': [{'voice_id': 'ara'}]} if url.endswith('/voices') else {'data': [{'id': 'grok-voice-next'}, {'id': 'new-audio-9'}]}
    monkeypatch.setattr(api.voice_models,'_get_json',get)
    response=client.get(f'/api/plugins/beacon/mobile/voice-catalog?provider={provider}&profile=default')
    assert response.status_code==200,response.text
    if provider == 'gemini':
        assert api.voice_models.voice_names(provider, response.json()) == ['Puck', 'puck']
    assert len(seen)==2
    for url,headers in seen:
        assert 'api.grok.com' in url if provider=='grok' else 'generativelanguage.googleapis.com' in url
        assert keys[provider] not in url
        assert (headers.get('x-goog-api-key') if provider=='gemini' else headers.get('Authorization')) == (
            keys[provider] if provider=='gemini' else 'Bearer '+keys[provider])
    again=client.get(f'/api/plugins/beacon/mobile/voice-catalog?provider={provider}&profile=default')
    assert again.status_code==200
    assert len(seen)==2
    assert keys[provider] not in response.text and keys[provider] not in again.text
    assert client.get('/api/plugins/beacon/mobile/voice-catalog?provider=openai').status_code==400


def test_all_voices_reads_three_pages_and_never_enters_the_store(harness, monkeypatch):
    api, client, _, tmp_path, _ = harness
    _write_keys(tmp_path, 'gemini')
    monkeypatch.setattr(api.voice_context, 'scoped', lambda profile, fn: fn(Path(api.mobile.home())), raising=False)
    requests = []

    def get(url, headers):
        requests.append(url)
        index = len(requests)
        result = {'voices': [{'id': f'ar-eg-voice-{index}', 'display_name': 'Fixture Voice', 'language_code': 'ar-EG',
                              'gender': 'female', 'description': 'Natural and clear', 'persona': 'Not retained'}]}
        if index < 3:
            result['next_page_token'] = f'next+{index}'
        return result

    monkeypatch.setattr(api.voice_models, '_get_json', get)
    url = '/api/plugins/beacon/mobile/voice-catalog?provider=gemini&all=1'
    first = client.get(url).json()
    rows = first['voices']['voices']
    assert [row['id'] for row in rows] == [f'ar-eg-voice-{i}' for i in (1, 2, 3)]
    assert set(rows[0]) == {'id', 'display_name', 'language_code', 'gender', 'description'}
    assert all('language_code=' not in request for request in requests)
    assert 'page_token=next%2B2' in requests[-1]
    assert client.get(url).json() == first
    assert len(requests) == 3
    assert api.voice_models.saved_catalog(api.mobile, 'owner', 'default', 'gemini') is None


def test_future_timestamp_refreshes_and_partial_reply_keeps_the_copy(harness, monkeypatch):
    api, client, _, tmp_path, _ = harness
    _write_keys(tmp_path, 'grok')
    monkeypatch.setattr(api.voice_context, 'scoped', lambda profile, fn: fn(Path(api.mobile.home())), raising=False)
    requests = []
    partial = False

    def get(url, headers):
        requests.append(url)
        if url.endswith('/voices'):
            return {'voices': [] if partial else [{'voice_id': 'ara', 'name': 'Ara'}]}
        return {'data': [{'id': 'grok-voice-4'}, {'id': 'other-9'}]}

    monkeypatch.setattr(api.voice_models, '_get_json', get)
    url = '/api/plugins/beacon/mobile/voice-catalog?provider=grok&wait=1'
    first = client.get(url).json()
    assert [row['id'] for row in first['models']['data']] == ['grok-voice-4', 'other-9']
    assert api.voice_models.live_models('grok', first) == ['grok-voice-4']
    api.voice_models._saved_entry(api.mobile, 'owner', 'default', 'grok')['time'] += 3600
    partial = True
    assert client.get(url).json() == first
    assert len(requests) == 4


def test_voice_preview_uses_the_profile_hermes_key_and_caches(harness,monkeypatch):
    api,client,_,tmp_path,_=harness
    keys=_write_keys(tmp_path,'grok')
    monkeypatch.setattr(api.voice_context,'scoped',lambda profile,fn:fn(Path(api.mobile.home())),raising=False)
    api.voice_models._previews.clear()
    api.voice_models._preview_bytes=0
    seen=[]
    def post(url,headers,payload):
        seen.append((url,dict(headers),payload))
        return b'ID3fixture-preview-audio'
    monkeypatch.setattr(api.voice_models,'_post_bytes',post)
    body={'provider':'grok','voice':'eve','language':'en','text':'Hi, this is how I sound.'}
    response=client.post('/api/plugins/beacon/mobile/voice-preview',json=body)
    assert response.status_code==200,response.text
    assert base64.b64decode(response.json()['audio'])==b'ID3fixture-preview-audio'
    assert len(seen)==1
    url,headers,payload=seen[0]
    assert url=='https://api.grok.com/v1/tts'
    assert headers.get('Authorization')=='Bearer '+keys['grok']
    assert payload=={'text':body['text'],'voice_id':'eve','language':'en'}
    again=client.post('/api/plugins/beacon/mobile/voice-preview',json=body)
    assert again.status_code==200 and len(seen)==1
    assert keys['grok'] not in response.text
    assert client.post('/api/plugins/beacon/mobile/voice-preview',json={'provider':'openai','voice':'marin'}).status_code==400


def test_voice_preview_reports_a_missing_hermes_key(harness,monkeypatch):
    api,client,_,tmp_path,_=harness
    (Path(tmp_path)/'.env').write_text('',encoding='utf-8')
    monkeypatch.setattr(api.voice_context,'scoped',lambda profile,fn:fn(Path(api.mobile.home())),raising=False)
    monkeypatch.setattr(api.voice_models,'_post_bytes',lambda *args: pytest.fail('preview must not call the provider without a key'))
    response=client.post('/api/plugins/beacon/mobile/voice-preview',json={'provider':'grok','voice':'eve','language':'en'})
    assert response.status_code==409
