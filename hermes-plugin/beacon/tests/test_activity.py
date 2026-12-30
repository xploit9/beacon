"""Synthetic native requests only: no model or mailbox action."""
import hashlib
import json
import os
import sys
import threading
import time
from contextlib import contextmanager
from types import SimpleNamespace
import pytest
from test_mobile import harness, phone, LOOP_PROMPT, HEARTBEAT_PROMPT

@pytest.fixture
def activity_harness(harness,monkeypatch):
    api,client,cfg,tmp,app=harness
    frames=[{'id':'srq-fixture','method':'approval','params':{'session_id':'runtime','request_id':'a'*32,'command':'echo fixture','choices':['once','deny']}}]
    work=[{'key':'activity-key','stored':'native-stored','runtime':'runtime','requests':frames,'tick':False}]
    monkeypatch.setattr(api.activity,'snapshot',lambda *args:work)
    monkeypatch.setitem(sys.modules,'tui_gateway',SimpleNamespace(server_requests=SimpleNamespace(open_requests=lambda sid:frames)))
    answers=[]
    monkeypatch.setattr(api.native,'rpc',lambda *args:answers.append(args) or (
        {'resolved':1} if args[-2]=='approval.respond' else {'status':'ok'}))
    api.activity.sync(api.mobile,api.native,'owner','basic','default')
    return api,client,frames,work,answers


@pytest.fixture
def live_gateway(harness, monkeypatch):
    api,_,_,tmp,_=harness
    record={'user_id':'basic:owner','session_key':'stored','running':True,'inflight_turn':{'started_at':time.time()-60}}
    frames=[]
    server=SimpleNamespace(_sessions_lock=threading.RLock(),_sessions={'runtime':record},
                           _session_auth_user_id=lambda row:row['user_id'],_profile_home=lambda profile:tmp)
    requests=SimpleNamespace(open_requests=lambda sid:list(frames))
    monkeypatch.setitem(sys.modules,'tui_gateway',SimpleNamespace(server=server,server_requests=requests))
    monkeypatch.setattr(api.native,'verify',lambda *args:{'messages':[],'source':''})
    class DB:
        def __init__(self): self.messages,self.chains,self.lineages,self.meta={},{},{},{}
        def get_messages(self,session,**kwargs):
            rows=list(self.messages.get(session,[]))
            if kwargs.get('include_ancestors') and session in self.lineages:
                rows=[row for sid in self.lineages[session] for row in self.messages.get(sid,[])]
            if 'after_id' in kwargs: return [row for row in rows if row['id']>kwargs['after_id']]
            limit=kwargs.get('limit')
            return rows[-limit:] if kwargs.get('latest') and limit else rows
        def get_meta(self,key): return self.meta.get(key)
        def get_compression_chain(self,session): return list(self.chains.get(session,[session]))
        def resume_lineage(self,session): return list(self.lineages.get(session,[session]))
    db=DB()
    @contextmanager
    def profile_db(_): yield db
    monkeypatch.setattr(api.native,'profile_db',profile_db,raising=False)
    return api,record,db,frames

BASE='/api/plugins/beacon/mobile/notifications/events'

@pytest.mark.parametrize('outcome', ['not_sent', 'lost_resolved', 'lost_still_open', 'confirmed'])
def test_canonical_notice_tracks_delivery_and_exact_prompt(harness, monkeypatch, outcome):
    from contextlib import asynccontextmanager
    from hermes_cli.gateway_client import DISCONNECTED, NOT_SENT, GatewayClientError
    api, client, *_ = harness
    principal = 'auth:v1:["basic","https://issuer.example","owner"]'
    monkeypatch.setattr(api, 'voice_principal', lambda *args: principal)
    event = api.activity.canonical_event('owner', 'default', principal, 'chat', 'approval', 'B', 2, 4)
    with api.mobile.connect() as conn:
        conn.execute('INSERT INTO notices(id,owner,profile,kind,conversation,expires,activity_key,runtime,request_id,principal) VALUES(?,?,?,?,?,?,?,?,?,?)',
                     (event,'owner','default','approval','chat',time.time()+60,event,'chat','B',principal))
    def state():
        with api.mobile.connect() as conn:
            return (conn.execute('SELECT state FROM notices WHERE id=?', (event,)).fetchone()[0],
                    conn.execute("SELECT COUNT(*) FROM notices WHERE kind='activity_end' AND activity_key=?", (event,)).fetchone()[0])

    prompts = [dict(prompt_id=i, kind='approval', execution_generation=4, command='echo fixture', choices=['deny']) for i in ('A', 'B')]
    sends, during = [], []
    available = True
    generation = 4
    class Gateway:
        async def rpc(self, method, **params):
            if method == 'session.resume':
                if not available:
                    raise GatewayClientError(DISCONNECTED)
                return dict(session_id='chat', stored_session_id='chat', authority_epoch=2, execution_generation=generation, prompts=prompts)
            assert method == 'approval.respond' and params['prompt_id'] == 'B'
            during.append(state())
            # A second dashboard process has its own Python lock, but sees the active SQLite claim.
            with api.mobile.connect() as conn:
                row = dict(conn.execute('SELECT * FROM notices WHERE id=?', (event,)).fetchone())
            if row['state'] == 'pending':
                with pytest.raises(ValueError, match='already in progress'):
                    await api.activity.canonical_prompt(None, row, api.mobile, 'deny')
            sends.append(params['prompt_id'])
            if len(sends) == 1 and outcome == 'not_sent':
                raise GatewayClientError(NOT_SENT)
            if len(sends) == 1 and outcome.startswith('lost'):
                if outcome == 'lost_resolved':
                    prompts.pop()
                raise GatewayClientError(DISCONNECTED)
            return dict(status='resolved', prompt_id='B')
    @asynccontextmanager
    async def connected(*args):
        yield Gateway()
    monkeypatch.setattr(sys.modules['beacon_canonical_transport'], 'session_client', connected)
    route = BASE+'/'+event
    def tap():
        return client.post(route+'/answer', json={'answer':'deny','request_id':'B'}).status_code

    first = tap()
    assert during == [('pending', 0)], 'the phone must keep the alert while the mutation is in flight'
    if outcome == 'confirmed':
        assert first == 200
    else:
        assert first == 503 and state() == ('pending', 0)
        with api.mobile.connect() as conn:
            claim = conn.execute('SELECT answer_claim FROM notices WHERE id=?', (event,)).fetchone()[0]
            assert (claim == 0) if outcome == 'not_sent' else (claim < 0)
        available = False
        assert tap() == 503 and sends == ['B'] and state() == ('pending', 0)
        available = True
        generation = 5
        assert tap() == 409 and sends == ['B'] and state() == ('pending', 0)
        generation = 4
        if outcome == 'lost_resolved':
            detail = client.get(route)
            assert detail.status_code == 200 and detail.json()['state'] == 'settled'
            assert tap() == 409 and sends == ['B'] and state() == ('settled', 1)
            return
        assert client.get(route).json()['request_id'] == 'B'
        assert tap() == 200 and sends == ['B', 'B']
    assert state() == ('answered', 1)
    assert tap() == 409 and state() == ('answered', 1)


@pytest.mark.parametrize('kind,value,choices', [('approval','once',['once','deny']), ('approval','deny',['once','deny']),
                                              ('clarify','Blue',['Amber','Blue']), ('clarify','Sky',[])])
def test_canonical_notification_answers_only_its_snapshot_prompt(harness, monkeypatch, kind, value, choices):
    from contextlib import asynccontextmanager
    import json
    api, client, *_ = harness
    principal = 'auth:v1:["basic","https://issuer.example","owner"]'
    monkeypatch.setattr(api, 'voice_principal', lambda *args: principal)
    prompt = dict(prompt_id='card-two', kind=kind, execution_generation=4, command='echo fixture',
                  question='Which color?', choices=choices)
    snapshot = dict(session_id='chat', stored_session_id='chat', authority_epoch=2, execution_generation=4,
                    prompts=[dict(prompt, prompt_id='card-one'), prompt])
    sent = []
    class Client:
        async def rpc(self, method, **params):
            assert params.pop('profile') == 'default' and params.pop('_timeout') > 0
            if method == 'session.resume':
                assert params == {'session_id':'chat', 'omit_messages':True}
                return snapshot
            sent.append((method, params))
            return {'status':'resolved','prompt_id':params['prompt_id']}
    @asynccontextmanager
    async def connected(*args):
        yield Client()
    monkeypatch.setattr(sys.modules['beacon_canonical_transport'], 'session_client', connected, raising=False)
    scope = ['owner', 'default', principal, 'chat', kind, 'card-two', 2, 4]
    event = 'prompt-' + hashlib.sha256(json.dumps(scope).encode()).hexdigest()
    with api.mobile.connect() as conn:
        conn.execute('INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,activity_key,runtime,request_id,principal) VALUES(?,?,?,?,?,?,?,?,?,?,?)',
                     (event,'owner','default',kind,'chat',time.time()-100,time.time()+20,event,'chat','card-two',principal))
    route = BASE+'/'+event
    monkeypatch.setattr(api.native, 'verify', lambda *args: {'source': 'local', 'created_source': 'cron', 'title': 'Synthetic run · Dec 26 01:15'})
    detail = client.get(route).json()
    assert detail['chat_source'] == 'local'
    assert detail['created_source'] == 'cron'
    assert detail['chat_title'] == 'Synthetic run · Dec 26 01:15'
    assert detail['request_id']=='card-two' and detail['preview']['complete']
    assert detail['text_reply'] == (kind=='clarify' and not choices)
    mismatched = client.post(route+'/answer',json={'answer':value,'request_id':'card-one'})
    assert (mismatched.status_code, mismatched.json()['detail']) == (409, 'Native request expired or settled')
    snapshot['execution_generation'] = 5
    assert client.post(route+'/answer',json={'answer':value}).status_code==409
    snapshot['execution_generation'] = 4
    snapshot['prompts'].pop()
    assert client.post(route+'/answer',json={'answer':value}).status_code==409
    assert notice(api, event)['state'] != 'answered'
    snapshot['prompts'].append(prompt)
    assert not sent
    with api.mobile.connect() as conn:
        conn.execute('UPDATE notices SET expires=? WHERE id=?', (time.time()-1,event))
    assert client.post(route+'/answer',json={'answer':value}).status_code==409
    with api.mobile.connect() as conn:
        # Ten seconds past a 90 s wait, the exact prompt can still be open after slow delivery.
        conn.execute('UPDATE notices SET expires=? WHERE id=?', (time.time()+20,event))
    body = {'answer':value}
    if kind == 'approval': body['request_id'] = 'card-two'
    assert client.post(route+'/answer',json=body).json()=={'event_id':event,'status':'answered'}
    assert client.post(route+'/answer',json={'answer':value}).status_code==409
    assert sent==[(kind+'.respond',{'session_id':'chat','prompt_id':'card-two','execution_generation':4,
                                    'choice' if kind=='approval' else 'answer':value})]


