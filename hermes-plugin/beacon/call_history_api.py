"""Owner-scoped call history from Beacon's existing call and invitation records."""
import asyncio
import base64
import json
import math
import re
import sys
import time

from fastapi import APIRouter, HTTPException, Request
from fastapi.responses import JSONResponse


def _read_cursor(value, mobile):
    if value is None:
        return None
    try:
        if not value or len(value) > 256:
            raise ValueError()
        raw = base64.b64decode(value + '=' * (-len(value) % 4), altchars=b'-_', validate=True)
        created, call_id = json.loads(raw)
        if (type(created) not in (int, float) or not math.isfinite(created) or created < 0
                or not isinstance(call_id, str) or not mobile.ID.fullmatch(call_id)):
            raise ValueError()
        return float(created), call_id
    except (ValueError, TypeError, json.JSONDecodeError):
        raise HTTPException(400, 'Invalid call history cursor') from None


def _write_cursor(created, call_id):
    raw = json.dumps([created, call_id], separators=(',', ':'), allow_nan=False).encode()
    return base64.urlsafe_b64encode(raw).decode().rstrip('=')


def _stored_object(raw):
    try:
        value = json.loads(raw or '{}')
        return value if isinstance(value, dict) else {}
    except (TypeError, ValueError):
        return {}


