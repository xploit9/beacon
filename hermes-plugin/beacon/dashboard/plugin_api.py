"""Supported Hermes dashboard API; no archive/WebUI runtime dependencies."""
import asyncio
import base64
import contextvars
import gzip
from concurrent.futures import ThreadPoolExecutor
import math
import threading
from contextlib import asynccontextmanager,nullcontext
from datetime import datetime,timedelta,timezone
import hashlib
import importlib.util
import ipaddress
import json
import logging
from pathlib import Path
import re
import sqlite3
import sys
import time
from urllib.parse import urlsplit
import uuid
from fastapi import APIRouter,BackgroundTasks,HTTPException,Request
from fastapi.responses import JSONResponse, Response
# Hermes loads this file by path rather than as a package. Load private sibling modules
# under stable plugin-specific names so the native tool and dashboard share durable state.
ROOT=Path(__file__).resolve().parent.parent
_PRODUCTION_PACKAGE='dev.hermes.android'
_STABLE_PACKAGE='dev.hermes.android.stable'
_PREVIEW_PACKAGE='dev.hermes.android.debug'
_SUPPORTED_PHONE_PACKAGES=(_PRODUCTION_PACKAGE,_STABLE_PACKAGE,_PREVIEW_PACKAGE)
def _stale(module):
    seen=getattr(module,'_beacon_mtime',None)
    try: return seen is not None and seen!=Path(module.__file__).stat().st_mtime_ns
    except (OSError,TypeError): return True
_MODULE_NAMES=('session_store','mobile','native','voice_context','voice_models','voice_tokens','activity','memory_api','skills_api','admin_api','files_api','call_updates','gateway_tools','gateway_api','bot_mode_api','observers','callbacks','callback_api','call_history_api','proactive','compat','health_api','hermes_settings_api','phone_tools','email_drafts','email_drafts_api','checkups','voice_continuation','canonical_transport','lost_turns_api','agent_phone_api','host_terminal_api','atomic_write','chat_mutes','phone_delivery')
# Only purge the siblings loaded here; other plugin entry points may still serve live work.
if any(_stale(sys.modules.get('beacon_'+name)) for name in _MODULE_NAMES):
    for name in _MODULE_NAMES: sys.modules.pop('beacon_'+name,None)
for name in _MODULE_NAMES:
    key='beacon_'+name
    if key not in sys.modules:
        path=ROOT/(name+'.py');spec=importlib.util.spec_from_file_location(key,path)
        module=importlib.util.module_from_spec(spec);module._beacon_mtime=path.stat().st_mtime_ns
        sys.modules[key]=module;spec.loader.exec_module(module)
mobile=sys.modules['beacon_mobile'];native=sys.modules['beacon_native'];voice_context=sys.modules['beacon_voice_context']
activity=sys.modules['beacon_activity']
voice_models=sys.modules['beacon_voice_models']
voice_tokens=sys.modules['beacon_voice_tokens']
proactive=sys.modules['beacon_proactive']
phone_tools=sys.modules['beacon_phone_tools']
chat_mutes=sys.modules['beacon_chat_mutes']
phone_delivery=sys.modules['beacon_phone_delivery']
# The version this dashboard process imported; /mobile/plugin/version reports it as `running`.
_read_plugin_version=mobile.read_plugin_version
_RUNNING_PLUGIN_VERSION=_read_plugin_version(ROOT/'plugin.yaml')
@asynccontextmanager
async def lifespan(app):
    watcher=getattr(app.state,'gateway_runner',None) is None
    if watcher: await start_watcher()
    try: yield
    finally:
        if watcher: await stop_watcher()
router=APIRouter(lifespan=lifespan)
router.include_router(sys.modules['beacon_voice_continuation'].build_owner_router(mobile,native))
# One refusal for every feature that needs the assistant's chat: the app maps this sentence to "Send <assistant> a message first, then turn this on."
NO_OWNED_CHAT='Choose an owned assistant conversation before enabling Proactive'
# 268: a tailnet name is answered only over the tailnet. See tailnet_only.
TAILNET_NETWORKS=tuple(ipaddress.ip_network(net) for net in ('100.64.0.0/10','fd7a:115c:a1e0::/48'))
TAILNET_REFUSAL='Beacon works only over Tailscale'
def _peer_address(request):
    host=((request.client.host if request.client else '') or '').strip().strip('[]')
    try: return ipaddress.ip_address(host)
    except ValueError: return None
def tailnet_only(request):
    """Refuses a `*.ts.net` request that did not come over the tailnet.

    With Funnel on, Tailscale's relay answers the same name from the public internet, so a phone with Tailscale off would send
    its bearer through the relay. Two facts from Hermes and Tailscale make the origin decidable: serve adds
    `Tailscale-User-Login` for tailnet users, never for Funnel traffic, and strips a copy a client sends itself
    (https://tailscale.com/kb/1312/serve); and in gated mode Hermes takes the peer from X-Forwarded-For, but only from a
    trusted loopback proxy (hermes_cli/web_server.py:1136-1140, web_server_lifecycle.py:490-520), so behind serve the peer is
    the phone's own tailnet address. A host that is not `*.ts.net` (the demo, loopback, a LAN name) is untouched.
    """
    host=(request.headers.get('host') or '').split(':',1)[0].strip().rstrip('.').casefold()
    if not host.endswith('.ts.net'): return
    peer=_peer_address(request)
    if peer is not None:
        peer=getattr(peer,'ipv4_mapped',None) or peer
        if any(peer in network for network in TAILNET_NETWORKS): return
    # The local serve proxy answers on loopback (or a test client names no address at all); there the identity header is the
    # only mark of a tailnet request, and a request through Funnel cannot carry one.
    if peer is None or peer.is_loopback:
        if (request.headers.get('tailscale-user-login') or '').strip(): return
    raise HTTPException(403,TAILNET_REFUSAL)
def enforce_request_policy(request):
    tailnet_only(request)
    site=request.headers.get('sec-fetch-site')
    if site is not None and site.strip().casefold() not in ('same-origin','none'):
        raise HTTPException(403,'Cross-site requests are not allowed')
    method=request.method.upper()
    if method=='GET': return
    # A browser without Fetch Metadata still sends Origin on every cross-origin write.
    origin=request.headers.get('origin')
    if site is None and origin is not None:
        try: netloc=urlsplit(origin).netloc.casefold()
        except ValueError: netloc=''
        same_origin=bool(netloc) and netloc==request.headers.get('host','').strip().casefold()
        if not same_origin: raise HTTPException(403,'Cross-site requests are not allowed')
    content_type=request.headers.get('content-type')
    has_body=(request.headers.get('content-length') not in (None,'0')
              or request.headers.get('transfer-encoding') is not None)
    # An empty HTML form post still declares a form content type, so a declared type is checked without a body too.
    if not has_body and not content_type: return
    if not content_type or content_type.split(';',1)[0].strip().casefold()!='application/json':
        raise HTTPException(415,'JSON content type required')
def dashboard_identity(request,allow_loopback=False,browser_only=False):
    auth_required=bool(getattr(request.app.state,'auth_required',False))
    session=getattr(request.state,'session',None)
    if browser_only:
        authorization=request.headers.get('authorization','').strip().casefold()
        if (not auth_required or getattr(request.state,'native_http_principal',None)
                or getattr(request.state,'token_authenticated',False) or authorization.startswith('bearer ')):
            raise HTTPException(401,'Verified dashboard browser session required')
    if not auth_required and allow_loopback:
        from hermes_cli.web_server import _has_valid_session_token
        if not _has_valid_session_token(request): raise HTTPException(401,'Verified dashboard session required')
        owner,provider='local','loopback'
    else:
        if not auth_required or session is None: raise HTTPException(401,'Verified native session required')
        owner=str(getattr(session,'user_id','') or '')
        provider=str(getattr(session,'provider','') or '')
    if not owner or not provider: raise HTTPException(401,'Verified dashboard identity required')
    return owner,provider

_names_listed=[None]  # 467: the profile names of the last look; a held poll ends when they change
_former_names=[{}]  # 467: the names each of them had before, for a phone that still holds something under one
def _native_profile_names():
    try:
        listed=mobile.profile_rows()
        names=[getattr(profile,'name',None) for profile in listed]
        _former_names[0]={profile.name:former for profile in listed if (former:=list(getattr(profile,'previous_names',None) or ()))}
    except Exception:
        raise HTTPException(503,'Native profiles unavailable') from None
    if (not 1<=len(names)<=64 or any(not isinstance(name,str) or not name.strip() or len(name)>80 for name in names)
            or len(set(names))!=len(names)):
        raise HTTPException(503,'Native profiles unavailable')
    mobile.apply_profile_renames(listed)  # 467: every request, socket and watcher pass asks here first, so all of them read after the move
    if _names_listed[0]!=set(names):
        _profiles_revision_held[0]=0.0  # the next answer to the phone says so, not one up to a minute later
        _names_listed[0]=set(names)
    return names

def _check_device_request(request,owner,provider,profile,update_seen=True):
    device_id=request.headers.get('x-beacon-device-id')
    if device_id is None: return
    try: mobile.touch_device(owner,provider,profile,device_id,update_seen,app_version=request.headers.get('x-beacon-app-version'))
    except LookupError as exc: raise HTTPException(403,str(exc)) from None

def identity(request,profile=None,owner_only=False,allow_loopback=False):
    enforce_request_policy(request)
    owner,provider=dashboard_identity(request,allow_loopback)
    cfg=mobile.settings()
    if 'owner_id' not in cfg and 'owner_provider' not in cfg and not allow_loopback:
        try: mobile.claim_owner(owner,provider)
        except ValueError: raise HTTPException(403,'Verified identity invalid') from None
        cfg=mobile.settings()
    if not owner or not provider or not cfg.get('owner_id') or owner!=cfg['owner_id'] or provider!=cfg.get('owner_provider'):
        raise HTTPException(403,'Owner not authorized')
    profiles=cfg['profiles'] if 'profiles' in cfg else _native_profile_names()
    if not isinstance(profiles,list) or not 1<=len(profiles)<=64 or any(not isinstance(p,str) or not p.strip() or len(p)>80 for p in profiles) or len(set(profiles))!=len(profiles):
        raise HTTPException(403,'Profile configuration invalid')
    if owner_only:
        _check_device_request(request,owner,provider,None)
        return owner,provider,None,{**cfg,'profiles':profiles}
    if profile is not None and not isinstance(profile,str): raise HTTPException(403,'Profile not authorized')
    profile=profile or request.query_params.get('beacon_profile') or request.query_params.get('profile') or (profiles[0] if len(profiles)==1 else None)
    if not isinstance(profiles,list) or not profile or profile not in profiles:
        _check_device_request(request,owner,provider,None,False)
        raise HTTPException(403,'Profile not authorized')
    _check_device_request(request,owner,provider,profile)
    # The owner check already read the config; only the claim's saved chat is added for this profile.
    return owner,provider,profile,{**mobile.profile_settings(cfg,profile),'profiles':profiles}

async def identity_async(request,*args,**kwargs):
    """identity() reads the config and SQLite (and may write); a handler runs it off the event loop so a slow disk never stalls other requests."""
    return await asyncio.to_thread(identity,request,*args,**kwargs)

def connect_info_url():
    try: return mobile.dashboard_connect_info()
    except ValueError: raise HTTPException(409,'A configured public HTTPS dashboard URL is required to connect a phone.') from None

def _contains_provider_key(value):
    if isinstance(value,dict):
        for name,item in value.items():
            normalized=str(name).casefold().replace('-','_')
            if normalized=='voice_token' and type(item) is bool: continue
            if normalized!='client_key' and any(part in normalized for part in ('key','token','secret','credential','authorization')):
                return True
            if _contains_provider_key(item): return True
    elif isinstance(value,list):
        return any(_contains_provider_key(item) for item in value)
    return False

def _client_key_mode(value):
    if _contains_provider_key(value):
        raise HTTPException(400,'Provider keys must remain on the phone')
    if value.get('client_key') is not True:
        raise HTTPException(400,'Update Beacon: provider keys stay on the phone.')
    if 'voice_provider' not in value:
        raise HTTPException(400,'Choose a voice provider for a phone-key call')

def _bounded_event_wait(value):
    try: value=float(value)
    except (TypeError,ValueError): return 0.0
    if not math.isfinite(value): return 0.0
    return min(MAX_EVENT_WAIT_SECONDS,max(0.0,value))

# A phone that holds one request open gets its notices without a request every 25 s; the app's own timeout sits above this.
# 192: a steady link steps its hold 240 -> 480 -> 900 s after three clean ones each, so the cap allows the longest of them. An older app
# still asks for 240 and is answered just the same.
MAX_EVENT_WAIT_SECONDS=900.0

@router.get('/connect-info')
async def connect_info(request:Request):
    enforce_request_policy(request)
    loopback=not bool(getattr(request.app.state,'auth_required',False))
    if not loopback: dashboard_identity(request,browser_only=True)
    await identity_async(request,owner_only=True,allow_loopback=loopback)
    url,name=connect_info_url()
    return JSONResponse({'url':url,'name':name},headers={'Cache-Control':'no-store'})

@router.post('/devices/link')
async def link_device(request:Request):
    owner,provider,_,cfg=await identity_async(request,owner_only=True,allow_loopback=not bool(getattr(request.app.state,'auth_required',False)))
    value=await body(request,2048)
    if set(value)-{'device_name','device_id'}: raise HTTPException(400,'Invalid device link fields')
    # The owner-level "a phone joined" notice lives in one authorized profile; every phone polls all of them. A name outside the
    # owner's profiles would be written where no phone polls and nothing would report it, so it falls back to the first profile.
    asked=request.query_params.get('beacon_profile')
    notice_profile=asked if asked in cfg['profiles'] else cfg['profiles'][0]
    try: result=await asyncio.to_thread(mobile.link_device,owner,provider,value.get('device_name'),value.get('device_id'),notice_profile)
    except mobile.DeviceLimitError as exc: raise HTTPException(409,str(exc)) from None
    except ValueError as exc: raise HTTPException(400,str(exc)) from None
    return JSONResponse({**result,'profiles':cfg['profiles']},headers={'Cache-Control':'no-store'})

# 266: what signed in to this Hermes, read from Hermes' own audit log, one JSON object per line
# (hermes_cli/dashboard_auth/audit.py:1-4, path at :63). Token-like fields never reach that file (:35-38) and are dropped again
# here, so the phone can show the log without ever holding a credential.
SIGN_IN_LINES=50
SIGN_IN_BYTES=128*1024
SIGN_IN_FIELDS=('provider','user','username','user_id','principal','display_name','ip','client_ip','remote_addr','method','reason','detail','kind','status')
def sign_in_entry(raw):
    """One audit line as the phone shows it: when, what happened, whether it failed, and who. Nothing else leaves."""
    try: entry=json.loads(raw)
    except (ValueError,TypeError): return None
    if not isinstance(entry,dict): return None
    event=str(entry.get('event') or '').strip()[:60]
    if not event: return None
    detail={name:str(entry[name])[:80] for name in SIGN_IN_FIELDS if name in entry}
    who=detail.pop('user',detail.pop('username',detail.pop('user_id',detail.pop('principal',detail.pop('display_name','')))))
    return {'at':str(entry.get('ts') or '')[:40],'event':event,'failed':event.endswith(('_failure','_rejected')),'who':who,'detail':detail}
def tail_lines(path,limit):
    """The last [limit] lines of a file that may be megabytes long, read from its end."""
    with open(path,'rb') as handle:
        handle.seek(0,2); size=handle.tell()
        handle.seek(max(0,size-SIGN_IN_BYTES))
        text=handle.read().decode('utf-8','replace')
    return text.splitlines()[-limit:]
@router.get('/security/sign-ins')
async def recent_sign_ins(request:Request):
    owner,provider,profile,_=await identity_async(request)
    def read():
        try: lines=tail_lines(mobile.home()/'logs'/'dashboard-auth.log',SIGN_IN_LINES)
        except OSError: return []
        return [entry for entry in (sign_in_entry(line) for line in lines) if entry]
    return {'sign_ins':await asyncio.to_thread(read)}
@router.get('/devices')
async def devices(request:Request):
    owner,_,_,cfg=await identity_async(request,owner_only=True,allow_loopback=not bool(getattr(request.app.state,'auth_required',False)))
    return {'devices':await asyncio.to_thread(mobile.list_devices,owner),'profiles':cfg['profiles'],'former_names':_former_names[0]}

@router.delete('/devices')
async def remove_other_devices(request:Request):
    """265: one call removes every other phone of the owner. The caller's own phone stays, so it keeps its calls and alerts."""
    owner,_,_,_=await identity_async(request,owner_only=True,allow_loopback=not bool(getattr(request.app.state,'auth_required',False)))
    # Only a linked phone can ask, because only it can be kept: the browser dashboard has no phone of its own to spare.
    device_id=(request.headers.get('x-beacon-device-id') or '').strip()
    if not device_id: raise HTTPException(400,'This phone is not linked')
    try: removed=await asyncio.to_thread(mobile.remove_other_devices,owner,device_id)
    except LookupError: raise HTTPException(403,'device_required') from None
    transport=sys.modules.get('beacon_canonical_transport')
    if transport is not None: transport.close_other_device_sockets(owner,device_id)
    return {'removed':removed}

@router.delete('/devices/{device_id}')
async def remove_device(device_id:str,request:Request):
    owner,_,_,_=await identity_async(request,owner_only=True,allow_loopback=not bool(getattr(request.app.state,'auth_required',False)))
    if not await asyncio.to_thread(mobile.remove_device,owner,device_id): raise HTTPException(404,'Device not found')
    transport=sys.modules.get('beacon_canonical_transport')
    if transport is not None: transport.close_device_sockets(owner,device_id)
    return {'removed':True,'device_id':device_id}

async def body(request,limit=65536):
    from starlette.requests import ClientDisconnect
    raw=bytearray()
    try:
        async for part in request.stream():
            raw.extend(part)
            if len(raw)>limit: raise HTTPException(413,'Request too large')
    except ClientDisconnect:
        # A cancelled upload must never dispatch its partial body or count as a server fault.
        raise HTTPException(400,'Request disconnected before body was received') from None
    try: value=json.loads(raw or b'{}')
    except Exception: raise HTTPException(400,'Invalid JSON') from None
    if not isinstance(value,dict): raise HTTPException(400,'Expected object')
    return value

@router.put('/mobile/assistant-conversation')
async def register_assistant_conversation(request:Request,background:BackgroundTasks):
    value=await body(request,1024)
    if set(value)!={'profile','session_id'} or not isinstance(value.get('profile'),str) or not isinstance(value.get('session_id'),str):
        raise HTTPException(400,'Profile and session_id are required')
    owner,provider,profile,_=await identity_async(request,value['profile'])
    # A chat made under a canonical login belongs to that login's principal: verified without it, the phone's own Beacon chat is never "owned" and never registered.
    # The login saved with the chat is the one background work will prove it with (the chat's own when it has one, else this request's).
    # Saving another one — or none — left a registration `native.verify_saved` refuses, so a ring went to a chat the phone's call list drops.
    principal=await asyncio.to_thread(native.saved_login,owner,provider,profile,value['session_id']) or voice_principal(request,owner,provider) or ''
    try: await feature(verify_voice_stored,owner,provider,profile,value['session_id'],principal or None,timeout=8)
    except HTTPException as exc:
        if exc.status_code==404: raise HTTPException(404,'Owned assistant conversation unavailable') from None
        raise
    # A store write (its transaction up to 15 s under SQLite's own lock) must never hold the dashboard's event loop. The chat already
    # saved for this profile is judged by the rule background work proves it with, so a phone that opens Beacon adopts the account's
    # chat instead of replacing it.
    conversation_id=await asyncio.to_thread(mobile.register_assistant_conversation,owner,provider,profile,value['session_id'],
                                            verify_voice_saved,principal=principal)
    if not conversation_id:
        raise HTTPException(409,'Assistant conversation registration unavailable')
    # The registration is kept only while the rule that proves it for background work proves it now: one that rule refuses is a ring the
    # phone's own call list drops, and the claim then flips back to a chat nothing can verify.
    try: await feature(verify_voice_saved,owner,provider,profile,conversation_id,timeout=8)
    except HTTPException as exc:
        if exc.status_code!=404: raise
        await asyncio.to_thread(mobile.clear_scheduled_callback_conversation,owner,provider,profile,conversation_id)
        raise HTTPException(409,'Assistant conversation registration unavailable') from None
    # The assistant's chat is called "Beacon chat", not by the first words the person sent (Hermes titles a chat from its first
    # message). The name follows the answer, in a worker thread because a store write never holds the event loop, and it never fails
    # the registration: a chat Hermes has not saved yet is named at the next start, and a name the person typed stays.
    background.add_task(asyncio.to_thread,native.name_assistant_chat,profile,conversation_id)
    return {'registered':True,'conversation_id':conversation_id}

@router.get('/mobile/assistant-conversation')
async def assistant_conversation(request:Request):
    # A phone with no Beacon chat of its own adopts the account's registered one instead of starting another.
    owner,provider,profile,cfg=await identity_async(request)
    stored=cfg.get('scheduled_callback_conversation_id')
    if not isinstance(stored,str) or not stored: raise HTTPException(404,'No assistant conversation')
    await feature(verify_voice_stored,owner,provider,profile,stored,voice_principal(request,owner,provider),timeout=8,lookup_message='No assistant conversation')
    return JSONResponse({'conversation_id':stored},headers={'Cache-Control':'no-store'})

# Row 116: chat mutes. The Android path is the plugin prefix plus these suffixes.
# GET ?profile=<profile> -> {"mutes":[{"conversation_id":"...","expires_at":int|null}]}.
# PUT {"profile":"...","conversation_id":"...","duration":"1h"|"8h"|"until_on"|"off"}.
# Active reply: {"conversation_id":"...","muted":true,"expires_at":int|null}; off omits expires_at and sets muted:false.
# Expiry is server-computed (1h=3600, 8h=28800). Safety/action-needed notices are never suppressed.
MUTE_DURATIONS={'1h':3600,'8h':28800}
MUTE_SESSION_ID=re.compile(r'[A-Za-z0-9][A-Za-z0-9_.:-]{0,255}\Z')

@router.get('/mobile/chats/mute')
async def list_chat_mutes(request:Request):
    owner,provider,profile,cfg=await identity_async(request)
    mutes=await asyncio.to_thread(chat_mutes.list_mutes,mobile,owner,profile)
    return JSONResponse({'mutes':mutes},headers={'Cache-Control':'no-store'})

@router.put('/mobile/chats/mute')
async def set_chat_mute(request:Request):
    value=await body(request,1024)
    if set(value)!={'profile','conversation_id','duration'}:
        raise HTTPException(400,'Profile, conversation_id and duration are required')
    profile_value=value['profile'];conversation_id=value['conversation_id'];duration=value['duration']
    if not isinstance(profile_value,str) or not isinstance(conversation_id,str) or not isinstance(duration,str):
        raise HTTPException(400,'Profile, conversation_id and duration are required')
    if not MUTE_SESSION_ID.fullmatch(conversation_id):
        raise HTTPException(400,'Invalid conversation id')
    owner,provider,profile,_=await identity_async(request,profile_value)
    now=time.time()
    if duration=='off':
        await asyncio.to_thread(chat_mutes.clear_mute,mobile,owner,profile,conversation_id)
        return {'conversation_id':conversation_id,'muted':False}
    if duration=='until_on':
        expires=None
    elif duration in MUTE_DURATIONS:
        expires=int(now)+MUTE_DURATIONS[duration]
    else:
        raise HTTPException(400,'Invalid duration')
    await asyncio.to_thread(chat_mutes.set_mute,mobile,owner,profile,conversation_id,expires)
    return {'conversation_id':conversation_id,'muted':True,'expires_at':expires}

@router.post('/mobile/session/pin')
async def pin_legacy_session(request:Request):
    """Pin/unpin a row the canonical authority cannot adopt as writable: a fallback, never a second writer.

    Hermes refuses adoption for a keyed row only (validate_legacy_row)
    rejects a row carrying session_key, chat_id or origin_json, and answers not_found. An ordinary
    CLI or TUI chat keeps its legacy source but IS adopted history, so this route refuses that row
    (409) and the canonical sidebar mutation stays its only writer, with its revision receipt and
    its own hidden handling. For a refused row, Hermes' own ``hermes sessions pin|unpin`` writes the
    durable store flag directly (hermes_cli/sessions_cmd.py:876-890 -> SessionDB.set_session_pinned);
    this route uses that exact write for the phone's own profile.

    A keyed row can also be adopted: state_meta then holds its gateway.local_policy.v1 creation
    receipt and canonical session.mutate owns it too. That row is refused here as well, so this
    fallback is never a second writer behind its own session.updated.
    """
    value=await body(request,1024)
    if (set(value)!={'profile','session_id','pinned'} or not isinstance(value.get('profile'),str)
            or not isinstance(value.get('session_id'),str) or not isinstance(value.get('pinned'),bool)):
        raise HTTPException(400,'Profile, session_id and pinned are required')
    session_id=value['session_id']
    if not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9_.:-]{0,255}',session_id):
        raise HTTPException(400,'Invalid session id')
    _,_,profile,_=await identity_async(request,value['profile'])
    def write():
        with native.profile_db({'profile':profile},writer=True) as db:
            if db is None: raise RuntimeError('session store unavailable')
            row=db.get_session(session_id)
            if row is None: raise LookupError(session_id)
            # The same three columns Hermes judges, read from the very store this route would write.
            if all(not row.get(k) for k in ('session_key','chat_id','origin_json')): raise NotLegacy(session_id)
            # An adopted row carries the canonical creation receipt: session.mutate is its writer.
            # The authority binds a local row through its own id and, when it has one, its chat_id.
            owners={session_id,row.get('chat_id') or ''}-{''}
            if any(native.session_store().has_creation_receipt(db,owner) for owner in owners): raise NotLegacy(session_id)
            if not db.set_session_pinned(session_id,value['pinned']): raise LookupError(session_id)
        return {'session_id':session_id,'pinned':value['pinned']}
    try:
        return await asyncio.to_thread(write)
    except NotLegacy:
        raise HTTPException(409,'This chat is edited in Hermes, not here.') from None
    except LookupError:
        raise HTTPException(404,'This chat is no longer on Hermes.') from None
    except RuntimeError:
        raise HTTPException(503,'Hermes session store unavailable') from None

class NotLegacy(Exception):
    """A row the canonical authority already owns, which the legacy fallback must not write behind its back."""

def skill_scope(profile,fn):
    # Skills use import-bound directories; use the native router's shared profile lock.
    from hermes_cli.web_server_profiles import _profile_scope
    from hermes_constants import get_hermes_home
    with _profile_scope(profile):
        return fn(get_hermes_home())

router.include_router(sys.modules['beacon_memory_api'].build_router(identity,body,voice_context.scoped))
router.include_router(sys.modules['beacon_skills_api'].build_router(identity,body,skill_scope,mobile.connect),prefix='/mobile')
router.include_router(sys.modules['beacon_admin_api'].build_router(identity))
router.include_router(sys.modules['beacon_files_api'].build_router(identity,body,native))
router.include_router(sys.modules['beacon_bot_mode_api'].build_router(identity,body,native,lambda request,owner,provider:voice_principal(request,owner,provider)))  # voice_principal is defined further down; looked up per request
router.include_router(sys.modules['beacon_hermes_settings_api'].build_router(identity))
def safely(fn,*args,**kwargs):
    try: return fn(*args,**kwargs)
    except (KeyError,OSError,TypeError,RuntimeError) as error:
        import traceback
        frames=' > '.join(f'{Path(frame.filename).name}:{frame.lineno}:{frame.name}' for frame in traceback.extract_tb(error.__traceback__,limit=8))
        logging.getLogger(__name__).warning('Beacon native %s unavailable (%s); frames=%s',getattr(fn,'__name__','operation'),type(error).__name__,frames)
        raise HTTPException(503,'Native service unavailable' if isinstance(error,RuntimeError) else 'Configured resource unavailable') from None
    except LookupError: raise HTTPException(404,'Owned resource unavailable') from None
    except ValueError as exc: raise HTTPException(409,str(exc)) from None