def _hermes_answer(prompt, response):
    """Run one answer through the real Hermes PendingControls under test; (receipt, what its waiter got)."""
    from gateway.session_pending_controls import PendingControls
    class Events:
        def __init__(self):
            self.lock = threading.RLock()
            self.published = []
        def publish(self, session_id, payload, event_type=''):
            self.published.append((session_id, payload, event_type))
    controls = PendingControls(Events())
    controls.pending[prompt['prompt_id']] = (None, dict(prompt))
    answered = []
    controls.remote_responders[prompt['prompt_id']] = lambda kind, prompt_id, choice, **extra: answered.append(
        {'kind': kind, 'prompt_id': prompt_id, 'choice': choice, **extra})
    receipt = controls.respond('chat', prompt['execution_generation'], prompt['prompt_id'], dict(response), kind=prompt['kind'])
    return receipt, answered


def _notice_answer_trip(api, client, monkeypatch, prompt, value):
    from contextlib import asynccontextmanager
    principal = 'auth:v1:["basic","https://issuer.example","owner"]'
    monkeypatch.setattr(api, 'voice_principal', lambda *args: principal)
    snapshot = dict(session_id='chat', stored_session_id='chat', authority_epoch=2,
                    execution_generation=prompt['execution_generation'], prompts=[prompt])
    sent = []
    class Gateway:
        async def rpc(self, method, **params):
            assert params.pop('profile') == 'default' and params.pop('_timeout') > 0
            if method == 'session.resume':
                return snapshot
            sent.append((method, params))
            return {'status': 'resolved', 'prompt_id': params['prompt_id']}
    @asynccontextmanager
    async def connected(*args):
        yield Gateway()
    monkeypatch.setattr(sys.modules['beacon_canonical_transport'], 'session_client', connected, raising=False)
    event = api.activity.canonical_event('owner', 'default', principal, 'chat', prompt['kind'],
                                         prompt['prompt_id'], 2, prompt['execution_generation'])
    with api.mobile.connect() as conn:
        conn.execute('INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,activity_key,runtime,request_id,principal) VALUES(?,?,?,?,?,?,?,?,?,?,?)',
                     (event, 'owner', 'default', prompt['kind'], 'chat', time.time(), time.time() + 60, event, 'chat', prompt['prompt_id'], principal))
    response = client.post(BASE + '/' + event + '/answer', json={'answer': value, 'request_id': prompt['prompt_id']})
    assert response.status_code == 200 and response.json() == {'event_id': event, 'status': 'answered'}
    assert len(sent) == 1
    return sent[0]


@pytest.mark.parametrize('value', ['once', 'deny'])
def test_canonical_notification_plain_approval_matches_the_real_hermes_responder(harness, monkeypatch, value):
    if not os.environ.get('HERMES_AGENT_SOURCE'):
        pytest.skip('needs HERMES_AGENT_SOURCE (Hermes source)')
    api, client, *_ = harness
    prompt = dict(prompt_id='card-plain', kind='approval', execution_generation=4, command='echo fixture',
                  description='Run the fixture', choices=['once', 'deny'])
    method, params = _notice_answer_trip(api, client, monkeypatch, prompt, value)
    assert method == 'approval.respond'
    assert params == {'session_id': 'chat', 'prompt_id': 'card-plain', 'execution_generation': 4, 'choice': value}
    receipt, answered = _hermes_answer(prompt, {'choice': params['choice']})
    assert receipt == {'status': 'resolved', 'prompt_id': 'card-plain'}
    assert answered == [{'kind': 'approval', 'prompt_id': 'card-plain', 'choice': value}]


@pytest.mark.parametrize('value', ['x' * 1025, '\t' * 16_384, '🌱' * 8192], ids=["over-old-cap", "escaped-json", "utf16-boundary"])
def test_long_shade_answer_reaches_the_real_hermes_responder(harness, monkeypatch, value):
    if not os.environ.get('HERMES_AGENT_SOURCE'):
        pytest.skip('needs HERMES_AGENT_SOURCE (Hermes source)')
    api, client, *_ = harness
    prompt = dict(prompt_id='long-answer', kind='clarify', execution_generation=4, question='What happened?')
    method, params = _notice_answer_trip(api, client, monkeypatch, prompt, value)
    assert method == 'clarify.respond'
    receipt, answered = _hermes_answer(prompt, {'answer': params['answer']})
    assert receipt == {'status': 'resolved', 'prompt_id': 'long-answer'}
    assert answered[0]['choice'] == value


def test_shade_answer_rejects_above_the_phone_card_limit(harness):
    api, *_ = harness
    with pytest.raises(ValueError, match='Bounded answer required'):
        api.activity.answer(None, None, '', '', '', '', 'x' * 16_385)


def test_installed_hermes_refuses_an_unexpected_include_word(harness, monkeypatch):
    if not os.environ.get('HERMES_AGENT_SOURCE'):
        pytest.skip('needs HERMES_AGENT_SOURCE (Hermes source)')
    import gateway.session_pending_controls as controls
    if hasattr(controls, '_include'):
        pytest.skip('v1.1.0 accepts include for a batched job card')
    prompt = dict(prompt_id='card-plain', kind='approval', execution_generation=4, command='echo fixture', choices=['once', 'deny'])
    with pytest.raises(Exception) as refused:
        _hermes_answer(prompt, {'choice': 'once', 'include': [1, 2]})
    assert getattr(refused.value, 'reason', '') == 'invalid_params'


@pytest.mark.parametrize('value,expected_include', [('once', [1, 2]), ('deny', None)])
def test_canonical_notification_batched_jobs_answer_passes_the_real_v110_include(harness, monkeypatch, value, expected_include):
    if not os.environ.get('HERMES_AGENT_SOURCE'):
        pytest.skip('needs HERMES_AGENT_SOURCE (Hermes source)')
    import gateway.session_pending_controls as controls
    if not hasattr(controls, '_include'):
        pytest.skip('installed Hermes has no batched schedule cards')
    api, client, *_ = harness
    prompt = dict(prompt_id='card-jobs', kind='approval', execution_generation=4,
                  command='<cronjob_manage> (schedule "Morning brief")', description='Schedule these 2 jobs',
                  choices=['once', 'deny'], jobs=[{'index': 1, 'name': 'Morning brief', 'summary': 'First'},
                                                  {'index': 2, 'name': 'Evening report', 'summary': 'Second'}])
    method, params = _notice_answer_trip(api, client, monkeypatch, prompt, value)
    assert method == 'approval.respond' and params['prompt_id'] == 'card-jobs' and params['choice'] == value
    response = {'choice': params['choice'], **({'include': params['include']} if 'include' in params else {})}
    try:
        receipt, answered = _hermes_answer(prompt, response)
    except Exception as error:
        pytest.fail(f"Hermes' real _include refused the notification answer ({getattr(error, 'reason', type(error).__name__)}): {error}")
    assert receipt == {'status': 'resolved', 'prompt_id': 'card-jobs'}
    expected = {'kind': 'approval', 'prompt_id': 'card-jobs', 'choice': value}
    if expected_include is not None:
        expected['include'] = expected_include
    assert answered == [expected]


@pytest.mark.parametrize('pinned', ['other-frame', '', None])
def test_legacy_notification_checks_the_optional_pinned_id(activity_harness, pinned):
    api, client, frames, work, sent = activity_harness
    route = BASE+'/native-srq-fixture/answer'
    refused = client.post(route, json={'answer':'once', 'request_id':pinned})
    assert (refused.status_code, refused.json()['detail']) == (409, 'Native request expired or settled')
    assert not sent
    assert client.post(route, json={'answer':'once','request_id':'srq-fixture'}).status_code == 200
    assert len(sent) == 1


def test_old_hook_notice_without_binding_opens_chat_only(activity_harness):
    api, client, _, _, sent = activity_harness
    with api.mobile.connect() as conn:
        conn.execute("UPDATE notices SET request_id='' WHERE id='native-srq-fixture'")
    route = BASE+'/native-srq-fixture'
    assert client.get(route).json()['request_id'] == ''
    for payload in ({'answer':'once'}, {'answer':'once','request_id':''}, {'answer':'once','request_id':'srq-fixture'}):
        refused = client.post(route+'/answer', json=payload)
        assert (refused.status_code, refused.json()['detail']) == (409, 'Native request expired or settled')
    assert not sent

def test_authenticated_offered_action_and_replay(activity_harness):
    api,c,frames,work,answers=activity_harness
    route=c.get(BASE+'/native-srq-fixture').json()
    assert (route['request_id'],route['review_request_id'])==('srq-fixture','a'*32)
    assert route['activity_ref']=='activity-key-srq-fixture' and [a['value'] for a in route['actions']]==['once','deny']
    assert 'command' not in route['preview']
    assert c.post(BASE+'/native-srq-fixture/answer',json={'answer':'always'}).status_code==409
    assert not answers
    assert c.post(BASE+'/native-srq-fixture/answer',json={'answer':'once'}).status_code==200
    assert answers[0][-2:] == ('approval.respond',{'session_id':'runtime','request_id':'a'*32,'choice':'once'})
    assert c.post(BASE+'/native-srq-fixture/answer',json={'answer':'once'}).status_code==409
    assert len(answers)==1


def test_a_marked_card_payment_reaches_the_phones_notice(activity_harness, monkeypatch, tmp_path):
    # 272: the mark is keyed by the id Hermes announced, which for this row is the frame's `request_id` and not its own id
    # (`srq-fixture`). A detail that read the wrong one would just answer without `payment`, and the shade would offer the yes again.
    _, c, *_ = activity_harness
    card = sys.modules['beacon_canonical_transport']._card_markers()
    monkeypatch.setattr(card, '_store_dir', lambda: tmp_path)
    assert 'payment' not in c.get(BASE + '/native-srq-fixture').json()
    (tmp_path / ('a' * 32 + '.json')).write_text(json.dumps({'surface': card.SURFACE, 'key': 'k', 'until': time.time() + 60}))
    assert c.get(BASE + '/native-srq-fixture').json()['payment'] is True


def test_private_hydration_explains_what_the_owner_is_answering(activity_harness):
    api,c,frames,work,answers=activity_harness
    frames[0]['params'].update(description='Inspect the workspace', command='ls -la')
    result=c.get(BASE+'/native-srq-fixture').json()
    assert 'Inspect the workspace' in result['preview']['body'] and 'ls -la' in result['preview']['body']
    with api.mobile.connect() as conn: row=dict(conn.execute("SELECT * FROM notices WHERE id='native-srq-fixture'").fetchone())
    assert 'ls -la' not in api.notice_wire(row,'owner')['preview']['body']