def _page(mobile, owner, provider, profile, limit, before, principal, verify, saved_login):
    mobile.prune_history(owner)
    now = time.time()
    days = mobile.history_retention_days(owner)
    cutoff = now - days * 86400 if days else None

    def query(table, columns, extra, args):
        where = "owner=? AND profile=? AND (principal='' OR principal=?)" + extra
        values = [owner, profile, principal or '', *args]
        if cutoff is not None:
            where += ' AND created>=?'
            values.append(cutoff)
        if before is not None:
            where += ' AND (created<? OR (created=? AND id<?))'
            values.extend((before[0], before[0], before[1]))
        return conn.execute(
            f'SELECT {columns} FROM {table} WHERE {where} ORDER BY created DESC,id DESC LIMIT ?',
            (*values, limit + 1),
        ).fetchall()

    with mobile.LOCK, mobile.connect() as conn:
        mobile.prune_notices(conn)
        pending = conn.execute("""SELECT id,call_id,stored,title,principal,cancel_requested FROM jobs
            WHERE owner=? AND profile=? AND (provider='' OR provider=?) AND (principal='' OR principal=?)
            AND ((callback=1 OR intent_callback=1) AND callback_consent!='declined' OR cancel_requested=1)
            AND status IN ('queued','watching','needs_input')
            ORDER BY history_updated DESC,id DESC""", (owner, profile, provider, principal or '')).fetchall() if before is None else []
        calls = query(
            'calls c',
            "c.id,c.conversation,c.created,c.ended,c.closed,c.status,c.voice_config,c.receipt,c.principal,"
            "COALESCE(NULLIF(c.callback_context,'{}'),(SELECT json_object('id',n.id,'reason',n.reason) "
            "FROM notices n WHERE n.call_id=c.id AND n.owner=c.owner AND n.profile=c.profile "
            "AND n.state='answered' ORDER BY n.created DESC,n.rowid DESC LIMIT 1),'{}') AS callback_context,"
            "(SELECT CASE WHEN l.feedback_verdict IS NULL THEN NULLIF(l.email_notice_id,'') END "
            "FROM call_log l WHERE l.call_id=c.id AND l.owner=c.owner AND l.profile=c.profile LIMIT 1) AS email_notice_id,"
            "EXISTS(SELECT 1 FROM timeline t WHERE t.call_id=c.id "
            "AND json_extract(t.payload,'$.type')='transcript') AS has_transcript",
            '', (),
        )
        call_logs = query(
            'call_log l', "l.id,l.call_id,l.conversation,l.created,l.expires,l.state,l.reason,l.principal,"
            "CASE WHEN l.feedback_verdict IS NULL THEN NULLIF(l.email_notice_id,'') END AS email_notice_id",
            " AND (l.state!='answered' OR NOT EXISTS (SELECT 1 FROM calls c "
            "WHERE c.id=l.call_id AND c.owner=l.owner AND c.profile=l.profile))", (),
        )

    raw=sorted([(float(row['created']),row['id']) for row in [*calls,*call_logs]
                if type(row['created']) in (int,float) and math.isfinite(row['created']) and row['created']>=0],reverse=True)
    selected=set(raw[:limit])
    has_more=len(raw)>limit
    def allowed(row):
        if (row['created'],row['id']) not in selected: return False
        bound=row['principal'] or ''
        if bound and bound!=principal: return False
        try:
            # A background ring carries no login of its own: it belongs to the login Beacon saved its chat with (`native.saved_login`,
            # the rule `verify_saved` proves a saved chat by), never to whichever login happens to be asking. A chat saved under no
            # login is proved without one, as before. Either way only the caller's own login lists the row.
            login=bound or saved_login(owner,provider,profile,row['conversation']) or ''
            if login and login!=principal: return False
            verify(owner,provider,profile,row['conversation'],login or None)
        except Exception: return False
        return True
    calls=[row for row in calls if allowed(row)]
    call_logs=[row for row in call_logs if allowed(row)]
    pending_callbacks = []
    for job in pending:
        try:
            login = job['principal'] or saved_login(owner, provider, profile, job['stored']) or ''
            if login and login != principal: continue
            verify(owner, provider, profile, job['stored'], login or None)
        except Exception: continue
        pending_callbacks.append({'job_id': job['id'], 'call_id': job['call_id'], 'conversation_id': job['stored'], 'title': job['title'],
                                  'cancel_unconfirmed': bool(job['cancel_requested'])})
    receipts = {}
    began = {}
    if calls:
        ids = [row['id'] for row in calls]
        with mobile.LOCK, mobile.connect() as conn:
            events = conn.execute(
                'SELECT call_id,payload FROM timeline WHERE call_id IN (%s) AND json_extract(payload,\'$.type\')=\'tool_receipt\' '
                'ORDER BY json_extract(payload,\'$.at_ms\'),rowid' % ','.join('?' * len(ids)), ids).fetchall()
        for event in events:
            payload = _stored_object(event['payload'])
            request = payload.get('request_id')
            if isinstance(request, str) and request:
                receipts.setdefault(event['call_id'], {})[request] = {key: payload[key] for key in
                    ('request_id', 'tool_name', 'status', 'result_present', 'error_code') if key in payload}
                at_ms = payload.get('at_ms')
                if type(at_ms) in (int, float) and math.isfinite(at_ms):
                    began.setdefault((event['call_id'], request), at_ms)
    rows = []
    for row in calls:
        try:
            created = float(row['created'])
            if not math.isfinite(created) or created < 0:
                continue
        except (TypeError, ValueError):
            continue
        callback = _stored_object(row['callback_context'])
        voice = _stored_object(row['voice_config'])
        failed = row['status'] == 'failed' or _stored_object(row['receipt']).get('failed') is True
        try:
            ended = float(row['ended']) if row['ended'] is not None else None
            duration = max(0, int(ended - created)) if ended is not None and math.isfinite(ended) else None
        except (TypeError, ValueError, OverflowError):
            duration = None
        rows.append({
            '_created': created,
            'id': row['id'],
            'direction': 'incoming' if callback.get('id') else 'outgoing',
            'state': 'active' if not row['closed'] else 'failed' if failed else 'completed',
            'started_at': int(created),
            'duration_s': duration,
            'provider': voice.get('provider') if isinstance(voice.get('provider'), str) else None,
            'conversation_id': row['conversation'],
            'reason': (callback['reason'][:120] or None) if isinstance(callback.get('reason'), str) else None,
            'has_transcript': bool(row['has_transcript']),
            # When the tool began, by the transcript lines' formula, so the phone can mark it between them.
            'tool_receipts': [{**receipt, 'created_at': created + began[row['id'], request] / 1000}
                              if (row['id'], request) in began else receipt
                              for request, receipt in receipts.get(row['id'], {}).items()],
            **({'email_notice_id': row['email_notice_id']} if row['email_notice_id'] else {}),
        })
    for row in call_logs:
        try:
            created = float(row['created'])
            expires = float(row['expires'])
            if not math.isfinite(created) or created < 0 or not math.isfinite(expires):
                continue
        except (TypeError, ValueError):
            continue
        state = 'missed' if row['state'] == 'pending' and expires <= now else 'active' if row['state'] == 'pending' else row['state']
        if state not in {'active', 'missed', 'declined', 'answered'}:
            continue
        rows.append({
            '_created': created,
            'id': row['call_id'] or row['id'],
            'direction': 'incoming',
            'state': 'completed' if state == 'answered' else state,
            'started_at': int(created),
            'duration_s': None,
            'provider': None,
            'conversation_id': row['conversation'],
            'reason': (row['reason'][:120] or None) if isinstance(row['reason'], str) else None,
            'has_transcript': False,
            **({'email_notice_id': row['email_notice_id']} if row['email_notice_id'] else {}),
        })

    rows.sort(key=lambda item: (item['_created'], item['id']), reverse=True)
    rows = rows[:limit]
    next_cursor = _write_cursor(*raw[limit-1]) if has_more else None
    for row in rows:
        row.pop('_created')
    return {'calls': rows, 'next': next_cursor, 'pending_callbacks': pending_callbacks}


