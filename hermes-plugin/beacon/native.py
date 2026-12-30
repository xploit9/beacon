"""Native RPC adapter. Uses the same identity-stamped dispatcher as /api/ws."""
import threading
import uuid
import logging
import hashlib
import json
import os
from pathlib import Path
import sqlite3
import re
import sys
import time
from contextvars import ContextVar
from contextlib import closing, contextmanager

call_principal=ContextVar('beacon_verified_tool_principal',default=None)

class ReplyTransport:
    def __init__(self, owner,provider,principal=None):
        self.auth_identity=login_identity(owner,provider,principal)
        self.done=threading.Event(); self.response=None; self.rid=None
    def write(self, obj):
        if obj.get('id')==self.rid:
            self.response=obj;self.done.set()
        return True
    def close(self): pass

def rpc(owner,provider,method,params,principal=None,transport=None):
    from tui_gateway import server
    transport=transport or ReplyTransport(owner,provider,principal);transport.rid=uuid.uuid4().hex
    result=server.dispatch({'jsonrpc':'2.0','id':transport.rid,'method':method,'params':params},transport=transport)
    if result is None:
        if not transport.done.wait(20): raise RuntimeError('Native RPC timeout')
        result=transport.response
    if not result or 'error' in result:
        error=result.get('error') if isinstance(result,dict) else None
        code=error.get('code') if isinstance(error,dict) else None
        logging.getLogger(__name__).warning('Beacon native RPC refused: code=%s',code if type(code) is int and -32768<=code<=65535 else 'unavailable')
        raise LookupError('Native session unavailable or forbidden')
    return result['result']

def _principal(owner,provider,principal):
    if principal is None:
        return None
    from gateway.session_identity import parse_authenticated_subject
    parts=parse_authenticated_subject(principal)
    if parts is None or parts[0]!=provider or parts[2]!=owner:
        raise LookupError('Native verified principal unavailable')
    return principal


async def dashboard_get(request, path, params, *, fallback):
    """Route a fixed native GET inside the already authorized Beacon request."""
    import httpx
    from fastapi import HTTPException
    from starlette.routing import Match

    target = {**request.scope, 'method': 'GET', 'path': path, 'path_params': {}}
    router = request.app.router
    # A plugin host contains the plugin router alone. A matched native route owns its response,
    # including refusals and file-not-found, so only a missing route takes the fallback.
    if not any(route.matches(target)[0] is Match.FULL for route in router.routes):
        return await fallback()

    async def route(scope, receive, send):
        # Keep the verified principal, profile scope and native route dependencies in the
        # original request. Replaying auth middleware could redeem a one-use ticket or refresh twice.
        await router({**target, 'raw_path': scope['raw_path'], 'query_string': scope['query_string']}, receive, send)

    transport = httpx.ASGITransport(app=route)
    async with httpx.AsyncClient(transport=transport, base_url='http://hermes.invalid', follow_redirects=False) as http:
        response = await http.get(path, params=params)
    try:
        value = response.json()
    except ValueError:
        value = None
    if response.is_error:
        detail = value.get('detail') if isinstance(value, dict) else None
        raise HTTPException(response.status_code, detail if isinstance(detail, str) else 'Native dashboard route unavailable')
    if not response.is_success or not isinstance(value, dict):
        raise HTTPException(503, 'Native dashboard route unavailable')
    return value


def login_identity(owner,provider,principal=None):
    principal=_principal(owner,provider,principal)
    if principal is None: return {'provider':provider,'user_id':owner}
    from gateway.session_identity import parse_authenticated_subject
    _,issuer,_=parse_authenticated_subject(principal)
    return {'provider':provider,'issuer':issuer,'user_id':owner}


def execution_subject(owner,provider,principal):
    identity=login_identity(owner,provider,principal)
    if principal is None: raise LookupError('Native verified principal unavailable')
    try:
        from gateway.owner_identity import principal_subject
    except ModuleNotFoundError as exc:
        if exc.name!='gateway.owner_identity': raise
        return principal  # Prior native contracts use the authenticated login subject.
    subject=principal_subject(identity)
    if not isinstance(subject,str) or not subject: raise LookupError('Native execution identity unavailable')
    return subject


def _binding_owns_stamp(binding,stamp,principal,label):
    if stamp==session_store().CRON_PRINCIPAL_ID:
        return bool(binding and binding['kind']=='canonical' and binding['execution']==stamp)
    return bool(binding and binding['execution'] in (stamp,principal,label))


def owns_row(owner,provider,profile,stored,row,principal=None,db=None):
    """Host execution stamps need Beacon provenance; native owner equivalence loses the login."""
    principal=_principal(owner,provider,principal)
    if not row: return False
    value=row.get('user_id')
    if value==provider+':'+owner or principal is not None and value==principal: return True
    if principal is None or value not in (execution_subject(owner,provider,principal),session_store().CRON_PRINCIPAL_ID): return False
    mobile=sys.modules.get('beacon_mobile')
    binding=mobile.native_conversation(owner,provider,profile,profile_fingerprint(profile),stored,principal) if mobile else None
    if binding is None and mobile is not None and value!=session_store().CRON_PRINCIPAL_ID:
        binding=prior_call_binding(mobile,owner,provider,profile,stored,principal,db)
    return _binding_owns_stamp(binding,value,principal,provider+':'+owner)


def prior_call_binding(mobile,owner,provider,profile,stored,principal,db=None):
    """Combine an old exact-login call with this container's native profile/receipt; never adopt."""
    try:
        from tui_gateway import server
        from hermes_constants import get_process_hermes_home
        from hermes_cli.profiles import profile_matches_home
        from gateway.config import Platform
        from gateway.session import SessionEntry,SessionSource
        from math import isfinite
        if not _principal(owner,provider,principal): return None
        container=Path(get_process_hermes_home()).resolve()
        if (home_fingerprint(mobile.home())!=home_fingerprint(container) or
                home_fingerprint(getattr(server,'_hermes_home',None) or container)!=home_fingerprint(container)): return None
        selected=Path(server._profile_home(profile) or container)
        if any(p.is_symlink() or getattr(p,'is_junction',lambda:False)() for p in (selected,*selected.parents)): return None
        home=selected.resolve()
        if not profile_matches_home(profile,home): return None
        call=mobile.prior_call(owner,profile,stored,principal)
        if call is None: return None
        path=home/'state.db'
        if db is not None and home_fingerprint(db.db_path)!=home_fingerprint(path): return None
        execution=execution_subject(owner,provider,principal)
        store=session_store()
        # A read-only view that never repairs schema (the web browse opener can).
        with store.read_only(path) as checked:
            legacy=not isinstance(checked,store.StoreSessions)
            original=checked.get_session(stored)
            if (not original or original.get('user_id')!=execution or original.get('source') not in store.LEGACY_LOCAL_SOURCES or
                    type(original.get('started_at')) not in (int,float) or type(call['created']) not in (int,float) or
                    not isfinite(original['started_at']) or not isfinite(call['created']) or
                    not 0<original['started_at']<=call['created']): return None
            receipt=store.local_receipt(checked,stored)
            if (receipt['session_id']!=stored or receipt['principal_id']!=execution or
                    home_fingerprint(receipt['profile_id'])!=home_fingerprint(home)): return None
            if 'legacy_session_id' in receipt:
                if receipt['legacy_session_id']!=stored or receipt['request_id']!='legacy:'+stored: return None
            elif store.local_identity(receipt['profile_id'],execution,receipt['request_id'])!=stored: return None
            entry=SessionEntry.from_dict(receipt['entry'])
            source=entry.origin
            expected_profile=(store.store_owner_name(Path(checked.db_path).parent) if legacy else checked.profile_name) or 'default'
            if (entry.platform!=Platform.LOCAL or source.platform!=Platform.LOCAL or source.chat_id!=stored or
                    source.user_id!=execution or source.profile not in (None,'',expected_profile) or
                    entry.session_key!=receipt['route']): return None
            physical=checked.get_session(entry.session_id)
            if (not physical or physical.get('source') not in store.LEGACY_LOCAL_SOURCES or
                    (physical.get('session_key'),physical.get('chat_id'),physical.get('user_id'))!=(receipt['route'],stored,execution) or
                    physical.get('profile_name') not in (None,'',expected_profile)): return None
            origin=SessionSource.from_dict(json.loads(physical['origin_json']))
            if (origin.platform!=Platform.LOCAL or origin.chat_id!=stored or origin.user_id!=execution or
                    origin.profile not in (None,'',expected_profile)): return None
            if legacy:
                try:
                    from hermes_state_local import local_lineage_owner
                    from hermes_state_local_migration import legacy_lineage_root
                except ImportError: return None  # only a Hermes before the storage interface hands out a SessionDB
                with checked._read_ctx() as conn:
                    root,segment_owner=legacy_lineage_root(conn,receipt),local_lineage_owner(conn,entry.session_id)
                    found=conn.execute("SELECT entry_json FROM gateway_routing WHERE scope='' AND session_key=?",(receipt['route'],)).fetchone()
                route=found[0] if found else None
            else:
                root,segment_owner,route=checked.lineage_root(receipt),checked.lineage_owner(entry.session_id),checked.routing_entry(receipt['route'])
            if root!=stored or segment_owner!=stored or route is None: return None
            routed=SessionEntry.from_dict(json.loads(route))
            if (routed.session_key!=entry.session_key or routed.session_id!=entry.session_id or
                    routed.origin.to_dict()!=source.to_dict()): return None
        if (profile_fingerprint(profile)!=home_fingerprint(home) or home_fingerprint(mobile.home())!=home_fingerprint(container) or
                home_fingerprint(get_process_hermes_home())!=home_fingerprint(container) or
                home_fingerprint(getattr(server,'_hermes_home',None) or container)!=home_fingerprint(container)): return None
        return {'owner':owner,'provider':provider,'profile':profile,'home':home_fingerprint(home),'session':stored,
                'principal':principal,'execution':execution,'kind':'prior_call','request':call['id'],'runtime':''}
    except Exception:
        return None


def bind_conversation(mobile,owner,provider,profile,stored,principal,execution,kind,request,runtime='',home=None,*,adoption=(),conn=None):
    _principal(owner,provider,principal)
    current_home=profile_fingerprint(profile)
    if home is not None and current_home!=home: raise LookupError('Native profile changed')
    if (not principal or execution!=execution_subject(owner,provider,principal) and kind!='legacy'
            and not (adoption and execution==session_store().CRON_PRINCIPAL_ID)):
        raise LookupError('Native execution identity changed')
    value={'owner':owner,'provider':provider,'profile':profile,'home':home or current_home,'session':stored,
           'principal':principal,'execution':execution,'kind':kind,'request':request,'runtime':runtime}
    return mobile.bind_native_conversation(value,adoption=adoption,conn=conn)


def find_admission(db,owner,provider,stored,principal,request):
    find=session_store().find_admission
    execution=execution_subject(owner,provider,principal)
    row=find(db,execution,stored,request)
    if row is None and execution!=principal:
        row=find(db,principal,stored,request)
    return row


def home_fingerprint(home):
    return hashlib.sha256(os.path.normcase(str(Path(home).resolve())).encode('utf-8')).hexdigest()


def session_store():
    """Beacon's reader for Hermes' session store on both store generations (session_store.py), loaded like the plugin loads its siblings."""
    module=sys.modules.get('beacon_session_store')
    if module is None:
        import importlib.util
        spec=importlib.util.spec_from_file_location('beacon_session_store',Path(__file__).resolve().parent/'session_store.py')
        module=importlib.util.module_from_spec(spec)
        sys.modules['beacon_session_store']=module
        spec.loader.exec_module(module)
    return module


@contextmanager
def profile_db(params,writer=False):
    """Hermes' session store for params['profile'] (tui_gateway.server._profile_db), read through session_store on both generations.

    Read callers that may browse a fresh sibling profile test ``profile_store`` first (``listing_rows``,
    ``principal_rows``, ``slice_changed``, ``thread_store`` and the readiness checks): Hermes'
    ``_profile_db`` seeds a missing store for a served profile home, and a Beacon read must not create it.
    """
    from tui_gateway import server
    with (server._profile_db(params,writer=True) if writer else server._profile_db(params)) as db:  # writer only when asked, as the callers did
        yield session_store().session_db(db)


def profile_fingerprint(profile):
    from tui_gateway import server
    from hermes_constants import get_process_hermes_home
    return home_fingerprint(server._profile_home(profile) or getattr(server,'_hermes_home',None) or get_process_hermes_home())


def _payload_fingerprint(payload):
    return hashlib.sha256(json.dumps(payload,sort_keys=True,ensure_ascii=False,separators=(',',':'),allow_nan=False).encode('utf-8')).hexdigest()


def remote_payload(params):
    """Use native's pure admission validators; never stage media or create a session."""
    from gateway.session_finite import admit_finite
    from gateway.session_surface import admit_surface
    from gateway.session_display import admit_display
    from gateway.session_cli_turn import admit_cli_turn
    allowed={'profile','session_id','text','submission_id','input_id','queued','finite','unattended',
             'surface','voice_context','interrupted','voice_turn','display_kind','title_preview',
             'turn_author','api_text','goal_resume','model_override','clarify_batch','attachments'}
    if set(params)-allowed or not isinstance(params.get('text'),str) or params.get('unattended') is True:
        raise ValueError('Remote admission payload unavailable')
    if 'attachments' in params:
        attachments=params['attachments']
        if (not isinstance(attachments,list) or not 1<=len(attachments)<=10 or
                any(not isinstance(part,dict) or set(part)!={'path','mime'} or
                    not isinstance(part['path'],str) or not part['path'] or
                    part['mime'] not in ('image/jpeg','image/png','image/gif','image/webp') for part in attachments)):
            raise ValueError('Remote admission attachments unavailable')
    return {'text':params['text'],**admit_finite(params),**admit_surface(params),
            **admit_display(params),**admit_cli_turn(params)}


def prepare_created(mobile,binding,profile,request):
    """Claim this create's provenance before sending it; a historical retry grants no ownership."""
    try:
        from tui_gateway import server
        from hermes_constants import get_process_hermes_home
        local_identity=session_store().local_identity
        owner,provider,principal=(binding[k] for k in ('owner','provider','principal'))
        home=server._profile_home(profile) or getattr(server,'_hermes_home',None) or get_process_hermes_home()
        if home_fingerprint(home)!=binding['home']: return None
        execution=execution_subject(owner,provider,principal)
        stored=local_identity(str(Path(home).resolve()),execution,request)
        with profile_db({'profile':profile}) as db:
            if db is None: return None
            row=db.get_session(stored)
        if row is not None:
            if not owns_row(owner,provider,profile,stored,row,principal):
                # An exact retry can find the native row already materialized while its pending claim
                # is still unconfirmed (the first response was lost). Keep the correlation only when
                # that claim is this same create; confirm_created still proves the row and receipt.
                claim=mobile.native_conversation(owner,provider,profile,binding['home'],stored,principal,include_pending=True)
                if (not claim or claim['kind']!='pending' or claim['request']!=request or
                        claim['owner']!=owner or claim['provider']!=provider or claim['principal']!=principal or
                        claim['home']!=binding['home'] or claim['execution']!=execution): return None
        elif not bind_conversation(mobile,owner,provider,profile,stored,principal,execution,
                                   'pending',request,home=binding['home']): return None
        return {**{k:binding[k] for k in ('owner','provider','principal','home')},
                'profile':profile,'request':request,'session':stored,'kind':'create',
                **({'epoch':binding['epoch']} if 'epoch' in binding else {})}
    except Exception:
        return None


