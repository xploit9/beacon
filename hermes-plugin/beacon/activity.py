"""Owned native work/request notifications. Never a second agent or prompt loop."""
import hashlib
import asyncio
import json
import sys
import time


def request_actions(frame):
    params = frame.get('params', {})
    choices = params.get('choices')
    if frame.get('method') == 'approval':
        return [{'value': c, 'label': {'once': 'Allow once', 'session': 'Allow session', 'always': 'Always allow', 'deny': 'Deny'}[c]}
                for c in choices or [] if c in ('once', 'session', 'always', 'deny')]
    if frame.get('method') == 'clarify' and not params.get('questions') and not params.get('multi_select'):
        return [{'value': c, 'label': c[:80]} for c in choices or [] if isinstance(c, str) and 0 < len(c) <= 1024]
    return []


def request_preview(frame):
    from agent.redact import redact_sensitive_text
    params = frame.get('params', {})
    if frame.get('method') == 'approval':
        title = 'Beacon needs approval'
        parts = [params.get('description'), params.get('command')]
    else:
        title = 'Beacon asks'
        parts = [params.get('question')]
    text = '\n'.join(part.strip() for part in parts if isinstance(part, str) and part.strip())
    redacted=redact_sensitive_text(text[:4000],force=True,redact_url_credentials=True)
    def units(value): return len(value.encode('utf-16-le','surrogatepass'))//2
    complete=bool(text) and units(text)<=640 and redacted==text
    if frame.get('method')=='approval': complete=complete and 'edit' not in params and isinstance(params.get('command'),str) and bool(params['command'].strip())
    else:
        choices=params.get('choices') or []
        complete=complete and not params.get('questions') and not params.get('multi_select') and isinstance(choices,list) and len(choices)<=3 and all(isinstance(c,str) and units(c)<=80 for c in choices)
    body=redacted if complete else (redacted[:560]+'\nOpen Beacon to review the full request.').strip()
    return {'title': title, 'body': body, 'complete':bool(complete)}


def snapshot(native, owner, provider, profile):
    from tui_gateway import server, server_requests
    with server._sessions_lock:
        records = [(sid, dict(r)) for sid, r in server._sessions.items()]
    result = []
    for sid, record in records:
        if len(result)>=512: break
        stored = record.get('session_key')
        if not stored: continue
        principal=None
        if server._session_auth_user_id(record)!=provider+':'+owner:
            import sys
            mobile=sys.modules.get('beacon_mobile')
            bound=mobile.native_conversation(owner,provider,profile,native.profile_fingerprint(profile),stored,None) if mobile else None
            if not bound or bound['kind']!='legacy' or bound['runtime']!=sid: continue
            principal=bound['principal']
        try:
            args=(owner,provider,profile,stored,sid,False)+((principal,) if principal else ())
            native.verify(*args)
        except LookupError: continue
        requests = [r for r in server_requests.open_requests(sid) if r.get('method') in ('approval', 'clarify')]
        turn = (record.get('_submit_user_row') or {}).get('_row_id')
        if not record.get('running') and not requests: continue
        key = hashlib.sha256((owner + '\0' + profile + '\0' + sid + '\0' + str(turn)).encode()).hexdigest()
        result.append({'key': key, 'stored': stored, 'runtime': sid, 'requests': requests,'principal':principal or ''})
    return result


def sync(mobile, native, owner, provider, profile):
    import sys
    observers = sys.modules['beacon_observers']  # the same request rules as the gateway's own hook (observers.human_input)
    live = snapshot(native, owner, provider, profile)
    now = time.time()
    with mobile.LOCK, mobile.connect() as conn:
        mobile.prune_notices(conn)
        active = set()
        remaining = max(0, 10000 - conn.execute('SELECT COUNT(*) FROM notices').fetchone()[0])
        for work in live:
            frames = [None] + work['requests']
            for frame in frames:
                event = 'native-' + (frame['id'] if frame else work['key'])
                active.add(event)
                if conn.execute('SELECT 1 FROM notices WHERE id=?', (event,)).fetchone(): continue
                if remaining == 0: continue
                remaining -= 1
                kind = frame['method'] if frame else 'working'
                conn.execute('INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,activity_key,runtime,request_id,principal) VALUES(?,?,?,?,?,?,?,?,?,?,?)',
                             (event, owner, profile, kind, work['stored'], now, now + (observers.human_wait_seconds(kind) if frame else 14400), (work['key'] + '-' + frame['id']) if frame else work['key'], work['runtime'], frame['id'] if frame else '',work.get('principal') or ''))
        previous = conn.execute("SELECT * FROM notices WHERE owner=? AND profile=? AND kind IN ('working','approval','clarify') AND (kind='working' OR id NOT LIKE 'prompt-%') AND activity_key!='' AND state='pending'", (owner, profile)).fetchall()
        for row in previous:
            if row['id'] not in active:
                if row['principal']:
                    proof=mobile.native_conversation(owner,provider,profile,native.profile_fingerprint(profile),row['conversation'],row['principal'])
                    if not proof or proof['kind']!='legacy' or proof['runtime']!=row['runtime']: continue
                try:
                    args=(owner,provider,profile,row['conversation'])+((None,True,row['principal']) if row['principal'] else ())
                    native.verify(*args)
                except (LookupError,RuntimeError,ValueError,ImportError,AttributeError): continue
                # A new outbox row makes cancellation observable to cursor polling as well as FCM.
                observers.ended(mobile, conn, row, now)