_NOT_OWNED_CONVERSATION='This chat is not linked to your Hermes sign-in, so Beacon cannot start a call from it. Start a new chat in Beacon.'
def owned_voice_lineage(owner,provider,profile,stored,principal,db,row,history=False):
    selected=stored,row,(stored,)
    root=(row or {}).get('chat_id')
    if not principal or not root or not hasattr(db,'lineage_owner'):
        return selected
    if root==stored and (not history or row.get('end_reason')!='compression'):
        return selected
    if row.get('source')!='local' and row.get('source') not in native.session_store().LEGACY_LOCAL_SOURCES:
        return selected
    try:
        if root!=stored and db.lineage_owner(stored)!=root: return selected
        if db.lineage_root({'session_id':root})!=root: return selected
        chain=db.get_compression_chain(root)
        if not chain or chain[0]!=root or stored not in chain: return selected
        if root==stored: return root,row,chain
        root_row=db.get_session(root)
        if native.owns_row(owner,provider,profile,root,root_row,principal,db): return root,root_row,chain
    except Exception:
        pass  # An incomplete native proof cannot authorize an alias.
    return selected


def voice_conversation(owner,provider,profile,stored,principal):
    if principal:
        try:
            with native.profile_db({'profile':profile}) as db:
                return owned_voice_lineage(owner,provider,profile,stored,principal,db,db.get_session(stored) if db else None)[0]
        except Exception:
            pass  # The endpoint still has to verify the requested conversation.
    return stored


def reject_unowned_conversation(owner,provider,profile,stored,principal=None,resolve=False):
    try:
        with native.profile_db({'profile':profile}) as db:
            row=db.get_session(stored) if db else None
            if resolve:
                root,_,_=owned_voice_lineage(owner,provider,profile,stored,principal,db,row)
                if root!=stored: return root
    except Exception:
        return stored
    if row is not None and not native.owns_row(owner,provider,profile,stored,row,principal,db):
        raise HTTPException(404,_NOT_OWNED_CONVERSATION) from None
    return stored
# A call authorisation slower than this is logged with the seconds each step took (step names only, nothing about the call).
SLOW_AUTHORISE_SECONDS=1.0
# After the grant (or a call's first request) the duplicate ownership read is skipped this long. Every request still checks the
# owner, the phone, the profile, the open call row, its principal and (one read) that the conversation is still the owner's.
CALL_AUTHORITY_SECONDS=60
# The call row's last-seen time keeps an active call from the stale sweep; it is written at most this often.
CALL_SEEN_SECONDS=10
_call_authority={}
_TABLES_LOCK=threading.Lock()  # the small in-memory tables of a call; never mobile.LOCK, which waits for the database
def remember_call_authority(call_id,owner,provider,principal,profile):
    with _TABLES_LOCK:
        if len(_call_authority)>=1024: _call_authority.pop(next(iter(_call_authority)))
        _call_authority[(call_id,owner,provider,principal or '',profile)]=time.monotonic()+CALL_AUTHORITY_SECONDS
def _call_authority_held(key):
    return time.monotonic()<_call_authority.get(key,0)
_contract_noted={}
CALL_CONTRACT_NOTE_SECONDS=600
def note_call_contract(request,owner):
    """The last time each phone called with and without the v3 header, for the v2 removal rule (CALLS-CONTRACT.md section 8)."""
    headers=getattr(request,'headers',None) or {}
    device=headers.get('x-beacon-device-id') or ''
    if device and not mobile.DEVICE_ID.fullmatch(device): device=''
    contract='3' if headers.get('x-beacon-call-contract','').strip()=='3' else '2'
    key=(owner,device,contract);now=time.monotonic()
    if _contract_noted.get(key,0)>now: return
    if len(_contract_noted)>=256: _contract_noted.clear()
    _contract_noted[key]=now+CALL_CONTRACT_NOTE_SECONDS
    try:
        with mobile.connect() as conn:
            conn.execute('INSERT OR REPLACE INTO meta(key,value) VALUES(?,?)',('call-contract-seen:'+contract+':'+device,str(int(time.time()))))
    except Exception: pass  # a count, never a reason to refuse the call
async def call(request,call_id,writable=False):
    def authorize():
        spent={};mark=[time.monotonic()]
        def took(step):
            now=time.monotonic();spent[step]=round(now-mark[0],2);mark[0]=now
        try:
            # First authorize owner, then select the call's recorded profile rather than trust input.
            owner,provider,profile,cfg=identity(request,owner_only=True);took('identity')
            note_call_contract(request,owner)
            with mobile.connect() as conn:
                row=safely(mobile.owned,conn,call_id,owner,None,writable)
                principal=voice_principal(request,owner,provider)
                saved=row.get('principal') or ''
                if saved and saved!=principal: raise HTTPException(403,'Call principal mismatch')
                if not row['closed'] and time.time()-(row.get('seen') or 0)>=CALL_SEEN_SECONDS:
                    conn.execute('UPDATE calls SET seen=? WHERE id=? AND owner=? AND profile=? AND closed=0',(time.time(),call_id,owner,row['profile']))
            took('call_row')
            selected=request.query_params.get('beacon_profile') or request.query_params.get('profile')
            if selected and selected!=row['profile']: raise HTTPException(403,'Call profile mismatch')
            held=(call_id,owner,provider,saved,row['profile'])
            fresh=not _call_authority_held(held)
            # identity() above proved the login and the phone for this very request; only the call's own profile is still to be allowed.
            if row['profile'] not in cfg['profiles']: raise HTTPException(403,'Profile not authorized')
            cfg={**mobile.profile_settings(cfg,row['profile']),'profiles':cfg['profiles']};took('profile')
            if fresh: reject_unowned_conversation(owner,provider,row['profile'],row['conversation'],saved or None);took('ownership')
            if saved: safely(native.verify,owner,provider,row['profile'],row['conversation'],None,True,saved)
            else: safely(native.verify,owner,provider,row['profile'],row['conversation'])
            took('verify')
            if fresh: remember_call_authority(*held)
            return owner,provider,row,cfg
        finally:
            rest=time.monotonic()-mark[0]
            if sum(spent.values())+rest>=SLOW_AUTHORISE_SECONDS:
                if rest>0.05: spent['unfinished_step']=round(rest,2)  # a step that raised, or that is the one still running
                logging.getLogger(__name__).warning('Beacon call authorisation was slow: %s',' '.join(f'{k}={v}s' for k,v in spent.items()))
    return await asyncio.to_thread(authorize)
admin=sys.modules['beacon_admin_api']
async def refuse_while_updating():
    # Mid-update Hermes replaces its code under this dashboard and lookups hang; say so at once instead.
    if await asyncio.to_thread(admin.update_in_progress): raise HTTPException(503,admin.UPDATING)
router.include_router(sys.modules['beacon_gateway_api'].build_router(call,body,voice_context.scoped,mobile,refuse_while_updating))
router.include_router(sys.modules['beacon_canonical_transport'].build_router(mobile,dashboard_identity,enforce_request_policy,_native_profile_names,_check_device_request,body,lambda:admin.update_in_progress()))
router.include_router(sys.modules['beacon_agent_phone_api'].build_router(mobile,identity_async,body,dashboard_identity,enforce_request_policy,_native_profile_names,_check_device_request,lambda:admin.update_in_progress()))
router.include_router(sys.modules['beacon_host_terminal_api'].build_router(mobile,dashboard_identity,enforce_request_policy,_native_profile_names,_check_device_request,body))

# Call contract v3 (CALLS-CONTRACT.md section 0): the same values in the bootstrap and both call contexts. The app decides per
# call from the context it builds the call with; a capability that is false keeps that one feature on its v2 route.
CALL_CONTRACT=3
def call_capabilities(principal):
    # /handover needs the call's verified principal and this dashboard's canonical relay; a relay that is down at the time
    # answers not_sent/transport_unavailable, as the v2 hand-over would fail too, so nothing is probed here.
    return {'tool_declarations':True,'invoke_wait':True,'call_updates':True,
            'handover':bool(principal) and 'hermes_cli.web_server' in sys.modules,'call_diagnostics':True,
            # A timeline tool receipt may carry cause_class (LINK-121); an older plugin refuses the whole batch on it.
            'tool_receipt_cause':True,
            # A call may report its in-call networks (VPN, Wi-Fi, mobile) as boolean samples; an older plugin refuses the row.
            'network_diagnostics':True,
            # A call start may carry client_request_id and be answered from the stored call when it is repeated.
            'idempotent_grant':True}
def call_tools(profile):
    """The profile's call tools as the background refresh last built them (TOOLS_REFRESH_SECONDS); a call context never builds
    or scans a list. Nothing built yet declares nothing, and the call finds its tools with discover_tools."""
    module=sys.modules['beacon_gateway_tools']
    now=time.monotonic()
    with module.CATALOG_LOCK:
        built=[entry for key,entry in module.CATALOG_CACHE.items()
               if isinstance(key,tuple) and key[:1]==(profile,) and now-entry[0]<module.CATALOG_STALE_TTL]
        return max(built,key=lambda entry:entry[0])[1] if built else module.LAST_CATALOG.get(profile) or []
_declared={}
def call_contract_fields(profile,principal,declare=True,private=False):
    # The declarations change only when the background refresh stores a new list, so they are built once per list.
    module=sys.modules['beacon_gateway_tools']
    rows=call_tools(profile) if declare else []
    held=_declared.get((profile,private))
    if held is None or held[0] is not rows:
        declarations=module.tool_declarations(module.call_rows(module.Gateway._call_tools(rows),private))
        if not declarations['tool_declarations']: declarations['tool_declarations_complete']=False
        if len(_declared)>=64: _declared.clear()
        held=_declared[(profile,private)]=(rows,declarations)
    return {'call_contract':CALL_CONTRACT,'call_capabilities':call_capabilities(principal),**held[1]}
@router.get('/mobile/bootstrap')
async def bootstrap(request:Request):
    owner,provider,profile,cfg=await identity_async(request)
    selection=await asyncio.to_thread(voice_models.selected,mobile,owner,profile,cfg)
    capabilities=call_capabilities(voice_principal(request,owner,provider))
    return {'contract_version':2,'backend':'hermes-dashboard','owner_id':owner,'profile':profile,
            'voice':{**selection,'available':True,'configured':True,'availability_scope':'plugin_enabled'},
            'capabilities':{'native_jobs':True,'pc_recording':False,'callbacks':cfg.get('callback_tool_enabled') is True and cfg.get('scheduled_callbacks_enabled') is True,'push':bool(cfg.get('firebase_credentials')),'permanent_recording_retention':False,'app_log':True},
            'call_contract':CALL_CONTRACT,'call_capabilities':capabilities}
@router.get('/mobile/voice-settings')
async def voice_settings(request:Request):
    owner,_,profile,cfg=await identity_async(request)
    def read():
        providers=voice_models.choices(cfg,mobile,owner,profile)
        for choice in providers:
            choice['key_source']='hermes' if voice_tokens.has_key(choice['id'],profile) else 'phone'
        return {'selected_provider':voice_models.selected(mobile,owner,profile,cfg)['provider'],
                'providers':providers,'applies_to':'next_call'}
    return await asyncio.to_thread(read)
@router.get('/mobile/voice-catalog')
async def voice_catalog(request:Request):
    owner,_,profile,_=await identity_async(request)
    provider=request.query_params.get('provider','')
    if provider not in voice_models.TOKEN_PROVIDERS: raise HTTPException(400,'Unknown voice model')
    key=await asyncio.to_thread(voice_tokens.key_for,provider,profile)
    result=await asyncio.to_thread(voice_models.catalog,provider,key,mobile,owner,profile,wait=request.query_params.get('wait')=='1',
                                   all_voices=request.query_params.get('all')=='1')
    return JSONResponse(result,headers={'Cache-Control':'no-store'})
@router.post('/mobile/voice-preview')
async def voice_preview(request:Request):
    value=await body(request,4096);owner,_,profile,_=await identity_async(request)
    provider=value.get('provider')
    if provider not in voice_models.TOKEN_PROVIDERS: raise HTTPException(400,'Unknown voice model')
    key=await asyncio.to_thread(voice_tokens.key_for,provider,profile)
    if not key: raise HTTPException(409,'No Hermes voice key')
    try:
        data=await asyncio.to_thread(voice_models.preview,provider,key,str(value.get('voice') or ''),
                                     str(value.get('language') or 'en'),str(value.get('text') or ''),mobile,owner,profile)
    except ValueError: raise HTTPException(400,'Invalid preview request') from None
    if data is None: raise HTTPException(502,'Voice preview unavailable')
    return JSONResponse({'audio':base64.b64encode(data).decode('ascii')},headers={'Cache-Control':'no-store'})
@router.get('/mobile/history-retention')
async def history_retention(request:Request):
    owner,_,_,_=await identity_async(request)
    days=await asyncio.to_thread(mobile.history_retention_days,owner)
    return JSONResponse({'history_retention_days':days},headers={'Cache-Control':'no-store'})
@router.put('/mobile/history-retention')
async def save_history_retention(request:Request):
    owner,_,_,_=await identity_async(request)
    value=await body(request,1024)
    days=value.get('history_retention_days')
    if set(value)!={'history_retention_days'} or type(days) is not int or days not in mobile.HISTORY_RETENTION_DAYS:
        raise HTTPException(400,'Choose Forever, 1 year, 90 days, or 30 days')
    days=await asyncio.to_thread(mobile.set_history_retention_days,owner,days)
    return JSONResponse({'history_retention_days':days},headers={'Cache-Control':'no-store'})
@router.put('/mobile/voice-settings')
async def save_voice_settings(request:Request):
    owner,_,profile,cfg=await identity_async(request);value=await body(request,1024)
    if 'provider' not in value or set(value)-{'provider','voice','personality'} or value['provider'] not in voice_models.PROVIDERS:
        raise HTTPException(400,'Choose an available voice model')
    def save():
        options=safely(voice_models.validate_options,value['provider'],value)
        current=voice_models.provider_selection(mobile,owner,profile,cfg,value['provider'])
        chosen={k:options.get(k,current[k]) for k in ('voice','personality')}
        with mobile.LOCK,mobile.connect() as conn:
            conn.execute('INSERT OR REPLACE INTO meta(key,value) VALUES(?,?)',(voice_models.preference_key(owner,profile),value['provider']))
            conn.execute('INSERT OR REPLACE INTO meta(key,value) VALUES(?,?)',(voice_models.options_key(owner,profile,value['provider']),json.dumps(chosen)))
    await asyncio.to_thread(save)
    return await voice_settings(request)
def uses_hermes_backend(row):
    return json.loads(row.get('voice_config') or '{}').get('backend')=='hermes'

def hand_over(owner,provider,row,failed=False):
    """A finished call's spoken exchanges go to the profile's Hermes memory, off the request path and once per call; a failed call only lets go of its memory provider."""
    def run():
        try:
            if failed or uses_hermes_backend(row): voice_context.end_call_memory(row['id'])
            else:
                args=(owner,provider,row['profile'],row['conversation'],row['id'])
                voice_context.hand_over_call(*(args+((row['principal'],) if row.get('principal') else ())))
        except Exception: pass  # Like Hermes' own turn sync, memory is best effort and never fails the call.
    threading.Thread(target=run,name='beacon-call-hand-over',daemon=True).start()
_warmed=set()
def warm_memory(owner,provider,row,value):
    """The owner's first final words start the memory provider's recall in the background, once per call."""
    if uses_hermes_backend(row): return
    words=next((e['text'] for e in value['events'] if e.get('type')=='transcript' and e.get('role')=='user'
                and e.get('final') is True and isinstance(e.get('text'),str) and e['text'].strip()),'')
    if not words or row['id'] in _warmed: return
    if len(_warmed)>256: _warmed.clear()
    _warmed.add(row['id'])
    def run():
        try:
            args=(owner,provider,row['profile'],row['conversation'],row['id'],words)
            voice_context.warm_recall(*(args+((row['principal'],) if row.get('principal') else ())))
        except Exception: pass  # A missing provider only means no head start.
    threading.Thread(target=run,name='beacon-call-recall',daemon=True).start()
_swept_until={}
_swept_calls=set()
def sweep_unended_calls(owner,provider,profile):
    """A call the phone never ended is closed as failed after five minutes; its finished exchanges still go to memory, once."""
    key=(owner,profile);now=time.monotonic()
    if now<_swept_until.get(key,0): return
    _swept_until[key]=now+60
    with mobile.connect() as conn:
        rows=conn.execute("""SELECT c.id,c.profile,c.conversation,c.voice_config,c.principal FROM calls c
            WHERE c.owner=? AND c.profile=? AND c.closed=1 AND c.status='failed' AND c.ended>?
              AND c.private=0 AND COALESCE(json_extract(c.receipt,'$.failed'),0)!=1
              AND EXISTS(SELECT 1 FROM timeline t WHERE t.call_id=c.id AND json_extract(t.payload,'$.type')='transcript')
              AND NOT EXISTS(SELECT 1 FROM timeline t WHERE t.call_id=c.id AND t.event_id='memory:handed-over')
            ORDER BY c.ended DESC,c.rowid DESC LIMIT 20""",(owner,profile,time.time()-86400)).fetchall()
    if len(_swept_calls)>256: _swept_calls.clear()
    # Each call is tried once per run (a provider that was down is not asked again every minute), at most three a minute.
    for row in [row for row in rows if row['id'] not in _swept_calls][:3]:
        _swept_calls.add(row['id']);hand_over(owner,provider,dict(row))
_forget_until={}
def forget_deleted_chats(owner,profile):
    """What was said in the calls of a chat he deleted goes within the hour. Deleting is final: when Hermes' store cannot tell, or a batch
    left some, the next pass looks again."""
    key=(owner,profile);now=time.monotonic()
    if now<_forget_until.get(key,0): return
    try:
        chats=mobile.chats_with_calls(owner,profile)
        gone=native.gone_chats(profile,chats) if chats else ()
        if gone is None: raise LookupError('Native store unavailable')
        _forget_until[key]=now+3600 if not gone or mobile.forget_calls(owner,profile,sorted(gone)) else 0
    except Exception as exc:
        if _forget_until.get(key)!=-1: logging.getLogger(__name__).warning('Beacon could not look for deleted chats: %s',type(exc).__name__)
        _forget_until[key]=-1  # said once, until a pass works again
_posts_until={}
_posts_logged=set()
def flush_held_posts(owner,provider,profile):
    """Scheduled posts a thread could not take mid-turn go in once that turn ended, and only then notify the phone."""
    key=(owner,profile);now=time.monotonic()
    if now<_posts_until.get(key,0): return
    _posts_until[key]=now+15
    for row in mobile.held_posts(owner,profile,limit=mobile.MAX_HELD_POSTS):
        try:
            conversation,principal=native.saved_destination(owner,provider,profile,row['conversation'])
            native.post(owner,provider,profile,conversation,row['key'],row['text'],row['name'],row['native_job_id'])
        except ValueError:
            logging.getLogger(__name__).warning('Beacon dropped scheduled post %s: it can never land',row['key'])
            mobile.drop_held_post(owner,profile,row['key']);continue
        except Exception as exc:
            # Mid-turn, a busy store or a thread that is gone: the next pass tries again, and a post that never lands expires after a day.
            if type(exc).__name__ not in native.POST_BUSY and row['key'] not in _posts_logged:
                if len(_posts_logged)>256: _posts_logged.clear()
                _posts_logged.add(row['key'])
                logging.getLogger(__name__).info('Beacon scheduled post %s waits: %s',row['key'],type(exc).__name__)
            continue
        try:
            mobile.enqueue_task_result(owner,profile,conversation,row['key'],row['text'][:4000],principal,row['native_job_id'],row['name'],notify=False if row.get('quiet') else None)
        except ValueError:
            logging.getLogger(__name__).warning('Beacon dropped invalid notice for scheduled post %s',row['key'])
        except Exception:
            continue
        mobile.drop_held_post(owner,profile,row['key'])
@router.post('/mobile/calls')
async def calls(request:Request):
    return await grant_call(request,await body(request))
@router.post('/mobile/hedged-calls')
async def calls_hedge(request:Request):
    # A hedged copy only exists for an idempotent plugin; the stored id makes it answer the original call.
    value=await body(request)
    try: client_request_id=mobile.client_request_id(value)
    except ValueError: raise HTTPException(400,'Invalid client request id') from None
    if not client_request_id: raise HTTPException(400,'A hedged call start requires client_request_id')
    return await grant_call(request,value)
async def grant_call(request:Request,value:dict):
    canonical=sys.modules['beacon_canonical_transport']
    wait_ms=request.query_params.get('proof_wait_ms','')
    deadline=time.monotonic()+(min(int(wait_ms)/1000,canonical.BOUNDED_SECONDS)
                               if re.fullmatch(r'[0-9]{1,5}',wait_ms) else canonical.BOUNDED_SECONDS)
    def grant():
        # One thread for the whole grant: reserve-only, nothing spoken or looked up for the model here.
        owner,provider,profile,cfg=identity(request,value.get('profile'))
        principal=voice_principal(request,owner,provider)
        _client_key_mode(value)
        try: client_request_id=mobile.client_request_id(value)
        except ValueError: raise HTTPException(400,'Invalid client request id') from None
        requested=value['voice_provider']
        if requested not in voice_models.PROVIDERS: raise HTTPException(400,'Unknown voice model')
        wants_token=value.get('voice_token') is True
        selected=value.get('conversation_id')
        # A retried call start must not make a second chat. The same owner/profile/start id is serialized in
        # this process and answered from the stored call; the partial unique index covers other processes.
        lock=mobile.call_lock('client-request:'+owner+'\x00'+profile+'\x00'+client_request_id) if client_request_id else nullcontext()
        with lock:
            if client_request_id:
                try: existing=mobile.existing_grant(owner,profile,client_request_id,rejoin=True)
                except ValueError as exc:
                    raise HTTPException(409,str(exc)) from None
                if existing is not None:
                    if isinstance(selected,str) and selected and selected!=existing['conversation_id']:
                        if safely(voice_conversation,owner,provider,profile,selected,principal)==existing['conversation_id']:
                            existing['conversation_id']=selected
                    if wants_token: existing=voice_tokens.attach(existing,existing.get('provider',''),profile)
                    existing.pop('closed',None);existing.pop('ended',None)
                    return existing
            native_home=safely(native.profile_fingerprint,profile) if principal else None
            selection=voice_models.provider_selection(mobile,owner,profile,cfg,requested)
            conversation=selected
            if conversation:
                if principal:
                    # A create whose socket confirmation was lost is retired here, only on the owner's
                    # explicit call start and only from its exact native receipt.
                    safely(native.reconcile_created,mobile,owner,provider,profile,conversation,principal)
                    canonical.wait_for_link(owner,provider,profile,native_home,principal,conversation,deadline=deadline)
                conversation=reject_unowned_conversation(owner,provider,profile,conversation,principal,True)
                safely(native.reserve_conversation,*(owner,provider,profile,conversation)+((principal,) if principal else ()))
            else:
                with mobile.connect() as conn:
                    if mobile.active_calls(conn,owner)>=mobile.MAX_ACTIVE_CALLS:
                        raise HTTPException(409,'Active call limit reached')
                conversation=safely(native.create,*(owner,provider,profile)+((principal,) if principal else ()))
            if principal and safely(native.profile_fingerprint,profile)!=native_home:
                raise HTTPException(409,'Native profile changed before call reservation')
            binding=(native_home,native.execution_subject(owner,provider,principal)) if principal else ()
            # Decided once: everything the call does later reads this mark from its row.
            private=activity.private_mark(native,profile,conversation) if selected else 0
            result=safely(mobile.reserve,owner,profile,conversation,selection,principal or '',*binding,client_request_id=client_request_id,private=private)
            if selected and result['conversation_id']==conversation: result['conversation_id']=selected
            # The conversation was verified just now: the call's own requests need not verify it again.
            remember_call_authority(result['call_id'],owner,provider,principal or '',profile)
            safely(note_phone_activity,profile)
            return voice_tokens.attach(result,requested,profile) if wants_token else result
    return await asyncio.to_thread(grant)
@router.get('/mobile/calls/{call_id}')
async def get_call(call_id:str,request:Request):
    owner,provider,row,cfg=await call(request,call_id)
    start_watch(owner,provider,row['profile'])
    def read():
        note_phone_activity(row['profile'])
        return call_status(row,owner)
    return await asyncio.to_thread(read)
@router.delete('/mobile/calls/{call_id}')
async def close_call(call_id:str,request:Request):
    owner,provider,row,cfg=await call(request,call_id)
    value=await body(request,2048)
    if set(value)-{'failed'} or type(value.get('failed',False)) is not bool:
        raise HTTPException(400,'Invalid call failure flag')
    ended=time.time()
    def close():
        with mobile.LOCK,mobile.connect() as conn:
            current=mobile.owned(conn,call_id,owner)
            receipt=json.loads(current['receipt'])
            # A closed call keeps its verdict: a replayed close reports it and never rewrites it.
            if value.get('failed') and not current['closed']: receipt['failed']=True
            current['receipt']=json.dumps(receipt)
            conn.execute('UPDATE calls SET closed=1,ended=COALESCE(ended,?),receipt=? WHERE id=? AND owner=? AND profile=?',
                         (ended,current['receipt'],call_id,owner,current['profile']))
        return current
    row=await asyncio.to_thread(close)
    start_watch(owner,provider,row['profile'])
    row['closed']=1;row['ended']=row['ended'] or ended
    clear_lookup_counts(call_id)
    hand_over(owner,provider,row,bool(json.loads(row['receipt']).get('failed')))
    return mobile.status(row)
@router.post('/mobile/calls/{call_id}/events')
async def events(call_id:str,request:Request):
    value=await body(request)
    late=value.get('late_transcript') is True
    owner,provider,row,_=await call(request,call_id,not late)
    def store():
        if late:
            chat=value.get('conversation_id')
            if row['private'] or not isinstance(chat,str) or (chat!=row['conversation'] and
                    voice_conversation(owner,provider,row['profile'],chat,row.get('principal'))!=row['conversation']):
                raise HTTPException(409,'Late captions do not belong to this call')
        else: note_phone_activity(row['profile'])
        return safely(mobile.events,call_id,owner,value,late_chat=row['conversation'] if late else None)
    result=await asyncio.to_thread(store)
    if not late: warm_memory(owner,provider,row,value)
    return result
@router.post('/mobile/calls/{call_id}/finalize')
async def finalize(call_id:str,request:Request):
    value=await body(request,1024);owner,provider,row,_=await call(request,call_id)
    result=await asyncio.to_thread(safely,mobile.finalize,call_id,owner,value)
    clear_lookup_counts(call_id)
    start_watch(owner,provider,row['profile'])
    hand_over(owner,provider,row,bool(result.get('failed')))
    return result