def confirm_created(mobile,pending,receipt):
    """Only a matching native creation receipt can link a host-stamped canonical row."""
    try:
        local_receipt=session_store().local_receipt
        owner,provider,profile,principal=(pending[k] for k in ('owner','provider','profile','principal'))
        if pending['home']!=profile_fingerprint(profile): return False
        stored=receipt.get('stored_session_id')
        if (not isinstance(stored,str) or not 1<=len(stored)<=256 or pending.get('session')!=stored or receipt.get('session_id')!=stored or
                type(receipt.get('authority_epoch')) is not int or
                pending.get('epoch',receipt['authority_epoch'])!=receipt['authority_epoch']): return False
        execution=execution_subject(owner,provider,principal)
        claim=mobile.native_conversation(owner,provider,profile,pending['home'],stored,principal,include_pending=True)
        if not claim or claim['kind']=='pending' and claim['request']!=pending['request']: return False
        with profile_db({'profile':profile}) as db:
            if db is None: return False
            row=db.get_session(stored)
            saved=local_receipt(db,stored)
            if (not row or row.get('user_id')!=execution or saved.get('session_id')!=stored or
                    saved.get('principal_id')!=execution or saved.get('request_id')!=pending['request'] or
                    home_fingerprint(saved['profile_id'])!=pending['home']): return False
        return bind_conversation(mobile,owner,provider,profile,stored,principal,execution,'canonical',pending['request'],home=pending['home'])
    except Exception:
        return False


def confirm_remote_receipt(mobile,pending,receipt,media=False):
    """Record a matched native admission. The relay supplies explicit image refs; the already-owned call hand-over supplies a bool."""
    try:
        names={'owner','provider','profile','principal','home','session','request','payload_digest','wire_digest'}
        if set(pending)-{'device'}!=names or not isinstance(receipt,dict): return False
        principal=_principal(pending['owner'],pending['provider'],pending['principal'])
        if profile_fingerprint(pending['profile'])!=pending['home']: return False
        if not all(isinstance(pending[k],str) and re.fullmatch(r'[A-Za-z0-9_.:-]{1,256}',pending[k]) for k in ('session','request')): return False
        if not isinstance(pending['wire_digest'],str) or not re.fullmatch(r'[0-9a-f]{64}',pending['wire_digest']): return False
        ref=receipt.get('ref')
        admission=receipt.get('admission_id')
        epoch=receipt.get('authority_epoch')
        if (principal is None or not isinstance(ref,dict) or not isinstance(ref.get('profile_id'),str) or
                ref.get('session_id')!=pending['session'] or
                home_fingerprint(ref.get('profile_id'))!=pending['home'] or
                not isinstance(admission,str) or not re.fullmatch(r'[A-Za-z0-9_-]{1,160}',admission) or
                type(epoch) is not int or epoch<=0 or receipt.get('status') not in ('queued','started','terminal')): return False
        owner,provider,profile,session=(pending[k] for k in ('owner','provider','profile','session'))
        with profile_db({'profile':profile}) as db:
            if db is None: return False
            stored=db.get_session(session)
            execution=execution_subject(owner,provider,principal)
            row=find_admission(db,owner,provider,session,principal,pending['request'])
            if (not stored or not row or row.get('admission_id')!=admission or
                    row.get('principal_id') not in (execution,principal) or row.get('target_session_id')!=session or
                    row.get('request_id')!=pending['request'] or row.get('owner_epoch')!=epoch or
                    row.get('status') not in ('queued','started','terminal') or not isinstance(row.get('payload'),dict) or
                    bool(media)!=('attachments_v1' in row['payload'])): return False
            payload=dict(row['payload'])
            saved_media=payload.pop('attachments_v1',None)
            if isinstance(media,list) and (
                    [part['mime'] for part in media]!=saved_media['media_types'] or
                    [Path(part['path']).name for part in media]!=[Path(part['path']).name for part in saved_media['media']]): return False
            cron=stored.get('user_id')==session_store().CRON_PRINCIPAL_ID
            if cron:
                from gateway.session_inbox import CONTINUED, CONTINUE_SOURCES
                if payload.pop('local_operator_v1',None)!={
                        'profile_id':ref['profile_id'],'session_id':session,'principal_id':row['principal_id']}: return False
                # Hermes marks the physical tip before committing its interactive policy at the root.
                saved=session_store().local_receipt(db,session)
                tip=db.get_session(saved['entry']['session_id'])
                config=(tip or {}).get('model_config') or {}
                if (saved['policy'].get('source') not in CONTINUE_SOURCES or
                        (json.loads(config) if isinstance(config,str) else config).get(CONTINUED) is not True): return False
            if _payload_fingerprint(payload)!=pending['payload_digest']: return False
            owned=owns_row(owner,provider,profile,session,stored,principal,db)
            value={key:pending[key] for key in ('owner','provider','profile','home','session','request','principal','wire_digest')}
            value.update(admission_id=admission,epoch=epoch,payload_digest=_payload_fingerprint(row['payload']),execution=row['principal_id'])
            with mobile.LOCK,mobile.connect() as conn:
                conn.execute('BEGIN IMMEDIATE')
                if not owned and not adopt_host_stamped(owner,provider,profile,session,principal,db=db,row=stored,
                                                       home=pending['home'],cron=cron,conn=conn): return False
                if not mobile.confirm_remote_admission(value,pending.get('device'),conn=conn):
                    conn.rollback()
                    return False
        generation=row.get('generation')
        if row.get('status')=='started' and type(generation) is int:
            if not confirm_remote_start(mobile,admission,pending['profile'],pending['session'],epoch,generation): return False
        # Snapshot an already-authorized job at acceptance, even when no phone polls overnight.
        continuation=sys.modules.get('beacon_voice_continuation')
        if continuation is not None:
            with mobile.connect() as conn:
                jobs=[dict(r) for r in conn.execute('''SELECT * FROM jobs WHERE owner=? AND provider=? AND profile=?
                    AND stored=? AND request=? AND principal=? AND epoch='canonical' ''',
                    (pending['owner'],pending['provider'],pending['profile'],pending['session'],pending['request'],principal))]
            for job in jobs:
                try: continuation.native_receipt(job,mobile.remote_admission(admission))
                except (LookupError,RuntimeError,ValueError): pass
        return True
    except Exception:
        return False


def current_epoch(profile):
    """The verified owner generation for this profile, or None when no owner is ready.

    A local runner is authoritative for this process: if it is known but draining, unready,
    retiring/retired or epoch-inconsistent, this returns None and never falls through to remote
    discovery to bypass that state. Only a process with no local runner reuses the validated
    canonical readiness/epoch discovery (the separate-dashboard path)."""
    try:
        from tui_gateway import server
        from hermes_constants import get_process_hermes_home
        from gateway.session_authorities import authority_for_home
        from gateway.session_authority import SessionAuthority
        home=server._profile_home(profile) or getattr(server,'_hermes_home',None) or get_process_hermes_home()
        runner=getattr(sys.modules.get('gateway.run_api'),'_ACTIVE_RUNNER',None)
        if runner is not None:
            descriptor=getattr(runner,'session_runtime_descriptor',None)
            launch=getattr(runner,'session_authority',None)
            if (not isinstance(descriptor,dict) or descriptor.get('state')!='ready' or
                    not isinstance(descriptor.get('instance_id'),str) or not descriptor['instance_id'] or
                    type(descriptor.get('authority_epoch')) is not int or descriptor['authority_epoch']<=0 or
                    getattr(runner,'_draining',True) or getattr(launch,'epoch',None)!=descriptor['authority_epoch']):
                return None
            authority=authority_for_home(runner,home) if home else None
            epoch=getattr(authority,'epoch',None)
            if (not isinstance(authority,SessionAuthority) or getattr(authority,'retired',False) or
                    getattr(authority,'retiring',False) or getattr(authority,'instance_id',None)!=descriptor['instance_id'] or
                    type(epoch) is not int or epoch<=0 or
                    home_fingerprint(getattr(authority,'profile_id',''))!=home_fingerprint(home)):
                return None
            return epoch
        transport=sys.modules.get('beacon_canonical_transport')
        if transport is None: return None
        endpoint=transport.discover(home)
        epoch=getattr(endpoint,'authority_epoch',None)
        if (type(epoch) is not int or epoch<=0 or not isinstance(getattr(endpoint,'instance_id',None),str)
                or not endpoint.instance_id or transport.home_digest(endpoint.profile_id)!=transport.home_digest(home)):
            return None
        return epoch
    except Exception:
        return None


def reconcile_created(mobile,owner,provider,profile,stored,principal):
    """Finish a create whose socket confirmation was lost, only from its exact native receipt.

    This runs when the owner starts a call on that chat, never from a passive read. The pending
    claim, the native row and the native creation receipt must all name the same session, execution
    subject, profile home and create request; anything else stays pending and is refused as before."""
    try:
        from tui_gateway import server
        from hermes_constants import get_process_hermes_home
        local_identity,local_receipt=session_store().local_identity,session_store().local_receipt
        if not principal or not isinstance(stored,str) or not 1<=len(stored)<=256: return False
        home=profile_fingerprint(profile)
        binding=mobile.native_conversation(owner,provider,profile,home,stored,principal,include_pending=True)
        if (not binding or binding['kind']!='pending' or binding['owner']!=owner or binding['provider']!=provider or
                binding['profile']!=profile or binding['principal']!=principal or binding['home']!=home): return False
        execution=binding['execution'];request=binding['request']
        profile_home=server._profile_home(profile) or getattr(server,'_hermes_home',None) or get_process_hermes_home()
        if home_fingerprint(profile_home)!=home: return False
        if local_identity(str(Path(profile_home).resolve()),execution,request)!=stored: return False
        with profile_db({'profile':profile}) as db:
            if db is None: return False
            row=db.get_session(stored)
            saved=local_receipt(db,stored)
            if (not row or row.get('user_id')!=execution or saved.get('session_id')!=stored or
                    saved.get('principal_id')!=execution or saved.get('request_id')!=request or
                    home_fingerprint(saved['profile_id'])!=home): return False
        epoch=current_epoch(profile)
        if epoch is None: return False
        return confirm_created(mobile,{'owner':owner,'provider':provider,'profile':profile,'principal':principal,
            'home':home,'session':stored,'request':request,'kind':'create','epoch':epoch},
            {'session_id':stored,'stored_session_id':stored,'authority_epoch':epoch})
    except Exception:
        return False


def confirm_remote_start(mobile,admission,profile,session,epoch,generation):
    try:
        binding=mobile.remote_admission(admission)
        if (not binding or binding['profile']!=profile or binding['session']!=session or
                binding['home']!=profile_fingerprint(profile) or
                binding['generation'] and binding['epoch']!=epoch or
                type(generation) is not int or generation<=0): return False
        with profile_db({'profile':profile}) as db:
            if db is None: return False
            stored=db.get_session(session)
            subject=binding.get('execution') or binding['principal']
            row=session_store().find_admission(db,subject,session,binding['request'])
        if (not owns_row(binding['owner'],binding['provider'],profile,session,stored,binding['principal']) or
                not row or row.get('admission_id')!=admission or
                row.get('principal_id')!=subject or row.get('target_session_id')!=session or
                row.get('status')!='started' or row.get('owner_epoch')!=epoch or row.get('generation')!=generation or
                _payload_fingerprint(row['payload'])!=binding['payload_digest']): return False
        return mobile.start_remote_admission(admission,epoch,generation)
    except Exception:
        return False


def confirmed_admission(mobile,row,owner,provider,profile,stored,binding=None):
    durable=binding is not None
    binding=binding if durable else mobile.remote_admission(row['admission_id'])
    if not binding: raise LookupError('Remote admission provenance unavailable')
    principal=_principal(owner,provider,binding['principal'])
    if (not principal or any(binding[key]!=value for key,value in (
            ('admission_id',row['admission_id']),
            ('owner',owner),('provider',provider),('profile',profile),('home',profile_fingerprint(profile)),
            ('session',stored),('request',row['request_id']),
            ('payload_digest',_payload_fingerprint(row['payload']))))):
        raise LookupError('Remote admission provenance changed')
    subject=binding.get('execution') or principal
    if row['principal_id']!=subject or subject not in (principal,execution_subject(owner,provider,principal)):
        raise LookupError('Remote execution identity changed')
    if row['status'] in ('started','terminal') and type(row.get('generation')) is int:
        if binding['generation']==0:
            if (type(row['owner_epoch']) is not int or row['owner_epoch']<binding['epoch'] or
                    type(row['generation']) is not int or row['generation']<=0):
                raise LookupError('Remote admission generation unavailable')
            if durable:
                binding={**binding,'epoch':row['owner_epoch'],'generation':row['generation']}
            elif not mobile.start_remote_admission(row['admission_id'],row['owner_epoch'],row['generation']):
                raise LookupError('Remote admission generation unavailable')
            else: binding=mobile.remote_admission(row['admission_id'])
        if (not binding or binding['epoch']!=row['owner_epoch'] or binding['generation']!=row['generation']):
            raise LookupError('Remote admission generation changed')
    elif binding['epoch']!=row['owner_epoch'] or binding['generation']!=0:
        raise LookupError('Remote admission state changed')
    return binding


def remote_admission_active(binding):
    """Retain expired metadata only for its exact queued/running native input; no activation."""
    try:
        store=session_store()
        with profile_db({'profile':binding['profile']}) as db:
            if db is None: return None
            row=store.get_admission(db,binding['admission_id'])
            if row is None or row['status'] not in ('queued','started'): return False
            stored=db.get_session(binding['session'])
            if not owns_row(binding['owner'],binding['provider'],binding['profile'],binding['session'],stored,binding['principal']): return False
            if row['status']=='started':
                if isinstance(db,store.StoreSessions):
                    if db.current_epoch()!=row['owner_epoch']: raise store.refusal('stale_epoch')
                else:
                    try: from hermes_state_runtime import _epoch
                    except ImportError: return None  # only a Hermes before the storage interface hands out a SessionDB
                    with db._read_ctx() as conn: _epoch(conn,row['owner_epoch'])
        confirmed_admission(sys.modules['beacon_mobile'],row,binding['owner'],binding['provider'],binding['profile'],
                            binding['session'],binding)
        return True
    except (LookupError,ValueError,KeyError,TypeError):
        return False
    except Exception:
        return None