@pytest.mark.parametrize('change',['long','missing','redacted'])
def test_incomplete_permission_preview_cannot_authorize_a_hidden_command(activity_harness,monkeypatch,change):
    api,c,frames,work,answers=activity_harness
    if change=='long': frames[0]['params']['command']='echo '+('fixture '*100)+'; echo hidden-tail'
    elif change=='missing': frames[0]['params'].pop('command');frames[0]['params']['description']='Action summary only'
    else: monkeypatch.setitem(sys.modules,'agent.redact',SimpleNamespace(redact_sensitive_text=lambda text,**kwargs:'[redacted]'))
    result=c.get(BASE+'/native-srq-fixture').json()
    assert result['preview']['complete'] is False
    assert [row['value'] for row in result['actions']]==['deny']
    assert c.post(BASE+'/native-srq-fixture/answer',json={'answer':'once'}).status_code==409
    assert not answers
    assert c.post(BASE+'/native-srq-fixture/answer',json={'answer':'deny'}).status_code==200
    assert answers[0][-2:] == ('approval.respond',{'session_id':'runtime','request_id':'a'*32,'choice':'deny'})


@pytest.mark.parametrize('request_id',[None,'',False,42,[],{},'bad id','x'*161])
def test_approval_requires_a_valid_native_queue_id(activity_harness,request_id):
    api,c,frames,work,answers=activity_harness
    frames[0]['params']['request_id']=request_id

    assert c.post(BASE+'/native-srq-fixture/answer',json={'answer':'once'}).status_code==409
    assert not answers


@pytest.mark.parametrize('receipt',[{'resolved':0},{'resolved':-1},{'resolved':True},
    {'resolved':1.0},{'resolved':'1'},{'ok':True},None])
def test_unconfirmed_approval_receipt_never_repeats_the_mutation(activity_harness,monkeypatch,receipt):
    api,c,frames,work,answers=activity_harness
    monkeypatch.setattr(api.native,'rpc',lambda *args:answers.append(args) or receipt)

    for _ in range(2):
        assert c.post(BASE+'/native-srq-fixture/answer',json={'answer':'once'}).status_code==409
    assert len(answers)==1
    with api.mobile.connect() as conn:
        assert conn.execute("SELECT state FROM notices WHERE id='native-srq-fixture'").fetchone()[0]=='settled'


def test_positive_native_resolved_count_is_accepted(activity_harness,monkeypatch):
    api,c,frames,work,answers=activity_harness
    monkeypatch.setattr(api.native,'rpc',lambda *args:answers.append(args) or {'resolved':2})

    response=c.post(BASE+'/native-srq-fixture/answer',json={'answer':'once'})

    assert response.status_code==200 and response.json()['status']=='answered'
    assert len(answers)==1


def test_lost_native_receipt_never_repeats_the_mutation(activity_harness,monkeypatch):
    api,c,frames,work,answers=activity_harness
    def fail(*args):
        answers.append(args)
        raise ValueError('Receipt unavailable')
    monkeypatch.setattr(api.native,'rpc',fail)

    for _ in range(2):
        assert c.post(BASE+'/native-srq-fixture/answer',json={'answer':'once'}).status_code==409
    assert len(answers)==1

def test_redaction_is_forced_and_android_utf16_preview_limit_is_respected(activity_harness,monkeypatch):
    api,c,frames,work,answers=activity_harness
    options=[]
    def redact(text,**kwargs): options.append(kwargs);return text
    monkeypatch.setitem(sys.modules,'agent.redact',SimpleNamespace(redact_sensitive_text=redact))
    frames[0]['params']['command']='echo '+chr(0x1f600)*320
    result=c.get(BASE+'/native-srq-fixture').json()
    assert result['preview']['complete'] is False
    assert options[-1]=={'force':True,'redact_url_credentials':True}
    assert c.post(BASE+'/native-srq-fixture/answer',json={'answer':'once'}).status_code==409

def test_expired_end_markers_are_pruned(activity_harness):
    api,c,frames,work,answers=activity_harness
    frames.clear();work.clear()
    api.activity.sync(api.mobile,api.native,'owner','basic','default')
    with api.mobile.connect() as conn:
        assert conn.execute("SELECT COUNT(*) FROM notices WHERE kind='activity_end'").fetchone()[0]>0
        conn.execute('UPDATE notices SET expires=?',(time.time()-1,))
        api.mobile.prune_notices(conn)
        assert conn.execute("SELECT COUNT(*) FROM notices WHERE kind='activity_end'").fetchone()[0]==0

def test_foreign_expired_cancelled_and_native_ownership(activity_harness,monkeypatch):
    api,c,frames,work,answers=activity_harness
    c.headers['x-fixture-owner']='foreign'
    assert c.post(BASE+'/native-srq-fixture/answer',json={'answer':'once'}).status_code==403
    c.headers['x-fixture-owner']='owner'
    monkeypatch.setattr(api.native,'verify',lambda *args:(_ for _ in ()).throw(LookupError('foreign native')))
    assert c.post(BASE+'/native-srq-fixture/answer',json={'answer':'once'}).status_code==404
    monkeypatch.setattr(api.native,'verify',lambda *args:{})
    frames.clear()
    assert c.post(BASE+'/native-srq-fixture/answer',json={'answer':'once'}).status_code==409
    with api.mobile.connect() as conn: conn.execute('UPDATE notices SET expires=?',(time.time()-1,))
    assert c.post(BASE+'/native-srq-fixture/answer',json={'answer':'once'}).status_code==409
    assert not answers

def test_single_question_text_and_complex_question_open_app(activity_harness):
    api,c,frames,work,answers=activity_harness
    frames[0]['method']='clarify';frames[0]['params']={'question':'Fixture question','choices':['yes','no']}
    with api.mobile.connect() as conn:conn.execute("UPDATE notices SET kind='clarify'")
    assert c.post(BASE+'/native-srq-fixture/answer',json={'answer':'unoffered'}).status_code==409
    frames[0]['params']={'question':'Fixture question'}
    assert c.get(BASE+'/native-srq-fixture').json()['text_reply'] is True
    frames[0]['params']['questions']=[{'qid':'q','question':'batch'}]
    assert c.post(BASE+'/native-srq-fixture/answer',json={'answer':'text'}).status_code==409
    frames[0]['params']={'question':'Fixture question'}
    assert c.post(BASE+'/native-srq-fixture/answer',json={'answer':'text'}).status_code==200
    assert answers[-1][-1]['result']=={'answer':'text'}


def test_empty_clarify_choices_allow_free_text(activity_harness):
    api,c,frames,work,answers=activity_harness
    frames[0]['method']='clarify';frames[0]['params']={'question':'Fixture question','choices':[]}
    with api.mobile.connect() as conn:conn.execute("UPDATE notices SET kind='clarify'")

    assert c.post(BASE+'/native-srq-fixture/answer',json={'answer':'free text'}).status_code==200
    assert answers[-1][-2:] == ('request.answer',{'id':'srq-fixture','result':{'answer':'free text'}})


@pytest.mark.parametrize('receipt',[{'status':'expired'},{'status':'unknown'},{'ok':True},None])
def test_expired_or_unconfirmed_answer_is_settled_without_resending(activity_harness,monkeypatch,receipt):
    api,c,frames,work,answers=activity_harness
    frames[0]['method']='clarify';frames[0]['params']={'question':'Fixture question','choices':[]}
    with api.mobile.connect() as conn: conn.execute("UPDATE notices SET kind='clarify'")
    monkeypatch.setattr(api.native,'rpc',lambda *args:answers.append(args) or receipt)

    for _ in range(2):
        assert c.post(BASE+'/native-srq-fixture/answer',json={'answer':'text'}).status_code==409
    assert len(answers)==1

def test_work_and_end_cursor_outbox(activity_harness, monkeypatch):
    api,c,frames,work,answers=activity_harness
    monkeypatch.setattr(api.activity, "activity_outcome", lambda *args: "done")
    frames.clear()
    api.activity.sync(api.mobile,api.native,'owner','basic','default')
    with api.mobile.connect() as conn:
        rows=[dict(r) for r in conn.execute('SELECT * FROM notices')]
    assert any(r['kind']=='working' and r['state']=='pending' for r in rows)
    work.clear()
    api.activity.sync(api.mobile,api.native,'owner','basic','default')
    with api.mobile.connect() as conn:
        rows=[dict(r) for r in conn.execute('SELECT * FROM notices ORDER BY seq')]
    assert any(r['kind']=='activity_end' and r['reason']=='done' for r in rows)
    ended = next(r for r in rows if r['kind'] == 'activity_end' and r['reason'] == 'done')
    assert api.notice_wire(ended, 'owner')['outcome'] == 'done'
    assert not any(r['state']=='pending' and r['kind']=='working' for r in rows)
    assert rows[-1]['seq']>rows[0]['seq']


def test_expired_native_request_is_not_renewed_by_polling(activity_harness):
    api,c,frames,work,answers=activity_harness
    with api.mobile.connect() as conn:
        conn.execute("UPDATE notices SET expires=? WHERE id='native-srq-fixture'",(time.time()-1,))
    api.activity.sync(api.mobile,api.native,'owner','basic','default')
    assert c.post(BASE+'/native-srq-fixture/answer',json={'answer':'once'}).status_code==409
    assert not answers
    frames.clear()
    api.activity.sync(api.mobile,api.native,'owner','basic','default')
    with api.mobile.connect() as conn:
        api.mobile.prune_notices(conn)
        assert conn.execute("SELECT 1 FROM notices WHERE id='native-srq-fixture'").fetchone() is None


def test_snapshot_filters_native_owner_profile_and_request_kind(harness,monkeypatch):
    import threading
    api,c,cfg,tmp,app=harness
    records={'ours':{'user_id':'basic:owner','session_key':'stored','running':True,'_submit_user_row':{'_row_id':7}},
             'foreign':{'user_id':'basic:other','session_key':'secret','running':True},
             'wrong-profile':{'user_id':'basic:owner','session_key':'elsewhere','running':True}}
    server=SimpleNamespace(_sessions_lock=threading.RLock(),_sessions=records,_session_auth_user_id=lambda r:r['user_id'],
                           _profile_home=lambda profile:tmp)
    requests=SimpleNamespace(open_requests=lambda sid:[{'id':'sudo-secret','method':'sudo','params':{}},{'id':'clarify-ours','method':'clarify','params':{'choices':['yes']}}])
    monkeypatch.setitem(sys.modules,'tui_gateway',SimpleNamespace(server=server,server_requests=requests))
    verified=[]
    def verify(owner,provider,profile,stored,runtime,history=True):
        verified.append(runtime)
        if runtime=='wrong-profile':raise LookupError('profile mismatch')
    monkeypatch.setattr(api.native,'verify',verify)
    live=api.activity.snapshot(api.native,'owner','basic','default')
    assert len(live)==1 and live[0]['runtime']=='ours'
    assert [r['method'] for r in live[0]['requests']]==['clarify']
    assert 'foreign' not in verified