@router.post('/mobile/calls/{call_id}/jobs')
async def jobs(call_id:str,request:Request):
    value=await body(request,4096);owner,provider,row,cfg=await call(request,call_id)
    principal=voice_principal(request,owner,provider)
    for name in ('stored_session_id','runtime_session_id','request_id'): safely(mobile.ident,value.get(name))
    if uses_hermes_backend(row) and value['stored_session_id']!=row['conversation']:
        raise HTTPException(409,'Native job belongs to another conversation')
    history=await asyncio.to_thread(safely,native.verify,owner,provider,row['profile'],value['stored_session_id'],value['runtime_session_id'])
    user_row_id=value.get('user_row_id')
    prompt=next((m for m in history.get('messages',[]) if m.get('role')=='user' and m.get('row_id',m.get('_row_id'))==user_row_id),None)
    if type(user_row_id) is not int or not prompt:
        raise HTTPException(409,'Actual prompt.submit user_row_id required')
    epoch=native_replay_epoch()
    if epoch is None: raise HTTPException(503,'Native replay unavailable')
    jid=uuid.uuid4().hex
    title=value.get('title','Hermes work')
    if not isinstance(title,str) or len(title)>120: raise HTTPException(400,'Invalid title')
    def register():
        with mobile.LOCK,mobile.connect() as conn:
            current=safely(mobile.owned,conn,call_id,owner,row['profile'])
            if uses_hermes_backend(current) and value['stored_session_id']!=current['conversation']:
                raise HTTPException(409,'Native job belongs to another conversation')
            existing=conn.execute('SELECT * FROM jobs WHERE owner=? AND profile=? AND request=?',(owner,row['profile'],value['request_id'])).fetchone()
            if existing:
                if existing['runtime']!=value['runtime_session_id'] or existing['stored']!=value['stored_session_id'] or existing['call_id']!=call_id: raise HTTPException(409,'Conflicting job registration')
                if existing['submission_digest'] and existing['principal']!=principal: raise HTTPException(403,'Work principal mismatch')
                if existing['submission_digest'] and existing['status']=='awaiting_admission' and existing['provider']==provider:
                    continuation=sys.modules['beacon_voice_continuation']
                    text=prompt.get('text',prompt.get('content',''))
                    if not continuation.matches_input(text,existing['submission_digest']):
                        raise HTTPException(409,'Conflicting native user row')
                    if bool(existing['callback'])!=bool(value.get('callback')): raise HTTPException(409,'Conflicting callback choice')
                    conn.execute("UPDATE jobs SET epoch=?,seq=?,status='watching',history_updated=? WHERE id=? AND status='awaiting_admission'",
                                 (epoch,user_row_id,time.time(),existing['id']))
                    return {'job_id':existing['id'],'status':'working','user_row_id':user_row_id,'request_id':existing['request'],'stored_session_id':existing['stored'],'runtime_session_id':existing['runtime']}
                if existing['seq']!=user_row_id: raise HTTPException(409,'Conflicting job registration')
                return job_status(dict(existing))
            safely(mobile.owned,conn,call_id,owner,row['profile'],True)
            if conn.execute("SELECT COUNT(*) FROM jobs WHERE owner=? AND profile=? AND epoch=? AND status IN ('watching','needs_input')",(owner,row['profile'],epoch)).fetchone()[0]>=512: raise HTTPException(409,'Native watch capacity reached')
            if conn.execute('SELECT COUNT(*) FROM jobs WHERE call_id=?',(call_id,)).fetchone()[0]>=64: raise HTTPException(409,'Job linkage capacity reached')
            if conn.execute('SELECT 1 FROM jobs WHERE owner=? AND profile=? AND stored=? AND seq=?',(owner,row['profile'],value['stored_session_id'],user_row_id)).fetchone(): raise HTTPException(409,'Native user row already linked')
            conn.execute('INSERT INTO jobs(id,call_id,owner,profile,stored,runtime,request,title,callback,epoch,seq,status,history_updated) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)',
                (jid,call_id,owner,row['profile'],value['stored_session_id'],value['runtime_session_id'],value['request_id'],title,int(value.get('callback') is True),epoch,user_row_id,'watching',time.time()))
        return {'job_id':jid,'status':'working','user_row_id':user_row_id,'request_id':value['request_id'],'stored_session_id':value['stored_session_id'],'runtime_session_id':value['runtime_session_id']}
    result=await asyncio.to_thread(register)
    start_watch(owner,provider,row['profile'])
    return result

def voice_principal(request,owner,provider):
    state=getattr(request,'state',None)
    session=getattr(state,'session',None)
    if (session is None or getattr(session,'user_id',None)!=owner or getattr(session,'provider',None)!=provider
            or not isinstance(getattr(session,'issuer',None),str)
            or getattr(state,'native_http_principal',None) is not None):
        return None
    from gateway.session_identity import authenticated_subject
    principal=sys.modules['beacon_gateway_tools'].request_principal(request,owner,provider)
    expected=authenticated_subject({'user_id':owner,'provider':provider,'issuer':session.issuer})
    return principal if principal==expected else None

def verify_voice_stored(owner,provider,profile,stored,principal=None,resolve_stored=None):
    if principal and resolve_stored is not None:
        return native.verify(owner,provider,profile,stored,None,True,principal,resolve_stored)
    if principal: return native.verify(owner,provider,profile,stored,None,True,principal)
    return native.verify(owner,provider,profile,stored)

def verify_voice_saved(owner,provider,profile,stored):
    """The rule background work proves a saved chat with, asked about the chat this request just registered."""
    return native.saved_destination(owner,provider,profile,stored)[1]

@router.post('/mobile/calls/{call_id}/work')
async def prepare_voice_work(call_id:str,request:Request):
    value=await body(request,65536)
    owner,provider,row,_=await call(request,call_id)
    await refuse_while_updating()
    principal=voice_principal(request,owner,provider)
    def verify_canonical(profile,stored,runtime):
        return sys.modules['beacon_canonical_transport'].verify_live_session(request,profile,stored,runtime)
    def prepare():
        stored=value.get('stored_session_id')
        conversation=row['conversation']
        if isinstance(stored,str) and stored!=conversation and value.get('runtime_session_id')==conversation:
            if voice_conversation(owner,provider,row['profile'],stored,principal)==conversation:
                value['stored_session_id']=conversation
        return sys.modules['beacon_voice_continuation'].prepare(mobile,native,owner,provider,principal or '',row,value,verify_canonical)
    return await feature(prepare,timeout=8)
@router.post('/mobile/calls/{call_id}/callback')
async def callback(call_id:str,request:Request):
    value=await body(request,1024);owner,provider,row,_=await call(request,call_id)
    if set(value)-{'scope','job_id','enabled'} or type(value.get('enabled',True)) is not bool: raise HTTPException(400,'Invalid callback consent')
    if value.get('scope','latest') not in ('latest','all'): raise HTTPException(400,'Invalid callback scope')
    def subscribe():
        with mobile.LOCK,mobile.connect() as conn:
            conn.execute('BEGIN IMMEDIATE')
            safely(mobile.owned,conn,call_id,owner,row['profile'],True)
            found=conn.execute("SELECT * FROM jobs WHERE call_id=? AND owner=? AND (provider='' OR provider=?) ORDER BY rowid DESC",(call_id,owner,provider)).fetchall()
            if value.get('job_id'): found=[r for r in found if r['id']==value['job_id']]
            elif value.get('scope','latest')=='latest': found=found[:1]
            if not found: raise HTTPException(404,'Owned native job unavailable')
            if any(r['principal'] and r['principal']!=voice_principal(request,owner,provider) for r in found): raise HTTPException(403,'Callback principal mismatch')
            for r in found: conn.execute('UPDATE jobs SET callback=?,callback_consent=?,history_updated=? WHERE id=?',
                                        (int(value.get('enabled',True)),'requested' if value.get('enabled',True) else 'declined',time.time(),r['id']))
        return found
    rows=await asyncio.to_thread(subscribe)
    start_watch(owner,provider,row['profile'])
    return {'subscribed':value.get('enabled',True),'job_ids':[r['id'] for r in rows]}
_UNCONFIRMED_JOB_ERROR='Native Hermes turn outcome is unconfirmed; review the native session before retrying.'
_PENDING_JOB_ERROR='Native Hermes outcome is unconfirmed; monitoring continues. Do not retry automatically.'
_MISSING_SESSION_ERROR='Native Hermes session no longer exists'

def native_replay_epoch():
    try:
        from tui_gateway import event_replay
        epoch=event_replay.replay_epoch()
        return epoch if isinstance(epoch,str) and epoch else None
    except Exception: return None

def job_status(job):
    mapped={'watching':'working','completed':'done','callback_pending':'done','failed':'failed','cancelled':'cancelled','needs_input':'needs_input','queued':'queued','awaiting_admission':'submission_unconfirmed','unknown':'uncertain'}
    result={'job_id':job['id'],'request_id':job['request'],'stored_session_id':job['stored'],'runtime_session_id':job['runtime'],'user_row_id':job['seq'],'status':mapped.get(job['status'],'working')}
    if job.get('tool_request'): result['tool_request_id']=job['tool_request']
    result['callback_consent']=job.get('callback_consent') or ('requested' if job.get('callback') else 'unset')
    if job.get('submission_digest') and job.get('epoch') in ('canonical','tool_receipt'):
        if job.get('admission'): result['admission_id']=job['admission']
        result['will_continue']=job['status'] in ('queued','watching','needs_input')
        if job.get('result'): result['result']=job['result']
        if job.get('error'): result['error']=job['error']
        return result
    missing=job.get('error','').partition('\n')[0]==_MISSING_SESSION_ERROR
    if job.get('status') in ('watching','needs_input') and (not (epoch:=native_replay_epoch()) or job.get('epoch')!=epoch):
        result.update(status='uncertain',error_code='native_turn_unconfirmed',error=_UNCONFIRMED_JOB_ERROR)
        return result
    if job.get('status')=='failed' and (job.get('error')==_UNCONFIRMED_JOB_ERROR or missing):
        result.update(status='uncertain',error_code='native_turn_unconfirmed')
    elif job.get('status')=='watching' and job.get('error')==_PENDING_JOB_ERROR:
        result.update(status='uncertain',error_code='native_turn_pending_confirmation',will_continue=True)
    if job.get('result'): result['result']=job['result']
    if job.get('error'): result['error']=_MISSING_SESSION_ERROR if missing else job['error']
    return result
def call_status(row,owner):
    with mobile.connect() as conn:
        jobs=[job_status(dict(j)) for j in conn.execute('SELECT * FROM jobs WHERE call_id=? AND owner=?',(row['id'],owner))]
    return {**mobile.status(row),'status':'closed' if row['closed'] else 'active','job_linkage':'row_bound','jobs':jobs}
def unconfirm_job(job_id):
    with mobile.LOCK,mobile.connect() as conn:
        conn.execute("UPDATE jobs SET status='failed',error=?,history_updated=? WHERE id=? AND status IN ('watching','needs_input')",(_UNCONFIRMED_JOB_ERROR,time.time(),job_id))

def watch_pending(job_id,pending,uncertain):
    marker=_PENDING_JOB_ERROR if uncertain and not pending else ''
    with mobile.LOCK,mobile.connect() as conn:
        # The watch pass prunes notices once, not once per waiting job.
        conn.execute("UPDATE jobs SET status=?,error=CASE WHEN ?<>'' THEN ? WHEN error=? THEN '' ELSE error END,history_updated=? WHERE id=? AND status IN ('watching','needs_input')",('needs_input' if pending else 'watching',marker,marker,_PENDING_JOB_ERROR,time.time(),job_id))

_activity_logged=set()

def note_phone_activity(profile):
    """Keep the agent phone's idle keeper from stopping it during a live call."""
    module = sys.modules.get('beacon_agent_phone_api')
    if module is not None:
        try:
            module.touch_call_activity(profile)
        except Exception:
            pass


PAIRING_PENDING='-pending.json'
PAIRING_PLATFORM=re.compile(r'[a-z0-9_]{1,32}')
PAIRING_REQUEST_ID=re.compile(r'[0-9a-f]{16}')

def pairing_requests(profile=None):
    """243: Hermes' own pending messaging pairing requests, read from the files its store keeps
    (`gateway/pairing.py:364` `_pending_path`, `:588` `list_pending`), in the directory Hermes' own resolver names
    (`hermes_constants.py:557` `get_hermes_dir`). Read only: nothing here creates, migrates or writes that directory, and only the
    platform and the request id leave it — never the DM'd code (`gateway/pairing.py:507-527` stores its hash alone) and never the
    stranger's id or name. A row Hermes itself would not approve (no hash and salt, or older than its own hour) is skipped.

    A profile's own gateway keeps its requests in that profile's home (`gateway/pairing.py:344-351` `PairingStore(profile=…)`), so
    [profile] reads there, the way `hermes -p <name> pairing list` does; without one, the launch home's store is the one read."""
    try:
        from hermes_constants import get_hermes_dir
        home=mobile.home()
        if profile:
            from hermes_cli import profiles as native_profiles
            home=native_profiles.get_profile_dir(profile)
        directory=get_hermes_dir('platforms/pairing','pairing',home=home)
        files=sorted(directory.glob('*'+PAIRING_PENDING))
    except (ImportError,AttributeError,OSError,ValueError): return []
    now=time.time();requests=[]
    for path in files:
        platform=path.name[:-len(PAIRING_PENDING)]
        if not PAIRING_PLATFORM.fullmatch(platform): continue
        try: rows=json.loads(path.read_text(encoding='utf-8'))
        except (OSError,ValueError): continue
        if not isinstance(rows,dict): continue
        for entry_id,entry in rows.items():
            if not isinstance(entry,dict): continue
            created=entry.get('created_at')
            if not isinstance(created,(int,float)) or now-created>mobile.PAIRING_NOTICE_SECONDS: continue
            if not (isinstance(entry.get('hash'),str) and isinstance(entry.get('salt'),str)): continue
            if not PAIRING_REQUEST_ID.fullmatch(str(entry_id)): continue
            requests.append({'key':platform+':'+str(entry_id),'platform':platform,'request_id':str(entry_id)})
    return requests

def watch(owner,provider,profile):
    sys.modules['beacon_voice_continuation'].sync(mobile,native,owner,provider,profile)
    # 243: someone new wrote to the bot on Telegram, Discord and their like, and Hermes holds their pairing request. Read first,
    # announce once; a Hermes without the pairing store (or with none pending) says nothing, and nothing here drops a push.
    try: mobile.note_pairing_requests(owner,profile,pairing_requests(profile))
    except Exception as exc: logging.getLogger(__name__).warning('Beacon could not read Hermes pairing requests: %s',type(exc).__name__)
    try: activity.sync(mobile,native,owner,provider,profile)
    except (ImportError,AttributeError,RuntimeError) as exc:
        # Native runtime or store unavailable: never invent or settle activity. Said once per kind, never with its text.
        if type(exc).__name__ not in _activity_logged:
            _activity_logged.add(type(exc).__name__)
            logging.getLogger(__name__).warning('Beacon could not read live Hermes work for phone alerts: %s',type(exc).__name__)
    sys.modules['beacon_observers'].settle_expired(mobile,owner,profile)
    epoch=native_replay_epoch()
    with mobile.connect() as conn: rows=[dict(r) for r in conn.execute("SELECT * FROM jobs WHERE owner=? AND profile=? AND (provider='' OR provider=?) AND ((epoch=? AND status IN ('watching','needs_input')) OR (status='completed' AND callback=1)) ORDER BY rowid LIMIT 512",(owner,profile,provider,epoch))]
    settled=[]
    for job in rows:
        if job['status'] in ('watching','needs_input'):
            stage='binding'
            try:
                native.verify(owner,provider,profile,job['stored'],job['runtime'],False)
                from tui_gateway import server,event_replay
                with server._sessions_lock:
                    record=server._sessions.get(job['runtime'],{})
                # Native emits its normal terminal event before clearing running under this lock.
                idle=False;uncertain_pending=True
                if lock:=record.get('history_lock'):
                    with lock:
                        inflight=record.get('inflight_turn')
                        terminal_inflight=isinstance(inflight,dict) and inflight.get('streaming') is False and inflight.get('status')=='error'
                        queued=bool(record.get('queued_prompt') or record.get('queued_prompts'))
                        active_inflight=isinstance(inflight,dict) and inflight.get('streaming') is True
                        idle=(record.get('running') is False and not record.get('lazy') and not queued
                              and (inflight is None or terminal_inflight))
                        uncertain_pending=bool(record.get('lazy') or (not idle and record.get('running') is not True
                                                and not queued and not active_inflight))
                # Native completion includes a persisted_turn receipt anchored to the
                # actual user row. Older completion and unrelated prompts never match.
                proof=None
                if event_replay.replay_epoch()==job['epoch']:
                    for event in event_replay.events_since(job['runtime'],0):
                        payload=event.get('payload',{})
                        if event.get('type')=='message.complete' and payload.get('persisted_turn',{}).get('user_row_id')==job['seq']:
                            proof=payload
                if not proof and idle:
                    unconfirm_job(job['id'])
                    continue
                if not proof:
                    try:
                        from tui_gateway import server_requests
                        staged=record.get('_submit_user_row') or {}
                        pending=server_requests.open_requests(job['runtime']) if staged.get('_row_id')==job['seq'] else []
                    except (ImportError,AttributeError): pending=[]
                    watch_pending(job['id'],bool(pending),uncertain_pending)
                    continue
                terminal={'complete':'completed','error':'failed','interrupted':'cancelled','cancelled':'cancelled'}.get(proof.get('status'))
                if not terminal:
                    if idle: unconfirm_job(job['id'])
                    else: watch_pending(job['id'],False,uncertain_pending)
                    continue
                receipt=proof.get('persisted_turn',{})
                if terminal=='completed':
                    stage='history'
                    history=native.verify(owner,provider,profile,job['stored'],job['runtime'],True)
                    final_id=receipt.get('final_assistant_row_id')
                    final=next((m for m in history.get('messages',[]) if m.get('row_id',m.get('_row_id'))==final_id and m.get('role')=='assistant'),None)
                    if type(final_id) is not int or final_id<=0 or not final:
                        if idle: unconfirm_job(job['id'])
                        else: watch_pending(job['id'],False,uncertain_pending)
                        continue
                    # The call hears the file's name, never a path to read aloud.
                    text=mobile.named_files(final.get('text',final.get('content','')),after=mobile.CALL_FILE_NOTE)
                else: text=''
                with mobile.LOCK,mobile.connect() as conn:
                    updated=conn.execute("UPDATE jobs SET status=?,result=?,error=?,history_updated=? WHERE id=? AND status IN ('watching','needs_input')",(terminal,text[:65536],('Native Hermes turn failed; review the native session.' if terminal=='failed' else ''),time.time(),job['id']))
                if not updated.rowcount: continue
            except LookupError as exc:
                reason={'Native stored conversation not owned':'stored_owner','Native session not owned':'runtime_owner',
                        'Native runtime unavailable':'runtime_missing',
                        'Native profile mismatch':'profile','Native session is not a compression continuation':'lineage',
                        'Native compression lineage not owned':'lineage_owner',
                        'Native session unavailable or forbidden':'rpc'}.get(str(exc),'unclassified')
                logging.getLogger(__name__).warning('Beacon native watch verification refused: stage=%s reason=%s',stage,reason)
                with mobile.LOCK,mobile.connect() as conn:
                    # Profile-routed logs may be unavailable; retain only fixed labels with the verdict.
                    conn.execute("UPDATE jobs SET status='failed',error=?,history_updated=? WHERE id=? AND status IN ('watching','needs_input')",(_MISSING_SESSION_ERROR+'\n'+stage+':'+reason,time.time(),job['id']))
                continue
            except Exception:
                watch_pending(job['id'],False,True)
                continue
        if job['status']=='completed' or job.get('epoch') in ('canonical','tool_receipt'):
            principal=job.get('principal') or None
            if job.get('epoch') in ('canonical','tool_receipt') and (not principal or job.get('provider')!=provider):
                continue
            try: verify_voice_stored(owner,provider,profile,job['stored'],principal)
            except Exception: continue
            if job.get('epoch') in ('canonical','tool_receipt') and job['status']=='completed':
                try:
                    if not sys.modules['beacon_voice_continuation'].confirmed_completion(mobile,job): continue
                except Exception: continue
        settled.append(job)
    if settled:
        # One connection, one prune and one read of the settled jobs for the whole pass (not one of each per job).
        with mobile.LOCK,mobile.connect() as conn:
            conn.execute('BEGIN IMMEDIATE')
            mobile.prune_notices(conn)
            active=mobile.active_calls(conn,owner)
            count=conn.execute('SELECT COUNT(*) FROM notices').fetchone()[0]
            fresh={r['id']:r for r in conn.execute('SELECT j.id,j.status,j.callback,j.principal,j.provider,j.epoch,j.stored,c.closed AS call_closed,c.principal AS call_principal,c.conversation AS call_conversation FROM jobs j LEFT JOIN calls c ON c.id=j.call_id WHERE j.id IN (%s)'%','.join('?'*len(settled)),[j['id'] for j in settled])}
            for job in settled:
                current=fresh.get(job['id'])
                if (not current or current['epoch']!=job.get('epoch') or current['stored']!=job['stored'] or
                        current['principal']!=(job.get('principal') or '') or current['provider']!=(job.get('provider') or '') or
                        current['call_conversation']!=current['stored']):
                    continue
                if (current and current['epoch'] in ('canonical','tool_receipt') and
                        (not current['principal'] or current['principal']!=job.get('principal') or
                         current['principal']!=current['call_principal'] or current['provider']!=provider or
                         current['stored']!=job['stored'] or current['call_conversation']!=current['stored'])):
                    continue
                if current and current['status']=='completed' and current['callback'] and current['call_closed'] and not active and count<10000:
                    nid=uuid.uuid4().hex
                    conn.execute('INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,job_id,reason,principal) VALUES(?,?,?,?,?,?,?,?,?,?)',(nid,owner,profile,'incoming_call',job['stored'],time.time(),time.time()+120,job['id'],job['title'],current['principal'] or ''))
                    conn.execute("UPDATE jobs SET status='callback_pending',history_updated=? WHERE id=?",(time.time(),job['id']))
                    count+=1
    activate(owner,profile)
_passes={}  # the passes start_watch has running, and whether another was asked for since
def start_watch(owner,provider,profile):
    """The pass the watcher makes, started and not waited for: with the dashboard inside Hermes' gateway there is no watcher. One runs at a
    time for a profile; a request that comes meanwhile has it run once more, so what that request stored is seen."""
    key=(owner,provider,profile)
    with _TABLES_LOCK:
        running=key in _passes;_passes[key]=running
    if running: return
    def run():
        while True:
            try: watch(owner,provider,profile)
            except Exception: pass  # The next pass reads the same rows again.
            with _TABLES_LOCK:
                if not _passes[key]: del _passes[key];return
                _passes[key]=False
    asyncio.get_running_loop().run_in_executor(None,run)
def task_clock(profile):
    now=proactive.profile_now(profile)
    return getattr(now.tzinfo,'key',None) or now.tzname()
@router.get('/mobile/private-toolsets')
async def private_toolsets(request:Request):
    _,_,profile,_=await identity_async(request)
    names=sys.modules['beacon_gateway_tools'].private_toolsets
    return {'toolsets':await feature(voice_context.scoped,profile,lambda root:names(),timeout=8)}
@router.get('/mobile/tasks/capabilities')
async def task_capabilities(request:Request):
    owner,provider,profile,cfg=await identity_async(request)
    zone=await feature(task_clock,profile,timeout=8)
    ready=cfg.get('scheduled_callbacks_enabled') is True and bool(cfg.get('scheduled_callback_conversation_id')) and bool(zone)
    try: callbacks=await feature(sys.modules['beacon_callbacks'].reasons,mobile,owner,provider,profile,timeout=8)
    except HTTPException: callbacks={}  # reasons are extra; the clock and check-up state still answer
    checkups=sys.modules['beacon_checkups']
    every=await feature(checkups.cadence,mobile,owner,profile,timeout=8)
    return {'timezone':zone,'checkups_ready':ready,'callbacks':callbacks,'checkup_cadence':every,'checkup_cadences':list(checkups.CADENCES),
            'checkups_preview':'Check-ins '+checkups.CADENCE_NAMES[every]+', 10:00 inclusive to 22:00 exclusive, profile local time; busy and missed check-ins are skipped.'}
@router.post('/mobile/tasks/checkups')
async def create_checkups(request:Request):
    value=await body(request,1024)
    # An older app sends nothing and keeps the saved frequency; the app's How often sends one of checkups.CADENCES.
    if set(value)-{'cadence'}: raise HTTPException(400,'Only how often Beacon checks in can be chosen')
    checkups=sys.modules['beacon_checkups']
    if 'cadence' in value and value['cadence'] not in checkups.CADENCES: raise HTTPException(400,'Choose how often Beacon checks in')
    owner,provider,profile,cfg=await identity_async(request)
    if cfg.get('scheduled_callbacks_enabled') is not True: raise HTTPException(409,'Scheduled callbacks are disabled on the host')
    stored=cfg.get('scheduled_callback_conversation_id')
    try: await feature(native.saved_destination,owner,provider,profile,stored,voice_principal(request,owner,provider),timeout=8,lookup_message=NO_OWNED_CHAT)
    except HTTPException as exc:
        if exc.status_code==404: raise HTTPException(409,NO_OWNED_CHAT) from None
        raise
    if not await feature(task_clock,profile,timeout=8): raise HTTPException(409,'The native profile timezone is unavailable')
    if 'cadence' in value: await feature(checkups.set_cadence,mobile,owner,profile,value['cadence'],timeout=8)
    every=await feature(checkups.cadence,mobile,owner,profile,timeout=8)
    return await task_install(install_checkup_task,profile,every)
async def task_install(fn,*args):
    try: return await feature(fn,*args,timeout=8)
    except HTTPException as exc:
        if exc.status_code==504: raise HTTPException(504,'Task creation status is unknown. Refresh Tasks before retrying; the native save may still finish.') from None
        raise

def install_checkup_task(profile,every='random'):
    with mobile.LOCK: return _install_checkup_task(profile,every)

def _install_checkup_task(profile,every='random'):
    from hermes_cli.web_server_cron import _cron_profile_home,_call_cron_for_profile,_create_cron_job_sync
    from hermes_cli.web_models import CronJobCreate
    _,home=_cron_profile_home(profile)
    # The name says how often, so Schedules reads the same as Settings › Assistant › Check-in calls.
    name='Beacon check-ins · '+sys.modules['beacon_checkups'].CADENCE_NAMES.get(every,'3–4 daily')+' · local 10–22'
    existing=_call_cron_for_profile(profile,'list_jobs',True)
    matches=[job for job in existing if job.get('script')=='beacon-checkups.py']
    if len(matches)>1: raise RuntimeError('Multiple Beacon check-up tasks require host inspection')
    scripts=Path(home)/'scripts'
    scripts.mkdir(parents=True,exist_ok=True)
    if scripts.is_symlink() or getattr(scripts,'is_junction',lambda:False)() or scripts.resolve().parent!=Path(home).resolve(): raise ValueError('Unsafe scripts directory')
    target=scripts/'beacon-checkups.py'
    if target.is_symlink() or getattr(target,'is_junction',lambda:False)(): raise ValueError('Unsafe check-up script')
    source=("import hermes_time\nhermes_timezone=hermes_time.get_timezone_name()\nhermes_now=hermes_time.now()\nimport os\nos.environ['HERMES_HOME']="+repr(str(mobile.home()))+
            "\nimport importlib.util\nfrom pathlib import Path\nspec=importlib.util.spec_from_file_location('beacon_checkups',"+repr(str(ROOT/'checkups.py'))+")\nmodule=importlib.util.module_from_spec(spec)\nspec.loader.exec_module(module)\nmodule.run("+repr(str(ROOT))+","+repr(profile)+",hermes_timezone,hermes_now)\n")
    legacy=("import importlib.util\nfrom pathlib import Path\nspec=importlib.util.spec_from_file_location('beacon_checkups',"+repr(str(ROOT/'checkups.py'))+")\nmodule=importlib.util.module_from_spec(spec)\nspec.loader.exec_module(module)\nmodule.run("+repr(str(ROOT))+","+repr(profile)+")\n")
    if target.exists() and target.read_text(encoding='utf-8') not in (source,legacy): raise ValueError('Existing check-up script differs; review it on the host')
    target.write_text(source,encoding='utf-8')
    if matches:
        if matches[0].get('name')!=name:
            renamed=_call_cron_for_profile(profile,'update_job',matches[0]['id'],{'name':name})
            if not isinstance(renamed,dict): raise RuntimeError('Existing check-up task could not be renamed')
            matches[0]=renamed
        return {'job':matches[0],'existing':True}
    return {'job':_create_cron_job_sync(CronJobCreate(name=name,schedule='every 1m',prompt='Owner-requested check-in calls in the profile local 10:00–22:00 window; missed/busy check-ins skipped.',deliver='local',script='beacon-checkups.py',no_agent=True),profile),'existing':False}
# Phone access: Hermes asks, this phone approves. Only a linked phone of the owner may list, decide or answer a request.
def phone_device(request,owner,provider,profile):
    try: mobile.touch_device(owner,provider,profile,request.headers.get('x-beacon-device-id'),True,True)
    except LookupError as exc: raise HTTPException(403,str(exc)) from None
    return request.headers['x-beacon-device-id']
@router.post('/mobile/cache/lease')
async def cache_lease(request:Request):
    owner,provider,_,_=await identity_async(request)
    try: result=await asyncio.to_thread(mobile.renew_cache_lease,owner,provider,request.headers.get('x-beacon-device-id'))
    except LookupError as exc: raise HTTPException(403,str(exc) or 'device_required') from None
    return JSONResponse(result,headers={'Cache-Control':'no-store'})
def phone_request_id(value):
    if not isinstance(value,str) or not re.fullmatch(r'[0-9a-f]{32}',value): raise HTTPException(404,'Phone request not found')
    return value