def current_principal(owner,provider,profile,stored,wait=0.4,ended=False):
    """An executing native row needs this exact remote authorization, never an inferred issuer. [wait] covers a turn that just started.

    [ended]: only the finished turn's alert is left to send. A Hermes that is shutting down may still name its login, and a turn Hermes
    started itself (a job's end, a loop, a heartbeat: nobody typed it) goes to the login its chat is saved under."""
    try:
        call=call_principal.get()
        if call is not None and call[:4]==(owner,provider,profile,stored) and call[4]==profile_fingerprint(profile):
            verify(owner,provider,profile,stored,principal=call[5])
            return call[5]
        from gateway.session_ingress import executing_admission,viewer_turn
        from gateway.session_authorities import authority_for_home
        from hermes_cli.profiles import profile_matches_home
        from hermes_constants import get_hermes_home
        list_session_admissions=session_store().list_admissions
        runner=getattr(sys.modules.get('gateway.run_api'),'_ACTIVE_RUNNER',None)
        mobile=sys.modules.get('beacon_mobile')
        home=get_hermes_home()
        if runner is None or mobile is None or not profile_matches_home(profile,home): return None
        authority=authority_for_home(runner,home)
        descriptor=getattr(runner,'session_runtime_descriptor',{})
        if (authority is None or not ended and (getattr(runner,'_draining',True) or descriptor.get('state')!='ready') or
                descriptor.get('instance_id')!=authority.instance_id or
                getattr(authority,'retiring',False) or getattr(authority,'retired',False) or
                home_fingerprint(authority.profile_id)!=home_fingerprint(home)):
            return None
        live,viewer=authority.sessions.get(stored),viewer_turn.get()
        if live is None or not executing_admission.get() or viewer is not live and not ended: return None
        deadline=time.monotonic()+wait
        while True:
            for row in list_session_admissions(session_store().authority_db(authority),stored):
                if (row['target_session_id']!=stored or row['status']!='started' or row['owner_epoch']!=authority.epoch or
                        authority.executing.get(stored)!=row.get('generation')): continue
                # No client sent it: Hermes did, or someone typed it in Telegram and reads the answer there.
                if viewer is None: return 'local_automation_v1' in row['payload'] and saved_login(owner,provider,profile,stored) or None
                try: binding=confirmed_admission(mobile,row,owner,provider,profile,stored)
                except LookupError: continue
                principal=binding['principal']
                saved=session_store().authority_db(authority).get_session(stored)
                subject=binding.get('execution') or principal
                live_owner=live.source.user_id
                if ((live_owner in (subject,principal) or live_owner==session_store().CRON_PRINCIPAL_ID and
                     saved and saved.get('user_id')==live_owner) and owns_row(owner,provider,profile,stored,saved,principal) and
                        authority.sessions.get(stored) is live and viewer_turn.get() is live and
                        authority.executing.get(stored)==row['generation']): return principal
            if time.monotonic()>=deadline: return None
            time.sleep(0.02)  # The response pump may still be confirming this just-started turn.
    except Exception:
        return None


def own_turn(stored,profile):
    """What Hermes started the running turn for, as its own queue names it (['goal-continuation', ...]); [] when somebody typed it, or typed during it."""
    try:
        from gateway.session_authorities import authority_for_home
        from hermes_constants import get_hermes_home
        authority=authority_for_home(sys.modules['gateway.run_api']._ACTIVE_RUNNER,get_hermes_home())
        store=session_store()
        own=next(list(json.loads(row['payload']['local_automation_v1']['identity'])) for row in
                 store.list_admissions(store.authority_db(authority),stored) if row['status']=='started' and
                 row['owner_epoch']==authority.epoch and authority.executing.get(stored)==row['generation'])
    except Exception:
        return []
    try:
        from session_rules.turns import user_originated_turn_view
        # As the chat shows it: a compaction repeats an older request at the end, and only this view puts it back in its place.
        with profile_db({'profile':profile}) as db: rows=db.get_messages(stored,latest=True,limit=1000,include_compacted=True)
        for row in reversed(rows):
            if user_originated_turn_view(row): return []
            if row.get('display_kind')=='internal_notification': break  # what Hermes started this turn with
    except Exception: pass  # a Hermes without that check: only its queue answers
    return own


class StoredConversationMissing(LookupError):
    pass


def verify(owner,provider,profile,stored,runtime=None,history=True,principal=None,resolve_stored=None):
    from tui_gateway import server
    principal=_principal(owner,provider,principal)
    with profile_db({'profile':profile}) as db:
        # A store that cannot be opened says nothing about ownership: the caller may try again.
        if db is None: raise RuntimeError('Native conversation store unavailable')
        stored_row=db.get_session(stored)
        if resolve_stored is not None and not runtime:
            stored,stored_row=resolve_stored(db,stored,stored_row)
        if not stored_row:
            raise StoredConversationMissing('Native stored conversation not owned')
        row_owner=stored_row.get('user_id')
        if principal is not None and row_owner==principal:
            if runtime: raise LookupError('Canonical runtime proof unavailable')
            return stored_row
        if not owns_row(owner,provider,profile,stored,stored_row,principal,db):
            raise LookupError('Native stored conversation not owned')
        if not runtime: return stored_row
        if row_owner!=provider+':'+owner:
            mobile=sys.modules.get('beacon_mobile')
            binding=mobile.native_conversation(owner,provider,profile,profile_fingerprint(profile),stored,principal) if mobile else None
            if not binding or binding['kind']!='legacy' or binding['runtime']!=runtime:
                raise LookupError('Canonical runtime proof unavailable')
        requested_home=server._profile_home(profile)
        expected_home=str(requested_home) if requested_home else None
        with server._sessions_lock:
            record=server._sessions.get(runtime)
            if not record: raise LookupError('Native runtime unavailable')
            if server._session_auth_user_id(record)!=row_owner or record.get('_finalized'):
                raise LookupError('Native session not owned')
            if (record.get('profile_home') or None)!=expected_home:
                raise LookupError('Native profile mismatch')
            current=record.get('session_key')
        if current!=stored:
            try: chain=db.get_compression_chain(stored)
            except Exception as exc:
                raise RuntimeError('Native compression lineage unavailable') from exc
            if not isinstance(chain,list) or not chain or chain[0]!=stored or current not in chain:
                raise LookupError('Native session is not a compression continuation')
            for sid in chain[:chain.index(current)+1]:
                try: segment=db.get_session(sid)
                except Exception as exc: raise RuntimeError('Native compression lineage unavailable') from exc
                if not segment or segment.get('user_id')!=row_owner:
                    raise LookupError('Native compression lineage not owned')
        with server._sessions_lock:
            if (server._sessions.get(runtime) is not record or record.get('session_key')!=current
                    or server._session_auth_user_id(record)!=row_owner or record.get('_finalized')
                    or (record.get('profile_home') or None)!=expected_home):
                raise RuntimeError('Native runtime changed during verification')
    args=(owner,provider,'session.history',{'profile':profile,'session_id':runtime})+((principal,) if principal else ())
    result=rpc(*args) if history else stored_row
    with server._sessions_lock:
        if (server._sessions.get(runtime) is not record or record.get('session_key')!=current
                or server._session_auth_user_id(record)!=row_owner or record.get('_finalized')
                or (record.get('profile_home') or None)!=expected_home):
            raise RuntimeError('Native runtime changed during verification')
    return result


def saved_login(owner,provider,profile,stored):
    """The login a saved chat is proved under by work that brings no login of its own (a scheduled post, a ring's own row).

    The chat's own binding names the login that made or admitted it; a chat with none was saved under the login its registration
    recorded. The registration that writes that field asks here too, so no registration is saved under a login this cannot prove it
    with — a chat saved without the login it needs is one `verify_saved` refuses, and the phone's own call list drops its rings."""
    mobile=sys.modules.get('beacon_mobile')
    if not mobile or not isinstance(stored,str) or not stored: return ''
    binding=mobile.native_conversation(owner,provider,profile,profile_fingerprint(profile),stored,None)
    principal=(binding.get('principal') or '') if binding else ''
    return principal or mobile.scheduled_callback_principal(owner,provider,profile,stored,profile_fingerprint(profile)) or ''

def verify_saved(owner,provider,profile,stored):
    """Verify a saved chat for work that brings no login of its own (a scheduled post), under the one login Beacon saved the chat with
    (a chat made in the app is stamped with that login, not the host's owner). Returns that login, or None."""
    principal=saved_login(owner,provider,profile,stored)
    if principal: verify(owner,provider,profile,stored,None,True,principal)
    else: verify(owner,provider,profile,stored)
    return principal or None


def delivery_root(db,stored):
    """Only the preferred, same-stamped compression chain can lend its root's link to a segment."""
    ancestors=_store_sql(db,f'''WITH RECURSIVE chain(id,depth) AS (
        SELECT id,0 FROM sessions WHERE id=? AND parent_session_id IS NOT NULL
        UNION ALL
        SELECT parent.id,c.depth+1 FROM chain c JOIN sessions child ON child.id=c.id
        JOIN sessions parent ON parent.id=child.parent_session_id
        WHERE c.depth<1000 AND child.user_id=parent.user_id AND {_child_filter()}
        AND COALESCE(child.source,'')!='subagent' AND COALESCE(child.created_source,'')!='subagent')
        SELECT id FROM chain ORDER BY depth DESC LIMIT 1''',(stored,))
    if ancestors:
        root=ancestors[0][0]
        if root!=stored and stored in db.get_compression_chain(root): return root
    return None if ancestors is None else stored


def saved_destination(owner,provider,profile,stored,principal=...):
    """The logical destination for a saved post or ring, and the exact login that can receive it."""
    with profile_db({'profile':profile}) as db:
        root=delivery_root(db,stored) or stored
    if principal is ...:
        if root==stored: return root,verify_saved(owner,provider,profile,stored)
        principal=(saved_login(owner,provider,profile,stored) or saved_login(owner,provider,profile,root)) or None
    if root!=stored:
        # Prove the requested segment again in the same read that verifies the root's stamp and login.
        def resolve(db,asked,row):
            if not row or delivery_root(db,asked)!=root:
                raise LookupError('Native compression lineage not owned')
            return root,db.get_session(root)
        verify(owner,provider,profile,stored,principal=principal,resolve_stored=resolve)
    elif principal: verify(owner,provider,profile,stored,None,True,principal)
    else: verify(owner,provider,profile,stored)
    return root,principal


ASSISTANT_CHAT_TITLE='Beacon chat'

def _our_title(title):
    """Whether a title is this plugin's own name for the assistant's chat ("Beacon chat", or Hermes' numbered next free one)."""
    return isinstance(title,str) and re.fullmatch(re.escape(ASSISTANT_CHAT_TITLE)+r'( #\d+)?',title) is not None

def _named_by_person(db,ids):
    """Whether the person named this chat themselves: Hermes' ``user`` title on any row of its own lineage (a compaction's rows
    included) outranks anything written here, so the chat is left alone. A row a compression transfer cleared keeps its ``user``
    provenance with no name (titles.py clears the title alone): no name there, nothing of the person's to keep."""
    for sid in ids:
        row=db.get_session(sid) or {}
        title=row.get('title')
        if row.get('title_source')=='user' and title and not _our_title(title): return True
    return False

def name_assistant_chat(profile,stored):
    """Name the registered assistant chat "Beacon chat" with Hermes' own rename, whatever title its first message earned.

    Hermes ranks titles derived < llm < user, so a name written here (``user`` provenance) is the one its titler never replaces,
    and a name the person typed stays. A compacted chat is named on the row its lists and search show (the resume tip), never
    renamed while the person's own name stands anywhere in it. Hermes keeps titles unique: the plain name is claimed first, so a
    chat of ours that took a number while another chat held it goes back to the plain one once that name is free; while it is
    held, our number stays as it is (an app registers its chat at every start, so a name that climbed would climb daily) and only
    a chat without our name takes Hermes' next number. Naming never fails a registration — a chat Hermes has not saved yet, a
    store that refuses, a hidden canonical Bot Chat whose name is its identity: the next registration tries again."""
    if not isinstance(stored,str) or not stored: return
    try:
        with profile_db({'profile':profile},writer=True) as db:
            if db is None: return
            resume=getattr(db,'resolve_resume_session_id',None)
            tip=(resume(stored) or stored) if resume else stored
            row=db.get_session(tip) or {}
            ours=row.get('title_source')=='user' and _our_title(row.get('title'))
            if ours and row.get('title')==ASSISTANT_CHAT_TITLE: return  # the plain name already: one local read
            chain=getattr(db,'get_compression_chain',None)
            ids=list(chain(stored) or ()) if chain else [stored]
            if tip not in ids: ids.append(tip)
            if _named_by_person(db,ids): return
            try: db.set_session_title(tip,ASSISTANT_CHAT_TITLE)
            except ValueError:
                if ours: return  # Hermes keeps titles unique: our own number stays as it is rather than climbing
                numbered=getattr(db,'next_title_in_lineage',None) or getattr(db,'get_next_title_in_lineage')
                db.set_session_title(tip,numbered(ASSISTANT_CHAT_TITLE))
    except Exception as exc:
        logging.getLogger(__name__).info('assistant chat left unnamed (%s)',type(exc).__name__)

def reserve_conversation(owner,provider,profile,stored,principal=None):
    """Persist an already-owned live draft without changing its conversation identity."""
    from tui_gateway import server
    with profile_db({'profile':profile}) as db:
        if db is None: raise RuntimeError('Native conversation store unavailable')
        existing=db.get_session(stored)
    if existing is not None:
        return verify(owner,provider,profile,stored,principal=principal)
    requested_home=server._profile_home(profile)
    expected_home=str(requested_home) if requested_home else None
    def owned(record):
        return (record.get('session_key')==stored
                and owns_row(owner,provider,profile,stored,{'user_id':server._session_auth_user_id(record)},principal)
                and (record.get('profile_home') or None)==expected_home
                and not record.get('_finalized'))
    with server._sessions_lock:
        matches=[(sid,record) for sid,record in server._sessions.items() if owned(record)]
        if len(matches)!=1: raise LookupError('Owned live draft unavailable')
        sid,record=matches[0]
    if server._ensure_session_db_row(record) is False:
        raise RuntimeError('Conversation reservation failed')
    with server._sessions_lock:
        if server._sessions.get(sid) is not record or not owned(record):
            raise LookupError('Conversation reservation changed')
    # The create-time title lands with the row, as Hermes' own _seed_row does, so a thread is named before its first message.
    if title:=record.get('pending_title'):
        try:
            with profile_db({'profile':profile},writer=True) as db:
                if db is not None and db.set_session_title(stored,title): record['pending_title']=None
        except Exception: pass  # a taken title stays queued; the first turn names the thread as before
    return verify(owner,provider,profile,stored,principal=principal)


def continues_chat(profile, stored, session_id):
    """Whether `session_id` is `stored` or a session Hermes continued it under.

    Hermes ends a chat's session and carries on under a new id when it compresses the history; a turn then finishes under the new
    id (agent/turn_finalizer.py, on_session_end session_id=agent.session_id) while the chat stays saved under its first one.
    Same lineage test as verify(): the compression chain from the saved id, never a branch or a helper's own session."""
    if not isinstance(stored, str) or not stored or not isinstance(session_id, str) or not session_id: return False
    if session_id == stored: return True
    try:
        with profile_db({'profile': profile}) as db:
            chain = db.get_compression_chain(stored) if db else None
    except Exception: return False  # unknown is not a claim: the chat keeps its own title
    return isinstance(chain, list) and bool(chain) and chain[0] == stored and session_id in chain


# A reply notification reads the newest rows only: one line of preview never needs the whole chat with its ancestors (and that read costs
# the PC seconds on a long one). 40 rows cover a turn's own tool calls above its reply.
REPLY_PREVIEW_ROWS = 40