def test_failure_is_standard_private_notification(harness):
    from test_mobile import load_private
    api,c,cfg,tmp,app=harness
    observer=load_private('observers')
    observer.completion(api.mobile,api.native,cfg,'default','owned-chat','failed-turn',failed=True)
    with api.mobile.connect() as conn: row=dict(conn.execute('SELECT * FROM notices').fetchone())
    assert row['kind']=='failure'
    route=api.notice_wire(row,'owner')
    assert route['session_id']=='owned-chat' and route['preview']['title']=='Beacon work failed'
    assert 'actions' not in route and route['activity_ref']==''


def test_result_notification_copy_is_plain_and_titles_stay_same(harness):
    api, *_ = harness
    assert api.notice_preview('completion') == ('Reply ready', 'A reply is ready.')
    assert api.notice_preview('task_result') == ('Task finished', 'A task finished.')


def test_capacity_does_not_settle_existing_requests_after_a_new_request(activity_harness):
    api, _, frames, work, _ = activity_harness
    now = time.time()
    with api.mobile.connect() as conn:
        count = conn.execute('SELECT COUNT(*) FROM notices').fetchone()[0]
        conn.executemany('INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,?,?,?,?,?,?)',
            [(f'capacity-{i}', 'owner', 'default', 'working', 'native-stored', now, now + 3600) for i in range(10000 - count)])
    frames.insert(0, {'id': 'new-request', 'method': 'approval', 'params': {}})
    api.activity.sync(api.mobile, api.native, 'owner', 'basic', 'default')
    with api.mobile.connect() as conn:
        assert conn.execute("SELECT state FROM notices WHERE id='native-srq-fixture'").fetchone()[0] == 'pending'
        assert conn.execute("SELECT COUNT(*) FROM notices WHERE id='native-new-request'").fetchone()[0] == 0


def test_a_failed_activity_pass_is_logged_once_by_kind_never_with_its_text(harness, monkeypatch, caplog):
    import logging
    api, *_ = harness
    def fail(*args): raise AttributeError('echo private-fixture-command')
    monkeypatch.setattr(api.activity, 'sync', fail)
    monkeypatch.setattr(api, '_activity_logged', set(), raising=False)
    with caplog.at_level(logging.WARNING):
        api.watch('owner', 'basic', 'default')
        api.watch('owner', 'basic', 'default')
    said = [r.getMessage() for r in caplog.records if 'live Hermes work' in r.getMessage()]
    assert said == ['Beacon could not read live Hermes work for phone alerts: AttributeError']
    assert 'private-fixture-command' not in caplog.text


def test_a_failed_question_alert_is_logged_once_by_kind_and_a_foreign_chat_is_not_a_failure(harness, monkeypatch, caplog):
    import logging
    from test_mobile import load_private
    plugin = load_private('__init__')
    monkeypatch.setattr(plugin, 'current_profile', lambda cfg: 'default')
    def foreign(*args, **kwargs): raise LookupError('not this owner')
    def broken(*args, **kwargs): raise RuntimeError('private-fixture-question')
    with caplog.at_level(logging.WARNING):
        monkeypatch.setattr(plugin.observers, 'human_input', foreign)
        plugin.native_human_input(kind='clarify', request_id='a' * 32, session_id='chat', prompt='private-fixture-question')
        monkeypatch.setattr(plugin.observers, 'human_input', broken)
        for _ in range(2):
            plugin.native_human_input(kind='clarify', request_id='a' * 32, session_id='chat', prompt='private-fixture-question')
    said = [r.getMessage() for r in caplog.records if 'question or approval' in r.getMessage()]
    assert said == ['Beacon could not alert the phone to a Hermes question or approval: RuntimeError']
    assert 'private-fixture-question' not in caplog.text


@pytest.mark.parametrize('kind,expected', [('canonical', 1), ('legacy', 0)])
def test_a_question_alert_is_made_once_and_never_for_a_runtime_the_dashboard_alerts_for(harness, monkeypatch, kind, expected):
    api, *_ = harness
    observers = sys.modules['beacon_observers']
    principal = 'auth:v1:["basic","https://issuer.example","owner"]'
    monkeypatch.setattr(api.native, 'current_principal', lambda *args, **kwargs: principal)
    monkeypatch.setattr(api.native, 'profile_fingerprint', lambda profile: 'f' * 64)
    monkeypatch.setattr(api.mobile, 'native_conversation', lambda *args, **kwargs: {'kind': kind, 'principal': principal})
    cfg = {'owner_id': 'owner', 'owner_provider': 'basic', 'profiles': ['default']}
    for _ in range(2):  # Hermes fires once per wait; a repeat still makes one notice
        observers.human_input(api.mobile, api.native, cfg, 'default', kind='clarify', request_id='b' * 32, session_id='chat')
    observers.human_input(api.mobile, api.native, cfg, 'default', kind='sudo', request_id='c' * 32, session_id='chat')
    with api.mobile.connect() as conn:
        assert conn.execute("SELECT COUNT(*) FROM notices").fetchone()[0] == expected


def test_a_wait_inside_a_calls_own_tool_run_makes_no_notice(harness, monkeypatch):
    # gateway_tools answers Hermes' gate there itself, from the owner's yes on the call screen: nobody waits on the phone.
    api, *_ = harness
    observers = sys.modules['beacon_observers']
    principal = 'auth:v1:["basic","https://issuer.example","owner"]'
    monkeypatch.setattr(api.native, 'current_principal', lambda *args, **kwargs: principal)
    monkeypatch.setattr(api.native, 'profile_fingerprint', lambda profile: 'f' * 64)
    monkeypatch.setattr(api.mobile, 'native_conversation', lambda *args, **kwargs: {'kind': 'canonical', 'principal': principal})
    cfg = {'owner_id': 'owner', 'owner_provider': 'basic', 'profiles': ['default']}
    token = api.native.call_principal.set(('owner', 'basic', 'default', 'chat', 'f' * 64, principal))
    try:
        observers.human_input(api.mobile, api.native, cfg, 'default', kind='approval', request_id='d' * 32, session_id='chat')
    finally:
        api.native.call_principal.reset(token)
    with api.mobile.connect() as conn:
        assert conn.execute("SELECT COUNT(*) FROM notices").fetchone()[0] == 0


PRINCIPAL = 'auth:v1:["basic","https://issuer.example","owner"]'


def bound_chat(api, monkeypatch, waits=None):
    """A canonical chat the owner holds, and Hermes' own wait settings (clarify, approval) when given."""
    monkeypatch.setattr(api.native, 'current_principal', lambda *args, **kwargs: PRINCIPAL)
    monkeypatch.setattr(api.native, 'profile_fingerprint', lambda profile: 'f' * 64)
    monkeypatch.setattr(api.mobile, 'native_conversation', lambda *args, **kwargs: {'kind': 'canonical', 'principal': PRINCIPAL})
    if waits:
        clarify = SimpleNamespace(get_clarify_timeout=lambda: waits[0])
        approval = SimpleNamespace(_get_approval_timeout=lambda: waits[1])
        monkeypatch.setitem(sys.modules, 'approval.clarify_gateway', clarify)
        monkeypatch.setitem(sys.modules, 'tools.clarify_gateway', clarify)
        monkeypatch.setitem(sys.modules, 'approval.context', approval)
        monkeypatch.setitem(sys.modules, 'tools.approval_context', approval)
    return {'owner_id': 'owner', 'owner_provider': 'basic', 'profiles': ['default']}


def notice(api, event):
    with api.mobile.connect() as conn:
        found = conn.execute('SELECT * FROM notices WHERE id=?', (event,)).fetchone()
    return dict(found) if found else None


def wait_for(predicate):
    deadline = time.monotonic() + 4
    while not predicate() and time.monotonic() < deadline:
        time.sleep(.025)
    assert predicate()


@pytest.mark.parametrize('waits,clarify,approval', [((7200, 600), 7200, 600), ((0, 0), 14400, 14400), ((3600, 300), 3600, 300)])
def test_a_question_or_approval_alert_lasts_as_long_as_hermes_waits(harness, monkeypatch, waits, clarify, approval):
    api, *_ = harness
    observers = sys.modules['beacon_observers']
    cfg = bound_chat(api, monkeypatch, waits)
    now = time.time()
    observers.human_input(api.mobile, api.native, cfg, 'default', kind='clarify', request_id='1' * 32, session_id='chat')
    observers.human_input(api.mobile, api.native, cfg, 'default', kind='approval', request_id='2' * 32, session_id='chat')
    assert abs(notice(api, 'human-' + '1' * 32)['expires'] - now - clarify) < 5
    assert abs(notice(api, 'human-' + '2' * 32)['expires'] - now - approval) < 5
    # Answered: the phone's "it ended" lives as long as the alert it ends, so a phone offline for a while still takes it down.
    observers.human_input_resolved(api.mobile, cfg, 'default', request_id='1' * 32)
    assert notice(api, 'settled-human-' + '1' * 32)['expires'] == notice(api, 'human-' + '1' * 32)['expires']


@pytest.mark.parametrize('outcome,state', [('submitted', 'answered'), ('timeout', 'settled')])
def test_a_human_hook_only_certifies_an_actual_answer(harness, monkeypatch, outcome, state):
    api, *_ = harness
    observers = sys.modules['beacon_observers']
    cfg = bound_chat(api, monkeypatch)
    request_id = '4' * 32
    event = 'human-' + request_id
    observers.human_input(api.mobile, api.native, cfg, 'default', kind='clarify', request_id=request_id, session_id='chat')
    observers.human_input_resolved(api.mobile, cfg, 'default', request_id=request_id, outcome=outcome)
    assert notice(api, event)['state'] == state
    assert notice(api, 'settled-' + event)['kind'] == 'activity_end'


def test_canonical_question_waits_for_the_submitted_hook(harness, monkeypatch):
    import threading
    from gateway.session_ingress import viewer_turn
    api, *_ = harness
    observers = sys.modules['beacon_observers']
    cfg = bound_chat(api, monkeypatch)
    hook = '5' * 32
    principal = 'auth:v1:["basic","https://issuer.example","owner"]'
    event = api.activity.canonical_event('owner', 'default', principal, 'chat', 'clarify', 'prompt-a', 2, 4)
    saw_missing = threading.Event()
    live = [dict(prompt_id='prompt-a', kind='clarify', execution_generation=4)]
    def snapshot(session, generation):
        view = list(live)
        if not view:
            saw_missing.set()
        return view
    stream = SimpleNamespace(lock=threading.Lock(), execution=dict(authority_epoch=2, execution_generation=4, admission_id='turn'))
    token = viewer_turn.set(SimpleNamespace(event_stream=stream, controls=SimpleNamespace(snapshot=snapshot)))
    try:
        assert observers._observe_prompts(api.mobile, 'owner', 'default', 'chat', principal, 'clarify', hook, 5)
        wait_for(lambda: notice(api, event) is not None)
        live.clear()
        assert saw_missing.wait(4)
    finally:
        observers.human_input_resolved(api.mobile, cfg, 'default', request_id=hook, outcome='submitted')
        viewer_turn.reset(token)
    wait_for(lambda: notice(api, 'settled-' + event) is not None)
    assert notice(api, event)['state'] == 'answered'