def build_router(identity, mobile, principal_for, verify, saved_login):
    router = APIRouter()

    def write(statement, values):
        with mobile.LOCK, mobile.connect() as conn: return conn.execute(statement, values).rowcount

    @router.get('/mobile/calls')
    async def call_history(request: Request):
        owner, provider, profile, _ = await asyncio.to_thread(identity, request)
        principal=principal_for(request,owner,provider)
        raw_limit = request.query_params.get('limit', '50')
        # ASCII digits only: str.isdigit() also accepts '²', which int() rejects.
        if not (raw_limit.isascii() and raw_limit.isdigit()) or not 1 <= int(raw_limit) <= 50:
            raise HTTPException(400, 'Invalid call history limit')
        before = _read_cursor(request.query_params.get('before'), mobile)
        result = await asyncio.to_thread(_page, mobile, owner, provider, profile, int(raw_limit), before, principal, verify, saved_login)
        return JSONResponse(result, headers={'Cache-Control': 'no-store'})

    @router.post('/mobile/callback-jobs/{job_id}/cancel')
    async def cancel_callback(job_id: str, request: Request):
        owner, provider, profile, _ = await asyncio.to_thread(identity, request)
        principal = principal_for(request, owner, provider)
        def read():
            with mobile.connect() as conn:
                return conn.execute("""SELECT * FROM jobs WHERE id=? AND owner=? AND profile=?
                    AND (provider='' OR provider=?) AND (principal='' OR principal=?)""",
                    (job_id, owner, profile, provider, principal or '')).fetchone()
        job = await asyncio.to_thread(read)
        if not job: raise HTTPException(404, 'Callback not found')
        job = dict(job)
        try:
            login = job['principal'] or await asyncio.to_thread(saved_login, owner, provider, profile, job['stored']) or ''
            if login and login != principal: raise LookupError()
            await asyncio.to_thread(verify, owner, provider, profile, job['stored'], login or None)
        except Exception: raise HTTPException(404, 'Callback not found') from None
        if job['status'] == 'cancelled':
            return JSONResponse({'cancelled': True}, headers={'Cache-Control': 'no-store'})
        if not ((job['callback'] or job['intent_callback']) and job['callback_consent'] != 'declined' or job['cancel_requested']) or job['status'] not in ('queued', 'watching', 'needs_input') or not job['admission']:
            raise HTTPException(409, 'Callback is no longer pending')
        changed = await asyncio.to_thread(write, """UPDATE jobs SET callback=0,callback_consent='declined',cancel_requested=1 WHERE id=? AND owner=? AND profile=?
            AND provider=? AND principal=? AND admission=? AND status IN ('queued','watching','needs_input')
            AND ((callback=1 OR intent_callback=1) AND callback_consent!='declined' OR cancel_requested=1)""",
            (job_id, owner, profile, job['provider'], job['principal'], job['admission']))
        if not changed: raise HTTPException(409, 'Callback is no longer pending')
        canonical = sys.modules['beacon_canonical_transport']
        try:
            async with canonical.session_client(request, profile, lambda limit: limit) as client:
                await client.rpc('session.resume', profile=profile, session_id=job['stored'], omit_messages=True, _timeout=5)
                receipt = await client.rpc('prompt.receipt', profile=profile, session_id=job['stored'], admission_id=job['admission'], _timeout=5)
                if receipt.get('admission_id') != job['admission'] or (receipt.get('ref') or {}).get('session_id') != job['stored']:
                    raise ValueError('Admission identity changed')
                result = await client.rpc('prompt.cancel', profile=profile, session_id=job['stored'], admission_id=job['admission'], _timeout=5)
            if result.get('admission_id') != job['admission']:
                raise ValueError('Cancellation not confirmed')
            # A started turn returns while its stop is still settling; the callback is off, so accept the stop request.
            if result.get('outcome') not in ('cancelled', 'interrupted') and result.get('status') != 'started':
                raise ValueError('Cancellation not confirmed')
        except Exception:
            # Hermes did not accept the stop: put the callback back so "Couldn't cancel" is true and the row stays retryable.
            await asyncio.to_thread(write, """UPDATE jobs SET callback=?,callback_consent=?,cancel_requested=?
                WHERE id=? AND owner=? AND profile=? AND admission=? AND status IN ('queued','watching','needs_input')
                AND callback=0 AND callback_consent='declined' AND cancel_requested=1""",
                (job['callback'], job['callback_consent'], job['cancel_requested'], job_id, owner, profile, job['admission']))
            raise HTTPException(503, 'Could not confirm cancellation') from None
        await asyncio.to_thread(write, "UPDATE jobs SET status='cancelled',history_updated=? WHERE id=? AND owner=? AND profile=? AND admission=? AND status IN ('queued','watching','needs_input')",
                                (time.time(), job_id, owner, profile, job['admission']))
        return JSONResponse({'cancelled': True}, headers={'Cache-Control': 'no-store'})

    @router.post('/mobile/sessions/{stored_id}/thread')
    async def mark_thread(stored_id: str, request: Request):
        # Not call history: this module already carries the verified-login principal and the owner check this route needs, and the frozen
        # dashboard router cannot take a new route. A chat made on a Hermes with session authority cannot carry the thread source, so
        # the app marks it here (idempotent). Only a chat the caller can see is ever marked; the mark goes when Hermes drops the chat.
        owner, provider, profile, _ = await asyncio.to_thread(identity, request)
        if not re.fullmatch(r'[A-Za-z0-9_.:-]{1,256}', stored_id):
            raise HTTPException(400, 'Choose an existing conversation')
        principal = principal_for(request, owner, provider)
        try:
            await asyncio.to_thread(verify, owner, provider, profile, stored_id, principal)
            await asyncio.to_thread(sys.modules['beacon_native'].mark_thread, owner, profile, stored_id)
        except LookupError:
            raise HTTPException(404, 'Conversation is not available to this account') from None
        except (RuntimeError, OSError):
            raise HTTPException(503, 'Native conversation store is unavailable; try again later') from None
        return JSONResponse({'thread': True, 'stored_session_id': stored_id, 'profile': profile}, headers={'Cache-Control': 'no-store'})

    return router