def conversation_snapshot(owner, provider, profile, stored,principal=None,reply_page=False):
    """Read native history without resuming, attaching or prewarming an agent.

    ``reply_page`` reads the newest page only (the reply notification's preview), never the whole conversation."""
    from tui_gateway import server
    # Newer Hermes rebinds session_history's functions onto server (method_ctx.bind_module); the module's own copy then
    # lacks server's names and raises NameError, which left every reply notification on its generic text.
    _history_to_messages = getattr(server, '_history_to_messages', None)
    if _history_to_messages is None:
        from tui_gateway.session_history import _history_to_messages
    profile_home = server._profile_home(profile)
    expected_home = str(profile_home) if profile_home else None
    with server._sessions_lock:
        live = [(sid, row) for sid, row in server._sessions.items()
                if row.get('session_key') == stored
                and owns_row(owner,provider,profile,stored,{'user_id':server._session_auth_user_id(row)},principal)
                and (row.get('profile_home') or None) == expected_home
                and not row.get('_finalized')]
        if len(live) > 1:
            # A lazy status probe opens its own live row beside the chat's runtime; every row here is the owner's own,
            # so read the one doing work, then one with an agent, then the oldest.
            live.sort(key=lambda item: (not (item[1].get('running') or item[1].get('inflight') or item[1].get('queued')),
                                        item[1].get('agent') is None))
        sid, active = live[0] if live else ('', {})
        running = bool(active.get('running') or active.get('inflight') or active.get('queued'))
        ephemeral = list(active.get('history') or [])
        info = {key: active[key] for key in ('model', 'provider', 'title', 'cwd', 'reasoning_effort') if key in active}
    with profile_db({'profile': profile}) as db:
        # A live chat still answers from its runtime; a saved one needs the store, and an unopenable store is not "not found".
        if db is None and not active: raise RuntimeError('Native conversation store unavailable')
        row = db.get_session(stored) if db else None
        if row is not None and not owns_row(owner,provider,profile,stored,row,principal,db):
            raise LookupError('Native conversation not owned')
        if row is None and not active:
            raise LookupError('Native conversation not owned')
        if not row: history = ephemeral[-REPLY_PREVIEW_ROWS:] if reply_page else ephemeral
        elif reply_page: history = db.get_messages(stored, limit=REPLY_PREVIEW_ROWS, latest=True, include_compacted=True)
        else: history = db.get_messages_as_conversation(stored, include_ancestors=True, include_row_ids=True, include_compacted=True)
    base = {key: row[key] for key in ('title', 'model', 'provider', 'cwd', 'reasoning_effort', 'hidden', 'source', 'created_source') if row and key in row}
    base.update(info)
    messages = _history_to_messages(history, profile_home=expected_home)
    return dict(base, session_id=stored, stored_session_id=stored, runtime_session_id=sid,
                profile=profile, messages=messages, message_count=len(messages),
                running=running, active_stream_id=sid if running else '',
                model_provider=base.get('provider') or '', workspace=base.get('cwd') or '',
                archived=bool(base.get('hidden')), passive_read=True)


def profile_state_db(profile):
    """The profile's own ``state.db``: its home, or the dashboard's launch home for the launch profile."""
    from tui_gateway import server
    from hermes_constants import get_process_hermes_home
    home = server._profile_home(profile) or getattr(server, '_hermes_home', None) or get_process_hermes_home()
    return Path(home) / 'state.db'


def profile_store(profile):
    """The profile's existing ``state.db``, or None when it holds no store; a read never creates one."""
    try:
        database = profile_state_db(profile)
        return database if database.is_file() and database.stat().st_size else None
    except Exception:
        return None


def gone_chats(profile, ids):
    """Which of the chats ``ids`` are gone from Hermes for sure, or None when its store cannot tell. Hermes leaves a mark for every id of a chat in
    the write that deletes it; one with ``expires`` is of its own clean-up, which he did not ask for.
    No row alone proves nothing: a store made new or an older one put back has none for any chat."""
    try:
        if profile_store(profile) is None: return None
        with profile_db({'profile': profile}) as db:
            rows = None if db is None else _store_sql(db, "SELECT c.value FROM json_each(?) c WHERE EXISTS (SELECT 1 FROM state_meta "
                "WHERE key='gateway.retired_session.v1.'||c.value AND json_valid(value) AND json_extract(value,'$.expires') IS NULL) AND NOT EXISTS (SELECT 1 FROM sessions WHERE c.value IN (id,chat_id))", (json.dumps(ids),))
        return None if rows is None else {row[0] for row in rows}
    except Exception:
        return None


def state_signature(profile):
    """What a profile's store looks like from outside: both file stamps, so any write makes a saved read stale."""
    database = profile_state_db(profile)
    signature = []
    for name in ('state.db', 'state.db-wal'):
        try:
            info = (database.parent / name).stat()
        except OSError:
            signature.append(None)
            continue
        signature.append((info.st_mtime_ns, info.st_size))
    return tuple(signature)


SESSION_FACT_LIMIT = 400


def session_facts(profile, ids):
    """``user_id``, ``created_source``, recency, model and flags of ``ids`` in one read-only statement.

    The RPC page names its rows without their owner, so this is the one read that proves ownership and answers the
    columns the drawer shows, where ``get_session`` did it once per chat. It reads the store by path, not through the
    dashboard's handle: a Hermes whose private ``server._profile_db`` is missing or broken still answers this. Read-only
    and column-tolerant like Beacon's other store reads: a store without a column (an older Hermes) still answers the
    rest, and no schema is created or repaired.
    """
    ids = [value for value in dict.fromkeys(ids) if isinstance(value, str) and value]
    database = profile_state_db(profile).resolve()
    if not ids or not database.is_file(): return None
    facts = {}
    try:
        with closing(sqlite3.connect(database.as_uri() + '?mode=ro', uri=True, timeout=1)) as conn:
            columns = {row[1] for row in conn.execute('PRAGMA table_info(sessions)')}
            if 'id' not in columns or 'user_id' not in columns: return None
            stamp = 'last_activity_at' if 'last_activity_at' in columns else 'started_at'
            extras = [name for name in ('created_source', 'model', 'pinned', 'archived', 'hidden') if name in columns]
            picked = ['id', 'user_id'] + extras
            recency = 'NULL'
            if 'started_at' in columns and stamp in columns: recency = 'COALESCE(%s,started_at)' % stamp
            elif stamp in columns or 'started_at' in columns: recency = stamp if stamp in columns else 'started_at'
            for start in range(0, len(ids), SESSION_FACT_LIMIT):
                chunk = ids[start:start + SESSION_FACT_LIMIT]
                rows = conn.execute('SELECT %s,%s AS last_active FROM sessions WHERE id IN (%s)'
                                    % (','.join(picked), recency, ','.join('?' * len(chunk))), chunk).fetchall()
                for row in rows:
                    facts[row[0]] = dict(zip(extras, row[2:-1]), user_id=row[1], last_active=row[-1])
    except (sqlite3.Error, OSError):
        return None
    return facts


def _compact_row(row):
    """The row Hermes' ``session.list`` sends (``tui_gateway.methods_session._session_row_summary``), field for field."""
    return {'id': row.get('id'), 'title': row.get('title') or '', 'preview': row.get('preview') or '',
            'started_at': row.get('started_at') or 0, 'message_count': row.get('message_count') or 0,
            'source': row.get('source') or '', '_lineage_root_id': row.get('_lineage_root_id')}


def _list_row(row):
    """A store listing row as the drawer reads it: the RPC's own fields, plus the ones a saved copy has to follow."""
    return dict(_compact_row(row), created_source=row.get('created_source') or '', model=row.get('model') or '',
                pinned=bool(row.get('pinned')), archived=bool(row.get('archived')), hidden=bool(row.get('hidden')),
                last_active=row.get('last_active') or row.get('last_activity_at') or row.get('started_at') or 0,
                stored_session_id=row.get('id'))


# The read-only columns the direct list needs: Hermes' own filters, its recency expression, and the cells the
# phone draws. ``end_reason``/``parent_session_id``/``model_config`` are read to prove that this store has no
# compression, local-lineage or delegate shape the direct statement would have to project; a store that has
# one answers the release-branch read instead, never fewer rows.
SESSION_COLUMNS = ('id', 'title', 'user_id', 'source', 'created_source', 'model', 'pinned', 'archived', 'hidden',
                   'message_count', 'last_activity_at', 'started_at', 'end_reason', 'parent_session_id',
                   'model_config')
_SESSION_READY = {}


def session_store_ready(profile):
    """Whether this store has the columns the direct chat/history read needs; checked once per store file.

    A store without one of them keeps the release-branch read. The answer is cached by resolved path, as the
    thread list's readiness check is: a schema does not change under a running Hermes.
    """
    database = profile_store(profile)
    if database is None: return False
    path = str(database.resolve())
    ready = _SESSION_READY.get(path)
    if ready is not None: return ready
    try:
        store = session_store()
        with profile_db({'profile': profile}) as db:
            if not isinstance(db, store.StoreSessions): return False
            found = {row[1] for row in _store_sql(db, 'PRAGMA table_info(sessions)') or ()}
    except Exception:
        return False
    if not found: return False
    ready = all(name in found for name in SESSION_COLUMNS)
    _SESSION_READY[path] = ready
    if not ready:
        logging.getLogger(__name__).warning('Beacon chat list reads the long way: this store has no %s',
                                            ', '.join(name for name in SESSION_COLUMNS if name not in found))
    return ready


def check_session_store(scope):
    """Startup: prepare every profile's chat/history store before a phone's first read needs it."""
    try:
        settings, profiles = scope()
        owner, provider = settings.get('owner_id'), settings.get('owner_provider')
        for profile in profiles or ():
            if session_store_ready(profile) and owner and provider:
                # Load the direct statement's fragments and prove its token query before the first phone read.
                session_token(profile, provider + ':' + owner, False, 200, None)
    except Exception: pass  # a startup preparation may never be a reason the plugin does not start


def _fresh_token(parts):
    return hashlib.sha256('\x1e'.join(parts or ()).encode('utf-8')).hexdigest()


def _session_token_part(prefix='page', preview='preview', title='title'):
    """One row's part of the change token: every value the list answers, in a stable order."""
    fields = (f'{prefix}.id', f"COALESCE({prefix}.{title},'')", f"COALESCE({preview},'')",
              f'COALESCE({prefix}.user_id,\'\')',
              f'COALESCE({prefix}.started_at,0)', f'COALESCE({prefix}.message_count,0)',
              f"COALESCE({prefix}.source,'')", f"COALESCE({prefix}.created_source,'')",
              f"COALESCE({prefix}.model,'')", f'COALESCE({prefix}.pinned,0)',
              f'COALESCE({prefix}.archived,0)', f'COALESCE({prefix}.hidden,0)',
              f'COALESCE({prefix}.last_active,0)')
    return 'json_array(' + ','.join(fields) + ')'


def _session_where(include_hidden):
    """Hermes' human-facing filters, as SQL over ``sessions s``."""
    from persistence.conversation.sessions import INTERNAL_LISTING_SOURCES
    denied = sorted({str(name).strip().lower() for name in INTERNAL_LISTING_SOURCES})
    where = ['s.archived=0', "INSTR(COALESCE(s.model_config,''),'_delegate_from')=0"]
    params = []
    if not include_hidden:
        where.append('s.hidden=0')
    if denied:
        where.append("LOWER(TRIM(COALESCE(s.source,''))) NOT IN (%s)" % ','.join('?' * len(denied)))
        params += denied
    return where, params


def _store_has_children(db):
    """Whether this store has any child session at all: the indexed probe that chooses the chain statement."""
    return bool(_store_sql(db, 'SELECT 1 FROM sessions WHERE parent_session_id IS NOT NULL LIMIT 1'))


def _child_filter():
    """Hermes' own continuation edge from `parent` to `child`: the parent ended compression, and the child is no branch, delegate, reset or tool session."""
    from persistence.sqlite._schema_ddl import _RESET_CHILD_SQL, _sql_json_extract
    return ("parent.end_reason='compression' "
            f"AND {_sql_json_extract('child.model_config','$._branched_from')} IS NULL "
            f"AND {_sql_json_extract('child.model_config','$._delegate_from')} IS NULL "
            f"AND NOT ({_RESET_CHILD_SQL.format(a='child')}) "
            "AND COALESCE(child.source,'')!='tool'")


# The chain's surfaced title: the tip's, else the newest one along the chain, else the root's.
_CHAIN_TITLE = ("COALESCE(ts.title,(SELECT t2.title FROM chain c2 JOIN sessions t2 ON t2.id=c2.cur_id "
                "WHERE c2.root_id=s.id AND t2.title IS NOT NULL AND COALESCE(t2.title,'')!='' "
                "ORDER BY c2.depth DESC LIMIT 1),s.title)")


def _preview_sql(column):
    """Hermes' preview of the session id in [column], without the alias Hermes gives it."""
    from persistence.sqlite.conversation._store.sql_common import _sql_preview_raw
    return _sql_preview_raw(column).removesuffix(' AS _preview_raw')


def _chain_page_sql(owner_stamp, include_hidden, limit, token_only=False):
    """The owner's page over a store with compression children, surfaced at each root's own tip.

    Hermes' listing keeps a compressed conversation as its root and replaces the surfaced fields with the
    deepest continuation's (the root's ``started_at`` stays, for stable ordering). The recursive walk is Hermes'
    own edge: the parent ended ``compression`` and the child is not a branch, reset, delegate or tool session.
    Ownership is applied to the surfaced row before ``LIMIT``, so another identity's rows never fill the window.
    """
    from persistence.sqlite.conversation._store.sql_common import (
        _LISTABLE_CHILD_SQL, _sql_session_last_active, _sql_session_last_active_by_id)
    where, params = _session_where(include_hidden)
    where.append(_LISTABLE_CHILD_SQL)
    recency = _sql_session_last_active('s')
    tip_recency = _sql_session_last_active('ts')
    by_id = _sql_session_last_active_by_id('c.cur_id')
    preview = _preview_sql('page.id')
    body = f"""chain(root_id,cur_id,depth) AS (
            SELECT seed.id,seed.id,0 FROM sessions seed
            WHERE seed.user_id=? AND EXISTS(SELECT 1 FROM sessions c WHERE c.parent_session_id=seed.id)
            UNION ALL
            SELECT c.root_id,child.id,c.depth+1
            FROM chain c
            JOIN sessions parent ON parent.id=c.cur_id
            JOIN sessions child ON child.parent_session_id=c.cur_id
            WHERE c.depth<1000 AND {_child_filter()}
        ),
        info AS (SELECT c.root_id,MAX(c.depth) AS depth,MAX({by_id}) AS last_active FROM chain c GROUP BY c.root_id),
        top AS (SELECT c.root_id,MAX(c.cur_id) AS cur_id FROM chain c JOIN info i
                ON i.root_id=c.root_id AND i.depth=c.depth GROUP BY c.root_id),
        page AS (
            SELECT s.id AS root_id,s.started_at AS root_started_at,t.cur_id AS tip_id,
                   COALESCE(i.last_active,{recency}) AS effective_last_active,
                   COALESCE(ts.id,s.id) AS id,
                   {_CHAIN_TITLE} AS title,
                   s.user_id AS user_id,
                   s.source AS source,
                   s.created_source AS created_source,
                   COALESCE(ts.model,s.model) AS model,
                   s.pinned AS pinned,
                   s.archived AS archived,
                   s.hidden AS hidden,
                   COALESCE(ts.message_count,s.message_count) AS message_count,
                   s.started_at AS started_at,
                   COALESCE(ts.end_reason,s.end_reason) AS end_reason,
                   s.parent_session_id AS parent_session_id,
                   s.model_config AS model_config,
                   COALESCE({tip_recency},{recency}) AS last_active
            FROM sessions s
            LEFT JOIN info i ON i.root_id=s.id
            LEFT JOIN top t ON t.root_id=s.id
            LEFT JOIN sessions ts ON ts.id=t.cur_id
            WHERE s.user_id=? AND {' AND '.join(where)} AND s.user_id=?
            ORDER BY COALESCE(i.last_active,{recency}) DESC,s.started_at DESC,s.id DESC
            LIMIT ?
        ),
        previewed AS (SELECT page.*,{preview} AS preview FROM page)"""
    page_params = [owner_stamp, owner_stamp, *params, owner_stamp, limit]
    part = _session_token_part('page', 'preview')
    order = 'page.effective_last_active DESC,page.root_started_at DESC,page.root_id DESC'
    if token_only:
        inner = f'SELECT {part} AS token_part,0 AS children FROM previewed page ORDER BY {order}'
        return (f'WITH RECURSIVE {body}, ordered AS ({inner}) '
                'SELECT group_concat(token_part,char(30)),MAX(children) FROM ordered', page_params)
    select = (f'SELECT page.id,page.title,page.user_id,page.source,page.created_source,page.model,page.pinned,'
              f'page.archived,page.hidden,page.message_count,page.started_at,page.end_reason,page.parent_session_id,'
              f'page.model_config,page.last_active,0 AS children,page.preview,{part} AS token_part,page.root_id '
              f'FROM previewed page ORDER BY {order}')
    return f'WITH RECURSIVE {body} {select}', page_params