def _canonical_prompts(live):
    from gateway.session_ingress import viewer_turn
    def snapshot(session, generation):
        return list(live)
    stream = SimpleNamespace(lock=threading.Lock(),
                             execution=dict(authority_epoch=2, execution_generation=4, admission_id='turn'))
    return viewer_turn.set(SimpleNamespace(event_stream=stream, controls=SimpleNamespace(snapshot=snapshot)))


def test_a_resolved_question_monitor_never_takes_the_next_question(harness, monkeypatch):
    from gateway.session_ingress import viewer_turn
    api, *_ = harness
    observers = sys.modules['beacon_observers']
    cfg = bound_chat(api, monkeypatch)
    hook_a, hook_b = '6' * 32, '7' * 32
    event_a = api.activity.canonical_event('owner', 'default', PRINCIPAL, 'chat', 'clarify', 'prompt-a', 2, 4)
    event_b = api.activity.canonical_event('owner', 'default', PRINCIPAL, 'chat', 'clarify', 'prompt-b', 2, 4)
    live = [dict(prompt_id='prompt-a', kind='clarify', execution_generation=4)]
    token = _canonical_prompts(live)
    try:
        assert observers._observe_prompts(api.mobile, 'owner', 'default', 'chat', PRINCIPAL, 'clarify', hook_a, 5)
        wait_for(lambda: notice(api, event_a) is not None)
        observers.human_input_resolved(api.mobile, cfg, 'default', request_id=hook_a, outcome='submitted')
        live[:] = [dict(prompt_id='prompt-b', kind='clarify', execution_generation=4)]
        wait_for(lambda: notice(api, 'settled-' + event_a) is not None)
        assert notice(api, event_a)['state'] == 'answered'
        time.sleep(.4)
        assert notice(api, event_b) is None, 'the resolved question A monitor adopted question B'
        assert observers._observe_prompts(api.mobile, 'owner', 'default', 'chat', PRINCIPAL, 'clarify', hook_b, 5)
        wait_for(lambda: notice(api, event_b) is not None)
        live.clear()
        observers.human_input_resolved(api.mobile, cfg, 'default', request_id=hook_b, outcome='cancelled')
        wait_for(lambda: notice(api, 'settled-' + event_b) is not None)
        assert notice(api, event_b)['state'] == 'settled', 'question B was certified as answered by question A'
    finally:
        observers.human_input_resolved(api.mobile, cfg, 'default', request_id=hook_a, outcome='submitted')
        observers.human_input_resolved(api.mobile, cfg, 'default', request_id=hook_b, outcome='cancelled')
        viewer_turn.reset(token)


@pytest.mark.parametrize('outcome,last_state', [('submitted', 'answered'), ('cancelled', 'settled')])
def test_a_new_card_answers_the_earlier_card_of_an_open_clarify_hook(harness, monkeypatch, outcome, last_state):
    """Hermes asks one card at a time and advances only after an answer or skip, so a later card proves the vanished one answered."""
    from gateway.session_ingress import viewer_turn
    api, *_ = harness
    observers = sys.modules['beacon_observers']
    cfg = bound_chat(api, monkeypatch)
    hook = '9' * 32
    event_a = api.activity.canonical_event('owner', 'default', PRINCIPAL, 'chat', 'clarify', 'prompt-a', 2, 4)
    event_b = api.activity.canonical_event('owner', 'default', PRINCIPAL, 'chat', 'clarify', 'prompt-b', 2, 4)
    live = [dict(prompt_id='prompt-a', kind='clarify', execution_generation=4)]
    token = _canonical_prompts(live)
    try:
        assert observers._observe_prompts(api.mobile, 'owner', 'default', 'chat', PRINCIPAL, 'clarify', hook, 10)
        wait_for(lambda: notice(api, event_a) is not None)
        live[:] = [dict(prompt_id='prompt-b', kind='clarify', execution_generation=4)]
        wait_for(lambda: notice(api, event_b) is not None)
        wait_for(lambda: notice(api, 'settled-' + event_a) is not None)
        assert notice(api, event_a)['state'] == 'answered'
        assert notice(api, event_b)['state'] == 'pending', 'the last card still waits for the hook outcome'
    finally:
        live.clear()
        observers.human_input_resolved(api.mobile, cfg, 'default', request_id=hook, outcome=outcome)
        viewer_turn.reset(token)
    wait_for(lambda: notice(api, 'settled-' + event_b) is not None)
    assert notice(api, event_b)['state'] == last_state
    assert notice(api, event_a)['state'] == 'answered'


@pytest.mark.parametrize('kind,wait,expected', [('clarify', 90, 120), ('clarify', 14390, 14400), ('approval', 90, 90)])
def test_canonical_delivery_window(harness, monkeypatch, kind, wait, expected):
    from gateway.session_ingress import viewer_turn
    api, *_ = harness
    observers = sys.modules['beacon_observers']
    cfg = bound_chat(api, monkeypatch)
    hook = 'd' * 32
    event = api.activity.canonical_event('owner', 'default', PRINCIPAL, 'chat', kind, 'prompt-a', 2, 4)
    live = [dict(prompt_id='prompt-a', kind=kind, execution_generation=4)]
    token = _canonical_prompts(live)
    try:
        assert observers._observe_prompts(api.mobile, 'owner', 'default', 'chat', PRINCIPAL, kind, hook, wait)
        wait_for(lambda: notice(api, event) is not None)
        row = notice(api, event)
        assert row['expires'] - row['created'] == expected
    finally:
        live.clear()
        observers.human_input_resolved(api.mobile, cfg, 'default', request_id=hook, outcome='timeout')
        viewer_turn.reset(token)
        wait_for(lambda: notice(api, 'settled-' + event) is not None)
    assert notice(api, event)['state'] == 'settled'


def test_the_monitor_follows_a_second_clarify_card_past_the_first_wait(harness, monkeypatch):
    from gateway.session_ingress import viewer_turn
    api, *_ = harness
    observers = sys.modules['beacon_observers']
    cfg = bound_chat(api, monkeypatch)
    hook = 'a' * 32
    event_a = api.activity.canonical_event('owner', 'default', PRINCIPAL, 'chat', 'clarify', 'prompt-a', 2, 4)
    event_b = api.activity.canonical_event('owner', 'default', PRINCIPAL, 'chat', 'clarify', 'prompt-b', 2, 4)
    live = []
    token = _canonical_prompts(live)
    try:
        assert observers._observe_prompts(api.mobile, 'owner', 'default', 'chat', PRINCIPAL, 'clarify', hook, 1)
        time.sleep(.35)  # the first card is delivered after the hook began
        live[:] = [dict(prompt_id='prompt-a', kind='clarify', execution_generation=4)]
        wait_for(lambda: notice(api, event_a) is not None)
        time.sleep(1.5)  # delivery alone can take longer than the configured one-second answer window
        live[:] = [dict(prompt_id='prompt-b', kind='clarify', execution_generation=4)]
        wait_for(lambda: notice(api, event_b) is not None)
        wait_for(lambda: notice(api, 'settled-' + event_a) is not None)
        assert notice(api, event_a)['state'] == 'answered'
        assert notice(api, event_b)['state'] == 'pending'
    finally:
        live.clear()
        observers.human_input_resolved(api.mobile, cfg, 'default', request_id=hook, outcome='cancelled')
        viewer_turn.reset(token)
    wait_for(lambda: notice(api, 'settled-' + event_b) is not None)
    assert notice(api, event_b)['state'] == 'settled'


def test_a_batch_panel_is_one_request_and_not_taken_for_clarify_cards(harness, monkeypatch):
    from gateway.session_ingress import viewer_turn
    api, *_ = harness
    observers = sys.modules['beacon_observers']
    cfg = bound_chat(api, monkeypatch)
    hook = 'b' * 32
    frames = [{'id': 'srq-batch', 'method': 'clarify', 'params': {'session_id': 'chat', 'questions': [
        {'qid': 'q0', 'question': 'First?'}, {'qid': 'q1', 'question': 'Second?'}]}}]
    monkeypatch.setitem(sys.modules, 'tui_gateway', SimpleNamespace(
        server_requests=SimpleNamespace(open_requests=lambda sid: list(frames))))
    token = _canonical_prompts([])
    with api.mobile.connect() as conn:
        before = conn.execute('SELECT COUNT(*) FROM notices').fetchone()[0]
    try:
        assert observers._observe_prompts(api.mobile, 'owner', 'default', 'chat', PRINCIPAL, 'clarify', hook, 5)
        observers.human_input_resolved(api.mobile, cfg, 'default', request_id=hook, outcome='submitted')
        time.sleep(.3)
        with api.mobile.connect() as conn:
            assert conn.execute('SELECT COUNT(*) FROM notices').fetchone()[0] == before
    finally:
        observers.human_input_resolved(api.mobile, cfg, 'default', request_id=hook, outcome='submitted')
        viewer_turn.reset(token)


def test_a_canonical_approval_still_ends_when_its_prompt_disappears(harness, monkeypatch):
    from gateway.session_ingress import viewer_turn
    api, *_ = harness
    observers = sys.modules['beacon_observers']
    bound_chat(api, monkeypatch)
    event = api.activity.canonical_event('owner', 'default', PRINCIPAL, 'chat', 'approval', 'approval-a', 2, 4)
    live = [dict(prompt_id='approval-a', kind='approval', execution_generation=4)]
    token = _canonical_prompts(live)
    try:
        assert observers._observe_prompts(api.mobile, 'owner', 'default', 'chat', PRINCIPAL, 'approval', '8' * 32, 1)
        wait_for(lambda: notice(api, event) is not None)
        live.clear()
        wait_for(lambda: notice(api, 'settled-' + event) is not None)
        assert notice(api, event)['state'] == 'settled'
        assert notice(api, 'settled-' + event)['kind'] == 'activity_end'
    finally:
        viewer_turn.reset(token)


def test_an_unreadable_hermes_wait_keeps_the_default_hour(harness, monkeypatch):
    api, *_ = harness
    observers = sys.modules['beacon_observers']
    cfg = bound_chat(api, monkeypatch)
    def broken(): raise RuntimeError('config unreadable')
    clarify = SimpleNamespace(get_clarify_timeout=broken)
    monkeypatch.setitem(sys.modules, 'approval.clarify_gateway', clarify)
    monkeypatch.setitem(sys.modules, 'tools.clarify_gateway', clarify)
    now = time.time()
    observers.human_input(api.mobile, api.native, cfg, 'default', kind='clarify', request_id='3' * 32, session_id='chat')
    assert abs(notice(api, 'human-' + '3' * 32)['expires'] - now - 3600) < 5