@router.put('/mobile/phone/state')
async def phone_state(request:Request):
    value=await body(request,4096)
    owner,provider,_,_=await identity_async(request,owner_only=True)
    device=await asyncio.to_thread(phone_device,request,owner,provider,None)
    try: state=phone_tools.clean_state(value)
    except ValueError: raise HTTPException(400,'Invalid phone state') from None
    await asyncio.to_thread(mobile.phone_state_put,owner,device,state)
    return JSONResponse({'stored':True},headers={'Cache-Control':'no-store'})
@router.get('/mobile/phone/requests')
async def phone_requests(request:Request):
    owner,provider,profile,_=await identity_async(request)
    device=await asyncio.to_thread(phone_device,request,owner,provider,profile)
    rows=await asyncio.to_thread(mobile.phone_requests_open,owner,profile,device)
    # The phone's activity list keeps no words of a private chat's request, nor of one whose chat cannot be read (None).
    private=await asyncio.to_thread(activity.private_chats,native,profile,[row['session'] for row in rows])
    for row in rows:
        sid=row.pop('session')
        if private is None or sid in private: row['private']=True
    return JSONResponse({'requests':rows},headers={'Cache-Control':'no-store'})
@router.post('/mobile/phone/requests/{request_id}/decision')
async def phone_decision(request_id:str,request:Request):
    value=await body(request,256)
    if set(value)!={'approved'} or type(value['approved']) is not bool: raise HTTPException(400,'Invalid phone decision')
    owner,provider,profile,_=await identity_async(request)
    device=await asyncio.to_thread(phone_device,request,owner,provider,profile)
    try: await asyncio.to_thread(mobile.phone_request_decide,owner,profile,phone_request_id(request_id),value['approved'],device)
    except LookupError: raise HTTPException(404,'Phone request not found') from None
    except ValueError as exc: raise HTTPException(409,'expired' if str(exc)=='expired' else 'settled') from None
    return JSONResponse({'approved':value['approved']},headers={'Cache-Control':'no-store'})
@router.post('/mobile/phone/requests/{request_id}/result')
async def phone_result(request_id:str,request:Request):
    # 16,384 characters at four UTF-8 bytes each, plus 11 bytes for the {"result":...} envelope.
    value=await body(request,mobile.PHONE_RESULT_CHARS*4+11)
    if set(value)!={'result'} or not isinstance(value['result'],dict): raise HTTPException(400,'Invalid phone result')
    owner,provider,profile,_=await identity_async(request)
    device=await asyncio.to_thread(phone_device,request,owner,provider,profile)
    try: await asyncio.to_thread(mobile.phone_request_finish,owner,profile,phone_request_id(request_id),device,value['result'])
    except LookupError: raise HTTPException(404,'Phone request not found') from None
    except ValueError as exc: raise HTTPException(409 if str(exc)=='settled' else 400,'settled' if str(exc)=='settled' else 'Invalid phone result') from None
    return JSONResponse({'stored':True},headers={'Cache-Control':'no-store'})
@router.get('/mobile/notifications/targets')
async def targets(request:Request):
    owner,provider,profile,_=await identity_async(request)
    principal=voice_principal(request,owner,provider) or ''
    def read():
        with mobile.connect() as conn: rows=[dict(r) for r in conn.execute('SELECT id,profile,expires,payload FROM targets WHERE owner=? AND profile=? AND '+mobile.ACTIVE_TARGET,(owner,profile))]
        rows=[{k:v for k,v in row.items() if k!='payload'} for row in rows if _target_matches(row['payload'],principal)]
        return {'targets':[{**r,'target_id':r['id'],'kind':'fcm','revoked':r['expires']<=time.time(),**mobile.refs(owner,profile)} for r in rows]}
    return await asyncio.to_thread(read)

def _target_matches(payload,principal):
    try:
        value=json.loads(payload)
        return isinstance(value,dict) and (value.get('principal') or '')==(principal or '')
    except (TypeError,ValueError): return False
def firebase_sender_configured(cfg):
    credentials=cfg.get('firebase_credentials')
    if isinstance(credentials,dict): configured=credentials.get('type')=='service_account' and all(credentials.get(key) for key in ('project_id','client_email','private_key'))
    elif isinstance(credentials,str):
        try: configured=Path(credentials).is_file()
        except OSError: configured=False
    else: configured=False
    try: sdk=importlib.util.find_spec('firebase_admin') is not None
    except (ImportError,ValueError): sdk=False
    return bool(configured and sdk)

@router.get('/mobile/notifications/status')
async def notification_status(request:Request):
    owner,_,profile,cfg=await identity_async(request)
    result=await targets(request)
    def counts():
        with mobile.connect() as conn:
            pending=conn.execute("SELECT COUNT(*) FROM notices WHERE owner=? AND profile=? AND push='pending' AND state='pending' AND expires>?",(owner,profile,time.time())).fetchone()[0]
            accepted=conn.execute("SELECT COUNT(*) FROM notices WHERE owner=? AND profile=? AND push='sent'",(owner,profile)).fetchone()[0]
            failed=conn.execute("SELECT COUNT(*) FROM notice_deliveries d JOIN notices n ON n.id=d.event WHERE n.owner=? AND n.profile=? AND n.state='pending' AND n.expires>? AND d.accepted=0 AND d.last_error!=''",(owner,profile,time.time())).fetchone()[0]
        return pending,accepted,failed
    pending,accepted,failed=await asyncio.to_thread(counts)
    return {**result,'android_configured':firebase_sender_configured(cfg),'delivery':{'pending':pending,'sender_accepted':accepted,'device_delivery_confirmed':False,'last_error':'Some device deliveries need a retry.' if failed else ''},'producers':{'calls':True,'approvals':True,'messages':True,'tasks':True},'delivery_note':'Sender acceptance is not confirmation of device arrival.'}
@router.post('/mobile/notifications/test')
async def notification_test(request:Request):
    value=await body(request,1024)
    owner,provider,profile,cfg=await identity_async(request)
    if set(value)-{'kind','conversation_id'} or value.get('kind','fcm')!='fcm': raise HTTPException(400,'Only a synthetic FCM test is supported')
    # Test has its own opaque reference and never creates a chat/model run or callback.
    event_id=uuid.uuid4().hex
    def queue():
        with mobile.connect() as conn:
            if not conn.execute('SELECT 1 FROM targets WHERE owner=? AND profile=? AND expires>? AND '+mobile.ACTIVE_TARGET,(owner,profile,time.time())).fetchone(): raise HTTPException(409,'Register this phone before testing')
        with mobile.LOCK,mobile.connect() as conn:
            if conn.execute('SELECT COUNT(*) FROM notices').fetchone()[0]>=10000: raise HTTPException(409,'Notification capacity reached')
            conn.execute('INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,?,?,?,?,?,?)',(event_id,owner,profile,'test','notification-test',time.time(),time.time()+300))
        return {'event_id':event_id,'status':'queued','device_delivery_confirmed':False,**mobile.refs(owner,profile,'notification-test')}
    return await asyncio.to_thread(queue)
@router.post('/mobile/notifications/targets')
async def target(request:Request):
    value=await body(request,8192);owner,provider,profile,_=await identity_async(request,value.get('profile'))
    principal=voice_principal(request,owner,provider) or ''
    device_id=request.headers.get('x-beacon-device-id')
    tok=value.get('token') or value.get('fcm_token')
    package=value.get('package_name',_PRODUCTION_PACKAGE)
    if package not in _SUPPORTED_PHONE_PACKAGES: raise HTTPException(400,'Invalid Beacon package')
    tid=value.get('id') or value.get('device_id') or hashlib.sha256((owner+':'+profile+':'+package+':'+str(tok)+(('\0'+principal) if principal else '')).encode()).hexdigest()
    safely(mobile.ident,tid)
    if not isinstance(tok,str) or not 20<=len(tok)<=4096 or any(ord(c)<32 for c in tok): raise HTTPException(400,'Invalid FCM target')
    def register():
        with mobile.LOCK,mobile.connect() as conn:
            # Only a linked, active phone of the owner registers push, checked inside the registration lock so a concurrent removal cannot restore its token.
            try: mobile.touch_device(owner,provider,profile,device_id,False,True)
            except LookupError as exc: raise HTTPException(403,str(exc)) from None
            conn.execute('DELETE FROM targets WHERE expires<=?',(time.time(),))
            if conn.execute('SELECT COUNT(*) FROM targets').fetchone()[0]>=32 and not conn.execute('SELECT 1 FROM targets WHERE id=?',(tid,)).fetchone(): raise HTTPException(409,'Target capacity reached')
            old=conn.execute('SELECT owner,profile,token,payload FROM targets WHERE id=?',(tid,)).fetchone()
            if old and (old['owner']!=owner or old['profile']!=profile): raise HTTPException(409,'Target already owned')
            if old:
                try: previous=json.loads(old['payload']).get('principal') or ''
                except (TypeError,ValueError,AttributeError): previous=''
                if previous!=principal: raise HTTPException(409,'Target principal differs')
            if old and old['token']!=tok: conn.execute('DELETE FROM notice_deliveries WHERE target=?',(tid,))
            conn.execute('INSERT INTO targets VALUES(?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET token=excluded.token,expires=excluded.expires,payload=excluded.payload',(tid,owner,profile,tok,time.time()+30*86400,json.dumps({'package_name':package,'device_id':device_id,'principal':principal})))
        return {'id':tid,'target_id':tid,'registered':True,'target':{'id':tid,'target_id':tid,**mobile.refs(owner,profile)},**mobile.refs(owner,profile)}
    return await asyncio.to_thread(register)
@router.delete('/mobile/notifications/targets')
async def remove_target(request:Request):
    value=await body(request,1024);owner,provider,profile,_=await identity_async(request)
    principal=voice_principal(request,owner,provider)
    target=value.get('id',value.get('device_id'))
    if not isinstance(target,str) or not mobile.ID.fullmatch(target): raise HTTPException(400,'Choose a registered phone')
    def revoke():
        with mobile.LOCK,mobile.connect() as conn:
            row=conn.execute('SELECT payload FROM targets WHERE id=? AND owner=? AND profile=?',(target,owner,profile)).fetchone()
            if row and _target_matches(row['payload'],principal): conn.execute('DELETE FROM targets WHERE id=? AND owner=? AND profile=?',(target,owner,profile))
    await asyncio.to_thread(revoke)
    return {'revoked':True}
@router.delete('/mobile/notifications/targets/{target_id}')
async def remove_target_id(target_id:str,request:Request):
    owner,provider,profile,_=await identity_async(request)
    principal=voice_principal(request,owner,provider)
    def revoke():
        with mobile.LOCK,mobile.connect() as conn:
            row=conn.execute('SELECT payload FROM targets WHERE id=? AND owner=? AND profile=?',(target_id,owner,profile)).fetchone()
            if row and _target_matches(row['payload'],principal): conn.execute('DELETE FROM targets WHERE id=? AND owner=? AND profile=?',(target_id,owner,profile))
    await asyncio.to_thread(revoke)
    return {'revoked':True,'target_id':target_id}
@router.get('/mobile/release')
async def relayed_release(request:Request):
    """GitHub's own latest-release document as Hermes last read it; the phone checks it exactly as it checks GitHub's answer."""
    await identity_async(request)
    document=await asyncio.to_thread(mobile.latest_release_document)
    if document is None: raise HTTPException(404,'No release read yet')
    return Response(document,media_type='application/json')
@router.get('/mobile/notifications/events')
async def notices(request:Request,after:str='0',wait:float=0):
    profiles_param=request.query_params.get('profiles','').strip()
    requested=None
    if profiles_param:
        requested=[p.strip() for p in profiles_param.split(',') if p.strip()]
        if not 1<=len(requested)<=64 or len(set(requested))!=len(requested): raise HTTPException(403,'Profile not authorized')
        owner,provider,_,cfg=await identity_async(request,owner_only=True)
        if any(p not in cfg['profiles'] for p in requested): raise HTTPException(403,'Profile not authorized')
        profile=requested[0]
    else:
        owner,provider,profile,_=await identity_async(request)
    listed=_names_listed[0]
    principal=voice_principal(request,owner,provider)
    # The phone reads who it is: a notice about this very phone is not for it (264).
    device=request.headers.get('x-beacon-device-id') or ''
    if requested is None:
        try: cursors={profile:int(after)}
        except (TypeError,ValueError): raise HTTPException(400,'Invalid cursor') from None
    else:
        values=after.split(',')
        if len(values)!=len(requested): raise HTTPException(400,'Invalid cursor')
        try: cursors={p:int(v) for p,v in zip(requested,values)}
        except (TypeError,ValueError): raise HTTPException(400,'Invalid cursor') from None
    if any(v<0 for v in cursors.values()): raise HTTPException(400,'Invalid cursor')
    duration=_bounded_event_wait(wait)
    # 209: a phone asking for these profiles keeps them hot, so the slower idle pass never delays a notice a phone is waiting on.
    for profile in ([profile] if requested is None else requested): mobile.note_profile_hot(owner,profile)
    def read_notices():
        if requested is None:
            rows,reset,cursor=_notices_after(owner,provider,profile,cursors[profile],principal,device)
            return rows,{profile:cursor},{profile} if reset else set()
        return _notices_after_profiles(owner,provider,requested,cursors,principal,device)
    async def snapshot():
        # Polls and probes share one upkeep pass a minute: the 3 s watcher already does the same work for every poller, and a probe
        # followed by its long poll would otherwise run the same pass twice (473).
        shared=(owner,tuple(sorted(cursors)))
        if time.monotonic()<_maintained_until.get(shared,0): return await asyncio.to_thread(read_notices)
        if len(_maintained_until)>=64: _maintained_until.clear()
        _maintained_until[shared]=time.monotonic()+POLL_MAINTENANCE_SECONDS
        def upkeep():
            mobile.prune_history(owner)
            sys.modules['beacon_callbacks'].prune_expired(mobile,native,owner)
        if _watch_task is None or _watch_task.done():
            # No watcher here (the dashboard inside Hermes' gateway): this pass is what finds the news.
            await asyncio.to_thread(upkeep)
            await asyncio.to_thread(watch,owner,provider,next(iter(cursors)))
            return await asyncio.to_thread(read_notices)
        found=await asyncio.to_thread(read_notices)
        asyncio.get_running_loop().run_in_executor(None,upkeep)  # the answer never waits for it
        return found
    async def answer():
        result={'events':await poll_events(rows,owner,provider),'next_cursor':max(next_cursors.values()) if next_cursors else 0,
                'profiles_revision':await asyncio.to_thread(_profiles_revision)}
        if requested is None:
            if resets: result['reset']=True
        else:
            result['cursors']=next_cursors
            result['multi_profile']=True
            if resets: result['reset_profiles']=sorted(resets)
        return result
    # 207: a notice this process wrote before this hold is the snapshot's own news; each poll counts the writes from where it started, so
    # another phone's poll can neither take this one's wake nor leave it waiting for one.
    seen_writes=await asyncio.to_thread(mobile.notice_writes)
    rows,next_cursors,resets=await snapshot()
    # A filtered page must not hide an eligible row behind it while the phone holds the poll open.
    while not rows and not resets and next_cursors!=cursors:
        cursors=next_cursors
        rows,next_cursors,resets=await asyncio.to_thread(read_notices)
    if resets or any(_wakes_phone(row) for row in rows) or duration<=0:
        return await answer()
    loop=asyncio.get_running_loop();deadline=loop.time()+duration
    probe=None;seen=None
    try:
        while True:
            remaining=deadline-loop.time()
            if remaining<=0: break
            woken=await loop.run_in_executor(_POLL_WAITS,mobile.wait_for_notice,seen_writes,min(POLL_INTERVAL_SECONDS,remaining))
            if _names_listed[0]!=listed: break  # 467: the phone reads the list again and asks for the names there are now
            if woken is not None:
                # A notice this process just wrote: read it now rather than wait for the version check.
                seen_writes=woken
                rows,next_cursors,resets=await asyncio.to_thread(read_notices)
                if resets or any(_wakes_phone(row) for row in rows): break
                if not rows: cursors=next_cursors
                if await request.is_disconnected(): break
                continue
            if probe is None:
                # Read the version before the query: a commit that lands before it is seen by the query, a later one by the version.
                probe=await asyncio.to_thread(mobile.connect,True)
                seen=await asyncio.to_thread(_data_version,probe)
            else:
                current=await asyncio.to_thread(_data_version,probe)
                if current==seen:
                    # Nothing was committed since the last look, so the notices cannot have changed.
                    if await request.is_disconnected(): break
                    continue
                seen=current
            rows,next_cursors,resets=await asyncio.to_thread(read_notices)
            if resets or any(_wakes_phone(row) for row in rows): break
            if not rows: cursors=next_cursors
            if await request.is_disconnected(): break
    finally:
        if probe is not None:
            try: probe.close()
            except Exception: pass
    return await answer()

_maintained_until={}
POLL_MAINTENANCE_SECONDS=60.0
# 193: a short stamp of the owner's profile list, so the phone re-reads Hermes' /api/profiles when it changes rather than on its own
# five-minute timer. Names and display names are what the phone shows; one native listing a minute at most.
PROFILES_REVISION_SECONDS=60.0
_profiles_revision_held=[0.0,'']
def _profiles_revision():
    if _profiles_revision_held[0]>time.monotonic(): return _profiles_revision_held[1]
    try:
        text='\n'.join('%s\x1f%s'%(name,display) for name,display in sorted(
            (str(getattr(profile,'name','')),str(getattr(profile,'display_name','') or ''))
            for profile in mobile.profile_rows()))
    except Exception:
        try: text='\n'.join(sorted(str(name) for name in (mobile.settings().get('profiles') or [])))
        except Exception: return ''
    stamp=hashlib.sha1(text.encode('utf-8')).hexdigest()[:16]
    _profiles_revision_held[:]=[time.monotonic()+PROFILES_REVISION_SECONDS,stamp]
    return stamp
# 207: a notice this process writes wakes a held poll at once (mobile.NOTICE_WAKE counts the writes); one another process writes is seen by
# the version check, which is this poll interval: one `PRAGMA data_version` on an open connection, so every second costs the PC nothing and
# the phone holds one request either way.
POLL_INTERVAL_SECONDS=1.0
# A thread per held poll would fill the server's shared pool: the waits get their own, and a ninth only wakes later.
_POLL_WAITS=ThreadPoolExecutor(max_workers=8,thread_name_prefix='beacon-poll')
# 182: five completions read one after another took about five seconds before any alert left. They are read at once inside this one budget;
# a read that misses it leaves its row without `preview`, and the phone reads the detail route as before.
PREVIEW_BUDGET_SECONDS=2.0
# A row that posts nothing must not wake a held poll: the phone cancels a working activity at once, turns chat_changed into a chat and list
# read, and an activity_end into a cancel. These go with the next alert, or at the hold's own 240 s end (181). The end of a background job
# or of a request does wake it: its notice stands on the screen, and an answered "Schedule this job?" stood there for 83 s (25 Dec).
SILENT_NOTICE_KINDS=frozenset({'working','chat_changed','activity_end'})
NOTICE_TICKS=frozenset({'loop','heartbeat','loop_complete','tick_failure'})
# The pushes Android may hold for the next wake: the two kinds above that still go out, because their effect is on the phone and not on
# the screen. A completion or an incoming call is an alert and keeps FCM's high priority.
QUIET_PUSH_PRIORITY={'working':'normal','activity_end':'normal'}

def _reply_clock(row):
    """255: the clock, or its end, of a reply one phone asked for (activity.reply_started)."""
    return str(row.get('id') or '').startswith(('reply-','settled-reply-'))

def _wakes_phone(row):
    key = str(row.get('activity_key') or '')
    # A turn's own clock ends under its bare sha256; a request inside a turn adds its id to it (activity.sync).
    return row['kind'] not in SILENT_NOTICE_KINDS or _reply_clock(row) or (
        row['kind'] == 'activity_end' and (key.startswith(('bg-', 'prompt-', 'human-', 'transport-')) or key[64:65] == '-'))


@router.get('/mobile/session-notes')
async def session_notes(request:Request,session_id:str='',after:float=0):
    """The learning lines a chat keeps, oldest first (Hermes' review wording; the gateway's own summary is not durable)."""
    owner,provider,profile,_=await identity_async(request)
    if not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9_.:-]{0,255}',session_id or ''): raise HTTPException(400,'Invalid session')
    if not (0<=after<=4e9): raise HTTPException(400,'Invalid cursor')
    notes=await asyncio.to_thread(mobile.session_notes,owner,profile,session_id,after)
    return {'notes':notes,'profile':profile}
PENDING_SUBSYSTEMS=('memory','skills')
# A full default memory store can hold 550 one-character entries plus separators, or 1,100 ops to rewrite them all.
MEMORY_REVIEW_OPS=2048
MEMORY_REVIEW_CHARS=64_000


def _memory_review(payload):
    target=payload.get('target')
    batched=payload.get('action')=='batch'
    ops=payload.get('operations') if batched else [payload]
    changes=[]
    if target not in ('memory','user') or not isinstance(ops,list) or not ops:
        return {'target':target if target in ('memory','user') else '', 'changes':changes, 'changes_incomplete':True}
    remaining=MEMORY_REVIEW_CHARS
    for item in ops[:MEMORY_REVIEW_OPS]:
        if not isinstance(item,dict) or item.get('target') not in (None,target): break
        action=item.get('action')
        if action not in ('add','patch','replace','remove'): break
        selector=item.get('old_text')
        pinned=item.get('matched_entry')
        new=item.get('content') or (item.get('new_text') if batched else None)
        if action!='add':
            if not isinstance(selector,str) or not selector.strip() or not isinstance(pinned,str) or not pinned.strip(): break
            if action=='patch':
                start=pinned.find(selector)
                if start<0 or pinned.find(selector,start+1)>=0: break
        old='' if action=='add' else pinned
        if action=='remove': new=''
        elif not isinstance(new,str) or not new.strip(): break
        elif action!='patch': new=new.strip()
        size=len(old)+len(new)
        if action=='patch': size+=len(pinned)-len(selector)
        remaining-=size
        if remaining<0: break
        if action=='patch': new=pinned.replace(selector,new,1)
        changes.append({'op':'change' if action in ('patch','replace') else action, 'old':old, 'new':new})
    return {'target':target, 'changes':changes, 'changes_incomplete':len(changes)!=len(ops)}


def _skill_review(payload, action):
    if action=='patch':
        content=payload.get('content')
        if isinstance(content,str) and content:
            from agent.skill_utils import parse_frontmatter
            metadata,_=parse_frontmatter(content[:4000])
            description=metadata.get('description')
            return {'description':description[:300] if isinstance(description,str) else ''},False
        path=payload.get('file_path')
        return {'description':path[:300] if isinstance(path,str) else ''},False
    if action not in ('batch','remove_file','delete'): return None
    ops=payload.get('operations') if action=='batch' else [payload]
    touched={}
    removed={}
    incomplete=False
    if isinstance(ops,list):
        for op in ops[:20]:  # Hermes' skill batch cap on both supported versions.
            if not isinstance(op,dict): continue
            name=op.get('name') or payload.get('name')
            if not isinstance(name,str) or not name: continue
            kind=op.get('action') if action=='batch' else action
            path=op.get('file_path')
            if kind=='remove_file' and (not isinstance(path,str) or not path.strip()):
                incomplete=True
            elif kind in ('remove_file','delete'):
                removed.setdefault(name,[]).append(path if kind=='remove_file' else '')
            else:
                path=path.strip() if isinstance(path,str) and kind not in ('create','edit') and not op.get('content') else ''
                touched.setdefault(name,set()).add(path or 'SKILL.md')
    skills=touched.keys()|removed.keys()
    files=len(skills)==1
    names=[f'{name}/{path}'[:120] for name,paths in touched.items() for path in sorted(paths)] if files else [name[:120] for name in touched]
    count=len(names)+sum(map(len,removed.values())) if files else len(skills)
    review={'names':names, 'count':count, 'files':files}
    remaining=MEMORY_REVIEW_CHARS-sum(map(len,names))
    for name,paths in removed.items():
        for path in paths:
            target=f'{name}/{path}' if path else name
            remaining-=len(target)
            if remaining<0: return review,True
            review.setdefault('removals',[]).append(target)
    return review,incomplete


def _pending_home(profile):
    """The Hermes home this profile's pending writes live in, read the way every native read resolves it."""
    from tui_gateway import server
    from hermes_constants import get_process_hermes_home
    return server._profile_home(profile) or getattr(server,'_hermes_home',None) or get_process_hermes_home()


def _waiting_changes(profile, *, reviews=True):
    """Hermes' own pending memory and skill writes, read-only (round 3, idea 317).

    ``approval/write_approval.py:95`` keeps each staged write as a record in
    ``<Hermes home>/pending/<subsystem>/<id>.json`` and is the only reader of them; Beacon lists the
    same records through ``list_pending`` so a card can offer Hermes' own ``/memory approve <id>``
    and ``/skills approve <id>`` instead of telling the owner to type them. Nothing is staged,
    approved or discarded here: this route only reads, and it resolves the profile's home under an
    override so a multi-profile gateway lists the right one.
    """
    from hermes_constants import set_hermes_home_override, reset_hermes_home_override
    from approval import write_approval as waiver
    token=set_hermes_home_override(str(_pending_home(profile)))
    try:
        rows=[]
        for subsystem in PENDING_SUBSYSTEMS:
            for record in waiver.list_pending(subsystem):
                if not isinstance(record,dict): continue
                pending_id=record.get('id')
                if not isinstance(pending_id,str) or not re.fullmatch(r'[A-Za-z0-9_-]{1,64}',pending_id): continue
                payload=record.get('payload') if isinstance(record.get('payload'),dict) else {}
                name=payload.get('name') if isinstance(payload.get('name'),str) else ''
                created=record.get('created_at')
                action=str(record.get('action') or payload.get('action') or '')
                row={
                    'id':pending_id,'subsystem':subsystem,
                    'action':action[:40],
                    'summary':str(record.get('summary') or '')[:300],
                    'origin':str(record.get('origin') or 'foreground')[:40],
                    'created_at':created if isinstance(created,(int,float)) and 0<=created<=4e9 else 0,
                    'name':name[:120],
                    # The gist Hermes itself prints for a skill write (write_approval.py:249): one line, no contents.
                    'gist':waiver.skill_gist(action,name[:120],
                                             content=str(payload.get('content') or '')[:10_000],
                                             file_path=str(payload.get('file_path') or '')[:300],
                                             old_string=str(payload.get('old_string') or ''),
                                             new_string=str(payload.get('new_string') or ''))[:300] if subsystem=='skills' else '',
                }
                if reviews:
                    if subsystem=='memory': row.update(_memory_review(payload))
                    elif (review:=_skill_review(payload,action)) is not None:
                        row['skill_review'],incomplete=review
                        if incomplete: row['changes_incomplete']=True
                rows.append(row)
        rows.sort(key=lambda row:(row['created_at'],row['id']))
        return rows
    finally:
        reset_hermes_home_override(token)


@router.get('/mobile/pending-changes')
async def pending_changes(request:Request):
    """Read-only: the memory batches and skill changes Hermes is holding for this owner's approval."""
    owner,provider,profile,_=await identity_async(request)
    try: rows=await asyncio.to_thread(_waiting_changes,profile)
    except Exception as exc:
        logging.debug('Beacon pending read failed: %s',exc)
        # Fail open on an older Hermes: a phone on 1.2.10 still reads its chats, it just sees no waiting list.
        raise HTTPException(503,'Waiting changes unavailable') from None
    return {'rows':rows,'profile':profile}


PENDING_DECISION_LOCK=threading.Lock()