def _session_page_sql(owner_stamp, include_hidden, limit, token_only=False, chain=False):
    """One statement for the owner's chat/history page and, when asked, its raw change token.

    The page filters by the caller's own stamp before the limit, reads only the columns the drawer and the
    provenance checks need. A store with children walks Hermes' compression edge and surfaces each root at its
    tip; a store without one keeps the simpler direct statement.
    """
    if chain:
        return _chain_page_sql(owner_stamp, include_hidden, limit, token_only)
    from persistence.sqlite.conversation._store.sql_common import _sql_session_last_active
    where, params = _session_where(include_hidden)
    store = 'WITH store AS (SELECT EXISTS(SELECT 1 FROM sessions WHERE parent_session_id IS NOT NULL) AS children)'
    recency = _sql_session_last_active('s')
    page_columns = ('s.id,s.title,s.user_id,s.source,s.created_source,s.model,s.pinned,s.archived,s.hidden,'
                    's.message_count,s.started_at,s.end_reason,s.parent_session_id,s.model_config')
    page = (f"page AS (SELECT {page_columns},{recency} AS last_active,store.children "
            'FROM sessions s CROSS JOIN store '
            'WHERE s.user_id=? AND ' + ' AND '.join(where) +
            ' ORDER BY last_active DESC,s.started_at DESC,s.id DESC LIMIT ?)')
    page_params = [owner_stamp, *params, limit]
    preview = _preview_sql('s.id')
    previewed = f"previewed AS (SELECT page.*,{preview} AS preview FROM page JOIN sessions s ON s.id=page.id)"
    if token_only:
        part = _session_token_part('page', 'preview')
        inner = (f'SELECT {part} AS token_part,page.children FROM previewed page '
                 'ORDER BY page.last_active DESC,page.started_at DESC,page.id DESC')
        statement = (store + ',' + page + ',' + previewed +
                     f',ordered AS ({inner}) SELECT group_concat(token_part,char(30)),MAX(children) FROM ordered')
        return statement, page_params
    part = _session_token_part('page', 'preview')
    select = (f'SELECT page.id,page.title,page.user_id,page.source,page.created_source,page.model,page.pinned,page.archived,page.hidden,'
              f'page.message_count,page.started_at,page.end_reason,page.parent_session_id,page.model_config,page.last_active,page.children,'
              f'page.preview,{part} AS token_part,NULL AS lineage_root FROM previewed page '
              'ORDER BY page.last_active DESC,page.started_at DESC,page.id DESC')
    return store + ',' + page + ',' + previewed + ' ' + select, page_params


def _session_rows(found, profile):
    """The drawer rows and token parts from the direct statement's fixed column order."""
    from persistence.sqlite._state.common import _shape_preview
    rows, parts = [], []
    for row in found:
        sid, title, user_id, source, created, model = row[0], row[1] or '', row[2], row[3] or '', row[4] or '', row[5] or ''
        rows.append({'id': sid, 'title': title, 'preview': _shape_preview(row[16] or ''),
                     'started_at': row[10] or 0, 'message_count': row[9] or 0, 'source': source,
                     '_lineage_root_id': row[18] if len(row) > 18 else None,
                     'created_source': created, 'model': model,
                     'pinned': bool(row[6]), 'archived': bool(row[7]), 'hidden': bool(row[8]),
                     'last_active': row[14] or row[10] or 0, 'stored_session_id': sid, 'profile': profile,
                     'user_id': user_id})
        parts.append(row[17] or '')
    return rows, parts


def _principal_stamps(owner, provider, principal):
    return tuple(dict.fromkeys((provider + ':' + owner, principal, execution_subject(owner, provider, principal),
                                session_store().CRON_PRINCIPAL_ID)))


def _principal_stamps_sql(include_hidden, stamps, chain=False):
    """Every candidate stamp in Hermes' order, without previews or the rest of the store's recency scan."""
    from persistence.sqlite.conversation._store.sql_common import _sql_session_last_active
    where, params = _session_where(include_hidden)
    recency = _sql_session_last_active('s')
    marks = ','.join('?' * len(stamps))
    if not chain:
        from persistence.sqlite.conversation._store.sql_common import _LISTABLE_CHILD_SQL
        statement = ('WITH store AS (SELECT 1 AS children) '
                     'SELECT s.id,s.id,s.user_id,s.model_config,s.title FROM sessions s CROSS JOIN store '
                     f'WHERE s.user_id IN ({marks}) AND ' + ' AND '.join(where + [_LISTABLE_CHILD_SQL]) +
                     f' ORDER BY {recency} DESC,s.started_at DESC,s.id DESC')
        return statement, list(stamps) + params
    from persistence.sqlite.conversation._store.sql_common import (
        _LISTABLE_CHILD_SQL, _sql_session_last_active_by_id)
    by_id = _sql_session_last_active_by_id('c.cur_id')
    statement = f"""WITH RECURSIVE
        chain(root_id,cur_id,depth) AS (
            SELECT seed.id,seed.id,0 FROM sessions seed
            WHERE seed.user_id IN ({marks}) AND EXISTS(SELECT 1 FROM sessions c WHERE c.parent_session_id=seed.id)
            UNION ALL
            SELECT c.root_id,child.id,c.depth+1
            FROM chain c
            JOIN sessions parent ON parent.id=c.cur_id
            JOIN sessions child ON child.parent_session_id=c.cur_id
            WHERE c.depth<1000 AND child.user_id=parent.user_id AND {_child_filter()}
        ),
        info AS (SELECT c.root_id,MAX(c.depth) AS depth,MAX({by_id}) AS last_active FROM chain c GROUP BY c.root_id),
        top AS (SELECT c.root_id,MAX(c.cur_id) AS cur_id FROM chain c JOIN info i
                ON i.root_id=c.root_id AND i.depth=c.depth GROUP BY c.root_id)
        SELECT s.id,COALESCE(ts.id,s.id),s.user_id,s.model_config,{_CHAIN_TITLE}
        FROM sessions s
        LEFT JOIN info i ON i.root_id=s.id
        LEFT JOIN top t ON t.root_id=s.id
        LEFT JOIN sessions ts ON ts.id=t.cur_id
        WHERE s.user_id IN ({marks}) AND {' AND '.join(where + [_LISTABLE_CHILD_SQL])}
        ORDER BY COALESCE(i.last_active,{recency}) DESC,s.started_at DESC,s.id DESC"""
    return statement, [*stamps, *stamps, *params]


def _principal_page(owner, provider, profile, include_hidden, limit, principal):
    """The caller's newest ``limit`` owned rows: ``(root-tip pairs, titles)`` or None.

    The old release read could answer a short page while older rows of the caller's sat beyond its window. Root's
    rule (10 Dec) is that a page is complete: every human-facing row is considered, ownership is decided once, and
    the first ``limit`` owned ids are the page. An empty or short page is only answered when the store ends.
    """
    candidates = _principal_stamps(owner, provider, principal)
    with profile_db({'profile': profile}) as db:
        if not isinstance(db, session_store().StoreSessions): return None
        chain = _store_has_children(db)
        statement, params = _principal_stamps_sql(include_hidden, candidates, chain)
        found = _store_sql(db, statement, params)
    if found is None: return None
    if any('_reset_from' in (row[3] or '') for row in found): return None
    owned = page_owned(owner, provider, profile, {row[0]: row[2] for row in found}, principal)
    kept = [row for row in found if row[0] in owned][:limit]
    return [(row[0],row[1]) for row in kept], [row[4] or '' for row in kept]


def _principal_rows_sql(include_hidden, pairs, titles=None):
    """The page and its cheap token use the same root columns and display at the same tip."""
    from persistence.sqlite.conversation._store.sql_common import _sql_session_last_active
    where, params = _session_where(include_hidden)
    recency = _sql_session_last_active('tip')
    preview = _preview_sql('tip.id')
    part = _session_token_part('page', 'preview', 'raw_title')
    values = json.dumps([(*pair, titles[i] if titles is not None else None) for i,pair in enumerate(pairs)])
    statement = (f"WITH page AS (SELECT je.key AS ord,tip.id,s.id AS root_id,tip.title AS raw_title,"
                 f"COALESCE(json_extract(je.value,'$[2]'),tip.title) AS title,"
                 f"s.user_id,s.source,s.created_source,COALESCE(tip.model,s.model) AS model,s.pinned,"
                 f"s.archived,s.hidden,tip.message_count,s.started_at,tip.end_reason,s.parent_session_id,"
                 f"s.model_config,{recency} AS last_active,{preview} AS preview "
                 f"FROM json_each(?) je JOIN sessions s ON s.id=json_extract(je.value,'$[0]') "
                 f"JOIN sessions tip ON tip.id=json_extract(je.value,'$[1]') AND tip.user_id=s.user_id "
                 f"WHERE " + ' AND '.join(where) + ') ')
    if titles is None:
        return (statement + f'SELECT group_concat(token_part,char(30)) FROM (SELECT {part} AS token_part '
                'FROM page ORDER BY page.ord)'), [values, *params]
    return (statement + 'SELECT page.id,page.title,page.user_id,page.source,page.created_source,page.model,page.pinned,'
            'page.archived,page.hidden,page.message_count,page.started_at,page.end_reason,page.parent_session_id,'
            f'page.model_config,page.last_active,0 AS children,page.preview,{part} AS token_part,NULLIF(page.root_id,page.id) '
            'FROM page ORDER BY page.ord'), [values, *params]


def _fresh_session_rows(owner, provider, profile, include_hidden, limit, principal=None):
    """The direct page and its token parts, or None where the fast shape cannot prove the release answer."""
    if principal is not None:
        return _fresh_principal_rows(owner, provider, profile, include_hidden, limit, principal)
    try:
        store = session_store()
        if not session_store_ready(profile): return None
        with profile_db({'profile': profile}) as db:
            if not isinstance(db, store.StoreSessions): return None
            chain = _store_has_children(db)
            statement, params = _session_page_sql(provider + ':' + owner, include_hidden, limit, chain=chain)
            found = _store_sql(db, statement, params)
            if found is None: return None
        if any('_reset_from' in (row[13] or '') for row in found): return None
        rows, parts = _session_rows(found, profile)
        cacheable = not include_hidden
        return rows, (_fresh_token(parts) if cacheable else None), cacheable
    except Exception:
        logging.getLogger(__name__).debug('Beacon direct chat list refused this store', exc_info=True)
        return None


def _fresh_principal_rows(owner, provider, profile, include_hidden, limit, principal):
    """The caller's own complete page: every human-facing row considered, then one read for the kept ids."""
    try:
        store = session_store()
        if not session_store_ready(profile): return None
        page = _principal_page(owner, provider, profile, include_hidden, limit, principal)
        if page is None: return None
        pairs, titles = page
        cacheable = not include_hidden
        if not pairs:
            token = _principal_page_token(profile, owner, provider, principal, [], [])
            return [], token, cacheable
        statement, params = _principal_rows_sql(include_hidden, pairs, titles)
        with profile_db({'profile': profile}) as db:
            if not isinstance(db, store.StoreSessions): return None
            found = _store_sql(db, statement, params)
        if found is None or len(found) != len(pairs): return None
        rows, parts = _session_rows(found, profile)
        token = _principal_page_token(profile, owner, provider, principal, pairs, parts)
        return rows, (token if cacheable else None), cacheable
    except Exception:
        logging.getLogger(__name__).debug('Beacon direct principal list refused this store', exc_info=True)
        return None


def fresh_listing(profile, include_hidden, limit, owner_stamp):
    """The owner's full direct page, or None where this store generation cannot answer it."""
    provider, _, owner = owner_stamp.partition(':')
    if not owner or not provider: return None
    return _fresh_session_rows(owner, provider, profile, include_hidden, limit, None)


def fresh_principal_page(owner, provider, profile, include_hidden, limit, principal):
    """The release branch's principal page from the direct statement, with its change token when safe."""
    return _fresh_session_rows(owner, provider, profile, include_hidden, limit, principal)


def _binding_version():
    """The plugin's own monotonic counter over bindings and prior calls, or None when it cannot be read."""
    mobile = sys.modules.get('beacon_mobile')
    if mobile is None: return None
    try: return mobile.bindings_version()
    except Exception:
        return None


def _principal_pool_digest(profile, ids, stamps):
    """A raw-column digest of every candidate row outside the page: what could enter or reorder it."""
    try:
        marks = ','.join('?' * len(stamps))
        fields = ("s.id", "COALESCE(s.user_id,'')", "COALESCE(s.title,'')", "COALESCE(s.message_count,0)",
                  "COALESCE(s.source,'')", "COALESCE(s.created_source,'')", "COALESCE(s.model,'')",
                  "COALESCE(s.pinned,0)", "COALESCE(s.archived,0)", "COALESCE(s.hidden,0)",
                  "COALESCE(s.started_at,0)", "COALESCE(s.last_activity_at,0)",
                  "COALESCE(s.parent_session_id,'')", "COALESCE(s.end_reason,'')",
                  "COALESCE(json_extract(s.model_config,'$._delegate_from'),'')",
                  "COALESCE(json_extract(s.model_config,'$._reset_from'),'')",
                  "COALESCE(json_extract(s.model_config,'$._branched_from'),'')",
                  "COALESCE(json_extract(s.model_config,'$._chat_adopted'),'')")
        digest = "||char(31)||".join(fields)
        statement = (f'SELECT COUNT(*),group_concat({digest},char(30)) FROM sessions s '
                     f'WHERE s.user_id IN ({marks}) AND s.id NOT IN (SELECT value FROM json_each(?))')
        with profile_db({'profile': profile}) as db:
            found = _store_sql(db, statement, [*stamps, json.dumps(ids)])
        if not found or len(found[0]) != 2: return None
        return _fresh_token(['%s\x1f%s' % (found[0][0] or 0, found[0][1] or '')])
    except Exception:
        return None