def test_a_wait_whose_end_never_came_is_settled_once_it_expires(harness, monkeypatch):
    # Hermes stopped mid-wait (no resolved hook): the row is not kept pending for ever.
    api, *_ = harness
    observers = sys.modules['beacon_observers']
    cfg = bound_chat(api, monkeypatch, (3600, 300))
    observers.human_input(api.mobile, api.native, cfg, 'default', kind='clarify', request_id='4' * 32, session_id='chat')
    with api.mobile.connect() as conn:
        conn.execute('UPDATE notices SET expires=? WHERE id=?', (time.time() - 1, 'human-' + '4' * 32))
    api.watch('owner', 'basic', 'default')
    # Settled (then pruned like any settled, expired notice) and the phone is told it ended.
    assert (notice(api, 'human-' + '4' * 32) or {'state': 'settled'})['state'] == 'settled'
    assert notice(api, 'settled-human-' + '4' * 32)['kind'] == 'activity_end'


def test_a_legacy_request_alert_follows_hermes_wait_even_in_the_chat_of_an_open_call(harness, monkeypatch):
    api, *_ = harness
    bound_chat(api, monkeypatch, (7200, 600))
    frames = [{'id': 'srq-a', 'method': 'approval', 'params': {}}, {'id': 'srq-c', 'method': 'clarify', 'params': {}}]
    work = [{'key': 'k1', 'stored': 'chat', 'runtime': 'runtime', 'requests': frames[:1], 'tick': False},
            {'key': 'k2', 'stored': 'call-chat', 'runtime': 'runtime-2', 'requests': frames[1:], 'tick': False}]
    monkeypatch.setattr(api.activity, 'snapshot', lambda *args: work)
    api.mobile.reserve('owner', 'default', 'call-chat')
    now = time.time()
    api.activity.sync(api.mobile, api.native, 'owner', 'basic', 'default')
    assert abs(notice(api, 'native-srq-a')['expires'] - now - 600) < 5 and notice(api, 'native-srq-a')['push'] == 'pending'
    assert abs(notice(api, 'native-srq-c')['expires'] - now - 7200) < 5 and notice(api, 'native-srq-c')['push'] == 'pending'


def test_a_question_in_the_chat_of_an_open_call_pushes_once_like_any_other(harness, monkeypatch):
    # The call screen has no card for a Hermes question, so the phone is told at once; it posts it quietly during the call.
    from test_mobile import phone
    api, client, cfg_api, tmp, app = harness
    observers = sys.modules['beacon_observers']
    cfg = bound_chat(api, monkeypatch, (3600, 300))
    cfg_api['firebase_credentials'] = str(tmp / 'synthetic-service-account.json')
    route = '/api/plugins/beacon/mobile/notifications/targets'
    assert client.post(route, json={'id': 'p', 'token': 'synthetic-token-' + 'x' * 20}, headers=phone(client)).status_code == 200
    with api.mobile.connect() as conn:
        conn.execute("UPDATE targets SET payload=json_set(payload,'$.principal',?)", (PRINCIPAL,))
    sent = []
    messaging = SimpleNamespace(Message=lambda **kwargs: kwargs, AndroidConfig=lambda **kwargs: kwargs, send=lambda message, app=None: sent.append(message))
    monkeypatch.setitem(sys.modules, 'firebase_admin', SimpleNamespace(get_app=lambda name: object(), credentials=SimpleNamespace(), messaging=messaging))
    api.mobile.reserve('owner', 'default', 'call-chat', principal=PRINCIPAL)
    in_call, elsewhere = 'human-' + 'a' * 32, 'human-' + 'b' * 32
    observers.human_input(api.mobile, api.native, cfg, 'default', kind='clarify', request_id='a' * 32, session_id='call-chat')
    observers.human_input(api.mobile, api.native, cfg, 'default', kind='approval', request_id='b' * 32, session_id='other-chat')
    for _ in range(2):  # two dashboard passes while the call stays open
        api.watch('owner', 'basic', 'default')
        api.push('owner', 'default')
    assert [m['data']['event_id'] for m in sent] == [in_call, elsewhere]
    assert [row['id'] for row in api._notices_after('owner', 'basic', 'default', 0, PRINCIPAL)[0]] == [in_call, elsewhere]


def test_activity_outcome_requires_its_own_final_row(activity_harness):
    from contextlib import contextmanager
    api, _, _, _, _ = activity_harness
    class Db:
        rows = []
        calls = []
        tip = None
        tip_rows = []
        def get_messages(self, *args, **kwargs):
            self.calls.append((args, kwargs))
            if self.tip and args and args[0] == self.tip and kwargs.get('latest'):
                return self.tip_rows
            return self.rows
        def get_compression_chain(self, session):
            return [session, self.tip] if self.tip else [session]
    db = Db()
    @contextmanager
    def profile_db(_): yield db
    class Native: pass
    native = Native()
    native.profile_db = profile_db
    # Compose the key the same way as the producer, keeping the separator distinct from the digit.
    key = hashlib.sha256(('owner' + '\0' + 'default' + '\0' + 'runtime' + '\0' + str(7)).encode()).hexdigest()
    row = {'conversation': 'chat', 'runtime': 'runtime', 'activity_key': key, 'turn_id': '7'}
    db.rows = [{'role': 'assistant', 'finish_reason': 'stop'}]
    assert api.activity.activity_outcome(native, 'owner', 'default', row) == 'done'
    assert db.calls[-1] == (('chat',), {'after_id': 7})
    db.rows = [{'role': 'tool'}] * 60 + [{'role': 'assistant', 'finish_reason': 'stop'}]
    assert api.activity.activity_outcome(native, 'owner', 'default', row) == 'done'
    db.rows = [{'role': 'assistant', 'finish_reason': 'interrupted'}]
    assert api.activity.activity_outcome(native, 'owner', 'default', row) == 'stopped'
    db.rows = [{'role': 'assistant', 'display_kind': 'failed_turn', 'finish_reason': 'stop'}]
    assert api.activity.activity_outcome(native, 'owner', 'default', row) == 'stopped'
    db.rows = [{'role': 'assistant', 'display_metadata': '{"interrupted": true}', 'finish_reason': 'stop'}]
    assert api.activity.activity_outcome(native, 'owner', 'default', row) == 'stopped'
    db.rows = [{'role': 'assistant', 'display_metadata': '{invalid', 'finish_reason': 'stop'}]
    assert api.activity.activity_outcome(native, 'owner', 'default', row) == 'unknown'
    db.rows = [{'role': 'assistant'}]
    assert api.activity.activity_outcome(native, 'owner', 'default', row) == 'unknown'
    db.rows = [{'id': 8, 'role': 'user'}, {'role': 'assistant', 'finish_reason': 'stop'}]
    assert api.activity.activity_outcome(native, 'owner', 'default', row) == 'unknown'
    db.rows = [{'role': 'assistant', 'finish_reason': 'stop'}, {'role': 'user'}, {'role': 'assistant', 'finish_reason': 'stop'}]
    assert api.activity.activity_outcome(native, 'owner', 'default', row) == 'done'
    db.rows = [{'role': 'assistant', 'finish_reason': 'tool_calls'}, {'role': 'user'}, {'role': 'assistant', 'finish_reason': 'stop'}]
    assert api.activity.activity_outcome(native, 'owner', 'default', row) == 'unknown'
    db.rows = [{'role': 'assistant', 'finish_reason': 'tool_calls'}]
    assert api.activity.activity_outcome(native, 'owner', 'default', row) == 'unknown'
    db.rows = [{'role': 'assistant', 'finish_reason': 'stop', 'error': 'not a Hermes field', 'status': 'interrupted'}]
    assert api.activity.activity_outcome(native, 'owner', 'default', row) == 'done'
    assert api.activity.activity_outcome(native, 'owner', 'default', {**row, 'turn_id': ''}) == 'unknown'
    db.tip, db.rows, db.tip_rows = 'continued', [{'role': 'tool'}], [{'role': 'assistant', 'finish_reason': 'stop'}]
    assert api.activity.activity_outcome(native, 'owner', 'default', row) == 'done'
    assert db.calls[-1] == (('continued',), {'latest': True, 'limit': 1})


def test_activity_outcome_reads_the_real_hermes_store(activity_harness, tmp_path, monkeypatch):
    import os
    from contextlib import contextmanager
    source = os.environ.get('HERMES_AGENT_SOURCE')
    if not source:
        pytest.skip('needs HERMES_AGENT_SOURCE (Hermes source)')
    monkeypatch.setenv('HERMES_HOME', str(tmp_path))
    from hermes_state import SessionDB
    api, _, _, _, _ = activity_harness
    db_path = tmp_path / 'state.db'
    @contextmanager
    def profile_db(_):
        db = SessionDB(db_path)
        try: yield db
        finally: db.close()
    native = SimpleNamespace(profile_db=profile_db)
    def row(session, runtime, turn):
        return {'conversation': session, 'runtime': runtime, 'turn_id': str(turn),
                'activity_key': hashlib.sha256(('owner' + '\0' + 'default' + '\0' + runtime + '\0' + str(turn)).encode()).hexdigest()}
    with SessionDB(db_path) as db:
        db.create_session('long', 'fixture')
        started = db.append_message('long', 'user', content='Fixture long turn')
        for index in range(105):
            db.append_message('long', 'tool', content='fixture', tool_call_id=f'fixture-{index}')
        db.append_message('long', 'assistant', content='Fixture final answer', finish_reason='stop')
        db.create_session('stopped', 'fixture')
        stopped = db.append_message('stopped', 'user', content='Fixture stopped turn')
        db.append_message('stopped', 'assistant', content='Fixture interrupted', finish_reason='interrupted')
        db.create_session('unknown', 'fixture')
        unknown = db.append_message('unknown', 'user', content='Fixture unknown turn')
        db.append_message('unknown', 'assistant', content='Fixture unfinished', finish_reason='tool_calls')
    # after_id is read alone: the final assistant row after more than one hundred tool rows is still reached.
    assert api.activity.activity_outcome(native, 'owner', 'default', row('long', 'runtime-long', started)) == 'done'
    assert api.activity.activity_outcome(native, 'owner', 'default', row('stopped', 'runtime-stopped', stopped)) == 'stopped'
    assert api.activity.activity_outcome(native, 'owner', 'default', row('unknown', 'runtime-unknown', unknown)) == 'unknown'
    assert api.activity.activity_outcome(native, 'owner', 'default', {**row('long', 'runtime-long', started), 'turn_id': ''}) == 'unknown'
    # The real sync path hands activity_outcome a sqlite Row; that row must reach the same real-store read.
    monkeypatch.setattr(api.native, 'profile_db', profile_db, raising=False)
    working = row('long', 'runtime-long', started)
    live = [{'key': working['activity_key'], 'stored': 'long', 'runtime': 'runtime-long', 'requests': [], 'user_row_id': started, 'tick': False}]
    monkeypatch.setattr(api.activity, 'snapshot', lambda *args: live)
    with api.mobile.connect() as conn:
        conn.execute('DELETE FROM notices')
    api.activity.sync(api.mobile, api.native, 'owner', 'basic', 'default')
    live.clear()
    api.activity.sync(api.mobile, api.native, 'owner', 'basic', 'default')
    with api.mobile.connect() as conn:
        ended = conn.execute("SELECT reason FROM notices WHERE kind='activity_end'").fetchone()
    assert ended is not None and ended['reason'] == 'done'