def _decide_change(profile,subsystem,pending_id,decision):
    """Approve or discard one staged write through Hermes' own review handler.

    ``hermes_cli/write_approval_commands.py:35`` is what ``/memory approve <id>`` and ``/skills approve <id>`` run
    in the CLI and the gateway: the same handler, the same applier (``tools/memory_tool.py:356`` for memory,
    ``apply_skill_pending`` for skills) and the same discard. A memory store is loaded under the caller's home so the
    approved batch lands in this profile's own MEMORY.md (``tui_gateway/methods_tools.py:924`` does the same).
    """
    from hermes_cli.write_approval_commands import handle_pending_subcommand
    from hermes_constants import set_hermes_home_override, reset_hermes_home_override
    token=set_hermes_home_override(str(_pending_home(profile)))
    try:
        # Hermes reads the staged file, applies it and only then deletes it, so two answers at once could both count.
        with PENDING_DECISION_LOCK:
            store=None
            if subsystem=='memory':
                from tools.memory_tool import load_on_disk_store
                store=load_on_disk_store()
            before={row['id'] for row in _waiting_changes(profile,reviews=False) if row['subsystem']==subsystem}
            if pending_id not in before: raise HTTPException(404,'That change is no longer waiting')
            detail=handle_pending_subcommand(subsystem,['approve' if decision=='approve' else 'reject',pending_id],
                                              memory_store=store)
        after={row['id'] for row in _waiting_changes(profile,reviews=False) if row['subsystem']==subsystem}
        # Hermes' handler reports in words; the record's absence is the fact. Both are returned, neither is invented.
        lines=_pending_lines(detail,subsystem)
        ok=pending_id not in after
        # On a failure Hermes says why in its own words ("Failed:" then "  <id>: <reason>"), and that reason is the answer.
        reason=_pending_reason(lines)
        if not ok and not reason: reason='Hermes did not apply that change'
        return {'ok':ok,'detail':(lines[0][:200] if lines else ''),'lines':lines,'message':'' if ok else reason[:400],
                'handled':pending_id in before}
    finally:
        reset_hermes_home_override(token)


# A waiting change's answer is a handful of short lines. Hermes' approve text carries the entry a
# memory 'replace' overwrote (write_approval_commands.py:91-99, #117952): the approver is the last
# person who can notice a clause went missing, so those lines reach the phone rather than being cut.
PENDING_LINE_MAX = 400
PENDING_LINES_MAX = 20
PENDING_TEXT_MAX = 2400


def _pending_reason(lines):
    """Hermes' own reason for a refused apply: the line under its 'Failed:' head, or its own complaint."""
    for index,line in enumerate(lines):
        if line.startswith('Failed:'):
            under=lines[index+1] if index+1<len(lines) else ''
            return under or line
        if line.startswith(('Could not',"Can't","cannot","Cannot")):
            return line
    return ''


# Hermes prefixes each changed entry with the pending id it staged it under (write_approval_commands.py:85-99); that id
# is the record's own key, `uuid4().hex[:8]` (approval/write_approval.py:82), and the card is about the entry, not the key.
PENDING_ID_PREFIX=re.compile(r'^[0-9a-f]{8}: ')


def _pending_lines(detail,subsystem):
    """Hermes' answer as bounded lines - what it applied, what it overwrote and why it failed - without each entry's id."""
    text=str(detail or '').replace('\r\n','\n').replace('\r','\n')
    lines=[]; used=0
    for raw in text.split('\n'):
        line=PENDING_ID_PREFIX.sub('',raw.strip())[:PENDING_LINE_MAX]
        if not line: continue
        # One pass, one running length: the per-line and whole-answer bounds are the same read.
        if used+len(line)>PENDING_TEXT_MAX: break
        lines.append(line); used+=len(line)+1
        if len(lines)>=PENDING_LINES_MAX: break
    return lines


@router.post('/mobile/pending-changes/decision')
async def decide_change(request:Request):
    """One tap: approve or discard a waiting change. The waiting list comes back with the answer."""
    owner,provider,profile,_=await identity_async(request)
    # Hermes' plugin loader injects this reader as `body`; `read_body` is not a name this module has.
    payload=await body(request,limit=4096)
    subsystem=payload.get('subsystem'); pending_id=payload.get('id'); decision=payload.get('decision')
    if subsystem not in PENDING_SUBSYSTEMS or not isinstance(pending_id,str) or not re.fullmatch(r'[A-Za-z0-9_-]{1,64}',pending_id) \
       or decision not in ('approve','discard'):
        raise HTTPException(400,'Choose a waiting change and what to do with it')
    try: answer=await asyncio.to_thread(_decide_change,profile,subsystem,pending_id,decision)
    except HTTPException: raise
    except Exception as exc:
        logging.debug('Beacon pending decision failed: %s',exc)
        raise HTTPException(503,'Hermes did not answer; try again') from None
    try: rows=await asyncio.to_thread(_waiting_changes,profile)
    except Exception: rows=None
    return {**answer,'rows':rows,'profile':profile}


CRON_SUGGESTIONS_LOCK=threading.Lock()


def _cron_suggestions(profile,suggestion_id=None,decision=None):
    """Hermes' own suggested automations (cron/suggestions.py), read and decided in the profile's own cron store (236)."""
    from hermes_cli.web_server_cron import _cron_profile_home
    try:
        from hermes_cli.web_server_cron import _cron_store_scope
        from cron import suggestions
        from cron.scheduler import CronSchedulerRegistrationError
    except ImportError:  # a Hermes without suggestions; optional to compat.missing_private
        raise HTTPException(503,'Suggestions unavailable') from None
    _,home=_cron_profile_home(profile)
    with _cron_store_scope(home):
        message=''
        if decision:
            # Hermes checks, creates the schedule and only then marks the suggestion, so two Adds at once make two.
            with CRON_SUGGESTIONS_LOCK:
                # Hermes also resolves a number or a title; only the id of one still waiting is taken from the phone.
                if not any(item.get('id')==suggestion_id for item in suggestions.list_pending()):
                    raise HTTPException(404,'That suggestion is no longer waiting')
                if decision=='dismiss': suggestions.dismiss_suggestion(suggestion_id)
                else:
                    # The origin is where a catalogue schedule reports; without one Hermes picks Telegram before the phone.
                    try: suggestions.accept_suggestion(suggestion_id,origin={'platform':'phone','chat_id':'phone'})
                    # The job is saved and the suggestion resolved; Hermes' own words say what did not happen.
                    except CronSchedulerRegistrationError as exc: message=str(exc.user_message())[:400]
        rows=[{'id':str(item.get('id') or ''),'title':str(item.get('title') or '')[:200],'description':str(item.get('description') or '')[:600]}
              for item in suggestions.list_pending()]
    return {'ok':True,'suggestions':rows,'message':message,'profile':profile}


async def _cron_suggestions_answer(*args):
    try: return await asyncio.to_thread(_cron_suggestions,*args)
    except HTTPException: raise
    except ValueError as exc: raise HTTPException(409,str(exc)[:400]) from None
    except Exception as exc:
        # An older Hermes has no suggestions: the phone then draws no section.
        logging.debug('Beacon cron suggestions failed: %s',exc)
        raise HTTPException(503,'Suggestions unavailable') from None


@router.get('/mobile/cron/suggestions')
async def cron_suggestions(request:Request):
    owner,provider,profile,_=await identity_async(request)
    return await _cron_suggestions_answer(profile)


@router.post('/mobile/cron/suggestions')
async def decide_cron_suggestion(request:Request):
    """Add or Dismiss one suggestion, through Hermes' own accept and dismiss."""
    owner,provider,profile,_=await identity_async(request)
    payload=await body(request,limit=4096)
    suggestion_id=payload.get('id'); decision=payload.get('decision')
    if not isinstance(suggestion_id,str) or not re.fullmatch(r'[A-Za-z0-9_-]{1,64}',suggestion_id) or decision not in ('accept','dismiss'):
        raise HTTPException(400,'Choose a suggestion and what to do with it')
    return await _cron_suggestions_answer(profile,suggestion_id,decision)


def _plan_todos(value):
    """Hermes' todo snapshot, bounded to what the chat block draws."""
    if not isinstance(value,dict) or not isinstance(value.get('todos'),list): return None
    rows=[]
    for item in value['todos'][:64]:
        if not isinstance(item,dict): continue
        content=str(item.get('content') or '').strip()[:500]
        if not content: continue
        rows.append({'id':str(item.get('id') or '')[:160],'content':content,
                     'status':str(item.get('status') or '')[:32],'parent':str(item.get('parent') or '')[:160]})
    revision=value.get('revision')
    revision=int(revision) if isinstance(revision,(int,float)) and 0<=revision<2**31 else 0
    return {'todos':rows,'revision':revision} if rows or revision else None
def _plan_goal(raw):
    """Omit the goal field when the stored state cannot be read."""
    if not raw:
        return {'goal':None}
    try:
        from hermes_cli.goals import GoalState
        from tui_gateway.methods_session_control import _safe_goal_snapshot
        snapshot=_safe_goal_snapshot(GoalState.from_json(raw))
    except (ImportError, ValueError, TypeError, AttributeError):
        return {}
    if snapshot is None:
        return {'goal':None}
    goal={key:snapshot[key] for key in ('title','status','turns_used','max_turns','wait_barrier') if key in snapshot}
    goal['title']=goal['title'].strip()
    # Why Hermes paused it, in Hermes' own string; the phone says it in the owner's words.
    if goal.get('status')=='paused' and snapshot.get('paused_reason'):
        goal['paused_reason']=str(snapshot['paused_reason'])[:500]
    for key in ('created_at','updated_at'):
        value=snapshot.get(key,0)
        if math.isfinite(value) and value>0:
            goal[key]=value
    return {'goal':goal} if goal['title'] else {}

def _session_plan(profile,session_id):
    """The stored goal and newest todo plan of one chat (Hermes' state_meta and message store), read-only."""
    with native.profile_db({'profile':profile}) as db:
        if db.get_session(session_id) is None: raise LookupError('Unknown conversation')
        # Compression carries the control state to the continuation: read the current segment.
        target=(db.get_compression_chain(session_id) or [session_id])[-1]
        goal=_plan_goal(db.get_meta('goal:'+target))
        todos,unread=None,False
        store=getattr(db,'store',None)
        latest=getattr(getattr(store,'messages',None),'latest_todo_result',None)
        if callable(latest):
            try: content=latest(target,max_chars=512000)
            except Exception: content,unread=None,True
            try: todos=_plan_todos(json.loads(content)) if content else None
            except (TypeError,ValueError): todos=None
        if not callable(latest):  # its None means no list; only an older Hermes needs the whole chat
            try:
                from tui_gateway.tool_progress import _todo_state_from_history
            except ImportError:
                pass
            else:
                todos=_plan_todos(_todo_state_from_history(db.get_messages_as_conversation(target,include_ancestors=True)))
        automation = {}
        try:
            from hermes_cli.loops import LoopState
            from hermes_cli.heartbeat import HeartbeatState
            from tui_gateway.methods_session_control import _safe_loop_snapshot, _safe_heartbeat_snapshot
        except ImportError:
            pass  # Older Hermes may not provide these codecs; absent fields preserve the phone's cache.
        else:
            try:
                loop_raw, heartbeat_raw = db.get_meta('loop:'+target), db.get_meta('heartbeat:'+target)
                loop = LoopState.from_json(loop_raw) if loop_raw else None
                heartbeat = HeartbeatState.from_json(heartbeat_raw) if heartbeat_raw else None
                goal_view = goal.get('goal') or {}
                deferred = bool(loop and loop.status == 'active' and goal_view.get('status') == 'active' and not goal_view.get('wait_barrier'))
                automation = {'loop': _safe_loop_snapshot(loop, deferred_by_goal=deferred),
                              'heartbeat': _safe_heartbeat_snapshot(heartbeat)}
            except (AttributeError, TypeError, ValueError):
                pass
        # A failed read is not "no list": left out, the phone keeps the one it has.
        return {**goal,**({} if unread else {'todos':todos}),**automation}
@router.get('/mobile/session-plan')
async def session_plan(request:Request,session_id:str=''):
    """The compact goal/todo block a chat shows on reopen, from Hermes' own stored control state."""
    owner,provider,profile,_=await identity_async(request)
    if not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9_.:-]{0,255}',session_id or ''): raise HTTPException(400,'Invalid session')
    try: plan=await asyncio.to_thread(_session_plan,profile,session_id)
    except LookupError: raise HTTPException(404,'No such conversation') from None
    except Exception as exc:
        logging.debug('Beacon session plan read failed: %s',exc)
        raise HTTPException(503,'Conversation plan unavailable') from None
    return {**plan,'profile':profile}
def _data_version(conn):
    # Changes whenever another connection commits to the database, which is how every notice is written.
    return conn.execute('PRAGMA data_version').fetchone()[0]

def _once(seen,key,ask):
    """One answer asks Hermes about a chat once, however many of its rows tell of it. [seen] is made for that answer and goes with it."""
    if seen is None: return ask()
    if key not in seen: seen[key]=ask()
    return seen[key]
def _owned_chat(owner,provider,profile,stored,bound):
    try: verify_voice_stored(owner,provider,profile,stored,bound)
    except Exception: return False
    return True
def _visible_notice(row,owner,provider,profile,principal,device='',seen=None):
    bound=row.get('principal') or ''
    if bound and bound!=principal: return False
    # 264: "a new phone was added" is for the owner's other phones; the phone it announces never reads it.
    if device and (row.get('not_device') or '')==device: return False
    # 255: a reply's clock belongs to the phone that sent the message, never to the owner's other phones.
    if (row.get('only_device') or device)!=device: return False
    # A chat_changed notice names a chat the watcher found in the owner's own store; it is not a call or voice ownership claim.
    if not row.get('conversation') or row.get('kind') in ('test','app_update','phone_request','agent_phone_approval','agent_phone_done','agent_phone_task_done','chat_changed'): return True
    return _once(seen,('owned',profile,row['conversation'],bound),
                 lambda: _owned_chat(owner,provider,profile,row['conversation'],bound or None))

def _feed(rows,owner,provider,principal,device):
    seen={}
    # A reply that ended before its clock was read sends only the end.
    return [row for row in rows if not (row['kind']=='working' and row['state']!='pending' and _reply_clock(row))
            and _visible_notice(row,owner,provider,row['profile'],principal,device,seen)]

def _notices_after(owner,provider,profile,after,principal,device=''):
    with mobile.connect() as conn:
        sequence=conn.execute("SELECT seq FROM sqlite_sequence WHERE name='notices'").fetchone()
        max_seq=sequence[0] if sequence else 0
        reset=after>max_seq
        rows=[dict(r) for r in conn.execute('SELECT * FROM notices WHERE owner=? AND profile=? AND seq>? ORDER BY seq LIMIT 100',(owner,profile,0 if reset else after))]
        cursor=rows[-1]['seq'] if rows else max_seq if reset else after
        rows=chat_mutes.visible_rows(conn,rows)
    return _feed(rows,owner,provider,principal,device),reset,cursor

def _notices_after_profiles(owner,provider,profiles,cursors,principal,device=''):
    """One poll for every authorized profile: each keeps its own cursor, and a page never advances a profile past a row it left out."""
    with mobile.connect() as conn:
        sequence=conn.execute("SELECT seq FROM sqlite_sequence WHERE name='notices'").fetchone()
        max_seq=sequence[0] if sequence else 0
        selected={}
        resets=set()
        for profile in profiles:
            after=cursors.get(profile,0)
            reset=after>max_seq
            if reset: resets.add(profile)
            selected[profile]=[dict(r) for r in conn.execute('SELECT * FROM notices WHERE owner=? AND profile=? AND seq>? ORDER BY seq LIMIT 100',(owner,profile,0 if reset else after))]
        merged=sorted((row for rows in selected.values() for row in rows),key=lambda r:r['seq'])[:100]
        ceiling=merged[-1]['seq'] if merged else -1
        next_cursors={}
        for profile in profiles:
            returned=[r for r in selected[profile] if r['seq']<=ceiling]
            if returned: next_cursors[profile]=returned[-1]['seq']
            elif profile in resets: next_cursors[profile]=max_seq
            else: next_cursors[profile]=cursors.get(profile,0)
        merged=chat_mutes.visible_rows(conn,merged)
    return _feed(merged,owner,provider,principal,device),next_cursors,resets
def notice_preview(kind,reason=''):
    # The phone names the phone that joined, from its own translated template (264): a name inside this sentence could never be
    # matched by the app's dictionaries, so an Arabic phone would read English. One wording, and the page is "Phones".
    if kind=='device_linked': return 'New phone added','A phone signed in to your Hermes. Open Phones to review it.'
    if kind=='test': return 'Beacon notification test','Synthetic test. Seeing this notification confirms arrival on this phone.'
    if kind=='approval': return 'Approval needed','Open Beacon to review the request.'
    if kind=='phone_request': return 'Phone request','Open Beacon to review the request.'
    if kind=='agent_phone_approval': return 'Approval needed','Open Beacon to review the request.'
    if kind=='agent_phone_done': return "Done on the assistant's phone",'Open Beacon to see it.'
    if kind=='agent_phone_task_done': return 'Phone task finished','Open Beacon to see it.'
    if kind=='clarify': return 'Question for you','Open Beacon to answer.'
    if kind=='working': return 'Beacon working','Hermes is working on your chat.'
    if kind=='activity_end': return 'Activity ended','Open Beacon to review your session.'
    if kind=='task_result': return 'Task finished','A task finished.'
    # 243/469: a stranger wrote to the bot on Telegram or Discord and Hermes holds their pairing request. The phone offers the
    # owner Hermes' own approve and honest deny actions; the request id, never the DM'd code, is the action's identity.
    if kind=='pairing_request': return 'Someone new wants to talk','Approve or deny it in Beacon.'
    if kind=='chat_changed': return 'Chat updated','Open Beacon to see the new messages.'
    if kind=='failure': return 'Beacon work failed','Open Beacon to see what went wrong.'
    if kind=='completion': return 'Reply ready','A reply is ready.'
    return 'Beacon calling','Open Beacon to hear the saved result.'
def reply_preview(messages,limit=300):
    """This turn's final reply as one plain line for a notification; '' keeps the generic text."""
    for message in reversed(messages):
        if not isinstance(message,dict): continue
        role=message.get('role')
        if role=='user': return ''  # the owner spoke last: this turn has no reply text yet
        if role!='assistant': continue
        if message.get('display_kind'): return ''  # a failed-turn notice or other display row is not a reply
        # Hermes' cleaned copy (think-blocks stripped, secrets redacted) first; its projection names the reply `text`.
        content=message.get('display_content') or message.get('text')
        if not isinstance(content,str) or not content.strip(): return ''
        text=re.sub(r'```.*?```',' ',native.visible_reply_words(content),flags=re.S)
        # A file the reply delivers reads as its name, never its MEDIA: tag or the folders on the computer (a reply of files only: "📎 a.pdf").
        # Markdown marks go; an underscore inside a word stays (recv_notes.txt, snake_case).
        text=mobile.named_files(text,lambda words:re.sub(r'[*`#>]+|(?<!\w)_+|_+(?!\w)','',words),mobile.FILES_MARK)
        text=' '.join(text.split())
        return text[:limit-1]+'…' if len(text)>limit else text
    return ''
def notice_conversation(row,seen=None):
    """Use History's compression lineage for the saved assistant chat; other references stay unchanged."""
    conversation=row['conversation']
    if row['kind'] not in ('completion','task_result','approval','clarify') or not conversation: return conversation,False
    profile=row['profile']
    stored=_once(seen,('saved',profile),lambda: mobile.settings(profile).get('scheduled_callback_conversation_id'))
    if stored==conversation: return conversation,True
    if isinstance(stored,str):
        def root():
            try:
                with native.profile_db({'profile':profile}) as db: return native.delivery_root(db,stored) or stored
            except Exception: return stored  # A missing proof must not hide the notice.
        root_id=_once(seen,('assistant-root',profile,stored),root)
        if root_id==conversation or _once(seen,('continues',profile,root_id,conversation),lambda: native.continues_chat(profile,root_id,conversation)): return root_id,True
    return conversation,False

def notice_reference(row,conversation):
    return mobile.notice_ref(row if row['kind'] in ('approval','clarify') else {**row,'conversation':conversation})

def _cron_failure_preview(text):
    return text.startswith(("⚠️ Cron '", "⚠ Cron '", "⛔ Cron '"))


def notice_wire(row,owner,key=None,seen=None):
    state='expired' if row['state']=='pending' and row['expires']<=time.time() else row['state']
    title,body=notice_preview(row['kind'],row.get('reason') or '')
    reason=row.get('reason') or ''
    if row['kind']=='task_result' and reason:
        named=mobile.named_files(reason,mark=mobile.FILES_MARK)
        body=named[:240]+('…' if len(named)>240 else '')
    job=str(row.get('activity_key') or '').startswith('bg-')
    visible={key:value for key,value in row.items() if key not in ('principal','answer_claim','not_device','only_device','turn_id')
             and not (key == 'request_id' and row['kind'] == 'working')}
    visible.pop('ended_at',None)
    preview={'title':title,'body':body}
    if row['kind']=='failure' and row.get('job_id') and _cron_failure_preview(reason):
        preview['schedule_failure']=reason
        visible.pop('reason',None)
    # A quiet delivery says so on the poll answer too (the Keep-connected phone never sees the push), and a loud one carries no mark.
    if not row.get('quiet'): visible.pop('quiet',None)
    if job:
        visible.pop('runtime', None); visible.pop('request_id', None)
        created=_epoch_text(row.get('created'))
        if created: visible['created_at']=created
        if row['kind']=='activity_end':
            ended=_epoch_text(row.get('ended_at') or row.get('created'))
            if ended: visible['ended_at']=ended
    conversation,assistant_chat=notice_conversation(row,seen)
    if row['kind']=='activity_end':
        outcome={'outcome': sys.modules['beacon_observers'].notice_outcome(row.get('reason'), job)}
    else: outcome={}
    tick = {'tick': row['reason']} if row['kind'] in ('completion', 'failure') and row.get('reason') in NOTICE_TICKS else {}
    pairing = ({'pairing_platform':row.get('reason') or '','pairing_request_id':row.get('request_id') or ''}
               if row['kind']=='pairing_request' else {})
    # 264: the phone that joined, so Remove on this notice takes that phone and no other of the same name.
    linked={'linked_device':row.get('not_device') or ''} if row['kind']=='device_linked' else {}
    ref=notice_reference(row,conversation)
    # 467: a notice that reached the phone before a rename is known there by these.
    former=[mobile.refs(owner,name,ref,key) for name in _former_names[0].get(row['profile'],())]
    return {**visible,**outcome,**tick,**pairing,**linked,**({'former_refs':former} if former else {}),'event_id':row['id'],'callback_id':row['id'],'owner_id':owner,'conversation_id':conversation,'session_id':conversation if row['kind']!='test' else '', 'assistant_chat':assistant_chat, 'expires_at':int(row['expires']),'state':state,'title':title,'body':body,'activity_ref':row.get('activity_key',''),'preview':preview,**mobile.refs(owner,row['profile'],ref,key)}
def notice_chat(row,*args):
    """The chat a notice tells of, as Hermes has it now; nothing of a private one, whose title and words stay off every phone's notices."""
    return {} if activity.private_chat(native,row['profile'],row['conversation']) else native.conversation_snapshot(*args)

async def poll_events(rows,owner,provider):
    """The rows as one poll answer carries them. 182: a completion's title and reply ride along, so the phone's alert is final and asks for no
    detail read.

    Each chat is read once, at once with the answer's other chats, inside one budget for the whole answer, and only for a row that alerts: a
    read that misses the budget leaves only the top-level generic title and body (no preview field), and the phone reads the detail route
    exactly as before. Computed when the poll answers and never stored: the notices table keeps no reply text. An older app ignores the field."""
    if not rows: return []
    deadline=asyncio.get_running_loop().time()+PREVIEW_BUDGET_SECONDS
    def wire():
        key=mobile.reference_key();seen={}
        return [notice_wire(row,owner,key,seen) for row in rows]
    events=await asyncio.to_thread(wire)
    chats={}
    for row,event in zip(rows,events):
        del event['preview']  # a poll answer carries preview only when the read below found real reply words
        if row['kind']=='completion' and row['conversation'] and _wakes_phone(row):
            chats.setdefault((row['profile'],row['conversation'],row.get('principal') or None),[]).append((row,event))
    async def preview(chat,told):
        budget=deadline-asyncio.get_running_loop().time()
        if budget<=0: return
        try:
            snapshot=await feature(notice_chat,told[0][0],owner,provider,*chat,True,timeout=budget)
            reply=reply_preview(snapshot.get('messages') or [])
            if reply:
                for _,event in told: event['preview']={'title':str(snapshot.get('title') or 'Reply ready')[:120],'body':reply}
        except Exception as exc:
            logging.getLogger(__name__).info('Beacon poll preview unavailable: %s',type(exc).__name__)
    await asyncio.gather(*[preview(chat,told) for chat,told in chats.items()])
    return events