def canonical_event(owner, profile, principal, session, kind, prompt_id, epoch, generation):
    # The same short clarify id in another chat or a later execution must address a different notice.
    scope = json.dumps([owner, profile, principal, session, kind, prompt_id, epoch, generation])
    return 'prompt-' + hashlib.sha256(scope.encode()).hexdigest()


def validate_answer(frame, value):
    if not request_preview(frame)['complete'] and not (frame['method']=='approval' and value=='deny'):
        raise ValueError('Open Beacon to review the full request')
    params = frame.get('params', {})
    choices = request_actions(frame)
    if params.get('choices') and value not in [c['value'] for c in choices]: raise ValueError('Answer was not offered')
    if frame['method'] == 'approval' and not choices: raise ValueError('No approval choice offered')
    if frame['method'] == 'clarify' and (params.get('questions') or params.get('multi_select')):
        raise ValueError('Review this question in the app')


async def canonical_prompt(request, row, mobile=None, value=None):
    from hermes_cli.gateway_client import GatewayRPCError, GatewayClientError
    transport = sys.modules['beacon_canonical_transport']
    profile, sid, pid, kind = row['profile'], row['conversation'], row['request_id'], row['kind']
    if not row['principal'] or row['runtime'] != sid or kind not in ('approval', 'clarify'):
        raise LookupError('Owned notification unavailable')
    try:
        async with transport.session_client(request, profile, lambda limit: limit) as client:
            snap = await client.rpc('session.resume', profile=profile, session_id=sid, omit_messages=True, _timeout=6)
            epoch, generation = snap.get('authority_epoch'), snap.get('execution_generation')
            if (snap.get('session_id') != sid or snap.get('stored_session_id') != sid or
                    (snap.get('info') or {}).get('profile_name') not in (None, profile) or
                    type(epoch) is not int or type(generation) is not int or not isinstance(snap.get('prompts'), list)):
                raise ValueError('Native request no longer open')
            if canonical_event(row['owner'], profile, row['principal'], sid, kind, pid, epoch, generation) != row['id']:
                if value is None and mobile is not None: return None  # This chat now has a different execution.
                raise ValueError('Native request no longer open')
            matches = [p for p in snap['prompts'] if isinstance(p, dict) and p.get('prompt_id') == pid]
            previous = row.get('answer_claim', 0)
            if not matches and mobile is not None and (value is None or previous) and all(
                    isinstance(p, dict) and isinstance(p.get('prompt_id'), str) and p['prompt_id']
                    for p in snap['prompts']):
                # The exact execution was read successfully. A different open card cannot keep this one alive.
                with mobile.LOCK, mobile.connect() as conn:
                    live = conn.execute("SELECT * FROM notices WHERE id=? AND state='pending'", (row['id'],)).fetchone()
                    if live: sys.modules['beacon_observers'].ended(mobile, conn, live, time.time())
                if value is None: return None
                raise ValueError('Native request no longer open')
            if (len(matches) != 1 or matches[0].get('kind') != kind or
                    type(matches[0].get('execution_generation')) is not int or matches[0]['execution_generation'] != generation):
                raise ValueError('Native request no longer open')
            frame = {'id': pid, 'method': kind, 'params': matches[0]}
            if value is None: return frame
            validate_answer(frame, value)
            await _send_canonical(client, mobile, row, generation, value)
    except GatewayRPCError as error:
        if str(error) in ('stale_generation', 'not_found', 'already_resolved'):
            raise ValueError('Native request no longer open') from None
        raise RuntimeError('Native request unavailable') from None
    except (GatewayClientError, transport.HandoverNotSent, TimeoutError):
        raise RuntimeError('Native request unavailable') from None