def test_working_notice_keeps_the_users_sqlite_row_id(activity_harness):
    api, _, _, work, _ = activity_harness
    with api.mobile.connect() as conn:
        conn.execute('DELETE FROM notices')
    work[0]['user_row_id'] = 73
    api.activity.sync(api.mobile, api.native, 'owner', 'basic', 'default')
    with api.mobile.connect() as conn:
        row = conn.execute("SELECT request_id,turn_id FROM notices WHERE kind='working'").fetchone()
    assert row is not None and row['turn_id'] == '73' and row['request_id'] == ''


def test_working_notice_detail_stays_pending_without_a_prompt(activity_harness):
    api, client, frames, work, _ = activity_harness
    frames.clear()
    with api.mobile.connect() as conn:
        conn.execute('DELETE FROM notices')
    work[0]['user_row_id'] = 73
    api.activity.sync(api.mobile, api.native, 'owner', 'basic', 'default')
    with api.mobile.connect() as conn:
        row = conn.execute("SELECT id,turn_id FROM notices WHERE kind='working' AND state='pending'").fetchone()
    assert row is not None and row['turn_id'] != ''
    detail = client.get(BASE + '/' + row['id'])
    assert detail.status_code == 200
    answer = detail.json()
    assert answer['state'] == 'pending' and 'request_id' not in answer and 'turn_id' not in answer


def test_schema_moves_a_legacy_working_turn_out_of_request_id(activity_harness):
    api, _, _, _, _ = activity_harness
    with api.mobile.connect() as conn:
        conn.execute('DELETE FROM notices')
        conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,activity_key,runtime,request_id,turn_id,state) VALUES('legacy-working','owner','default','working','chat',1,2,'legacy-key','runtime','91','','pending')")
        api.mobile._initialize_schema(conn)
        row = conn.execute("SELECT request_id,turn_id FROM notices WHERE id='legacy-working'").fetchone()
    assert row['request_id'] == '' and row['turn_id'] == '91'

def test_adopted_turn_identity_and_outcome_across_two_turns(live_gateway):
    api, record, db, _ = live_gateway
    rows = db.messages.setdefault('stored', [])
    keys = []
    for turn in (11, 13):
        record['running'] = True
        rows.append({'id': turn, 'role': 'user'})
        api.activity.sync(api.mobile, api.native, 'owner', 'basic', 'default')
        with api.mobile.connect() as conn:
            work = dict(conn.execute("SELECT * FROM notices WHERE kind='working' AND state='pending'").fetchone())
        keys.append(work['activity_key'])
        assert work['turn_id'] == str(turn)
        rows.append({'id': turn + 1, 'role': 'assistant', 'finish_reason': 'stop'})
        record['running'] = False
        api.activity.sync(api.mobile, api.native, 'owner', 'basic', 'default')
    with api.mobile.connect() as conn:
        outcomes = [row['reason'] for row in conn.execute("SELECT reason FROM notices WHERE kind='activity_end' ORDER BY seq")]
    assert keys[0] != keys[1]
    assert outcomes == ['done', 'done']


def test_back_to_back_turns_keep_distinct_notices_without_an_idle_sync(live_gateway):
    api, record, db, _ = live_gateway
    record.update({'_submit_user_row': {'_row_id': 11, 'content': 'first'}, 'inflight_turn': {'started_at': time.time() - 60}})
    rows = db.messages.setdefault('stored', [{'id': 11, 'role': 'user', 'content': 'first'}])
    api.activity.sync(api.mobile, api.native, 'owner', 'basic', 'default')
    with api.mobile.connect() as conn:
        first = conn.execute("SELECT created FROM notices WHERE kind='working' AND state='pending'").fetchone()
    rows.extend([{'id': 12, 'role': 'assistant', 'finish_reason': 'stop'},
                 {'id': 13, 'role': 'user', 'content': 'second'}])
    record['_submit_user_row'] = None
    record['inflight_turn'] = {'started_at': first['created'] + 1}
    record['running'] = True
    api.activity.sync(api.mobile, api.native, 'owner', 'basic', 'default')
    rows.append({'id': 14, 'role': 'assistant', 'finish_reason': 'stop'})
    record['running'] = False
    api.activity.sync(api.mobile, api.native, 'owner', 'basic', 'default')
    with api.mobile.connect() as conn:
        keys = [row['activity_key'] for row in conn.execute("SELECT activity_key FROM notices WHERE kind='working' ORDER BY seq")]
        outcomes = [row['reason'] for row in conn.execute("SELECT reason FROM notices WHERE kind='activity_end' ORDER BY seq")]
    assert len(keys) == 2 and keys[0] != keys[1]
    assert outcomes == ['done', 'done']


def test_compression_changes_the_chat_id_without_a_duplicate_tick_notice(live_gateway):
    api, record, db, _ = live_gateway
    record.update({'session_key': 'old-chat', '_submit_user_row': {'_row_id': 21, 'content': LOOP_PROMPT},
                   'inflight_turn': {'started_at': time.time() - 60}})
    db.messages['old-chat'] = [{'id': 21, 'role': 'user', 'content': LOOP_PROMPT}]
    db.chains['old-chat'] = ['old-chat', 'compressed-chat']
    api.activity.sync(api.mobile, api.native, 'owner', 'basic', 'default')
    record['session_key'] = 'compressed-chat'
    record['_submit_user_row'] = None
    api.activity.sync(api.mobile, api.native, 'owner', 'basic', 'default')
    with api.mobile.connect() as conn:
        working = conn.execute("SELECT activity_key,state,push FROM notices WHERE kind='working'").fetchall()
        ended = conn.execute("SELECT 1 FROM notices WHERE kind='activity_end'").fetchall()
    assert len(working) == 1 and working[0]['state'] == 'pending' and working[0]['push'] == 'none' and not ended
    db.messages['compressed-chat'] = [{'id': 22, 'role': 'assistant', 'finish_reason': 'stop'}]
    record['running'] = False
    api.activity.sync(api.mobile, api.native, 'owner', 'basic', 'default')
    with api.mobile.connect() as conn:
        ended = conn.execute("SELECT reason,push FROM notices WHERE kind='activity_end'").fetchone()
    assert ended is not None and ended['reason'] == 'done' and ended['push'] == 'none'


def test_routine_tick_activity_is_quiet_and_only_user_work_requests_push(harness, live_gateway, monkeypatch):
    api, record, db, frames = live_gateway
    _, client, cfg, _, _ = harness
    rows = db.messages.setdefault('stored', [])

    def start(turn, content, frame_list=()):
        record['running'] = True
        record['inflight_turn'] = {'started_at': time.time() - 1}
        record['_submit_user_row'] = {'_row_id': turn, 'content': content}
        rows.append({'id': turn, 'role': 'user', 'content': content})
        frames[:] = list(frame_list)
        api.activity.sync(api.mobile, api.native, 'owner', 'basic', 'default')

    def stop(final):
        record['running'] = False
        record['_submit_user_row'] = None
        frames.clear()
        rows.append({'id': rows[-1]['id'] + 1, **final})
        api.activity.sync(api.mobile, api.native, 'owner', 'basic', 'default')

    start(31, LOOP_PROMPT)
    with api.mobile.connect() as conn:
        first = dict(conn.execute("SELECT * FROM notices WHERE kind='working' AND state='pending'").fetchone())
    assert first['push'] == 'none'
    stop({'role': 'assistant', 'finish_reason': 'stop'})
    with api.mobile.connect() as conn:
        ended = dict(conn.execute("SELECT * FROM notices WHERE kind='activity_end' ORDER BY seq DESC").fetchone())
    assert ended['reason'] == 'done' and ended['push'] == 'none' and ended['activity_key'] == first['activity_key']

    approval = {'id': 'srq-tick-approval', 'method': 'approval',
                'params': {'session_id': 'runtime', 'request_id': 'a' * 32, 'command': 'echo fixture', 'choices': ['once', 'deny']}}
    start(33, HEARTBEAT_PROMPT, [approval])
    with api.mobile.connect() as conn:
        working = dict(conn.execute("SELECT * FROM notices WHERE kind='working' AND state='pending' ORDER BY seq DESC").fetchone())
        prompt = dict(conn.execute("SELECT * FROM notices WHERE kind='approval' AND state='pending'").fetchone())
    assert working['push'] == 'none'
    assert prompt['push'] == 'pending' and prompt['activity_key'].startswith(working['activity_key'] + '-')

    cfg['firebase_credentials'] = 'fixture-private-file'
    headers = phone(client)
    registered = client.post('/api/plugins/beacon/mobile/notifications/targets',
                             json={'id': 'tick-phone', 'token': 'tick-synthetic-token-' + 'x' * 24}, headers=headers)
    assert registered.status_code == 200, registered.text
    sent = []
    messaging = SimpleNamespace(Message=lambda **kwargs: kwargs, AndroidConfig=lambda **kwargs: kwargs,
                                send=lambda message, app=None: sent.append(message))
    monkeypatch.setitem(sys.modules, 'firebase_admin', SimpleNamespace(
        get_app=lambda name: object(), credentials=SimpleNamespace(Certificate=lambda value: object()), messaging=messaging))
    api.push('owner', 'default')
    assert [message['data']['kind'] for message in sent] == ['approval']

    with api.mobile.connect() as conn:
        conn.execute('DELETE FROM notice_deliveries')
        conn.execute('DELETE FROM notices')
    start(35, HEARTBEAT_PROMPT)
    stop({'role': 'assistant', 'display_kind': 'failed_turn', 'finish_reason': 'stop'})
    with api.mobile.connect() as conn:
        failed = dict(conn.execute("SELECT * FROM notices WHERE kind='activity_end' ORDER BY seq DESC").fetchone())
    assert failed['reason'] == 'stopped' and failed['push'] == 'none'

    start(37, 'Please report the result')
    with api.mobile.connect() as conn:
        direct = dict(conn.execute("SELECT * FROM notices WHERE kind='working' AND state='pending' ORDER BY seq DESC").fetchone())
    assert direct['push'] == 'pending' and direct['activity_key'] != failed['activity_key']
    stop({'role': 'assistant', 'finish_reason': 'stop'})
    with api.mobile.connect() as conn:
        direct_end = dict(conn.execute("SELECT * FROM notices WHERE kind='activity_end' ORDER BY seq DESC").fetchone())
    assert direct_end['reason'] == 'done' and direct_end['push'] == 'pending'