@router.get('/mobile/notifications/events/{event_id}')
async def notice_detail(event_id:str,request:Request):
    owner,provider,profile,cfg=await identity_async(request)
    principal=voice_principal(request,owner,provider)
    def load():
        with mobile.connect() as conn:
            found=conn.execute('SELECT * FROM notices WHERE id=? AND owner=? AND profile=?',(event_id,owner,profile)).fetchone()
            found=dict(found) if found else None
            if not found or not chat_mutes.visible_rows(conn,[found]): raise HTTPException(404,'Owned notification unavailable')
            # A clock read after its reply ended says how it ended, as the end's own notice does.
            end=conn.execute('SELECT reason FROM notices WHERE id=?',('settled-'+event_id,)).fetchone() if found['kind']=='working' and not str(found['activity_key'] or '').startswith('bg-') else None
            turn=found.get('turn_id')
            # A request stores no turn of its own: it waits inside the turn of its chat's running notice, whose tools place the mark on the bar.
            if found['kind'] in ('approval','clarify'):
                running=conn.execute("SELECT turn_id FROM notices WHERE owner=? AND profile=? AND conversation=? AND kind='working' AND state='pending' AND turn_id!='' ORDER BY seq DESC LIMIT 1",
                                     (owner,profile,found['conversation'])).fetchone()
                turn=running[0] if running else ''
        if not _visible_notice(found,owner,provider,profile,principal,request.headers.get('x-beacon-device-id') or ''): raise HTTPException(404,'Owned notification unavailable')
        wired=notice_wire(found,owner)
        if end: wired['outcome']=sys.modules['beacon_observers'].notice_outcome(end[0])
        if found['conversation']:  # null: the store cannot tell. A poll answer needs no such word: a private chat has no preview there.
            private=activity.private_chats(native,found['profile'],[found['conversation']])
            wired['private']=None if private is None else bool(private)
        return found,wired,turn
    row,result,turn=await asyncio.to_thread(load)
    if turn:
        count=await asyncio.to_thread(activity.tool_count,native,row.get('profile') or profile,row.get('conversation') or '',turn)
        if isinstance(count,int) and not isinstance(count,bool) and count>=0:
            result['tool_count']=count
    # The Beacon chat's own replies are titled with the assistant's name on the phone, not with the chat's title. After Hermes compresses the
    # chat it finishes turns under a continuation id; that is still the Beacon chat, and the phone opens and answers it by its saved id.
    if row['kind'] not in ('completion','task_result','approval','clarify'):
        stored=cfg.get('scheduled_callback_conversation_id')
        if isinstance(stored,str) and row['conversation'] and (row['conversation']==stored or await asyncio.to_thread(native.continues_chat,row['profile'],stored,row['conversation'])):
            result.update(assistant_chat=True,session_id=stored,conversation_id=stored)
    if row['kind']=='completion' and row['conversation']:
        # The notification shows what the reply says; Android's lock-screen setting still hides it when locked. The chat is read
        # under the profile the notice was stored for (the query above already requires it to be the selected one).
        try:
            # The fifth argument is the notice's principal; the sixth reads the newest page only, never the whole conversation (183).
            args=(owner,provider,row['profile'],row['conversation'])+((row['principal'],) if row.get('principal') else (None,))+(True,)
            snapshot=await feature(notice_chat,row,*args,timeout=6)
            reply=reply_preview(snapshot.get('messages') or [])
            if reply: result['preview']={'title':str(snapshot.get('title') or 'Reply ready')[:120],'body':reply}
        except Exception as exc:  # the generic text stays
            logging.getLogger(__name__).info('Beacon reply preview unavailable: %s',type(exc).__name__)
    if row['kind'] in ('working', 'activity_end') and str(row.get('activity_key') or '').startswith('bg-') and row['conversation']:
        # A job's chat title is read here over the authenticated route, never carried by the FCM push.
        try:
            args=(owner,provider,row['profile'],row['conversation'])+((row['principal'],) if row.get('principal') else (None,))+(True,)
            snapshot=await feature(notice_chat,row,*args,timeout=6)
            title=' '.join(str(snapshot.get('title') or '').split())[:512]
            if title:
                result.update(chat_title=title, chat_source=snapshot.get('source') or '',
                              created_source=snapshot.get('created_source') or '')
        except Exception as exc:
            logging.getLogger(__name__).info('Beacon job title unavailable: %s',type(exc).__name__)
    if row['kind']=='agent_phone_done':  # the activity row's label, read here over Hermes only: the push itself carries none
        label=await asyncio.to_thread(sys.modules['beacon_agent_phone_api'].done_label,mobile.connect,owner,row.get('activity_key'))
        if label: result['preview']={'title':result['preview']['title'],'body':label}
    if row['kind']=='agent_phone_task_done':
        summary=await asyncio.to_thread(sys.modules['beacon_agent_phone_api'].task_done_summary,mobile.home(),owner,provider,profile,row.get('activity_key'))
        if summary: result['task']=summary
    if row['kind']=='task_result':
        def email_marks():
            with mobile.connect() as conn:
                alert=conn.execute('SELECT 1 FROM meta WHERE key=?',('proactive-email-notice:'+event_id,)).fetchone() is not None
                return alert,conn.execute('SELECT value FROM meta WHERE key=?',('proactive-email-rule:'+event_id,)).fetchone() if alert else None
        email_alert,source_row=await asyncio.to_thread(email_marks)
        phone_job=row['job_id'] if isinstance(row['job_id'],str) else ''
        if email_alert:
            try: source=proactive.source_name(json.loads(source_row[0]).get('source')).title() if source_row else ''
            except (AttributeError,TypeError,ValueError): source=''
            result.update(email_alert=True,preview={'title':'Important from '+source if source else 'Important update','body':result['preview']['body']})
        # shortcut: no code writes phone-hermes- ids since a9492d0, but older rows live up to 86400 s; remove once every install is past that.
        elif phone_job.startswith('phone-hermes-'):
            result['preview']={'title':'Hermes','body':result['preview']['body']}
        elif phone_job.startswith('phone-cron-') and not result['assistant_chat']:
            # A post into a thread reads like a channel message: the thread's name over the post.
            try:
                args=(owner,provider,profile)+((row['principal'],) if row.get('principal') else ())
                title=next((t['title'] for t in await feature(native.threads,*args,timeout=6) if t['id']==row['conversation']),'')
                if title: result['preview']={'title':str(title)[:120],'body':result['preview']['body']}
            except Exception: pass  # the generic title stays
    if row['kind'] in ('approval', 'clarify') and row['request_id'] and result['state']=='pending':
        chat = {}
        frame=await asyncio.to_thread(safely,activity.pending,native,owner,provider,profile,dict(row),request,mobile,chat)
        if frame is None:
            result['state']='settled'
            return result
        # A private chat's question is read and answered in the app; an approval's words stay, since Approve needs them.
        if row['kind']=='clarify' and await asyncio.to_thread(safely,activity.private_chat,native,profile,row['conversation']): return result
        if result.get('private') is False: result.update(chat)
        result['actions']=activity.request_actions(frame)
        result['preview']=activity.request_preview(frame)
        if not result['preview']['complete']: result['actions']=[a for a in result['actions'] if frame['method']=='approval' and a['value']=='deny']
        params=frame.get('params',{})
        # 272: Hermes' own card consent, marked in the event so the phone keeps its one-tap yes out of the notification shade, where
        # no unlock can be asked for. A plugin that cannot read the marker sends no mark, and an older app behaves as before.
        transport_module=sys.modules.get('beacon_canonical_transport')
        if transport_module is not None and transport_module.card_payment(transport_module.card_prompt_id(frame)): result['payment']=True
        # Legacy notifications bind a server-request frame. The in-chat approval card uses its queue ID.
        if row['id'].startswith('native-') and frame['method']=='approval':
            queue_id=params.get('request_id')
            if isinstance(queue_id,str) and mobile.ID.fullmatch(queue_id): result['review_request_id']=queue_id
        result['text_reply']=result['preview']['complete'] and frame['method']=='clarify' and not params.get('choices') and not params.get('questions') and not params.get('multi_select')
    return result

@router.post('/mobile/notifications/events/{event_id}/answer')
async def activity_answer(event_id:str,request:Request):
    # A JSON escape can take six bytes per UTF-16 unit.
    value=await body(request,6 * activity.CLARIFICATION_ANSWER_LIMIT + 4096);owner,provider,profile,_=await identity_async(request)
    principal=voice_principal(request,owner,provider)
    args=(mobile,native,owner,provider,profile,event_id,value.get('answer'),principal,request,value.get('request_id',...))
    return await asyncio.to_thread(safely,activity.answer,*args)

@router.get('/mobile/transport-approvals')
async def transport_approvals(request:Request):
    """Pending plugin-transport approvals for one chat, shown in full on the in-app approval card."""
    owner,provider,profile,_=await identity_async(request)
    principal=voice_principal(request,owner,provider)
    session=request.query_params.get('session_id','')
    if not mobile.ID.fullmatch(session): raise HTTPException(400,'Invalid session')
    def load():
        from agent.redact import redact_sensitive_text
        now=time.time()
        with mobile.connect() as conn:
            rows=[dict(row) for row in conn.execute(
                "SELECT * FROM notices WHERE owner=? AND profile=? AND kind='approval' AND state='pending' AND expires>? "
                "AND conversation=? AND id LIKE 'transport-%' ORDER BY seq", (owner,profile,now,session))]
        device=request.headers.get('x-beacon-device-id') or ''
        prompts=[]
        for row in rows:
            if not _visible_notice(row,owner,provider,profile,principal,device): continue
            frame=activity.pending(native,owner,provider,profile,row,request,mobile)
            if not isinstance(frame,dict) or frame.get('method')!='approval': continue
            params=frame.get('params') or {}
            command,description,choices=params.get('command'),params.get('description'),params.get('choices')
            if not isinstance(command,str) or not isinstance(description,str) or not isinstance(choices,list): continue
            prompts.append({'id':row['id'],'approval_id':row['request_id'],'request_id':row['request_id'],
                'session_id':session, 'command':redact_sensitive_text(command,force=True,redact_url_credentials=True),
                'description':redact_sensitive_text(description,force=True,redact_url_credentials=True),
                'choices':choices,'_transport':True,'_notice_id':row['id']})
        return {'pending':prompts[0] if prompts else None,'waiting':prompts[1:]}
    return await asyncio.to_thread(load)

@router.post('/mobile/callbacks/{invitation_id}/{action}')
async def answer(invitation_id:str,action:str,request:Request):
    value=await body(request,1024);owner,provider,profile,cfg=await identity_async(request)
    if action not in ('answer','decline','missed'): raise HTTPException(404,'Unknown callback action')
    wants_token=value.get('voice_token') is True
    client_request_id=''
    if action=='answer':
        _client_key_mode(value)
        try: client_request_id=mobile.client_request_id(value)
        except ValueError: raise HTTPException(400,'Invalid client request id') from None
        if client_request_id:
            existing=await asyncio.to_thread(mobile.existing_grant,owner,profile,client_request_id)
            if existing is not None:
                if existing.get('callback_id')!=invitation_id: raise HTTPException(409,'Invitation already answered')
                if wants_token: existing=await asyncio.to_thread(voice_tokens.attach,existing,existing.get('provider',''),profile)
                existing.pop('closed',None);existing.pop('ended',None)
                return existing
    def peek():
        with mobile.connect() as conn:
            row=conn.execute('SELECT * FROM notices WHERE id=? AND owner=? AND profile=?',(invitation_id,owner,profile)).fetchone()
        if not row or row['kind']!='incoming_call': raise HTTPException(404,'Owned invitation unavailable')
        # A ring that timed out on the phone is reported after the server window too, so only a settled notice is refused for it.
        if row['state']!='pending' or (row['expires']<=time.time() and action!='missed'): raise HTTPException(409,'Invitation consumed or expired')
        return dict(row)
    initial=await asyncio.to_thread(peek)
    principal=voice_principal(request,owner,provider)
    bound=initial.get('principal') or ''
    if bound and bound!=principal: raise HTTPException(403,'Invitation principal mismatch')
    if action=='answer':
        await asyncio.to_thread(reject_unowned_conversation,owner,provider,profile,initial['conversation'],bound or None)
        await asyncio.to_thread(safely,verify_voice_stored,owner,provider,profile,initial['conversation'],bound or None)
        private=await asyncio.to_thread(activity.private_mark,native,profile,initial['conversation'])
    source=await asyncio.to_thread(mobile.refs,owner,profile)
    selection=await asyncio.to_thread(voice_models.selected,mobile,owner,profile,cfg)
    if action=='answer':
        requested=value['voice_provider']
        if requested not in voice_models.PROVIDERS: raise HTTPException(400,'Unknown voice model')
        selection=await asyncio.to_thread(voice_models.provider_selection,mobile,owner,profile,cfg,requested)
    def consume():
        with mobile.LOCK,mobile.connect() as conn:
            row=conn.execute('SELECT * FROM notices WHERE id=? AND owner=? AND profile=?',(invitation_id,owner,profile)).fetchone()
            if not row or row['kind']!='incoming_call': raise HTTPException(404,'Owned invitation unavailable')
            if (row['state']!='pending' or (row['expires']<=time.time() and action!='missed') or row['conversation']!=initial['conversation']
                    or (row['principal'] or '')!=bound): raise HTTPException(409,'Invitation consumed or expired')
            if action=='missed':
                # Another linked phone may still ring from a late push, an idle one most of all: only the window's end settles the call then.
                if conn.execute('SELECT COUNT(*) FROM beacon_devices WHERE owner=? AND removed=0',(owner,)).fetchone()[0]>1:
                    return {'missed':False,'state':'pending','callback_id':invitation_id,'kind':'incoming_call','profile':profile,**source}
                conn.execute("UPDATE notices SET state='missed' WHERE id=?",(invitation_id,))
                return {'missed':True,'state':'missed','callback_id':invitation_id,'kind':'incoming_call','profile':profile,**source}
            if action=='decline':
                conn.execute("UPDATE notices SET state='declined' WHERE id=?",(invitation_id,))
                return {'declined':True,'state':'declined','callback_id':invitation_id,'kind':'incoming_call','profile':profile,**source}
            if mobile.active_calls(conn,owner)>=mobile.MAX_ACTIVE_CALLS: raise HTTPException(409,'Active call limit reached')
            cid=uuid.uuid4().hex
            context={key:row[key] for key in ('id','reason','job_id','conversation')}
            voice_config={**selection,'client_key':True}
            conn.execute('INSERT INTO calls(id,owner,profile,conversation,created,callback_context,voice_config,principal,client_request,private) VALUES(?,?,?,?,?,?,?,?,?,?)',(cid,owner,profile,row['conversation'],time.time(),json.dumps(context),json.dumps(voice_config),bound,client_request_id,private))
            conn.execute("UPDATE notices SET state='answered',call_id=? WHERE id=?",(cid,invitation_id))
        return {'call_id':cid,'conversation_id':row['conversation'],'profile':profile,'recording_status':'disabled','transcript_status':'pending','callback_id':invitation_id,'kind':'incoming_call','state':'answered',
                **({'private':True} if private else {}),**selection,**mobile.refs(owner,profile,row['conversation'])}
    result=await asyncio.to_thread(consume)
    if action=='answer':
        remember_call_authority(result['call_id'],owner,provider,bound,profile)
        if not wants_token: return result
        return await asyncio.to_thread(voice_tokens.attach,result,result.get('provider',''),profile)
    return result
def activate(owner,profile):
    with mobile.LOCK:
        with mobile.connect() as conn:
            mobile.prune_notices(conn)
            if mobile.active_calls(conn,owner): return
            deferred=[dict(row) for row in conn.execute('SELECT * FROM deferred WHERE owner=? AND profile=? ORDER BY created,rowid LIMIT 32',(owner,profile)).fetchall()]
        callbacks=sys.modules['beacon_callbacks'];observers=callbacks.observers
        quiet=None;quiet_now=None
        for row in deferred:
            now=datetime.now(timezone.utc)
            missed=callbacks.missed_reason(mobile,row['id'],now,owner,profile)
            explicit=callbacks.deferred_allowed(mobile,row['id'],now,owner)
            if explicit is False:
                if missed is not None:
                    try:
                        options={'principal':row['principal']} if row.get('principal') else {}
                        observers._notice(mobile,owner,profile,row['conversation'],
                                          callbacks.missed_words(native,profile,row['conversation'],missed),
                                          'missed-callback:'+row['id'],now,**options)
                    except Exception:
                        continue
                with mobile.connect() as conn: conn.execute('DELETE FROM deferred WHERE id=?',(row['id'],))
                continue
            with mobile.connect() as conn:
                email_notice=conn.execute('SELECT 1 FROM meta WHERE key=?',
                                          ('proactive-email-notice:'+row['id'],)).fetchone()
                email_rule=conn.execute('SELECT value FROM meta WHERE key=?',
                                         ('proactive-email-rule:'+row['id'],)).fetchone()
            request=None;proactive_call=email_notice is not None
            if email_notice:
                rule_id='default'
                if email_rule:
                    try:
                        value=json.loads(email_rule[0]).get('rule_id')
                        if isinstance(value,str): rule_id=value
                    except (AttributeError,TypeError,ValueError): pass
                if re.fullmatch(r'[0-9a-f]{32}',rule_id):
                    request=next((r for r in proactive.list_requests(mobile,owner,profile)
                                  if r.get('id')==rule_id),None)
            else:
                request_id=re.match(r'(?:Request|Email rule): ([0-9a-f]{32})[;:] ',row['reason'] or '')
                request=request_id and next((r for r in proactive.list_requests(mobile,owner,profile)
                                             if r.get('id')==request_id.group(1)),None)
                proactive_call=request is not None
            if explicit is None and proactive_call and not (request and request.get('night') is True):
                if quiet is None:
                    setup=proactive._setup(mobile,owner,profile)
                    quiet_now=proactive.profile_now(profile)
                    quiet=observers._inside_quiet(quiet_now,setup)
                if quiet:
                    with mobile.connect() as conn:
                        if conn.execute('SELECT COUNT(*) FROM notices').fetchone()[0]>=10000: break
                    observers._notice(mobile,owner,profile,row['conversation'],row['reason'],
                                      'proactive-alert:deferred:'+row['id'],quiet_now,principal=row.get('principal') or '')
                    with mobile.connect() as conn: conn.execute('DELETE FROM deferred WHERE id=?',(row['id'],))
                    continue
            with mobile.connect() as conn:
                if conn.execute('SELECT COUNT(*) FROM notices').fetchone()[0]>=10000: break
                conn.execute('INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,reason,principal) VALUES(?,?,?,?,?,?,?,?,?)',(row['id'],owner,profile,'incoming_call',row['conversation'],time.time(),time.time()+120,row['reason'],row.get('principal') or ''))
                if email_notice:
                    conn.execute('UPDATE call_log SET email_notice_id=? WHERE id=? AND owner=? AND profile=?',
                                 (row['id'],row['id'],owner,profile))
                conn.execute('DELETE FROM deferred WHERE id=?',(row['id'],))
def push(owner,profile,ring=True):
    # A successful second device must not consume the first device's failed delivery.
    if not mobile.PUSH_LOCK.acquire(blocking=False): return
    try:
        if ring: activate(owner,profile)
        _push_devices(owner,profile)
    finally: mobile.PUSH_LOCK.release()

def _epoch_text(value):
    try: return str(int(value))
    except (TypeError,ValueError,OverflowError): return ''
def _push_devices(owner,profile):
    cfg=mobile.settings();credentials=cfg.get('firebase_credentials')
    if not credentials: return
    now=time.time()
    with mobile.LOCK,mobile.connect() as conn:
        targets=[dict(r) for r in conn.execute('SELECT id,token,payload FROM targets WHERE owner=? AND profile=? AND expires>? AND '+mobile.ACTIVE_TARGET,(owner,profile,now))]
        if not targets: return
        # Fill after mute filtering and make suppressed rows feed-only so the next pass skips them.
        rows=[];after=0
        while len(rows)<64:
            batch=[dict(r) for r in conn.execute("SELECT * FROM notices WHERE owner=? AND profile=? AND push='pending' AND state='pending' AND expires>? AND seq>? ORDER BY seq LIMIT 64",(owner,profile,now,after))]
            if not batch: break
            after=batch[-1]['seq']
            visible=chat_mutes.visible_rows(conn,batch,now=now)
            visible_ids={row['id'] for row in visible}
            suppressed=[row['id'] for row in batch if row['id'] not in visible_ids]
            if suppressed:
                conn.executemany("UPDATE notices SET push='none' WHERE id=? AND push='pending'",[(event_id,) for event_id in suppressed])
            rows.extend(visible)
            if len(batch)<64: break
        rows=rows[:64]
    try:
        import firebase_admin
        from firebase_admin import credentials as fb_credentials,messaging
        try: app=firebase_admin.get_app('beacon')
        except ValueError: app=firebase_admin.initialize_app(fb_credentials.Certificate(credentials),options={'httpTimeout':10},name='beacon')
        seen={}  # not for the owner check: the sends before a row can take long
        for row in rows:
            if not _visible_notice(row,owner,cfg.get('owner_provider'),profile,row.get('principal') or None,row.get('only_device') or ''):
                # Left pending it would fill the batch. Only Hermes' delete mark is definite: a proof that failed may be a failed read.
                if row['conversation'] in (native.gone_chats(profile,[row['conversation']]) or ()):
                    with mobile.LOCK,mobile.connect() as conn: conn.execute("UPDATE notices SET push='none' WHERE id=?",(row['id'],))
                continue
            if row.get('principal'):
                def same_principal(target):
                    try:
                        phone=json.loads(target['payload'])
                        return phone.get('principal')==row['principal'] and row.get('only_device') in ('',None,phone.get('device_id'))
                    except (TypeError,ValueError,AttributeError): return False
                selected=[target for target in targets if same_principal(target)]
            else: selected=targets
            if row.get('only_device') and not selected:
                # Its phone hears it through Keep connected; left pending, such rows would fill the batch and hold back the other phones' alerts.
                with mobile.LOCK,mobile.connect() as conn: conn.execute("UPDATE notices SET push='none' WHERE id=?",(row['id'],))
                continue
            conversation,_=notice_conversation(row,seen)
            preview=None
            for target in selected:
                now=time.time()
                with mobile.LOCK,mobile.connect() as conn:
                    receipt=conn.execute("SELECT d.accepted,d.next_attempt,d.attempts FROM notices n JOIN targets t ON t.id=? "
                        "LEFT JOIN notice_deliveries d ON d.event=n.id AND d.target=t.id "
                        "WHERE n.id=? AND n.state='pending' AND n.expires>? AND t.token=? AND t.expires>?",
                        (target['id'],row['id'],now,target['token'],now)).fetchone()
                if not receipt or receipt['accepted'] or (receipt['next_attempt'] or 0)>now: continue
                attempts=(receipt['attempts'] or 0)+1
                accepted=0;error=''
                try:
                    # 310: the owner and the profile travel only as the HMAC refs below, which the phone maps back to the account that
                    # registered it; Google's servers carry no clear name. A 1.2.10 app reads `source_ref` and never these two, so it
                    # still shows every push it gets.
                    data={'type':row['kind'],'kind':row['kind'],'event_id':row['id'],'expires_at':str(int(row['expires'])),'activity_ref':row.get('activity_key',''),**mobile.refs(owner,profile,notice_reference(row,conversation))}
                    if row['kind']!='agent_phone_task_done':
                        if preview is None: preview=notice_preview(row['kind'],row.get('reason') or '')
                        data['title'],data['body']=preview
                    if row['kind']=='pairing_request' and PAIRING_PLATFORM.fullmatch(row.get('reason') or '') and PAIRING_REQUEST_ID.fullmatch(row.get('request_id') or ''):
                        data['pairing_platform']=row['reason'];data['pairing_request_id']=row['request_id']
                    if row['kind'] in ('completion', 'failure') and row.get('reason') in NOTICE_TICKS: data['tick']=row['reason']
                    # cron.delivery.notify: false: the result is delivered, and the phone lists it without a sound.
                    if row.get('quiet'): data['quiet']='1'
                    if row['kind']=='activity_end':
                        job=str(row.get('activity_key') or '').startswith('bg-')
                        data['outcome']=sys.modules['beacon_observers'].notice_outcome(row.get('reason'), job)
                        if job:
                            ended=_epoch_text(row.get('ended_at'))
                            if ended: data['ended_at']=ended
                    created=_epoch_text(row['created'])
                    if created: data['created_at']=created  # when it happened, so a late delivery is not shown as new
                    # 175: Android may hold a normal-priority push until the phone next wakes. A turn start, a card's end and a silent
                    # loop/heartbeat report add no alert content, so they use normal priority; failures, final replies and calls stay high.
                    priority='normal' if row['kind']=='completion' and row.get('reason') in ('loop', 'heartbeat') else QUIET_PUSH_PRIORITY.get(row['kind'],'high')
                    messaging.send(messaging.Message(token=target['token'],data=data,android=messaging.AndroidConfig(priority=priority,ttl=timedelta(seconds=max(1,row['expires']-time.time())))),app=app)
                    accepted=time.time()
                except Exception as exc:
                    error=type(exc).__name__[:64]
                with mobile.LOCK,mobile.connect() as conn:
                    # A revoked/replaced device may disappear while the provider request is in flight.
                    if conn.execute('SELECT 1 FROM targets t JOIN notices n ON n.id=? WHERE t.id=? AND t.token=?',(row['id'],target['id'],target['token'])).fetchone():
                        conn.execute('INSERT OR REPLACE INTO notice_deliveries VALUES(?,?,?,?,?,?)',(row['id'],target['id'],accepted,attempts,0 if accepted else time.time()+min(60,3*2**min(attempts-1,5)),error))
                        if error=='UnregisteredError': conn.execute('UPDATE targets SET expires=0 WHERE id=?',(target['id'],))
            with mobile.LOCK,mobile.connect() as conn:
                delivered={r[0] for r in conn.execute('SELECT target FROM notice_deliveries WHERE event=? AND accepted>0',(row['id'],))}
                if selected and all(target['id'] in delivered for target in selected):
                    conn.execute("UPDATE notices SET push='sent' WHERE id=?",(row['id'],))
    except Exception: return

@router.get('/mobile/plugin/version')
async def plugin_version(request:Request):
    await identity_async(request,owner_only=True)
    installed,gateway,target=await asyncio.to_thread(lambda:(_read_plugin_version(ROOT/'plugin.yaml'),mobile.gateway_plugin_version(),admin.restart_target(mobile.home())))
    free=admin.idle_restart(request)
    # 509: restart_profile, the profile whose gateway the restart route restarts and can tell is back; '' or absent: use Hermes' route.
    # 303: whether "When Hermes is free" can be offered here, and whether Hermes is waiting for that moment now.
    return JSONResponse({'running':_RUNNING_PLUGIN_VERSION,'installed':installed,'gateway':gateway,
        'restart_profile':target,'can_wait':free is not None or admin.waiting_spawn(request) is not None,
        'waiting':bool(free and getattr(free[0],'_restart_requested',False)) or admin.waiting()},headers={'Cache-Control':'no-store'})

_watch_task=None
_jobs_warming=set()
_jobs_retry_after={}
_JOB_WARM_RETRY_SECONDS=600
def _warm_profile(owner,profile):
    key=(owner,profile)
    try:
        if time.monotonic()<_jobs_retry_after.get(key,0): return
        proactive.upgrade_jobs(mobile,owner,profile)
    except Exception:
        _jobs_retry_after[key]=time.monotonic()+_JOB_WARM_RETRY_SECONDS
    else:
        _jobs_retry_after.pop(key,None)
    finally:
        _jobs_warming.discard(key)
_tools_next={}
# The call tool list is rebuilt in the background this often (a complete list is current for gateway_tools.CATALOG_REFRESH and is
# still served, while the next one builds, until CATALOG_STALE_TTL), so a call finds it warm, a dashboard restart included.
TOOLS_REFRESH_SECONDS=180
_release_next=0.0
# Beacon on for every profile the owner may use (admin_api.turn_on_for_profiles): the first pass at start, then one a minute for a profile created later.
_profiles_on_next=0.0
_profiles_on=None
def _watch_scope():
    """The watcher's settings and profiles; profiles is None while no owner is set."""
    cfg=mobile.settings()
    if not (cfg.get('owner_id') and cfg.get('owner_provider')): return cfg,None
    profiles=cfg.get('profiles')
    return cfg,(_native_profile_names() if profiles is None else profiles)

# A chat changed on Hermes' own surfaces (CLI, Telegram, another dashboard) writes state.db; the phone gets one chat_changed notice per
# changed chat so its saved copy stays current. Scanning waits for the profile's next minute, and an unchanged index costs two stats only.
CHAT_WATCH_SECONDS=60.0
_chat_watch={}

def _chat_index(home):
    signature=[]
    for name in ('state.db','state.db-wal'):
        try: info=(Path(home)/name).stat()
        except OSError:
            signature.append(None);continue
        signature.append((info.st_mtime_ns,info.st_size))
    return tuple(signature)

# The sources the phone's own list never shows: Hermes' own non-client labels (persistence/authority/vocabulary.py:46), and the drawer
# always leaves cron out (NativeOperations.sessionIndex). A worker's child session is a helper's, not a chat the owner opens.
HIDDEN_CHAT_SOURCES=frozenset({'cron','subagent','kanban'})

def _watch_chats(owner,profile):
    """One read-only look at a profile's session index; emits a chat_changed notice for each chat whose activity moved since the last look.

    A chat the phone hides and a chat whose turn still runs are left out: the phone would read a chat its list never shows, and a running
    chat's own completion refreshes it when the turn ends. A parent id is not a hidden chat: Hermes continues a compressed chat in a child
    session that carries the parent's own source (agent/conversation_compression.py:3125), so filtering on it would leave a long chat
    stale on the phone for good. The source filter already covers helpers (a delegate's child is `subagent`)."""
    from hermes_cli import profiles as native_profiles
    home=Path(native_profiles.get_profile_dir(profile));signature=_chat_index(home);now=time.monotonic()
    held=_chat_watch.get((owner,profile))
    if held is not None and held[0]==signature: return
    if held is not None and now<held[2]: return
    database=home/'state.db'
    if not database.is_file():
        _chat_watch[(owner,profile)]=[signature,held[1] if held else 0.0,now+CHAT_WATCH_SECONDS];return
    previous=held[1] if held else None
    conn=sqlite3.connect(database.resolve().as_uri()+'?mode=ro',uri=True,timeout=1)
    try:
        columns={row[1] for row in conn.execute('PRAGMA table_info(sessions)')}
        stamp='last_activity_at' if 'last_activity_at' in columns else 'started_at'
        if 'id' not in columns or stamp not in columns: return
        # Older stores carry neither column; the read then says nothing about a source and keeps every chat.
        sources="||','||".join("COALESCE("+name+",'')" for name in ('source','created_source') if name in columns) or "''"
        read=f"SELECT id,COALESCE({stamp},started_at) AS changed,{sources} AS sources FROM sessions"
        if previous is None:
            row=conn.execute(f"SELECT MAX(COALESCE({stamp},started_at)) FROM sessions").fetchone()
            _chat_watch[(owner,profile)]=[signature,float(row[0] or 0.0),now+CHAT_WATCH_SECONDS];return
        rows=conn.execute(read+' WHERE COALESCE('+stamp+',started_at)>? ORDER BY changed DESC,rowid DESC LIMIT 50',(previous,)).fetchall()
    finally:
        conn.close()
    changed=[(sid,changed_at) for sid,changed_at,sources in rows if isinstance(sid,str) and 1<=len(sid)<=256
             and not HIDDEN_CHAT_SOURCES.intersection(str(sources or '').lower().split(','))]
    if changed:
        now_wall=time.time()
        with mobile.LOCK,mobile.connect() as conn:
            # activity.sync keeps one pending working notice for every chat whose turn still runs: its own end tells the phone.
            # Background jobs are independent: chat_changed still reaches the phone while their notice is open. A reply's clock is
            # one phone's, so it holds nothing back from the owner's other phones either.
            running={row[0] for row in conn.execute("SELECT conversation FROM notices WHERE owner=? AND profile=? AND kind='working' AND state='pending' AND COALESCE(activity_key,'') NOT LIKE 'bg-%' AND id NOT LIKE 'reply-%'",(owner,profile))}
            for sid,_ in changed:
                if sid in running: continue
                conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,push) VALUES(?,?,?,?,?,?,?,'none')",
                             (uuid.uuid4().hex,owner,profile,'chat_changed',sid,now_wall,now_wall+300))
    _chat_watch[(owner,profile)]=[signature,max(previous,max((value for _,value,_ in rows),default=previous)),now+CHAT_WATCH_SECONDS]