def _principal_page_token(profile, owner, provider, principal, pairs, parts):
    """The composite principal token: the page's own fields, the candidate pool and the binding counter."""
    if isinstance(parts, (list, tuple)): parts = '\x1e'.join(parts)
    # Keep both compressed endpoints in the pool to catch changes to the continuation edge.
    pool = _principal_pool_digest(profile, [root for root,tip in pairs if root==tip], _principal_stamps(owner, provider, principal))
    version = _binding_version()
    if pool is None or version is None: return None
    return _fresh_token([json.dumps([pairs, parts, pool, str(version)], separators=(',', ':'))])


def session_token(profile, owner_stamp, include_hidden, limit, principal=None, rows=None):
    """The cheap per-caller change token, or None where the direct read cannot prove it.

    A principal's page is answered from the cached rows: the token covers exactly the fields those rows answer,
    the raw candidate rows outside the page, and the plugin's binding counter. No completeness scan runs here.
    """
    try:
        provider, _, owner = owner_stamp.partition(':')
        if not owner or not provider or not session_store_ready(profile): return None
        if principal is not None:
            if rows is None: return None
            pairs = [(row.get('_lineage_root_id') or row['id'],row['id']) for row in rows]
            statement, params = _principal_rows_sql(include_hidden, pairs)
            with profile_db({'profile': profile}) as db:
                found = _store_sql(db, statement, params)
            if found is None or len(found) != 1: return None
            parts = [found[0][0] or '']
            return _principal_page_token(profile, owner, provider, principal, pairs, parts)
        with profile_db({'profile': profile}) as db:
            chain = _store_has_children(db)
            statement, params = _session_page_sql(owner_stamp, include_hidden, limit, token_only=True, chain=chain)
            found = _store_sql(db, statement, params)
        if not found: return None
        row = found[0]
        return _fresh_token([row[0]] if row[0] is not None else [])
    except Exception:
        return None


def listing_rows(profile, include_hidden, limit, owner_stamp):
    """One profile's chat listing read straight from its store, or None where this store generation has no such read.

    The RPC (``session.list``) is the same read, but on a live dashboard it waits on the gateway: measured on the demo,
    0.9-1.2 s per call against 96 ms for Hermes' own ``/api/sessions``. Reading the store the way that route does costs
    tens of milliseconds. The statement takes no owner filter (``SessionQuery`` carries no ``user_id``), so a store
    shared by several identities answers its newest rows first and they may all be somebody else's: every row carries
    its own stamp, ownership is applied here, and a window filled with other stamps is re-read whole rather than
    leaving this owner's older chats out. Deny-listed sources are filtered exactly as Hermes filters them; delegate
    runs stay out (``include_subagents`` is off unless a profile config asks, and this read never asks).
    """
    try:
        if profile_store(profile) is None: return None
        from persistence.conversation.sessions import INTERNAL_LISTING_SOURCES, SessionOrder, SessionQuery, SessionWindow
        store = session_store()
        denied = {name.strip().lower() for name in INTERNAL_LISTING_SOURCES}

        def owned(window):
            entries = db.store.sessions.list_sessions(SessionQuery(order=SessionOrder.LAST_ACTIVE, include_hidden=include_hidden),
                                                      window, compact_rows=True)
            rows = [entry.as_list_row() for entry in entries]
            return [_list_row(row) for row in rows
                    if (row.get('source') or '').strip().lower() not in denied and row.get('user_id') == owner_stamp], len(rows)

        # The dashboard's own open handle (``server._profile_db``), never a fresh reader: opening a read-only handle
        # beside a live writer waits on it, measured at ~0.9 s per call on the demo, where the shared handle is ~30 ms.
        with profile_db({'profile': profile}) as db:
            if not isinstance(db, store.StoreSessions): return None  # an older store: its own listing API differs
            window = max(limit * 2, 200)
            rows, read = owned(SessionWindow(limit=window))
            if len(rows) < limit and read == window: rows = owned(SessionWindow(limit=None))[0]
            return rows[:limit], _facts(_store_sql(db, SLICE_FACTS_SQL))
    except Exception:
        return None


# What a saved slice was read at: the rows in the store, the newest rowid, and the newest activity. A row landing, a
# chat getting newer, or a delete moves one of them; a foreign identity's write moves them without touching this
# owner's chats, which is why the slice is questioned per chat and not re-read whole.
SLICE_FACTS_SQL = 'SELECT COUNT(*),MAX(rowid),MAX(COALESCE(last_activity_at,started_at)) FROM sessions'
SLICE_CHILDREN_SQL = 'SELECT 1 FROM sessions WHERE parent_session_id IS NOT NULL LIMIT 1'
SLICE_LANDED_SQL = ('SELECT id,user_id FROM sessions WHERE COALESCE(last_activity_at,started_at) > ? '
                    'ORDER BY COALESCE(last_activity_at,started_at) DESC LIMIT 400')
SLICE_STAMPS_SQL = ('SELECT s.id,s.user_id,s.source,s.created_source,s.title,s.model,s.pinned,s.archived,s.hidden,'
                    's.message_count,s.last_activity_at,s.started_at,'
                    '(SELECT MAX(m.timestamp) FROM messages m INDEXED BY idx_messages_session WHERE m.session_id=s.id) AS newest '
                    'FROM sessions s WHERE s.id IN (%s)')
SLICE_IDS = 400  # one statement per this many cached chats, inside SQLite's bound-parameter ceiling


def _store_sql(db, statement, params=()):
    """One statement on the store's own connection, never a second reader (see ``listing_rows``). None when this
    Hermes hands out no connection Beacon may run it on, which every caller reads as 'cannot tell'."""
    inner = getattr(getattr(getattr(db, 'store', None), 'sessions', None), '_store', None)
    holder = inner.holder() if inner is not None and hasattr(inner, 'holder') else None
    if holder is not None and hasattr(holder, '_read_all'): return holder._read_all(statement, list(params))
    reader = getattr(db, '_read_ctx', None)
    if reader is None: return None
    with reader() as conn: return conn.execute(statement, tuple(params)).fetchall()


def _facts(found):
    """The three facts from one ``SLICE_FACTS_SQL`` answer, or None."""
    if not found or len(found[0]) < 3: return None
    count, newest, activity = found[0][0], found[0][1], found[0][2]
    return int(count or 0), int(newest or 0), float(activity or 0.0)


def slice_changed(profile, rows, owner_stamp, facts):
    """Whether anything a saved slice shows has moved since it was read at ``facts``: False only when it provably has not.

    A chat's place in the drawer follows its newest activity, and a row lands at the top, so the slice is re-read when
    a row landed or left, when one of its own chats moved, or when the store carries continuation children (a chain
    makes a chat's place depend on its tip, which no cached row can follow). Every refusal answers True: the caller
    then reads the profile the long way, and the one outcome this read may not produce is a row short.
    """
    ids = [row.get('id') for row in rows or [] if isinstance(row.get('id'), str) and row.get('id')]
    if not ids or not facts: return True
    try:
        if profile_store(profile) is None: return True
        store = session_store()
        with profile_db({'profile': profile}) as db:
            if not isinstance(db, store.StoreSessions): return True
            if _store_sql(db, SLICE_CHILDREN_SQL): return True
            found = _store_sql(db, SLICE_FACTS_SQL)
            now = _facts(found)
            if now is None: return True
            if now != tuple(facts):
                # Only a row that LANDED can join a slice it is not in; one that merely got newer is already on it
                # (a chat of somebody else's moving must cost this owner nothing — that is the whole crowded case).
                landed = _store_sql(db, SLICE_LANDED_SQL, (facts[2],)) or []
                if any(stamp[1] == owner_stamp for stamp in landed): return True
                rows_in = now[0] - facts[0]
                if rows_in > 0 and len(landed) != rows_in: return True  # a row landed below the newest activity: cannot tell
                if rows_in < 0 and landed: return True                  # a landing beside a departure: cannot tell
            stamps = {}
            for start in range(0, len(ids), SLICE_IDS):
                for stamp in _store_sql(db, SLICE_STAMPS_SQL % ','.join('?' * len(ids[start:start + SLICE_IDS])),
                                        ids[start:start + SLICE_IDS]) or []:
                    stamps[stamp[0]] = stamp
            if len(stamps) != len(ids): return True  # a chat left the store
            return any(_slice_row_moved(row, stamps[row['id']], owner_stamp) for row in rows if row.get('id') in stamps)
    except Exception:
        return True


def _slice_row_moved(row, stamp, owner_stamp):
    """Whether one cached row still matches the store's own: its owner, the columns the drawer shows, and its recency
    (a message newer than the rate-limited activity heartbeat is a move too)."""
    values = [value for value in (stamp[12], stamp[10], stamp[11]) if isinstance(value, (int, float))]
    if not values: return True
    try:
        return (stamp[1] != owner_stamp
                or (stamp[2] or '') != (row.get('source') or '')
                or (stamp[3] or '') != (row.get('created_source') or '')
                or (stamp[4] or '') != (row.get('title') or '')
                or (stamp[5] or '') != (row.get('model') or '')
                or bool(stamp[6]) != bool(row.get('pinned'))
                or bool(stamp[7]) != bool(row.get('archived'))
                or bool(stamp[8]) != bool(row.get('hidden'))
                or int(stamp[9] or 0) != int(row.get('message_count') or 0)
                or abs(max(values) - float(row.get('last_active') or 0.0)) > 1e-6)
    except (TypeError, ValueError):
        return True


def page_owned(owner, provider, profile, stamps, principal):
    """Which of a page's chats ``owns_row`` accepts, decided per stamp instead of per chat.

    The owner's label and the caller's own principal need no lookup. Host and cron stamps consult Beacon's
    bindings once for the whole page; only a host-stamped chat with no recorded binding takes the
    per-chat rule itself, which is where a prior call's provenance lives. Same rule, same refusals, one page.
    """
    label = provider + ':' + owner
    owned = {sid for sid, stamp in stamps.items() if stamp in (label, principal)}
    if len(owned) == len(stamps): return owned
    # The execution subject is one signed parse; computing it per row cost ~0.06 ms x 197 on the demo's page.
    execution = execution_subject(owner, provider, principal)
    bound_stamps = (execution, session_store().CRON_PRINCIPAL_ID)
    candidates = {sid: stamp for sid, stamp in stamps.items() if sid not in owned and stamp in bound_stamps}
    if not candidates: return owned
    mobile = sys.modules.get('beacon_mobile')
    if mobile is None: return owned
    bindings = mobile.native_conversations(owner, provider, profile, profile_fingerprint(profile), list(candidates), principal)
    for sid, stamp in candidates.items():
        if _binding_owns_stamp((bindings or {}).get(sid),stamp,principal,label): owned.add(sid)
    rest = {sid: stamp for sid, stamp in candidates.items() if sid not in owned and stamp == execution}
    if not rest: return owned
    # A prior call is the one provenance rule that needs more than a binding row: only a chat that has one can reach it.
    calls = mobile.prior_calls(owner, profile, list(rest), principal)
    for sid, stamp in rest.items():
        if calls.get(sid) and owns_row(owner, provider, profile, sid, {'user_id': stamp}, principal): owned.add(sid)
    return owned


def principal_rows(owner, provider, profile, include_hidden, limit, principal):
    """One page of the store's own listing, kept to the chats ``owns_row`` accepts for this caller, or None.

    Same page as the RPC (``session.list``): the store's newest ``max(limit*2, 200)`` human-facing rows, cut to
    ``limit`` and then filtered, which is what the release branch answers a signed-in dashboard session — but read
    the way Hermes' own ``/api/sessions`` reads it, because the RPC waits on the gateway (0.9-1.2 s per call on the
    demo, most of that caller's 1.1-2.4 s). Ownership is applied to the page's own stamps at once (``page_owned``),
    so a page costs one listing and one binding lookup instead of a store read per row.
    """
    try:
        if profile_store(profile) is None: return None
        from persistence.conversation.sessions import INTERNAL_LISTING_SOURCES, SessionOrder, SessionQuery, SessionWindow
        store = session_store()
        denied = {name.strip().lower() for name in INTERNAL_LISTING_SOURCES}
        with profile_db({'profile': profile}) as db:
            if not isinstance(db, store.StoreSessions): return None
            entries = db.store.sessions.list_sessions(SessionQuery(order=SessionOrder.LAST_ACTIVE, include_hidden=include_hidden),
                                                     SessionWindow(limit=max(limit * 2, 200)), compact_rows=True)
            rows = [entry.as_list_row() for entry in entries]
            page = [row for row in rows if (row.get('source') or '').strip().lower() not in denied][:limit]
            owned = page_owned(owner, provider, profile, {row.get('_lineage_root_id') or row['id']: row.get('user_id') for row in page}, principal)
            return [_list_row(row) for row in page if (row.get('_lineage_root_id') or row['id']) in owned]
    except Exception:
        return None


# A row is a person's or the assistant's words only when Hermes typed it as none of its own lines, saved typed or not.
SPOKEN_DISPLAY_KINDS = ('', 'steer', 'skill_invocation', 'content_refused', 'cron_delivery')
HERMES_LINE_PREFIXES = ('[System:', '[System note', '[IMPORTANT: Background', '[Your active task list',
                        '[Planning state preserved', '[ASYNC DELEGATION', '[OUT-OF-BAND', '[Runtime note:', '[SYSTEM]', 'Cronjob Response:')

# What of a stored row says whose words it holds, and that its session is no helper: one can carry its parent's source, so its marks count too.
SPOKEN_COLUMNS = 'm.role,m.display_kind,m.content,m.display_metadata,m._compressed_summary'
NOT_A_HELPER = "INSTR(COALESCE(s.model_config,''),'_delegate_from')=0 AND COALESCE(s.created_source,'')<>'subagent'"


# What tells a messenger chat several people share.
MESSENGER_FACTS = ('source', 'chat_id', 'chat_type', 'thread_id', 'session_key')


def _row_text(content):
    """A stored row's words: the plain string, or the text parts of a turn saved as a list (a photo with its prompt)."""
    content = str(content or '')
    if not content.startswith('\x00json:'): return content
    try: parts = json.loads(content[6:])
    except ValueError: return content
    return '\n'.join(p['text'] for p in parts if isinstance(p, dict) and isinstance(p.get('text'), str)) if isinstance(parts, list) else ''


_FINAL_LOOP_MARKER = re.compile(r'(?im)^[^\S\r\n]*LOOP_COMPLETE\s*[.!]?\s*\Z')


def visible_reply_words(text):
    return _FINAL_LOOP_MARKER.sub('', text)


def _spoken_words(role, kind, content, metadata, summary):
    """The kind and the words of a stored row as Hermes' own chat shows them, or None when Hermes wrote it as one of its own lines."""
    from session_rules.turns import project_compaction_message_for_display, steer_marker_text
    metadata = json.loads(metadata or '{}')
    shown = project_compaction_message_for_display({'role': role, 'content': _row_text(content), 'display_kind': kind,
                                                    'display_metadata': metadata, '_compressed_summary': bool(summary)})
    if shown is None: return None
    kind, text = shown.get('display_kind') or '', shown['content']
    # With a photo Hermes saves the turn's context behind his words in the same row, and the words alone as its "typed_ask".
    typed = metadata.get('typed_ask') if role == 'user' and isinstance(metadata, dict) else None
    if isinstance(typed, str) and typed.strip() and text.startswith(typed): text = typed
    if kind == 'steer': text = steer_marker_text(text) or text
    if role == 'assistant': text = visible_reply_words(text)
    return (kind, text) if kind in SPOKEN_DISPLAY_KINDS and not text.lstrip().startswith(HERMES_LINE_PREFIXES) else None