def test_three_loop_ticks_share_one_silent_notice_and_heartbeat_has_its_own(harness, live_gateway):
    api, record, db, _ = live_gateway
    _, _, cfg, _, _ = harness
    observer = sys.modules['beacon_observers']
    rows = db.messages.setdefault('stored', [])
    for index, report in enumerate(('Checked one', 'Checked two', 'Checked three'), start=1):
        rows[:] = [{'id': 101 + index * 2, 'role': 'user', 'content': LOOP_PROMPT},
                   {'id': 102 + index * 2, 'role': 'assistant', 'content': report, 'finish_reason': 'stop'}]
        observer.completion(api.mobile, api.native, cfg, 'default', 'stored', f'loop-{index}', completed=True)
    rows[:] = [{'id': 109, 'role': 'user', 'content': HEARTBEAT_PROMPT},
               {'id': 110, 'role': 'assistant', 'content': 'Nothing changed', 'finish_reason': 'stop'}]
    observer.completion(api.mobile, api.native, cfg, 'default', 'stored', 'heartbeat-1', completed=True)
    with api.mobile.connect() as conn:
        notices = [dict(row) for row in conn.execute('SELECT kind,push,activity_key,reason FROM notices ORDER BY seq')]
    loops, heartbeat = notices[:3], notices[3]
    assert len(loops) == 3 and all(row['kind'] == 'completion' and row['push'] == 'pending' and row['reason'] == 'loop' for row in loops)
    assert len({row['activity_key'] for row in loops}) == 1
    assert heartbeat['kind'] == 'completion' and heartbeat['push'] == 'pending' and heartbeat['reason'] == 'heartbeat'
    assert heartbeat['activity_key'] != loops[0]['activity_key']


def test_a_failed_tick_alerts_and_a_looping_completion_reply_alerts(harness, live_gateway):
    api, record, db, _ = live_gateway
    _, _, cfg, _, _ = harness
    observer = sys.modules['beacon_observers']
    rows = db.messages.setdefault('stored', [])
    rows[:] = [{'id': 201, 'role': 'user', 'content': LOOP_PROMPT},
               {'id': 202, 'role': 'assistant', 'content': 'The check failed', 'display_kind': 'failed_turn'}]
    observer.completion(api.mobile, api.native, cfg, 'default', 'stored', 'failed-tick', failed=True)
    rows[:] = [{'id': 203, 'role': 'user', 'content': LOOP_PROMPT},
               {'id': 204, 'role': 'assistant', 'content': 'All done.\nLOOP_COMPLETE', 'finish_reason': 'stop'}]
    observer.completion(api.mobile, api.native, cfg, 'default', 'stored', 'final-tick', completed=True)
    rows[:] = [{'id': 205, 'role': 'user', 'content': LOOP_PROMPT},
               {'id': 206, 'role': 'assistant', 'content': 'Still watching', 'finish_reason': 'stop'}]
    observer.completion(api.mobile, api.native, cfg, 'default', 'stored', 'routine-tick', completed=True)
    with api.mobile.connect() as conn:
        failed, final, routine = [dict(row) for row in conn.execute(
            'SELECT kind,push,activity_key,reason FROM notices ORDER BY seq')]
    assert failed['kind'] == 'failure' and failed['push'] == 'pending' and failed['reason'] == 'tick_failure'
    assert final['kind'] == 'completion' and final['push'] == 'pending' and final['reason'] == 'loop_complete'
    assert routine['kind'] == 'completion' and routine['reason'] == 'loop'
    assert failed['activity_key'] == final['activity_key'] == routine['activity_key']


def _loop_json(**fields):
    state = {'prompt': 'check the fixture', 'status': 'active', 'mode': 'interval', 'interval_seconds': 300,
             'times': 0, 'until': '', 'max_ticks': 100, 'ticks_fired': 1, 'awaiting_response': True}
    state.update(fields)
    return json.dumps(state)


def _tick_key(owner, profile, conversation, kind):
    return hashlib.sha256((owner + '\0' + profile + '\0' + conversation + '\0tick\0' + kind).encode()).hexdigest()


def test_long_loop_tick_finds_its_own_user_message(live_gateway):
    api, _, db, _ = live_gateway
    activity = sys.modules['beacon_activity']
    earlier = [{'id': 1, 'role': 'user', 'content': 'An older chat turn'}]
    rows = ([{'id': 100, 'role': 'user', 'content': LOOP_PROMPT}]
            + [{'id': 101 + index, 'role': 'tool', 'content': 'fixture'} for index in range(25)]
            + [{'id': 200, 'role': 'assistant', 'content': 'Checked CI.', 'finish_reason': 'stop'}])
    db.messages['root'] = earlier
    db.messages['tip'] = rows
    db.lineages['tip'] = ['root', 'tip']
    assert activity.completion_tick(api.native, 'owner', 'default', 'tip') == (
        'loop', _tick_key('owner', 'default', 'root', 'loop'), 'Checked CI.', False)


def test_loop_state_recognizes_slash_loops_and_defers_ending_to_status(live_gateway):
    api, _, db, _ = live_gateway
    activity = sys.modules['beacon_activity']
    key = _tick_key('owner', 'default', 'chat', 'loop')
    def tick(rows, **state):
        db.messages['chat'] = rows
        db.meta['loop:chat'] = _loop_json(**state)
        return activity.completion_tick(api.native, 'owner', 'default', 'chat')
    slash_rows = [{'id': 301, 'role': 'user', 'content': '/recap'},
                  {'id': 302, 'role': 'assistant', 'content': 'Recap.'}]
    assert tick(slash_rows, prompt='/recap') == ('loop', key, 'Recap.', True)
    final_rows = [{'id': 311, 'role': 'user', 'content': LOOP_PROMPT},
                  {'id': 312, 'role': 'assistant', 'content': 'All done.\nLOOP_COMPLETE'}]
    assert tick(final_rows, times=3, ticks_fired=3) == ('loop', key, 'All done.\nLOOP_COMPLETE', True)


def test_loop_status_after_hermes_completion_decides_final_alert(harness, live_gateway, monkeypatch):
    api, record, db, _ = live_gateway
    _, _, cfg, _, _ = harness
    observer = sys.modules['beacon_observers']
    monkeypatch.setattr(observer, 'LOOP_SETTLE_SECONDS', 5)
    monkeypatch.setattr(observer, 'LOOP_SETTLE_POLL_SECONDS', 0.01)
    key = _tick_key('owner', 'default', 'stored', 'loop')

    def notices():
        with api.mobile.connect() as conn:
            return [dict(row) for row in conn.execute('SELECT kind,reason,activity_key FROM notices ORDER BY seq')]

    def wait_for(count):
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline:
            found = notices()
            if len(found) >= count: return found
            time.sleep(0.01)
        raise AssertionError(f'timed out waiting for {count} notices; got {notices()}')

    db.messages['stored'] = [{'id': 401, 'role': 'user', 'content': LOOP_PROMPT},
                             {'id': 402, 'role': 'assistant', 'content': 'Still waiting'}]
    db.meta['loop:stored'] = _loop_json(times=3, ticks_fired=3)
    observer.completion(api.mobile, api.native, cfg, 'default', 'stored', 'final-status', completed=True)
    assert notices() == []
    db.meta['loop:stored'] = _loop_json(times=3, ticks_fired=3, awaiting_response=False, status='done')
    assert wait_for(1) == [{'kind': 'completion', 'reason': 'loop_complete', 'activity_key': key}]

    db.messages['stored'] = [{'id': 411, 'role': 'user', 'content': LOOP_PROMPT},
                             {'id': 412, 'role': 'assistant', 'content': 'Nothing changed'}]
    db.meta['loop:stored'] = _loop_json(until='queue is empty')
    observer.completion(api.mobile, api.native, cfg, 'default', 'stored', 'continue-status', completed=True)
    assert len(notices()) == 1
    db.meta['loop:stored'] = _loop_json(until='queue is empty', awaiting_response=False, status='active')
    two = wait_for(2)
    assert two[1] == {'kind': 'completion', 'reason': 'loop', 'activity_key': key}

    # Paused while the tick ran (the owner's Pause, or an --until stop): the reply is the loop's last, so it alerts.
    db.messages['stored'] = [{'id': 421, 'role': 'user', 'content': LOOP_PROMPT},
                             {'id': 422, 'role': 'assistant', 'content': 'Paused here'}]
    db.meta['loop:stored'] = _loop_json(awaiting_response=False, status='paused')
    observer.completion(api.mobile, api.native, cfg, 'default', 'stored', 'paused-status', completed=True)
    assert wait_for(3)[2] == {'kind': 'completion', 'reason': 'loop_complete', 'activity_key': key}


def test_old_hermes_without_loop_state_falls_back_to_markers(live_gateway, monkeypatch):
    api, _, db, _ = live_gateway
    activity = sys.modules['beacon_activity']
    monkeypatch.setitem(sys.modules, 'hermes_cli.loops', SimpleNamespace())
    def tick(rows):
        db.messages['chat'] = rows
        return activity.completion_tick(api.native, 'owner', 'default', 'chat')
    rows = [{'id': 501, 'role': 'user', 'content': LOOP_PROMPT},
            {'id': 502, 'role': 'assistant', 'content': 'Checked.'}]
    assert tick(rows) == ('loop', _tick_key('owner', 'default', 'chat', 'loop'), 'Checked.', False)
    hb_rows = [{'id': 511, 'role': 'user', 'content': HEARTBEAT_PROMPT},
               {'id': 512, 'role': 'assistant', 'content': 'Nothing changed'}]
    assert tick(hb_rows) == ('heartbeat', _tick_key('owner', 'default', 'chat', 'heartbeat'), 'Nothing changed', False)
    assert tick([{'id': 521, 'role': 'user', 'content': '/recap'},
                 {'id': 522, 'role': 'assistant', 'content': 'Recap.'}]) is None


def test_owner_turn_finishing_while_a_tick_is_queued_still_alerts(harness, live_gateway):
    api, record, db, _ = live_gateway
    _, _, cfg, _, _ = harness
    observer = sys.modules['beacon_observers']
    db.messages['stored'] = [{'id': 601, 'role': 'user', 'content': 'Please report the result'},
                             {'id': 602, 'role': 'assistant', 'content': 'Here is the result.'}]
    db.meta['loop:stored'] = _loop_json(prompt='check the fixture', awaiting_response=True)
    observer.completion(api.mobile, api.native, cfg, 'default', 'stored', 'owner-turn', completed=True)
    with api.mobile.connect() as conn:
        rows = [dict(row) for row in conn.execute('SELECT kind,reason,activity_key FROM notices ORDER BY seq')]
    assert rows == [{'kind': 'completion', 'reason': '', 'activity_key': ''}]