# A local cron result is a completion note, not a turn: no hook or session timestamp announces it. The growing message id bounds the walk;
# an unchanged database keeps the two stats and opens nothing. Initial reconciliation filters by time and pages by id inside that set; later passes use ids alone.
CHAT_RESULT_SECONDS=3600
CHAT_RESULT_BATCH=500
_chat_results={}

def _chat_result_metadata(value):
    try:
        meta=json.loads(value) if isinstance(value,(str,bytes,bytearray)) else value
        entries=meta.get('completion_note',()) if isinstance(meta,dict) else ()
        for entry in entries:
            try: note=json.loads(entry) if isinstance(entry,str) else entry
            except (ValueError,TypeError): continue
            if isinstance(note,list) and note and note[0]=='cron': return meta
    except (ValueError,TypeError): pass
    return None

def _chat_result_job(home,conversation):
    try:
        path=home/'cron'/'jobs.json'
        if path.is_symlink() or getattr(path,'is_junction',lambda:False)() or not path.is_file() or path.stat().st_size>4*1024*1024: return '',''
        data=json.loads(path.read_text(encoding='utf-8-sig'))
        jobs=data.get('jobs') if isinstance(data,dict) else data
        if isinstance(jobs,dict): jobs=[{**row,'id':row.get('id') or key} for key,row in jobs.items() if isinstance(row,dict)]
        found=[job for job in jobs if isinstance(job,dict) and isinstance(job.get('origin'),dict) and job['origin'].get('chat_id')==conversation] if isinstance(jobs,list) else []
    except (OSError,ValueError,TypeError): return '',''
    if len(found)!=1: return '',''
    job=found[0];job_id=job.get('id');name=job.get('name')
    return (job_id if isinstance(job_id,str) and mobile.ID.fullmatch(job_id) else ''),(name.replace('\x00','')[:120] if isinstance(name,str) else '')

def _chat_result_notify(home):
    try:
        cfg=mobile.read_yaml(home/'config.yaml') or {};cron=cfg.get('cron') if isinstance(cfg,dict) else None
        delivery=cron.get('delivery') if isinstance(cron,dict) else None
        return False if isinstance(delivery,dict) and delivery.get('notify') is False else None
    except Exception: return None

def _watch_chat_results(owner,provider,profile):
    """Turn recent local cron completion notes into the same durable schedule notices as phone delivery."""
    from hermes_cli import profiles as native_profiles
    home=Path(native_profiles.get_profile_dir(profile));key=(owner,profile);signature=_chat_index(home);held=_chat_results.get(key)
    if held is not None and held[0]==signature: return
    database=home/'state.db'
    if not database.is_file():
        _chat_results[key]=[signature,held[1] if held else None];return
    now=time.time();cutoff=now-CHAT_RESULT_SECONDS
    conn=sqlite3.connect(database.resolve().as_uri()+'?mode=ro',uri=True,timeout=1)
    try:
        columns={row[1] for row in conn.execute('PRAGMA table_info(messages)')}
        if not {'id','session_id','content','timestamp','display_kind','display_metadata'}<=columns:
            _chat_results[key]=[signature,held[1] if held else None];return
        high=conn.execute('SELECT MAX(id) FROM messages').fetchone()[0] or 0
        # An id below the last one seen: the store was replaced, or its newest rows went.
        if held is not None and held[1] is not None and held[1]<=high:
            last=held[1];reconcile_cutoff=held[2] if len(held)>2 else None
        else:
            last=0;reconcile_cutoff=cutoff
        if reconcile_cutoff is None:
            rows=conn.execute("SELECT id,session_id,content,timestamp,display_metadata FROM messages WHERE id>? AND id<=? "
                              "AND display_kind='internal_notification' ORDER BY id LIMIT ?",(last,high,CHAT_RESULT_BATCH)).fetchall()
        else:
            rows=conn.execute("SELECT id,session_id,content,timestamp,display_metadata FROM messages WHERE timestamp>=? AND id>? AND id<=? "
                              "AND display_kind='internal_notification' ORDER BY id LIMIT ?",(reconcile_cutoff,last,high,CHAT_RESULT_BATCH)).fetchall()
    finally:
        conn.close()
    notify=_chat_result_notify(home) if rows else None
    valid_from=cutoff if reconcile_cutoff is None else reconcile_cutoff
    for message_id,session,content,stamp,raw in rows:
        if not isinstance(stamp,(int,float)) or stamp<valid_from: continue
        meta=_chat_result_metadata(raw)
        if meta is None or not isinstance(session,str) or not mobile.ID.fullmatch(session) or not isinstance(content,str): continue # No notice can name such a chat.
        content=content.replace('\x00','') # A script's output may hold it, and no notice takes it.
        try: principal=native.verify_saved(owner,provider,profile,session)
        except (LookupError,ValueError): continue
        try: private=bool(activity.private_chat(native,profile,session))
        except Exception: private=True
        try: body,native_id,name=phone_delivery._strip_cron_header(content)
        except ValueError: body=content;native_id,name=_chat_result_job(home,session)
        # Shortening a long chat copies the row under a new id, so the note is told by Hermes' own name for it.
        row_id='chat-note-'+str(meta.get('completion_admission') or message_id);diagnostic=meta.get('notification_category')=='diagnostic'
        if not mobile.ID.fullmatch(row_id): row_id='chat-note-'+str(message_id)
        if diagnostic:
            preview=body[:4000] if not private and _cron_failure_preview(body) else ''
            sys.modules['beacon_observers']._store_completion(mobile,owner,profile,session,row_id,'failure',principal,'',preview,native_id,at=stamp,cron_note=True)
        else:
            mobile.enqueue_task_result(owner,profile,session,row_id,'' if private else body[:4000],principal,native_id,name[:120],notify=notify,at=stamp)
    if len(rows)<CHAT_RESULT_BATCH: _chat_results[key]=[signature,high]
    elif reconcile_cutoff is not None: _chat_results[key]=[None,rows[-1][0],reconcile_cutoff]
    else: _chat_results[key]=[None,rows[-1][0]]

async def start_watcher():
    global _watch_task
    async def loop():
        global _release_next,_profiles_on_next,_profiles_on
        while True:
            try:
                # Settings and the profile list read SQLite under mobile.LOCK: a worker holding it must never stall this loop.
                cfg,profiles=await asyncio.to_thread(_watch_scope)
                if profiles is not None:
                    if time.monotonic()>=_profiles_on_next and (_profiles_on is None or _profiles_on.done()):
                        _profiles_on_next=time.monotonic()+admin.PROFILES_ON_SECONDS
                        _profiles_on=asyncio.create_task(asyncio.to_thread(admin.turn_on_for_profiles,list(profiles)))
                    # First of everything this pass does, for every profile: the watch below can be slow on a large state database, and
                    # a call must not wait for it to find its tools. Each build runs on its own thread; this returns at once.
                    for profile in profiles:
                        profile_key=(cfg['owner_id'],profile)
                        if time.monotonic()>=_tools_next.get(profile_key,0):
                            _tools_next[profile_key]=time.monotonic()+TOOLS_REFRESH_SECONDS
                            # 208: only a profile a call came near in the last three minutes is warmed again; an idle PC never scans MCP.
                            if voice_context.call_near(profile):
                                try: voice_context.prefetch_tools(profile)
                                except Exception: pass
                    # 209: the marks a hook left in mobile.sqlite, read once for this pass, so a turn that ended in the gateway's own
                    # process makes its profile hot here too.
                    hot_marks=await asyncio.to_thread(mobile.profile_hot_marks,cfg['owner_id'])
                    for profile in profiles:
                        profile_key=(cfg['owner_id'],profile);watched=False
                        # 209: only the two slow reads wait for a hot profile. Push, held posts and unended calls carry work already
                        # done, so they run on every pass: a cron job's notice reaches a phone that lives on FCM without the idle wait.
                        if await asyncio.to_thread(mobile.profile_pass_due,cfg['owner_id'],profile,hot_marks):
                            await asyncio.to_thread(mobile.note_profile_pass,cfg['owner_id'],profile)
                            if (profile_key not in _jobs_warming and time.monotonic()>=_jobs_retry_after.get(profile_key,0)
                                    and await asyncio.to_thread(proactive._meta_get,mobile,proactive._key(*profile_key,'jobs-version'))!=proactive.JOBS_VERSION):
                                # Native disable invalidates the durable version even while this dashboard stays alive.
                                _jobs_warming.add(profile_key)
                                asyncio.create_task(asyncio.to_thread(_warm_profile,cfg['owner_id'],profile))
                            try: await asyncio.to_thread(watch,cfg['owner_id'],cfg['owner_provider'],profile);watched=True
                            except Exception: pass
                            try: await asyncio.to_thread(_watch_chats,cfg['owner_id'],profile)
                            except Exception: pass
                        try: await asyncio.to_thread(_watch_chat_results,cfg['owner_id'],cfg['owner_provider'],profile)
                        except Exception: pass
                        # A watch that went through has just rung what was deferred.
                        try: await asyncio.to_thread(push,cfg['owner_id'],profile,not watched)
                        except Exception: pass
                        try: await asyncio.to_thread(sweep_unended_calls,cfg['owner_id'],cfg['owner_provider'],profile)
                        except Exception: pass
                        try: await asyncio.to_thread(forget_deleted_chats,cfg['owner_id'],profile)
                        except Exception: pass
                        try: await asyncio.to_thread(flush_held_posts,cfg['owner_id'],cfg['owner_provider'],profile)
                        except Exception: pass
                    # A new Beacon release reaches the owner's phones within minutes, even when a phone's own GitHub check is late or refused.
                    if profiles and time.monotonic()>=_release_next:
                        _release_next=time.monotonic()+mobile.RELEASE_CHECK_SECONDS
                        try: await asyncio.to_thread(mobile.check_release,cfg['owner_id'],profiles[0])
                        except Exception: pass
                # Phone requests belong to no profile's watch: their private text goes once nobody can answer them.
                try: await asyncio.to_thread(mobile.phone_requests_sweep)
                except Exception: pass
                await asyncio.to_thread(sys.modules['beacon_agent_phone_api'].sweep_approvals)
            except Exception:
                pass
            await asyncio.sleep(3)
    _watch_task=asyncio.create_task(loop())
    asyncio.create_task(asyncio.to_thread(_prepare_tool_catalogue))
    # A store whose columns the fast thread read cannot rely on is named once, here, rather than discovered by a phone read.
    asyncio.create_task(asyncio.to_thread(native.check_thread_store,_watch_scope))
    # The direct chat/history read's one schema probe and imports run here, before the first phone request.
    asyncio.create_task(asyncio.to_thread(native.check_session_store,_watch_scope))


check_hermes = sys.modules['beacon_compat'].check_hermes


def _prepare_tool_catalogue():
    # Load the native tool registry before the compatibility scan competes for disk and CPU.
    try: from model_tools import get_tool_definitions  # noqa: F401
    except Exception: pass
    check_hermes()


async def stop_watcher():
    global _watch_task
    if _watch_task:
        _watch_task.cancel()
        try: await _watch_task
        except asyncio.CancelledError: pass
        _watch_task=None
# Four lookups wait at once. A lookup that times out cannot be stopped, so its worker keeps running; up to eight such
# abandoned workers are tolerated, with their results ignored, and past that new lookups are refused instead of piling up.
_FEATURE_WAITING=4
_FEATURE_ABANDONED=8
# A caller that finds every live place taken waits briefly instead of failing at once: a chat's opening burst and a call's lookups
# then share the four places in turn, where the fifth caller used to see an immediate 429.
FEATURE_WAIT_SECONDS=2.0
_feature_pool=ThreadPoolExecutor(max_workers=_FEATURE_WAITING+_FEATURE_ABANDONED,thread_name_prefix='beacon-native-lookup')
_feature_live=threading.BoundedSemaphore(_FEATURE_WAITING)
_feature_slots=threading.BoundedSemaphore(_FEATURE_WAITING+_FEATURE_ABANDONED)
_feature_counts={}
def clear_lookup_counts(call_id):
    with _TABLES_LOCK:
        for key in list(_feature_counts):
            if key[0]==call_id: _feature_counts.pop(key,None)
async def feature(fn,*args,timeout=12,value_error_status=409,lookup_message='Owned native context unavailable'):
    deadline=time.monotonic()+min(FEATURE_WAIT_SECONDS,max(0.0,timeout))
    while not _feature_live.acquire(blocking=False):
        left=deadline-time.monotonic()
        if left<=0: raise HTTPException(429,'Native lookup capacity busy')
        await asyncio.sleep(min(0.02,left))
    if not _feature_slots.acquire(blocking=False):
        _feature_live.release();raise HTTPException(429,'Native lookup capacity busy')
    waiting=[True];guard=threading.Lock()
    def stop_waiting():
        # The caller's place frees when it stops waiting (answer, timeout or cancel); the worker's slot frees when the worker exits.
        with guard:
            if waiting[0]: waiting[0]=False;_feature_live.release()
    context=contextvars.copy_context()
    def run():
        try: return context.run(fn,*args)
        finally: _feature_slots.release();stop_waiting()
    try: future=_feature_pool.submit(run)
    except Exception:
        _feature_slots.release();stop_waiting();raise HTTPException(503,'Native lookup unavailable') from None
    # A queued future cancelled before execution has no wrapper finally.
    future.add_done_callback(lambda done: (_feature_slots.release(),stop_waiting()) if done.cancelled() else None)
    try: return await asyncio.wait_for(asyncio.wrap_future(future),timeout=timeout)
    except asyncio.TimeoutError: raise HTTPException(504,'Native lookup timed out') from None
    except HTTPException: raise
    except LookupError: raise HTTPException(404,lookup_message) from None
    except ValueError as exc: raise HTTPException(value_error_status,str(exc)) from None
    except Exception as exc:
        logging.getLogger(__name__).warning('Beacon native lookup %s failed: %s',getattr(fn,'__name__','?'),type(exc).__name__)
        raise HTTPException(503,'Native lookup unavailable') from None
    finally: stop_waiting()
def lookup_budget(call_id,kind):
    key=(call_id,kind)
    with _TABLES_LOCK:
        count=_feature_counts.get(key,0)
        if count>=60: raise HTTPException(429,'Call lookup limit reached')
        if len(_feature_counts)>=1024 and key not in _feature_counts:
            _feature_counts.pop(next(iter(_feature_counts)))
        _feature_counts[key]=count+1

async def query_body(request,call_id,kind):
    value=await body(request,4096);owner,provider,row,cfg=await call(request,call_id,True)
    query=value.get('query')
    if not isinstance(query,str) or len(query)>1024 or not query.strip(): raise HTTPException(400,'A bounded query is required')
    query=' '.join(query.split())
    await refuse_while_updating()
    lookup_budget(call_id,kind)
    # The call's native stored row is reverified before any profile lookup.
    await feature(verify_voice_stored,owner,provider,row['profile'],row['conversation'],row.get('principal') or None,timeout=6)
    return owner,provider,row,query
@router.get('/mobile/calls/{call_id}/context')
async def get_context(call_id:str,request:Request):
    owner,provider,row,cfg=await call(request,call_id)
    display=getattr(request.state.session,'display_name',None)
    display=display[:120] if isinstance(display,str) else ''
    owner_name=getattr(request,'query_params',{}).get('owner_name','')
    if not voice_context.valid_owner_name(owner_name): raise HTTPException(400,'Invalid owner name')
    backend=getattr(request,'query_params',{}).get('backend','direct')
    if backend not in ('direct','hermes'): raise HTTPException(400,'Invalid voice backend')
    args=(owner,provider,row['profile'],row['conversation'],call_id,display,owner_name.strip())
    if backend=='hermes':
        args+= (True,)
        if not row['closed']:
            selection=json.loads(row['voice_config']);selection['backend']='hermes'
            def mark_backend():
                with mobile.LOCK,mobile.connect() as conn:
                    conn.execute('UPDATE calls SET voice_config=? WHERE id=? AND owner=? AND profile=?',
                                 (json.dumps(selection),call_id,owner,row['profile']))
            await asyncio.to_thread(mark_backend)
    if row.get('principal'):
        if backend!='hermes': args+=(False,)
        args+=(None,False,row['principal'])
    result=await feature(voice_context.context,*args,timeout=8)
    callback=result.get('callback')
    reason=callback.get('reason','') if isinstance(callback,dict) else ''
    result['reason']=reason if isinstance(reason,str) else ''
    if display: result['owner_display_name']=display
    private=result.pop('private',False)
    if not result.get('tool_catalogue'): result['tool_catalogue']=voice_context.ready_tools(row['profile'],private)
    result.update(await asyncio.to_thread(call_contract_fields,row['profile'],row.get('principal') or None,backend=='direct',private))
    return result
_SESSION_ID=re.compile(r'[A-Za-z0-9][A-Za-z0-9_.:-]{0,255}')
@router.get('/mobile/voice/context')
async def voice_session_context(request:Request):
    """The call context of the selected profile and conversation, before any call exists: the phone keeps it fresh
    while a call entry is on screen, so a tap never waits for it. Call-bound fields arrive with the grant."""
    owner,provider,profile,cfg=await identity_async(request)
    stored=request.query_params.get('session','')
    if not _SESSION_ID.fullmatch(stored): raise HTTPException(400,'Invalid conversation')
    owner_name=request.query_params.get('owner_name','')
    if not voice_context.valid_owner_name(owner_name): raise HTTPException(400,'Invalid owner name')
    display=getattr(request.state.session,'display_name',None)
    display=display[:120] if isinstance(display,str) else ''
    principal=voice_principal(request,owner,provider)
    def resolve_stored(db,selected,row):
        stored,owned,_=owned_voice_lineage(owner,provider,profile,selected,principal,db,row)
        return stored,owned
    # A call entry is on screen: start the profile's tool list and give a just-restarted Hermes a moment to finish it.
    # The request still answers without a slow MCP scan; declarations and discover_tools remain the sources of truth.
    voice_context.note_call_read(profile)
    voice_context.prefetch_tools(profile)
    await asyncio.to_thread(voice_context.await_tools,profile,1.5)
    result=await feature(voice_context.session_context,owner,provider,profile,stored,display,owner_name.strip(),
                         principal,resolve_stored if principal else None,timeout=8)
    result['selected_session_id']=stored
    private=result.pop('private',False)
    if not result.get('tool_catalogue'): result['tool_catalogue']=voice_context.ready_tools(profile,private)
    result['reason']=''
    if display: result['owner_display_name']=display
    result.update(await asyncio.to_thread(call_contract_fields,profile,principal,True,private))
    return result
def _refusal(error):
    return sys.modules['beacon_gateway_api'].refusal(error)
_update_polls={}
_receipt_reader=[None]
UPDATES_WAIT_MS=20000
UPDATES_STEP=0.1
UPDATES_REFRESH=2.0
def updates_cycle(row,owner,provider,after):
    """Brings the call's update log up to date (time-based receipt changes, job changes, the close) and reads one page."""
    updates=sys.modules['beacon_call_updates'];tools=sys.modules['beacon_gateway_tools']
    scope=(owner,provider,row['profile'],row['id'])
    with mobile.connect() as conn:
        waiting=[r[0] for r in conn.execute("SELECT request_id FROM tool_receipts WHERE owner=? AND provider=? AND profile=? AND call_id=? "
                 "AND json_extract(payload,'$.status') IN ('ready','running','needs_approval','transferred')",scope)]
        jobs=[job_status(dict(j)) for j in conn.execute('SELECT * FROM jobs WHERE call_id=? AND owner=? ORDER BY rowid',(row['id'],owner))]
    gateway=_receipt_reader[0] or tools.Gateway(mobile,voice_context.scoped);_receipt_reader[0]=gateway
    for request_id in waiting:
        try: gateway._stored(scope,request_id)  # an approval that expired or a run past its deadline is saved, and so recorded
        except HTTPException: pass
    with mobile.LOCK,mobile.connect() as conn:
        conn.execute('BEGIN IMMEDIATE')
        current=conn.execute('SELECT closed FROM calls WHERE id=? AND owner=?',(row['id'],owner)).fetchone()
        closed=bool(current and current['closed'])
        updates.record_jobs(conn,row['id'],jobs)
        if closed: updates.record_closed(conn,row['id'])
        return updates.page(conn,row['id'],after,closed)
@router.get('/mobile/calls/{call_id}/updates')
async def call_updates_feed(call_id:str,request:Request):
    """Call contract v3 updates channel (CALLS-CONTRACT.md section 3): answers at once with new events, else waits for them."""
    try:
        owner,provider,row,_=await call(request,call_id)
        await asyncio.to_thread(note_phone_activity,row['profile'])
        try:
            after=int(request.query_params.get('after','0'));wait_ms=int(request.query_params.get('wait_ms',str(UPDATES_WAIT_MS)))
        except ValueError: raise HTTPException(400,'after and wait_ms must be integers') from None
        if after<0 or not 0<=wait_ms<=UPDATES_WAIT_MS: raise HTTPException(400,'after must be 0 or more and wait_ms 0 to 20000')
        await refuse_while_updating()
    except HTTPException as error: return _refusal(error)
    result=await asyncio.to_thread(updates_cycle,row,owner,provider,after)
    if result['events'] or result['reset'] or result['closed'] or wait_ms==0: return result
    # One waiting poll per call: a newer one takes over and this one answers empty at once.
    token=object();_update_polls[call_id]=token
    if len(_update_polls)>256: _update_polls.pop(next(iter(_update_polls)))
    changes=sys.modules['beacon_gateway_tools'].RECEIPT_CHANGES
    loop=asyncio.get_running_loop();deadline=loop.time()+wait_ms/1000;refreshed=loop.time()
    probe=None
    try:
        probe=await asyncio.to_thread(mobile.connect,True)
        seen=(await asyncio.to_thread(_data_version,probe),changes[0])
        while _update_polls.get(call_id) is token:
            remaining=deadline-loop.time()
            if remaining<=0: break
            await asyncio.sleep(min(UPDATES_STEP,remaining))
            current=(await asyncio.to_thread(_data_version,probe),changes[0])
            if current==seen and loop.time()-refreshed<UPDATES_REFRESH:
                if await request.is_disconnected(): break
                continue
            seen=current;refreshed=loop.time()
            result=await asyncio.to_thread(updates_cycle,row,owner,provider,after)
            if result['events'] or result['reset'] or result['closed']: return result
    finally:
        if probe is not None:
            try: probe.close()
            except Exception: pass
        if _update_polls.get(call_id) is token: _update_polls.pop(call_id,None)
    return {**result,'events':[],'next_after':after}

HANDOVER_FIELDS=frozenset({'request_id','text','mode','callback','frame_jpeg'})
@router.post('/mobile/calls/{call_id}/handover')
async def handover(call_id:str,request:Request):
    """Call contract v3 hand-over (CALLS-CONTRACT.md section 4): one canonical Hermes admission into the call's own chat, with
    the callback choice stored in the same write as the job. Answers once Hermes has admitted it, never after the work."""
    started=time.perf_counter()
    try:
        value=await body(request,140000)
        owner,provider,row,_=await call(request,call_id)
        if set(value)-HANDOVER_FIELDS or not {'request_id','text'}<=set(value): raise HTTPException(400,'Invalid hand-over fields')
        try: request_id=mobile.ident(value['request_id'])
        except ValueError: raise HTTPException(400,'Invalid hand-over request id') from None
        text=value['text'];mode=value.get('mode','background');frame=value.get('frame_jpeg')
        if not isinstance(text,str) or not text.strip() or len(text)>16000: raise HTTPException(400,'Hand-over text must be 1 to 16000 characters')
        if mode not in ('background','inline'): raise HTTPException(400,'Hand-over mode must be background or inline')
        if 'callback' in value and type(value['callback']) is not bool: raise HTTPException(400,'callback must be true or false')
        if frame is not None and (not isinstance(frame,str) or not 0<len(frame)<=65536 or not re.fullmatch(r'[A-Za-z0-9+/=]+',frame)):
            raise HTTPException(400,'frame_jpeg must be base64 of at most 65536 characters')
    except HTTPException as error: return _refusal(error)
    authority_ms=(time.perf_counter()-started)*1000
    consent='requested' if value.get('callback') is True else 'declined' if 'callback' in value else 'unset'
    answer={'request_id':request_id,'status':'not_sent','admission_id':None,'job_id':None,'stored_session_id':row['conversation'],
            'runtime_session_id':row['conversation'],'callback_consent':consent,'outcome':None,'server_ms':{},'error_code':None,'reason':None}
    def finish(**fields):
        answer.update(fields)
        answer['server_ms']={'authority':round(authority_ms,3),**answer['server_ms'],'total':round((time.perf_counter()-started)*1000,3)}
        return answer
    if row['closed']: return finish(error_code='call_closed',reason='call_closed')
    principal=voice_principal(request,owner,provider)
    if not principal or (row.get('principal') or '')!=principal: return finish(error_code='session_unavailable',reason='session_unavailable')
    if await asyncio.to_thread(admin.update_in_progress): return finish(error_code='hermes_updating',reason='hermes_updating')
    canonical=sys.modules['beacon_canonical_transport'];continuation=sys.modules['beacon_voice_continuation']
    work={'stored_session_id':row['conversation'],'runtime_session_id':row['conversation'],'request_id':request_id,'text':text,
          **({'callback':value['callback']} if 'callback' in value else {})}
    def prepare(seconds):
        def verify_canonical(profile,stored,runtime): return canonical.verify_live_session(request,profile,stored,runtime,seconds)
        job=continuation.prepare(mobile,native,owner,provider,principal,row,work,verify_canonical)
        with mobile.LOCK,mobile.connect() as conn: conn.execute('UPDATE jobs SET work_mode=? WHERE id=?',(mode,job['job_id']))
        return job
    def confirm(params,receipt,media):
        pending={'owner':owner,'provider':provider,'principal':principal,'home':native.profile_fingerprint(row['profile']),
                 'profile':row['profile'],'session':row['conversation'],'request':request_id,
                 'payload_digest':native._payload_fingerprint(native.remote_payload({k:v for k,v in params.items() if k!='attachments'})),
                 'wire_digest':hashlib.sha256(json.dumps(params,sort_keys=True).encode('utf-8')).hexdigest()}
        if not native.confirm_remote_receipt(mobile,pending,receipt,media):
            logging.getLogger(__name__).warning('Beacon hand-over admitted but its provenance was not confirmed; the job cannot settle')
    def discard(job):
        if job.get('status')!='prepared': return  # only the job this try created; an earlier try's job may still be admitted
        with mobile.LOCK,mobile.connect() as conn:
            conn.execute("DELETE FROM jobs WHERE id=? AND status='awaiting_admission' AND admission='' AND seq IS NULL",(job['job_id'],))
    def adopt(job):
        # The admission Hermes holds under this request id, when its text is this request with or without the frame notice.
        with native.profile_db({'profile':row['profile']}) as db:
            held=native.find_admission(db,owner,provider,row['conversation'],principal,request_id) if db is not None else None
        payload=held.get('payload') if isinstance(held,dict) else None
        if not isinstance(payload,dict) or not continuation.matches_input(payload.get('text'),continuation.digest(text)): return None
        params={'session_id':row['conversation'],'text':payload['text'],'submission_id':request_id,'surface':'voice-live','queued':True}
        return held['admission_id'],params,'attachments_v1' in payload
    admit=time.perf_counter()
    try:
        job,receipt=await canonical.canonical_handover(request,row['profile'],row['conversation'],text,request_id,frame,prepare,confirm,discard,adopt)
    except canonical.HandoverNotSent as refused:
        return finish(error_code=refused.code,reason=refused.reason,server_ms={'admit':round((time.perf_counter()-admit)*1000,3)})
    except canonical.HandoverUnconfirmed:
        def known_job():
            with mobile.connect() as conn:
                return conn.execute('SELECT id FROM jobs WHERE owner=? AND profile=? AND request=?',(owner,row['profile'],request_id)).fetchone()
        known=await asyncio.to_thread(known_job)
        return finish(status='uncertain',job_id=known[0] if known else None,error_code='admission_unconfirmed',reason='admission_unconfirmed',
                      server_ms={'admit':round((time.perf_counter()-admit)*1000,3)})
    except canonical.HandoverConflict:
        return _refusal(HTTPException(409,'Request identity conflicts with its original hand-over'))
    except HTTPException as error:
        return _refusal(error)
    except LookupError:
        return finish(error_code='session_unavailable',reason='session_unavailable')
    except RuntimeError:
        # Hermes' session store or runtime could not be read: nothing was sent.
        return finish(error_code='transport_unavailable',reason='transport_unavailable')
    except ValueError as error:
        if str(error)=='Canonical admission unavailable': return finish(error_code='transport_unavailable',reason='transport_unavailable')
        if 'capacity' in str(error): return finish(error_code='capacity',reason='capacity')
        if 'Conflicting work identity' in str(error) or 'changed before replay' in str(error):
            return _refusal(HTTPException(409,'Request identity conflicts with its original hand-over'))
        if 'closed' in str(error) or 'expired' in str(error): return finish(error_code='call_closed',reason='call_closed')
        return finish(error_code='session_unavailable',reason='session_unavailable')
    admitted=receipt or {'admission_id':job.get('admission_id'),'status':{'done':'terminal','failed':'terminal','cancelled':'terminal',
                                                                            'working':'started','queued':'queued'}.get(job.get('status'),'unknown'),'outcome':None}
    return finish(status=admitted.get('status') if admitted.get('status') in ('queued','started','terminal','unknown') else 'unknown',
                  admission_id=admitted.get('admission_id'),job_id=job['job_id'],
                  callback_consent=job.get('callback_consent') or consent,outcome=admitted.get('outcome'),
                  server_ms={'admit':round((time.perf_counter()-admit)*1000,3)})