def _shown_cut(snippet, text, query):
    """Hermes' cut of a row. Its index also covers what the chat does not show, as tool calls and the wording around a correction: a cut
    from those gives way to one of the row's own words around a found word, and to None when no found word stands in them."""
    found = re.findall(r'>>>(.*?)<<<', snippet, re.S)
    if found and snippet.replace('>>>', '').replace('<<<', '').removeprefix('...').removesuffix('...') in text: return snippet
    for word in found or re.findall(r'\w+', query):
        at = re.search(re.escape(word), text, re.I)
        if at:
            begin, end = max(0, at.start() - 60), at.end() + 140
            return f"{'...' if begin else ''}{text[begin:at.start()]}>>>{at.group()}<<<{text[at.end():end]}{'...' if len(text) > end else ''}"
    return None


# How many hits of one chat are shown, so a page of them reaches many chats.
PER_CHAT = 3


def search_messages(profile, query, limit, sources=None, exclude_sources=(), archived=False):
    """The words said in the profile's chats that hold ``query``, best first and at most PER_CHAT of a chat; never those of a private chat or of
    a helper. The reach is Hermes' own search: only the dashboard's verified owner gets here. LookupError when private chats cannot be told apart."""
    if not query.strip() or profile_store(profile) is None: return []
    from persistence.conversation.sessions import INTERNAL_LISTING_SOURCES
    # Part of a word finds it, by the rule of Hermes' own search route; a single letter would find nearly every message, and slowly.
    starts = ' '.join(word if len(word) == 1 or word.startswith('"') or word.endswith('*') else word + '*' for word in re.findall(r'"[^"]*"|\S+', query))
    with profile_db({'profile': profile}) as db:
        if db is None: raise LookupError('The conversation store is unavailable.')
        # A helper's first row is the asking chat's own words, private ones too, and Hermes names no chat on it.
        hidden = {*INTERNAL_LISTING_SOURCES, 'subagent', *(exclude_sources or ())}
        results, chats, lines = {}, {}, {}
        # Hermes cuts before anything is dropped here, and one long chat can fill its cut: a second look reaches the others.
        # shortcut: one look more, so a chat with a thousand better hits still hides the rest.
        for past, more in ((0, 200), (200, 800)):
            found = db.store.search.search_messages(starts, source_filter=sources, exclude_sources=sorted(hidden), role_filter=['user', 'assistant'],
                                                   limit=more, offset=past, fields=('id', 'session_id', 'role', 'snippet', 'timestamp', 'source'))
            private = sys.modules['beacon_activity'].private_chats(sys.modules[__name__], profile, list({hit.session_id for hit in found}))
            if private is None: raise LookupError('Private chats cannot be told apart on this Hermes.')
            hits = [hit for hit in found if hit.session_id not in private]
            rows = _store_sql(db, f"SELECT m.id,m.message_uid,{SPOKEN_COLUMNS} FROM messages m JOIN sessions s ON s.id=m.session_id "
                                  f"WHERE m.id IN ({','.join('?' * len(hits))}) AND {NOT_A_HELPER}", [hit.message_id for hit in hits])
            if rows is None: raise LookupError('Notes and helpers cannot be told apart on this Hermes.')
            spoken = {number: (uid, *said) for number, uid, *row in rows if (said := _spoken_words(*row))}
            for hit in hits:
                if hit.message_id not in spoken: continue
                uid, kind, text = spoken[hit.message_id]
                snippet = _shown_cut(hit.snippet, text, query)
                if snippet is None: continue
                sid = hit.session_id
                if sid not in chats:
                    if len(results) == limit: continue
                    # A compacted chat goes on under a newer id: that row is the chat the phone lists and opens.
                    tip = db.resolve_resume_session_id(sid) or sid
                    row = db.get_session(tip) or {}
                    chats[sid] = (bool(row.get('archived') or row.get('hidden')), {'chat_id': tip, 'title': row.get('title') or '', 'created_source': row.get('created_source') or ''},
                                  {key: row.get(key) for key in MESSENGER_FACTS} if row.get('chat_type') else None)
                put_away, chat, messenger = chats[sid]
                if put_away != archived: continue
                # Hermes copies a compacted chat's last messages into its continuation, with their time, and repeats an unfinished request under its
                # own id: one line for them, the newest row.
                said = (chat['chat_id'], hit.role, hit.timestamp, text)
                same = lines.setdefault(said, lines.get((chat['chat_id'], uid), said) if uid else said)
                if uid: lines.setdefault((chat['chat_id'], uid), same)
                if same in results and results[same]['id'] > hit.message_id: continue
                if same not in results and (len(results) == limit or sum(kept['chat_id'] == chat['chat_id'] for kept in results.values()) == PER_CHAT): continue
                results[same] = {'id': hit.message_id, 'session_id': sid, 'role': hit.role, 'snippet': snippet, 'timestamp': hit.timestamp,
                                 'source': hit.source, 'kind': kind, **chat}
                # The phone takes Hermes' own notes off the whole owner's row, as its chat does, and names who wrote it in a shared messenger chat.
                # shortcut: a word only past 16000 characters of an owner's row is no hit on the phone; send the cut around the match if that shows.
                if hit.role == 'user': results[same].update(text=text[:16000], **({'messenger': messenger} if messenger else {}))
            if len(results) == limit or len(found) < more: break
        return list(results.values())


def messages_around(profile, message, each_side=5):
    """The stored message with the words said just before and after it in its session, oldest first; for a message the phone's own history no
    longer reaches. None when there is no such message, or it is a private chat's, a helper's or Hermes' own line."""
    if profile_store(profile) is None: return None
    from persistence.conversation.sessions import INTERNAL_LISTING_SOURCES
    with profile_db({'profile': profile}) as db:
        if db is None: raise LookupError('The conversation store is unavailable.')
        found = _store_sql(db, "SELECT m.session_id,s.source,m.display_order FROM messages m JOIN sessions s ON s.id=m.session_id "
                               f"WHERE m.id=? AND {NOT_A_HELPER}", [message])
        if found is None: raise LookupError('Helpers cannot be told apart on this Hermes.')
        if not found or found[0][1] in {*INTERNAL_LISTING_SOURCES, 'subagent'}: return None
        sid, source, place = found[0]
        # A compacted chat holds some messages twice; Hermes' own chat stands them in one place. A chat it never drew has no places yet.
        by, place = ('m.id', message) if place is None else ('m.display_order', place)
        private = sys.modules['beacon_activity'].private_chats(sys.modules[__name__], profile, [sid])
        if private is None: raise LookupError('Private chats cannot be told apart on this Hermes.')
        if sid in private: return None
        def said(side, order, count):
            # shortcut: tool calls and Hermes' own lines are left out after this cut; a long run of them shortens that side.
            rows = _store_sql(db, f"SELECT m.id,m.timestamp,{by},{SPOKEN_COLUMNS} FROM messages m WHERE m.session_id=? AND m.role IN ('user','assistant') "
                                  f"AND (m.active=1 OR m.compacted=1) AND {by}{side}? ORDER BY {by} {order},m.id=? DESC,m.active DESC,m.id DESC LIMIT 60", [sid, place, message])
            shown = {}
            for number, at, stands, *row in rows: shown.setdefault(stands, (number, at, row[0], _spoken_words(*row)))
            return [{'id': number, 'role': role, 'display_kind': said[0], 'content': said[1][:16000], 'timestamp': at}
                    for number, at, role, said in shown.values() if said and said[1].strip()][:count]
        before = said('<=', 'DESC', each_side + 1)
        if not before or before[0]['id'] != message: return None
        tip = db.resolve_resume_session_id(sid) or sid
        chat = db.get_session(tip) or {}
        return {'chat_id': tip, 'title': chat.get('title') or '', 'source': chat.get('source') or source, 'messages': before[::-1] + said('>', 'ASC', each_side),
                **({'messenger': {key: chat.get(key) for key in MESSENGER_FACTS}} if chat.get('chat_type') else {})}


def conversation_list(owner, provider, profile, archived=False,principal=None,limit=200):
    """The phone must not offer profile-wide rows that its call/read authority cannot open."""
    limit = 200 if not isinstance(limit, int) or limit < 1 else min(limit, 200)
    result = None
    # A call's own principal may consult its binding per row, and an older store has no listing read: both keep the RPC.
    def read(hidden):
        """This caller's rows, the facts they were read at, and the direct read's cheap token."""
        if principal is not None:
            fresh = fresh_principal_page(owner, provider, profile, hidden, limit, principal)
            if fresh is not None: return fresh[0], None, fresh[1], fresh[2]
            return principal_rows(owner, provider, profile, hidden, limit, principal), None, None, False
        fresh = fresh_listing(profile, hidden, limit, provider + ':' + owner)
        if fresh is not None: return fresh[0], None, fresh[1], fresh[2]
        found = listing_rows(profile, hidden, limit, provider + ':' + owner)
        return (found[0], found[1], None, False) if found else (None, None, None, False)
    found = read(archived)
    rows, read_facts, read_token, cacheable = found if found else (None, None, None, False)
    if rows is None:
        args=(principal,) if principal else ()
        result = rpc(owner, provider, 'session.list', {'profile': profile, 'limit': limit, 'include_hidden': archived},*args)
        rows = result.get('sessions', [])
    visible = set()
    if archived:
        if result is None:
            visible = {row.get('id') for row in ((read(False) or (None, None, None, False))[0] or [])}
        else:
            current = rpc(owner, provider, 'session.list', {'profile': profile, 'limit': limit, 'include_hidden': False},*args)
            visible = {row.get('id') for row in current.get('sessions', [])}
    listed = []
    for item in rows:
        if archived and item.get('id') in visible: continue
        listed.append((item.get('stored_session_id') or item.get('resolved_id') or item.get('id'), item))
    selected = []
    seen = set()
    if result is None:
        # The store read answered this caller's own rows, each already carrying every column the drawer shows, so a
        # rename, a pin, an archive or a model change is a visible change and moves the read's tag.
        for sid, item in listed:
            if not isinstance(sid, str) or sid in seen: continue
            seen.add(sid)
            shown = {name: value for name, value in item.items() if name != 'user_id'}
            selected.append(dict(shown, id=sid, stored_session_id=sid, profile=profile))
        # The token is over every returned field, so a later read can answer 304 without building these rows.
        return dict(sessions=selected, store_facts=read_facts, store_token=read_token if cacheable else None)
    # The RPC page is profile-wide, so ownership is proved in one statement for the whole page (no dashboard handle
    # needed); a call's own lookup keeps the per-row check, which may consult its binding.
    facts = session_facts(profile, [sid for sid, _ in listed]) if principal is None else None
    if facts is not None:
        for sid, item in listed:
            fact = facts.get(sid) if isinstance(sid, str) else None
            if not fact or fact['user_id'] != provider + ':' + owner or sid in seen: continue
            seen.add(sid)
            shown = {name: value for name, value in fact.items()
                     if name not in ('user_id', 'created_source', 'last_active') and value is not None}
            selected.append(dict(item, **shown, id=sid, stored_session_id=sid, profile=profile,
                                 created_source=fact.get('created_source') or item.get('created_source'),
                                 last_active=fact['last_active'] or item.get('started_at') or 0))
        return dict(result, sessions=selected)
    with profile_db({'profile': profile}) as db:
        if db is None: raise RuntimeError('Native conversation store unavailable')
        for sid, item in listed:
            row = db.get_session(sid) if isinstance(sid, str) else None
            if not owns_row(owner,provider,profile,sid,row,principal,db) or sid in seen: continue
            seen.add(sid)
            selected.append(dict(item, id=sid, stored_session_id=sid, profile=profile,
                                 created_source=row.get('created_source') or item.get('created_source')))
    return dict(result, sessions=selected)

THREAD_SOURCES = ('android_thread', 'phone')  # the app's Threads lane: Beacon threads and Relay threads
# Hermes' session authority creates a chat only under one of its own surfaces (gateway/session_policy.py SURFACES), so a thread made on one
# cannot carry the `android_thread` source. The plugin keeps that marker itself, in its own store, and never writes Hermes' source column.
THREAD_MARKS_DDL = 'CREATE TABLE IF NOT EXISTS thread_marks(owner TEXT NOT NULL,profile TEXT NOT NULL,session TEXT NOT NULL,created REAL NOT NULL,PRIMARY KEY(owner,profile,session))'


def mark_thread(owner, profile, stored):
    """Remember that the owner's chat `stored` is a thread. Idempotent; the caller has verified that the owner holds the chat."""
    mobile = sys.modules['beacon_mobile']
    with mobile.LOCK, mobile.connect() as conn:
        conn.execute(THREAD_MARKS_DDL)
        conn.execute('INSERT OR IGNORE INTO thread_marks(owner,profile,session,created) VALUES(?,?,?,?)', (owner, profile, stored, time.time()))


def _thread_mark_ids(owner, profile):
    """The chats the owner marked as threads in this profile. A read never creates or migrates the store, so a plugin that never marked one reads none."""
    mobile = sys.modules.get('beacon_mobile')
    database = mobile.home() / 'plugin-data' / 'beacon' / 'mobile.sqlite' if mobile else None
    if database is None or not database.is_file(): return set()
    with closing(sqlite3.connect(database.resolve().as_uri() + '?mode=ro', uri=True)) as conn:
        if not conn.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='thread_marks'").fetchone(): return set()
        return {row[0] for row in conn.execute('SELECT session FROM thread_marks WHERE owner=? AND profile=?', (owner, profile))}


def marked_threads(owner, profile, listed, marked=None):
    """The marked thread ids still in Hermes. A mark whose chat Hermes no longer holds at all (deleted) is dropped here; a chat that is only
    archived, hidden or past the list window keeps its mark."""
    marked = _thread_mark_ids(owner, profile) if marked is None else marked
    absent = marked - {row.get('id') for row in listed}
    if not absent: return marked
    gone = set()
    try:
        with profile_db({'profile': profile}) as db:
            if db is not None: gone = {sid for sid in absent if not db.get_session(sid)}
    except Exception: return marked  # a store that cannot be read says nothing about the chat; the mark waits
    if gone:
        try:
            mobile = sys.modules['beacon_mobile']
            with mobile.LOCK, mobile.connect() as conn:
                conn.executemany('DELETE FROM thread_marks WHERE owner=? AND profile=? AND session=?', [(owner, profile, sid) for sid in gone])
        except Exception: pass  # the next list drops it
    return marked - gone
# The fast thread read answers from one statement over the store's ``sessions`` table, so these are the columns it
# reads: Hermes' own filters, its own order, and the cells a thread row shows.
THREAD_COLUMNS = ('id','title','user_id','source','created_source','parent_session_id','archived','hidden',
                  'started_at','ended_at','end_reason','last_activity_at','model_config','session_key')
THREAD_PAGE = 200  # the hard ceiling on a thread page, the same one /mobile/history keeps
_THREAD_READY = {}  # profile store path -> whether its sessions table has THREAD_COLUMNS