async def _send_canonical(client, mobile, row, generation, value):
    from hermes_cli.gateway_client import GatewayClientError, NOT_SENT
    # A live sender owns its positive claim. A negative one lost the receipt. A crashed
    # sender's lease outlives the six-second RPC. Both need a fresh exact snapshot to retry.
    previous, claim = row['answer_claim'], time.time_ns()
    if previous > 0 and claim - previous < 60_000_000_000:
        raise ValueError('Native answer already in progress')
    with mobile.LOCK, mobile.connect() as conn:
        if not conn.execute("UPDATE notices SET answer_claim=? WHERE id=? AND answer_claim=? AND state='pending' AND expires>?",
                            (claim, row['id'], previous, time.time())).rowcount:
            raise ValueError('Native request expired or settled')
    confirmed, replacement = False, -claim
    try:
        field = 'choice' if row['kind'] == 'approval' else 'answer'
        receipt = await client.rpc(row['kind']+'.respond', profile=row['profile'], session_id=row['conversation'],
                                   prompt_id=row['request_id'], execution_generation=generation, _timeout=6, **{field: value})
        confirmed = isinstance(receipt, dict) and receipt.get('prompt_id') == row['request_id'] and receipt.get('status') == 'resolved'
        if not confirmed: raise ValueError('Native answer not confirmed')
    except GatewayClientError as error:
        if str(error) == NOT_SENT: replacement = 0
        raise
    finally:
        with mobile.LOCK, mobile.connect() as conn:
            if confirmed:
                live = conn.execute('SELECT * FROM notices WHERE id=?', (row['id'],)).fetchone()
                if live:
                    if live['state'] == 'pending': sys.modules['beacon_observers'].ended(mobile, conn, live, time.time())
                    conn.execute("UPDATE notices SET state='answered', answer_claim=0 WHERE id=?", (row['id'],))
            else:
                conn.execute('UPDATE notices SET answer_claim=? WHERE id=? AND answer_claim=?', (replacement, row['id'], claim))


def pending(native, owner, provider, profile, row, request=None, mobile=None):
    if row['state'] != 'pending' or row['expires'] <= time.time() or not row.get('request_id'):
        raise ValueError('Native request expired or settled')
    if row['id'].startswith('prompt-'):
        native.verify(owner, provider, profile, row['conversation'], None, False, row['principal'])
        return asyncio.run(canonical_prompt(request, row, mobile))
    args=(owner,provider,profile,row['conversation'],row['runtime'],False)+((row['principal'],) if row.get('principal') else ())
    native.verify(*args)
    from tui_gateway import server_requests
    frame = next((r for r in server_requests.open_requests(row['runtime']) if r['id'] == row['request_id']), None)
    if frame is None and mobile is not None: return None  # Detail of a bound legacy frame that just ended.
    if not frame or frame.get('method') != row['kind']: raise ValueError('Native request no longer open')
    return frame


def answer(mobile, native, owner, provider, profile, event, value,principal=None,request=None,expected_id=...):
    if not isinstance(value, str) or not 0 < len(value) <= 1024: raise ValueError('Bounded answer required')
    with mobile.call_lock('notice:'+event):
        with mobile.LOCK, mobile.connect() as conn:
            found = conn.execute('SELECT * FROM notices WHERE id=? AND owner=? AND profile=?', (event, owner, profile)).fetchone()
            if not found: raise LookupError('Owned notification unavailable')
            row = dict(found)
            if row.get('principal') and row['principal']!=principal: raise LookupError('Native request principal changed')
            if not row.get('request_id') or (expected_id is not ... and expected_id != row['request_id']):
                raise ValueError('Native request expired or settled')
        if event.startswith('prompt-'):
            if row['state'] != 'pending' or row['expires'] <= time.time():
                raise ValueError('Native request expired or settled')
            native.verify(owner, provider, profile, row['conversation'], None, False, row['principal'])
            asyncio.run(canonical_prompt(request, row, mobile, value))
            return {'status': 'answered', 'event_id': event}
        frame = pending(native, owner, provider, profile, row)
        validate_answer(frame, value)
        params = frame.get('params', {})
        if frame['method'] == 'approval':
            method = 'approval.respond'
            arguments = {'session_id': row['runtime'], 'request_id': mobile.ident(params.get('request_id')), 'choice': value}
        else:
            method = 'request.answer'
            arguments = {'id': frame['id'], 'result': {'answer': value}}
        # A lost or unrecognized receipt must not send the same mutation again.
        with mobile.LOCK, mobile.connect() as conn:
            conn.execute("UPDATE notices SET state='settled' WHERE id=? AND owner=? AND profile=?", (event,owner,profile))
        options={'principal':row['principal']} if row.get('principal') else {}
        receipt = native.rpc(owner, provider, method, arguments,**options)
        if frame['method'] == 'approval':
            accepted = isinstance(receipt,dict) and type(receipt.get('resolved')) is int and receipt['resolved'] > 0
        else:
            accepted = isinstance(receipt,dict) and receipt.get('status') == 'ok'
        if not accepted: raise ValueError('Native request already settled')
        with mobile.LOCK, mobile.connect() as conn:
            conn.execute("UPDATE notices SET state='answered' WHERE id=? AND owner=? AND profile=?", (event,owner,profile))
        return {'status': 'answered', 'event_id': event}