@router.post('/mobile/call-diagnostics')
async def call_diagnostics(request:Request):
    """Call contract v3 (CALLS-CONTRACT.md section 5): the stages of call starts the phone could not report through a call."""
    try:
        value=await body(request,16384)
        owner,_,_,_=await identity_async(request)
        device=request.headers.get('x-beacon-device-id') or ''
        try: return await asyncio.to_thread(mobile.store_call_diagnostics,owner,device if mobile.DEVICE_ID.fullmatch(device) else '',value)
        except ValueError as error: raise HTTPException(400,str(error)) from None
    except HTTPException as error: return _refusal(error)

APP_LOG=logging.getLogger('beacon.phone')
APP_LOG_RATE_ROWS=120
APP_LOG_RATE_WINDOW=60.0
APP_LOG_RATE={}
APP_LOG_RATE_LOCK=threading.Lock()

def _app_log_rate_ok(device,count):
    """A fixed rows-per-minute budget per device, so one looping phone cannot push real log lines out."""
    now=time.monotonic()
    with APP_LOG_RATE_LOCK:
        times=APP_LOG_RATE.setdefault(device,[])
        times[:]=[at for at in times if now-at<APP_LOG_RATE_WINDOW]
        if len(times)+count>APP_LOG_RATE_ROWS: return False
        times.extend([now]*count)
        return True

@router.post('/mobile/app-log')
async def app_log(request:Request):
    """The phone's own log rows, written to Hermes' agent.log under beacon.phone (errors as WARNING so they also reach errors.log)."""
    try:
        value=await body(request,16384)
        owner,provider,profile,_=await identity_async(request)
        device=request.headers.get('x-beacon-device-id') or ''
        if not mobile.DEVICE_ID.fullmatch(device): raise HTTPException(403,'device_required')
        try: await asyncio.to_thread(mobile.touch_device,owner,provider,profile,device,False,True)
        except LookupError as error: raise HTTPException(403,str(error) or 'device_required') from None
        version=request.headers.get('x-beacon-app-version') or ''
        version=version if mobile.APP_VERSION.fullmatch(version) else ''
        rows=await asyncio.to_thread(mobile.app_log_rows,value)
        if not await asyncio.to_thread(_app_log_rate_ok,device,len(rows)):
            raise HTTPException(429,'rate_limited',headers={'Retry-After':'60'})
        for row in rows:
            at=time.strftime('%H:%M:%S',time.localtime(row['at']/1000))
            # Root, 11 Dec: a short tag still tells the owner's two phones apart; the full device id stays in authentication only.
            line='device=%s app=%s at=%s event=%s %s'%(device[:8],version,at,row['event'],row['detail'])
            if row['level']=='error': APP_LOG.warning(line)
            else: APP_LOG.info(line)
        return {'stored':len(rows)}
    except ValueError as error: return _refusal(HTTPException(400,str(error)))
    except HTTPException as error: return _refusal(error)

@router.post('/mobile/calls/{call_id}/search')
async def quick_search(call_id:str,request:Request):
    owner,provider,row,query=await query_body(request,call_id,'search')
    return await feature(voice_context.search,row['profile'],query,timeout=12)
@router.post('/mobile/calls/{call_id}/memory')
async def quick_memory(call_id:str,request:Request):
    owner,provider,row,query=await query_body(request,call_id,'memory')
    args=(owner,provider,row['profile'],row['conversation'],query,call_id)+((row['principal'],) if row.get('principal') else ())
    return await feature(voice_context.recall,*args,timeout=12)
@router.post('/mobile/calls/{call_id}/skills')
async def voice_skills(call_id:str,request:Request):
    value=await body(request,4096)
    owner,provider,row,cfg=await call(request,call_id,True)
    query,name=value.get('query',''),value.get('name','')
    if (set(value)-{'query','name'} or not isinstance(query,str) or len(query)>1024
            or not isinstance(name,str) or len(name)>160 or any(ord(c)<32 for c in name)):
        raise HTTPException(400,'A bounded skill name or query is required')
    await refuse_while_updating()
    lookup_budget(call_id,'skills')
    await feature(verify_voice_stored,owner,provider,row['profile'],row['conversation'],row.get('principal') or None,timeout=6)
    if private:=await feature(mobile.private_call,call_id,timeout=6): return {'status':'empty','summary':voice_context.no_memory(private),'sources':[],'observed_at':int(time.time())}
    return await feature(voice_context.skills,row['profile'],query,name,skill_scope,timeout=12)
@router.post('/mobile/calls/{call_id}/profile-context')
async def current_voice_profile(call_id:str,request:Request):
    owner,provider,row,query=await query_body(request,call_id,'profile-context')
    args=(owner,provider,row['profile'],row['conversation'],call_id)+((row['principal'],) if row.get('principal') else ())
    return await feature(voice_context.profile_context,*args,timeout=8)
@router.post('/mobile/sessions/{stored_id}/reserve')
async def reserve_chat(stored_id:str,request:Request):
    value=await body(request,1024)
    owner,provider,profile,cfg=await identity_async(request)
    if value or not 1<=len(stored_id)<=256:
        raise HTTPException(400,'Choose an existing conversation')
    principal=voice_principal(request,owner,provider)
    args=(owner,provider,profile,stored_id)+((principal,) if principal else ())
    await feature(native.reserve_conversation,*args,timeout=6)
    return {'reserved':True,'stored_session_id':stored_id,'profile':profile}
# A read the phone holds already costs it almost nothing: the answer carries a tag, the next read sends it back, and an
# unchanged one is a 304 with no body. A big one travels gzipped when the phone asks. Encoding runs off the event loop.
READ_GZIP_BYTES=1024
READ_CACHE_SIZE=8
_read_cache={}
def read_tag(*parts):
    return '"%s"' % hashlib.sha256(''.join(str(part) for part in parts).encode('utf-8')).hexdigest()[:40]
def rows_tag(profile,rows):
    """A list read's tag covers every field it answers, so a rename, a pin or a new message all change it."""
    return read_tag(profile,json.dumps(rows or [],sort_keys=True,separators=(',',':'),default=str))
def _read_response(value,tag,squeeze,cache_control):
    body=json.dumps(value,separators=(',',':'),ensure_ascii=False,allow_nan=False,default=str).encode('utf-8')
    headers={'ETag':tag,'Cache-Control':cache_control,'Vary':'Accept-Encoding'}
    if squeeze and len(body)>=READ_GZIP_BYTES:
        body=gzip.compress(body,6);headers['Content-Encoding']='gzip'
    return Response(body,media_type='application/json',headers=headers)
async def conditional_json(request,value,tag,cache_control='private, no-cache'):
    """A saved read answers 304 to the tag it handed out, and compresses a big one for a phone that asks for gzip."""
    proposed=request.headers.get('if-none-match') or ''
    if tag in {part.strip()[2:] if part.strip().startswith('W/') else part.strip() for part in proposed.split(',')}:
        return Response(status_code=304,headers={'ETag':tag,'Cache-Control':cache_control,'Vary':'Accept-Encoding'})
    squeeze='gzip' in (request.headers.get('accept-encoding') or '').lower()
    return await asyncio.to_thread(_read_response,value,tag,squeeze,cache_control)
def _saved_list(key,profile):
    """This read's saved answer while this owner's own chats have not moved: two stats, or one cheap look at the store.

    A store shared with another identity moves on every write of its own; that must not make this owner's read pay for
    the whole store (262 ms window-free, 60 ms windowed on the demo). ``native.slice_changed`` answers False only when
    nothing this owner sees has moved, and every doubt it raises re-reads the profile the long way. The owner's answer
    is proved by the two stats alone while the store is quiet; a principal's answer also covers Beacon's bindings, so
    it always pays the token query. Called on the bounded feature worker, so neither the stats nor the query run on
    FastAPI's event loop.
    """
    held=_read_cache.get(key)
    if held is None: return None
    signature=((profile,native.state_signature(profile)),)
    if key[5] is None and held[0]==signature: return held[1],held[2]
    token=held[5] if len(held)>5 else None
    if token is not None:
        rows=held[2].get('sessions') if isinstance(held[2],dict) else None
        if native.session_token(key[2],held[3],key[3],key[4],key[5],rows) != token: return None
    else:
        if held[4] is None or native.slice_changed(key[2],held[2].get('sessions'),held[3],held[4]) is not False:
            return None
    _read_cache[key]=(signature,held[1],held[2],held[3],held[4],token)
    return held[1],held[2]
def _save_list(key,signature,tag,value,owner_stamp,facts,token=None):
    """`facts` is what the profile's store looked like when this answer was read: None when it told us nothing
    (an RPC answer, an older store), and a saved answer without them is only ever served while the store is quiet."""
    if key not in _read_cache and len(_read_cache)>=READ_CACHE_SIZE: _read_cache.pop(next(iter(_read_cache)))
    _read_cache[key]=(signature,tag,value,owner_stamp,facts,token)

def _read_list(owner,provider,profile,archived,principal,limit):
    # Stamps before rows: a write between them leaves the saved stamps older than the rows, so the next read re-checks.
    stamps,result=native.state_signature(profile),native.conversation_list(owner,provider,profile,archived,principal,limit)
    # The phone keeps no copy of a private chat, also of one another phone made: it has to know before it saves the list.
    private=activity.private_chats(native,profile,[row['id'] for row in result.get('sessions',())]) or ()
    for row in result.get('sessions',()):
        if row['id'] in private: row['ignore_rules']=True
    return stamps,result
async def _profile_list(owner,provider,profile,archived,limit,principal):
    """One profile's chat list and its tag: saved while that store still looks the same (two stats), and re-read only
    when this owner's own chats moved under it.

    History and the single-profile read ask the same question, so they share this one saved answer: a read after any
    other profile changed costs nothing here, and a read after somebody else's write costs one look at this profile.
    """
    # The principal is part of the key, so a saved answer can only ever answer the caller it was read for. The
    # direct read's cheap token covers every returned field, including a principal's page; a page whose ownership
    # needs a per-chat binding lookup is not saved (the read's token is None).
    key=('sessions',owner,profile,archived,limit,principal)
    held=None
    if key in _read_cache:
        held=await feature(_saved_list,key,profile,timeout=8)
    if held is not None: return held
    stamps,result=await feature(_read_list,owner,provider,profile,archived,principal,limit,timeout=8)
    facts=result.pop('store_facts',None) if isinstance(result,dict) else None
    token=result.pop('store_token',None) if isinstance(result,dict) else None
    # The direct read's token already covers every field the answer carries, so it is the tag; only a
    # release-branch answer has to be serialized to prove it. One encode of the rows, not two.
    tag=('"%s"' % token[:40]) if token else rows_tag(profile,result.get('sessions'))
    if token is not None or principal is None:
        _save_list(key,((profile,stamps),),tag,result,provider+':'+owner,facts,token)
    return tag,result
# One search at a time: on a large store one can take seconds, and it must not hold the places chats, history and calls read through.
_message_search=threading.Lock()
def _search_once(*args):
    if not _message_search.acquire(blocking=False): raise HTTPException(429,'Message search busy')
    try: return native.search_messages(*args)
    # 404 is a plugin without this route: the phone then asks for an update, which does not help a store that cannot say what is private.
    except LookupError: raise HTTPException(503,'Message search is not available') from None
    finally: _message_search.release()
@router.get('/mobile/search-messages')
async def search_mobile_messages(request:Request):
    owner,provider,profile,cfg=await identity_async(request)
    asked=request.query_params
    try: limit=max(1,min(int(asked.get('limit') or 30),50))
    except ValueError: raise HTTPException(400,'Choose a search window') from None
    names=lambda key:[name.strip() for name in (asked.get(key) or '').split(',') if name.strip()] or None
    deadline=time.monotonic()+FEATURE_WAIT_SECONDS
    while True:
        # A phone that typed on has gone: its old search must not take the turn of its new one.
        if await request.is_disconnected(): raise HTTPException(499,'The phone stopped waiting')
        if not _message_search.locked() or time.monotonic()>=deadline:
            try:
                found=await feature(_search_once,profile,(asked.get('q') or '')[:200],limit,names('sources'),names('exclude_sources'),asked.get('archived')=='1',timeout=8)
                break
            except HTTPException as busy:
                if busy.status_code!=429 or time.monotonic()>=deadline: raise
        await asyncio.sleep(0.02)
    return JSONResponse({'results':found},headers={'Cache-Control':'no-store'})
@router.get('/mobile/search-messages/{message}')
async def read_mobile_message(message:int,request:Request):
    owner,provider,profile,cfg=await identity_async(request)
    found=await feature(native.messages_around,profile,message,timeout=8,lookup_message='Messages are not available')
    if found is None: raise HTTPException(404,'Message not found')
    return JSONResponse(found,headers={'Cache-Control':'no-store'})
@router.get('/mobile/history')
async def read_mobile_history(request:Request):
    """Every profile's chat list in one answer: History asked once per profile, in series, and waited on each."""
    owner,provider,_,cfg=await identity_async(request,owner_only=True)
    archived=request.query_params.get('include_archived')=='1'
    try: limit=int(request.query_params.get('limit') or 200)
    except ValueError: raise HTTPException(400,'Choose a history window') from None
    limit=max(1,min(limit,200))
    asked=[name.strip() for name in (request.query_params.get('profiles') or '').split(',') if name.strip()]
    configured=list(cfg['profiles'])
    profiles=configured if not asked or asked==['all'] else [name for name in asked if name in configured]
    if not profiles: raise HTTPException(403,'Profile not authorized')
    # A signed-in dashboard session sees the page its own ownership rule allows, an uncredentialed phone the owner's slice.
    principal=voice_principal(request,owner,provider)
    read=await asyncio.gather(*(_profile_list(owner,provider,name,archived,limit,principal) for name in profiles),
                              return_exceptions=True)
    value={'profiles':{},'missing':[]}
    tags=[]
    for name,result in zip(profiles,read):
        if isinstance(result,BaseException):
            value['missing'].append(name);continue
        tag,rows=result
        tags.append(tag)
        value['profiles'][name]={'sessions':rows.get('sessions',[]),'tag':tag}
    return await conditional_json(request,value,read_tag(*tags,'missing',*value['missing']))
@router.get('/mobile/sessions/{stored_id}/voice-history')
async def get_voice_history(stored_id:str,request:Request):
    owner,provider,profile,cfg=await identity_async(request)
    principal=voice_principal(request,owner,provider)
    window=request.query_params.get('caption_window')
    bounds=None
    if window is not None:
        if not re.fullmatch(r'[0-9]{1,16}:[0-9]{1,16}',window): raise HTTPException(400,'Invalid caption window')
        bounds=tuple(map(int,window.split(':')))
        if bounds[0]>=bounds[1]: raise HTTPException(400,'Invalid caption window')
    # One lookup place for the chat's opening read: the proof and the history run together on that place, not one after another.
    def history():
        segments=(stored_id,)
        def resolve_stored(db,selected,row):
            nonlocal segments
            stored,owned,segments=owned_voice_lineage(owner,provider,profile,selected,principal,db,row,history=True)
            return stored,owned
        verify_voice_stored(owner,provider,profile,stored_id,principal,resolve_stored)
        return mobile.voice_history(owner,profile,stored_id,principal=principal,segments=segments,caption_window=bounds)
    result=await feature(history,timeout=8)
    headers={'Cache-Control':'no-store'}
    if window is not None: headers['X-Beacon-Caption-Window']=window
    return JSONResponse(result,headers=headers)
@router.get('/mobile/threads')
async def list_threads(request:Request):
    # The chats a scheduled job can post into (`deliver: phone:<id>`); small and stable so the app can show a saved copy first.
    owner,provider,profile,cfg=await identity_async(request)
    principal=voice_principal(request,owner,provider)
    # The app's own window, and the same hard ceiling the two list reads keep: no caller gets an unbounded body.
    try: limit=int(request.query_params.get('limit') or native.THREAD_PAGE)
    except ValueError: raise HTTPException(400,'Choose a thread window') from None
    # No saved answer here: a thread mark lives in Beacon's own store, not the profile's, so its stamp is no signal.
    # Hermes' own list does not say which chats are private either: a phone that reads it asks here about the ones it has to know (`ids`).
    ids=[sid for sid in (request.query_params.get('ids') or '').split(',') if sid]
    def read(): return native.threads(owner,provider,profile,principal,limit),activity.private_chats(native,profile,ids,owner,provider,principal)
    threads,private=await feature(read,timeout=8)
    # None: the store could not tell. A phone that asked reads no `private` at all as an older plugin.
    value={'threads':threads,**({'private':private} if ids else {})}
    return await conditional_json(request,value,read_tag(profile,json.dumps(value,sort_keys=True,separators=(',',':'),default=str)))
async def _proactive_source_labels(profile):
    # Settings can wait for a cold discovery longer than a call's opening can (6 s of the 8 s budget).
    try: catalogue=await feature(voice_context.tool_catalogue,profile,6.0,timeout=8)
    except (HTTPException,TimeoutError): return []
    return list(dict.fromkeys(line.partition(':')[0].strip() for line in catalogue.splitlines() if ':' in line))

async def _proactive_source_rows(profile):
    # The call catalogue's own tool rows, which say what toolsets carry each source, and whether nothing is left to scan (a source
    # missing from a catalogue that is still filling is starting up, not gone). Read after the labels, whose lookup stores the list.
    def read():
        module=sys.modules['beacon_gateway_tools']
        gateway=module.Gateway(mobile,voice_context.scoped)
        rows=gateway.catalog(profile,discover=False)
        return rows,gateway._catalog_key(profile) in module.CATALOG_SETTLED
    try: return await feature(read,timeout=8)
    except Exception: return [],False

async def _proactive_sources(owner,profile,sync):
    # The sources the watch can read, each with whether it is chosen. A settled catalogue also drops chosen sources that are gone.
    labels=await _proactive_source_labels(profile)
    rows,settled=await _proactive_source_rows(profile) if labels else ([],False)
    if sync and settled and rows:
        try: await feature(proactive.sync_watch_sources,mobile,owner,profile,proactive.watch_source_options(rows),timeout=30)
        except Exception: pass  # the next look tries again; a failed tidy-up never hides the sources
    return {'sources':labels,**await asyncio.to_thread(proactive.watch_source_state,mobile,owner,profile,labels)}

@router.get('/mobile/proactive')
async def proactive_status(request:Request):
    owner,_,profile,_=await identity_async(request)
    # The saved status and the connected sources are independent lookups; they wait together, not one after the other.
    result,sources=await asyncio.gather(feature(proactive.status,mobile,owner,profile,timeout=8,lookup_message='This item is no longer available.'),
                                        _proactive_sources(owner,profile,True))
    result.update(sources)
    return result

@router.put('/mobile/proactive')
async def proactive_enabled(request:Request):
    value=await body(request,4096)
    if set(value)=={'sources'}:
        # Which sources the watch reads; none (or null) is every source. It travels alone, so an older plugin refuses it as an unknown field.
        names=[] if value['sources'] is None else value['sources']
        if not isinstance(names,list) or len(names)>proactive.WATCH_SOURCE_LIMIT: raise HTTPException(400,'Choose up to %d sources'%proactive.WATCH_SOURCE_LIMIT)
        owner,_,profile,_=await identity_async(request)
        labels=await _proactive_source_labels(profile)
        rows,_=await _proactive_source_rows(profile) if names and labels else ([],False)
        result=await feature(proactive.set_watch_sources,mobile,owner,profile,names,labels,proactive.watch_source_options(rows),timeout=30,value_error_status=400,lookup_message='This item is no longer available.')
        result.update(await asyncio.to_thread(proactive.watch_source_state,mobile,owner,profile,labels),sources=labels)
        return result
    toggle=set(value)=={'enabled'}
    if toggle:
        if type(value['enabled']) is not bool: raise HTTPException(400,'enabled must be a boolean')
    else:
        allowed={'enabled','delivery','check_minutes','quiet_start','quiet_end','model','provider','watch_model','watch_provider'}
        if not value or set(value)-allowed or type(value.get('enabled',False)) is not bool:
            raise HTTPException(400,'Invalid Proactive setup fields')
    owner,provider,profile,cfg=await identity_async(request)
    if not toggle:
        try: proactive.validate_setup({'enabled':False,**proactive.default_setup(),**value})
        except ValueError as exc: raise HTTPException(400,str(exc)) from None
    # The owned-conversation check is for turning the watch on; a full save of a watch that is already on only changes its choices. (A save racing a disable from another phone can pass this once; narrow, accepted.)
    if value.get('enabled') is True and (toggle or not await feature(proactive.enabled,mobile,owner,profile,timeout=8)):
        stored=cfg.get('scheduled_callback_conversation_id')
        if not isinstance(stored,str) or not stored.strip():
            raise HTTPException(409,NO_OWNED_CHAT)
        try: await feature(native.saved_destination,owner,provider,profile,stored,voice_principal(request,owner,provider),timeout=8)
        except HTTPException as exc:
            if exc.status_code==404:
                raise HTTPException(409,NO_OWNED_CHAT) from None
            raise
    function=proactive.set_enabled if toggle else proactive.configure
    args=(mobile,owner,profile,value['enabled']) if toggle else (mobile,owner,profile,value)
    result=await feature(function,*args,timeout=30,value_error_status=400,lookup_message='This item is no longer available.')
    result.update(await _proactive_sources(owner,profile,False))
    return result

@router.post('/mobile/proactive/feedback')
async def proactive_feedback(request:Request):
    # Alone, the choice marks this alert only; with the owner's reviewed `rule` words it also saves one importance rule.
    value=await body(request,2048)
    if not {'notice_id','verdict'}<=set(value) or set(value)-{'notice_id','verdict','rule'} or value['verdict'] not in ('important','not_important'):
        raise HTTPException(400,'Expected notice_id and verdict important or not_important, with an optional rule')
    if 'rule' in value and (not isinstance(value['rule'],str) or len(value['rule'])>300):
        raise HTTPException(400,'The rule must be up to 300 characters')
    owner,_,profile,_=await identity_async(request)
    return await feature(proactive.add_email_feedback,mobile,owner,profile,value['notice_id'],value['verdict'],value.get('rule'),timeout=30,value_error_status=400,lookup_message='This item is no longer available.')

@router.get('/mobile/proactive/suggestion')
async def proactive_suggestion(notice_id:str,verdict:str,request:Request):
    # One editable rule for the alert the owner is rating, built from its quoted words.
    owner,_,profile,_=await identity_async(request)
    result=await feature(proactive.importance_suggestion,mobile,owner,profile,notice_id,verdict,timeout=8,value_error_status=400,lookup_message='This item is no longer available.')
    return JSONResponse(result,headers={'Cache-Control':'no-store'})

@router.get('/mobile/proactive/alerts')
async def proactive_alerts(session_id:str,request:Request,before:int=0,limit:int=50):
    # The alerts Beacon posted into one owned chat, with the owner's verdict on each; the chat shows them as messages.
    owner,provider,profile,_=await identity_async(request)
    await feature(verify_voice_stored,owner,provider,profile,session_id,voice_principal(request,owner,provider),timeout=6)
    result=await feature(proactive.email_alerts,mobile,owner,profile,session_id,before or None,limit,timeout=8,value_error_status=400)
    return JSONResponse(result,headers={'Cache-Control':'no-store'})

@router.delete('/mobile/proactive/learned')
async def proactive_learned_delete(request:Request):
    value=await body(request,2048)
    if set(value)=={'all'} and value['all'] is True: note=True
    elif set(value)=={'note'}: note=value['note']
    else: raise HTTPException(400,'Expected one earlier rating, or all')
    owner,_,profile,_=await identity_async(request)
    return await feature(proactive.delete_learned,mobile,owner,profile,note,timeout=12,value_error_status=400,lookup_message='This item is no longer available.')

@router.post('/mobile/proactive/learned/rules')
async def proactive_learned_rules(request:Request):
    # The rules the owner reviewed from their earlier ratings; the ratings go once these are saved.
    value=await body(request,4096)
    if set(value)!={'rules'}: raise HTTPException(400,'Expected the reviewed rules')
    owner,_,profile,_=await identity_async(request)
    return await feature(proactive.convert_learned,mobile,owner,profile,value['rules'],timeout=30,value_error_status=400,lookup_message='This item is no longer available.')

@router.post('/mobile/proactive/requests')
async def proactive_request_create(request:Request):
    value=await body(request,2048)
    if set(value)-{'text','action','signal','night'} or not {'text','action'}<=set(value):
        raise HTTPException(400,'Expected text and action, with optional source and night')
    text=value.get('text');action=value.get('action');signal=value.get('signal');night=value.get('night',False)
    if not isinstance(text,str) or len(text)>300 or action not in ('notify','call'):
        raise HTTPException(400,'Request text and action are invalid')
    if type(night) is not bool: raise HTTPException(400,'Request night must be a boolean')
    owner,_,profile,_=await identity_async(request)
    return await feature(proactive.create_request,mobile,owner,profile,text,action,signal,night,timeout=30,value_error_status=400,lookup_message='This item is no longer available.')

@router.patch('/mobile/proactive/requests/{request_id}')
async def proactive_request_patch(request_id:str,request:Request):
    value=await body(request,2048)
    if not value or set(value)-{'enabled','action','night','text'}: raise HTTPException(400,'Invalid Proactive request fields')
    owner,_,profile,_=await identity_async(request)
    return await feature(proactive.patch_request,mobile,owner,profile,request_id,value,timeout=30,value_error_status=400,lookup_message='This item is no longer available.')

@router.delete('/mobile/proactive/requests/{request_id}')
async def proactive_request_delete(request_id:str,request:Request):
    owner,_,profile,_=await identity_async(request)
    return await feature(proactive.delete_request,mobile,owner,profile,request_id,timeout=30,lookup_message='This item is no longer available.')

router.include_router(sys.modules['beacon_callback_api'].build_router(call,body,feature,mobile,native,sys.modules['beacon_callbacks']))
router.include_router(sys.modules['beacon_call_history_api'].build_router(identity,mobile,voice_principal,verify_voice_stored,native.saved_login))
router.include_router(sys.modules['beacon_health_api'].build_router(identity))
router.include_router(sys.modules['beacon_email_drafts_api'].build_router(identity,body,sys.modules['beacon_email_drafts']))
router.include_router(sys.modules['beacon_lost_turns_api'].build_router(identity))  # WEDGE-121: which chats hold a reply lost in a Hermes restart (read-only)