def thread_store(profile):
    """Whether the fast thread read may answer this profile: one PRAGMA, once per store file, on the store's own handle.

    The columns are read from the store the statement will run on, so an older or newer Hermes is judged by the data it
    has. A store without one of them answers False and the thread list keeps the long read (never fewer rows); the
    answer is cached because a column set does not move under a running Hermes, and a handle of the wrong generation is
    not cached at all, since the store behind it may be reopened.
    """
    database = profile_store(profile)
    if database is None: return False
    path = str(database.resolve())
    ready = _THREAD_READY.get(path)
    if ready is not None: return ready
    try:
        store = session_store()
        with profile_db({'profile': profile}) as db:
            if not isinstance(db, store.StoreSessions): return False
            found = {row[1] for row in _store_sql(db, 'PRAGMA table_info(sessions)') or ()}
    except Exception:
        return False
    if not found: return False  # no sessions table: nothing to answer and nothing to cache
    ready = all(name in found for name in THREAD_COLUMNS)
    _THREAD_READY[path] = ready
    if not ready:
        logging.getLogger(__name__).warning('Beacon thread list reads the long way: this store has no %s',
                                            ', '.join(name for name in THREAD_COLUMNS if name not in found))
    return ready


def check_thread_store(scope):
    """Startup: name every profile whose store the fast thread read cannot answer, before a phone read needs it.

    ``scope`` answers ``(settings, profiles)`` as the watcher reads them. A profile with no store, no owner, or another
    store generation is named once and then answers the long way, which never shows fewer rows.
    """
    try:
        _, profiles = scope()
        for profile in profiles or (): thread_store(profile)
    except Exception: pass  # a check may never be a reason the plugin does not start


def thread_statement(stamps, sources, denied, marks, limit, lineage=True):
    """One thread-list statement that follows Hermes' compression continuations, hides delegate runs, and
    resolves every marked id, even when a mark is an older segment of a chain.

    The chain edge is Hermes' own: a parent ended with ``compression``, and a child that is not a branch, reset,
    delegate or tool session. A root is surfaced as its tip (Hermes' own projection), keeps the root's started_at
    for stable ordering, and takes the freshest activity in the chain. Marks are supplied as one JSON array, so
    more than 400 marks stay one statement rather than the old long-read refusal. Marked rows come first; source
    rows fill the caller's remaining window. Every unknown schema or JSON shape raises to the caller, which keeps
    the release-branch read.
    """
    from persistence.sqlite.conversation._store.sql_common import _LISTABLE_CHILD_SQL, _sql_session_last_active_by_id
    bind = lambda values: ','.join('?' * len(values))
    listable = _LISTABLE_CHILD_SQL.replace('{a}', 's')
    clauses = ['s.user_id IN (%s)' % bind(stamps), 's.archived=0', 's.hidden=0',
               "INSTR(COALESCE(s.model_config,''),'_delegate_from')=0", listable]
    params = list(stamps)
    if denied:
        clauses.append("LOWER(TRIM(COALESCE(s.source,''))) NOT IN (%s)" % bind(denied))
        params += list(denied)
    if not lineage:
        # No row in this store has a child, so the page is its roots and the recursive walk can be skipped.
        clauses[clauses.index(listable)] = 's.parent_session_id IS NULL'
        recency = _sql_session_last_active_by_id('s.id')
        marks_json = json.dumps(sorted(marks))
        sources_marks = ' OR '.join('s.%s IN (%s)' % (name, bind(sources)) for name in ('source', 'created_source'))
        statement = f"""WITH chosen AS (
            SELECT s.id,s.title,s.user_id,{recency} AS last_active,s.started_at,
                   EXISTS(SELECT 1 FROM json_each(?) m WHERE m.value=s.id) AS marked
            FROM sessions s
            WHERE {' AND '.join(clauses)} AND (({sources_marks}) OR EXISTS(SELECT 1 FROM json_each(?) m WHERE m.value=s.id))
            ORDER BY marked DESC,last_active DESC,s.started_at DESC,s.id DESC LIMIT ?)
        SELECT id,title,user_id,id AS root_id,marked FROM chosen ORDER BY last_active DESC,started_at DESC,id DESC"""
        return statement, [marks_json, *params, *sources, *sources, marks_json, limit]
    by_id = _sql_session_last_active_by_id('c.cur_id')
    statement = f"""WITH RECURSIVE
        chain(root_id,cur_id,depth) AS (
            SELECT s.id,s.id,0 FROM sessions s
            WHERE {' AND '.join(clauses)}
            UNION ALL
            SELECT c.root_id,child.id,c.depth+1
            FROM chain c
            JOIN sessions parent ON parent.id=c.cur_id
            JOIN sessions child ON child.parent_session_id=c.cur_id
            WHERE c.depth<64 AND child.user_id=parent.user_id AND {_child_filter()}
        ),
        info AS (
            SELECT c.root_id,MAX(c.depth) AS depth,MAX({by_id}) AS last_active
            FROM chain c GROUP BY c.root_id
        ),
        tip AS (
            SELECT c.root_id,c.cur_id FROM chain c JOIN info i
            ON i.root_id=c.root_id AND i.depth=c.depth
        ),
        effective AS (
            SELECT r.id AS root_id,t.cur_id AS id,COALESCE(ts.title,r.title) AS title,r.source,
                   r.created_source,r.user_id,r.started_at,i.last_active,
                   (EXISTS(SELECT 1 FROM json_each(?) m JOIN chain c
                           ON c.root_id=r.id AND c.cur_id=m.value)) AS marked
            FROM sessions r
            JOIN info i ON i.root_id=r.id
            JOIN tip t ON t.root_id=r.id
            JOIN sessions ts ON ts.id=t.cur_id
            WHERE {' OR '.join('r.%s IN (%s)' % (name, bind(sources)) for name in ('source', 'created_source'))}
               OR EXISTS(SELECT 1 FROM json_each(?) m JOIN chain c
                         ON c.root_id=r.id AND c.cur_id=m.value)
        ),
        chosen AS (
            SELECT * FROM effective
            ORDER BY marked DESC,last_active DESC,started_at DESC,root_id DESC
            LIMIT ?
        )
        SELECT id,title,user_id,root_id,marked
        FROM chosen
        ORDER BY last_active DESC,started_at DESC,root_id DESC"""
    marks_json = json.dumps(sorted(marks))
    return statement, params + [marks_json, *sources, *sources, marks_json, limit]


def thread_page(owner, provider, profile, marked, principal=None, limit=THREAD_PAGE):
    """This caller's own threads in Hermes' order, from two statements at most, or None where the store cannot prove it.

    The listing the phone used to read was profile-wide (``session.list`` carries no ``user_id`` filter), so a store
    crowded by another identity answered its newest rows first and the whole store was read to find this caller's own
    rows — 215 ms p95 at the crowded size — and a signed-in caller read the store's page instead of its own threads.
    One statement filtered by the caller's own owner stamps and Beacon's thread sources answers the page, and the
    caller's marked chats are answered by id beside it (Root, 10 Dec): a mark is taken first and a source row fills
    what is left of ``limit``, so a thread older than the newest page is still a thread. ``limit`` is the caller's own
    ask, clamped to ``THREAD_PAGE`` — the same hard ceiling ``/mobile/history`` keeps, so no
    caller can be sent an unbounded body.

    It refuses — and the caller then reads the long way — wherever Hermes' own listing could answer differently: a
    store without the columns this statement reads (``thread_store``), or a statement or JSON shape this generation
    cannot run. Continuation children, delegate runs and marks are resolved by the statement itself.
    """
    try:
        from persistence.conversation.sessions import INTERNAL_LISTING_SOURCES
        store = session_store()
        limit = THREAD_PAGE if not isinstance(limit, int) or limit < 1 else min(limit, THREAD_PAGE)
        if not thread_store(profile): return None
        stamps = (provider + ':' + owner,) if principal is None else _principal_stamps(owner, provider, principal)
        denied = sorted({name.strip().lower() for name in INTERNAL_LISTING_SOURCES})
        with profile_db({'profile': profile}) as db:
            if not isinstance(db, store.StoreSessions): return None
            lineage = bool(_store_sql(db, 'SELECT 1 FROM sessions WHERE parent_session_id IS NOT NULL LIMIT 1'))
            # Ownership decides after the statement, so a page holds the caller's own rows: the window is the
            # pattern the principal list uses, and the limit is applied once those rows are known.
            window = max(limit * 2, 200) if principal is not None else limit
            found = _store_sql(db, *thread_statement(stamps, list(THREAD_SOURCES), denied, marked, window, lineage))
            if found is None: return None
        if principal is not None:
            owned = page_owned(owner, provider, profile, {row[3]: row[2] for row in found}, principal)
            found = [row for row in found if row[3] in owned][:limit]
        return [{'id': row[0], 'title': row[1] or ''} for row in found]
    except Exception:
        logging.getLogger(__name__).debug('Beacon direct thread list refused this store', exc_info=True)
        return None
POST_KIND = 'cron_delivery'
# Hermes refuses a row while the thread's own turn runs or its context is being compressed; the post waits instead.
POST_BUSY = ('SessionTurnLeaseLostError', 'SessionCompressionInProgressError', 'TurnLeaseLost', 'CompressionInProgress')


def threads(owner, provider, profile,principal=None,limit=THREAD_PAGE):
    """The owner's open threads, newest first: the chats a scheduled job can post into. ``limit`` is the caller's own
    ask, clamped to ``THREAD_PAGE``."""
    limit = THREAD_PAGE if not isinstance(limit, int) or limit < 1 else min(limit, THREAD_PAGE)
    marked = _thread_mark_ids(owner, profile)
    page = thread_page(owner, provider, profile, marked, principal, limit)
    if page is not None:
        if page: marked_threads(owner, profile, page, marked)  # a mark whose chat Hermes no longer holds is dropped here
        return page
    rows = (conversation_list(owner,provider,profile,False,principal) if principal else
            conversation_list(owner,provider,profile))['sessions']
    marked = marked_threads(owner, profile, rows, marked)
    return [{'id': row['id'], 'title': row.get('title') or ''} for row in rows
            if row.get('source') in THREAD_SOURCES or row.get('created_source') in THREAD_SOURCES or row['id'] in marked][:limit]


def post(owner, provider, profile, stored, key, text, name, job_id=''):
    """Record a scheduled result in an owned conversation, as Hermes records any result that arrives between turns.

    The row is a user turn labelled like Hermes' own cron mirror ("[Cron delivery: ...]"), so alternation holds and
    the thread's next turn adopts it (tui_gateway.prompt_turn._adopt_out_of_band_turns) whether the thread is open
    or not. One row per ``key``, on the thread's live continuation; Hermes refuses it while a turn is running and the
    caller retries. The caller has verified that the owner holds ``stored``."""
    with profile_db({'profile': profile}, writer=True) as db:
        if db is None: raise RuntimeError('Native conversation store unavailable')
        add = getattr(db, 'append_completion_note', None)
        if add is None: raise RuntimeError('Scheduled posts need a newer Hermes')
        # A compressed thread continues under a new id; a row on the closed parent would be refused for good, as Hermes' own delivery rows are.
        try: target = db.resolve_resume_session_id(stored) or stored
        except Exception: target = stored
        if target != stored and delivery_root(db,target)!=stored:
            raise LookupError('Native compression lineage not owned')
        metadata = {'job': name}
        if isinstance(job_id, str) and job_id.strip():
            metadata['job_id'] = job_id.strip()[:160]
        return add(target, key, '[Cron delivery: ' + name + ']\n' + text, POST_KIND, metadata)


def provision(owner,provider,profile):
    """Save an empty owned chat without a live session: this also runs in Hermes' cron process, where session.create would start an agent."""
    stored=session_store().new_session_id()
    with profile_db({'profile':profile},writer=True) as db:
        if db is None: raise RuntimeError('Native conversation store unavailable')
        db.create_session(stored,source='android',user_id=provider+':'+owner)
    verify(owner,provider,profile,stored)
    return stored


def adopt_host_stamped(owner,provider,profile,stored,principal,*,db=None,row=None,home=None,cron=False,conn=None):
    """Only Hermes' exact-title answer or a matched phone admission may link a host-stamped chat."""
    if not principal: return False
    if db is None:
        with profile_db({'profile':profile}) as db:
            if db is None: raise RuntimeError('Native conversation store unavailable')
            return adopt_host_stamped(owner,provider,profile,stored,principal,db=db,row=db.get_session(stored))
    stamp=session_store().CRON_PRINCIPAL_ID if cron else execution_subject(owner,provider,principal)
    if not row or row.get('user_id')!=stamp: return False
    lineage=(stored,)
    if row.get('parent_session_id') or row.get('end_reason')=='compression':
        chain=db.store.lineage.lineage(stored) if isinstance(db,session_store().StoreSessions) else db.get_compression_lineage(stored)
        if stored in chain: lineage=chain
    mobile=sys.modules.get('beacon_mobile')
    kind='legacy' if stamp==principal else 'canonical'
    return bool(mobile and bind_conversation(mobile,owner,provider,profile,stored,principal,stamp,kind,'adopt:'+stored,
                                             home=home,adoption=lineage,conn=conn))


def create(owner,provider,profile,principal=None,title='Beacon voice call',params=None,named=None):
    """[named] runs once the row exists, before Beacon records it, for a title the host must also hold."""
    from tui_gateway import server
    transport=ReplyTransport(owner,provider,principal)
    expected=server._transport_auth_user_id(transport)
    if not expected: raise RuntimeError('Native identity unavailable')
    if expected!=provider+':'+owner and principal is None: raise LookupError('Native verified principal unavailable')
    expected_home=server._profile_home(profile)
    expected_home=str(expected_home) if expected_home else None
    expected_fingerprint=profile_fingerprint(profile)
    result=rpc(owner,provider,'session.create',{'profile':profile,'source':'android','title':title,'close_on_disconnect':False,**(params or {})},transport=transport)
    sid=result['session_id'];record=None
    def owned(current):
        return (current is record and current is not None and server._session_auth_user_id(current)==expected
                and current.get('session_key')==result['stored_session_id']
                and (current.get('profile_home') or None)==expected_home and not current.get('_finalized')
                and server._session_transport_contains(current,transport))
    try:
        with server._sessions_lock:
            record=server._sessions.get(sid)
            if not owned(record):
                record=None;raise RuntimeError('Native identity unavailable')
        if server._ensure_session_db_row(record) is False: raise RuntimeError('Voice history reservation failed')
        with server._sessions_lock:
            if not owned(server._sessions.get(sid)):
                raise RuntimeError('Native reservation changed')
        if named: named(sid)
        if principal:
            mobile=sys.modules.get('beacon_mobile')
            if mobile is None or not bind_conversation(mobile,owner,provider,profile,result['stored_session_id'],principal,
                                                       expected,'legacy',transport.rid,sid,expected_fingerprint):
                raise LookupError('Native conversation provenance changed')
        verify(owner,provider,profile,result['stored_session_id'],principal=principal)
        return result['stored_session_id']
    except Exception:
        with server._sessions_lock:
            current=server._sessions.get(sid)
            close=owned(current) and not any(record.get(k) for k in ('running','inflight','queued','inflight_turn'))
        if close:
            try: rpc(owner,provider,'session.close',{'profile':profile,'session_id':sid})
            except Exception: pass  # Never close a replacement or another owner's session.
        raise
