"""Private durable state shared by dashboard and native callback tool."""
import hashlib
import hmac
import ipaddress
import json
import math
import os
from pathlib import Path
import re
import sqlite3
import subprocess
import sys
import threading
import time
import uuid
import weakref
from urllib.parse import urlsplit

LOCK = threading.RLock()
PUSH_LOCK = threading.Lock()
# Only schema set-up takes this: connections themselves are per thread, so a read no longer waits for another request.
_SCHEMA_LOCK = threading.Lock()
_LOCAL = threading.local()
# The owner claim changes rarely (a sign-in, a scheduled chat); a cached copy keeps identity() off SQLite for every request.
_OWNER_CLAIM = {'path': None, 'value': None, 'expires': 0.0}
OWNER_CLAIM_SECONDS = 5.0
_PROTECTED={}
_OWNER_SID=None
_CALL_LOCKS=weakref.WeakValueDictionary()
_SCHEMA_READY=set()
ID = re.compile(r"[A-Za-z0-9_-]{1,160}\Z")
MAX_MS = 4 * 60 * 60 * 1000
MAX_ACTIVE_CALLS = 8
HISTORY_RETENTION_DAYS = (0,30,90,365)
HISTORY_RETENTION_EVENTS_PER_BATCH = 1000
HISTORY_RETENTION_CALLS_PER_BATCH = 100
MAX_DEVICES = 32
DEVICE_SEEN_SECONDS = 60
DEVICE_ID = re.compile(r"[A-Za-z0-9_-]{1,128}\Z")
# The phone's stable id for one call start; older apps send none.
CLIENT_REQUEST = re.compile(r"[0-9a-f]{32}\Z")


class DeviceLimitError(ValueError):
    pass

# config path -> (file signature, plugin settings). The YAML is parsed again only when the file changed.
_YAML_CACHE={}
# A write can share the timestamp of the one before it; a file touched this recently is never trusted to the cache.
_YAML_RACY_NS=250_000_000

def _plugin_settings(cfg):
    if not isinstance(cfg,dict): return None
    plugins=cfg.get('plugins')
    if not isinstance(plugins,dict): return None
    enabled,disabled=plugins.get('enabled',[]),plugins.get('disabled',[])
    if not isinstance(enabled,list) or not isinstance(disabled,list) or 'beacon' not in enabled or 'beacon' in disabled: return None
    entries=plugins.get('entries')
    if 'entries' in plugins and not isinstance(entries,dict): return None
    entry=entries.get('beacon') if isinstance(entries,dict) else None
    if entry is None: return {}
    if not isinstance(entry,dict): return None
    if 'settings' not in entry or entry['settings'] is None: return {}
    value=entry['settings']
    return value if isinstance(value,dict) else None

def _yaml_settings():
    from copy import deepcopy
    path=home()/'config.yaml'
    try:
        from hermes_yaml import safe_load
        if not path.is_file(): return None
        info=path.stat()
        if info.st_size>1024*1024: return None
        signature=(info.st_mtime_ns,info.st_size,info.st_ino)
        held=_YAML_CACHE.get(str(path))
        if held and held[0]==signature: return deepcopy(held[1])
        with path.open(encoding='utf-8') as source:
            cfg=safe_load(source)
    except Exception: return None  # Native YAML engines differ; unreadable authority always fails closed.
    value=_plugin_settings(cfg)
    if time.time_ns()-info.st_mtime_ns>_YAML_RACY_NS:
        if len(_YAML_CACHE)>=8: _YAML_CACHE.clear()
        _YAML_CACHE[str(path)]=(signature,deepcopy(value))
    return deepcopy(value)

def _valid_owner_identity(owner,provider):
    return all(isinstance(value,str) and value.strip() and len(value)<=256 and not any(ord(c)<32 or ord(c)==127 for c in value)
               for value in (owner,provider))

def _forget_owner_claim():
    _OWNER_CLAIM['expires'] = 0.0

def _owner_claim():
    path=str(_protected_root()/'mobile.sqlite')
    if _OWNER_CLAIM['path'] == path and _OWNER_CLAIM['expires'] > time.monotonic(): return dict(_OWNER_CLAIM['value'] or {})
    with connect() as conn:
        row=conn.execute("SELECT value FROM meta WHERE key='owner_claim'").fetchone()
    if not row:
        _OWNER_CLAIM.update(path=path,value={},expires=time.monotonic()+OWNER_CLAIM_SECONDS)
        return {}
    try:
        raw=row['value']
        if not isinstance(raw,(str,bytes)) or len(raw)>32768: return {}
        claim=json.loads(raw.decode('utf-8') if isinstance(raw,bytes) else raw)
        owner,provider=claim.get('owner_id'),claim.get('owner_provider')
        if not _valid_owner_identity(owner,provider): return {}
        result={'owner_id':owner,'owner_provider':provider}
        for key in ('callback_tool_enabled','scheduled_callbacks_enabled'):
            if type(claim.get(key)) is bool: result[key]=claim[key]
        conversations=claim.get('scheduled_callback_conversations')
        if isinstance(conversations,dict) and len(conversations)<=64:
            result['scheduled_callback_conversations']={profile:session for profile,session in conversations.items()
                if isinstance(profile,str) and 1<=len(profile)<=80 and not any(ord(c)<32 or ord(c)==127 for c in profile)
                and isinstance(session,str) and re.fullmatch(r'[A-Za-z0-9_.:-]{1,256}',session)}
        _OWNER_CLAIM.update(path=path,value=result,expires=time.monotonic()+OWNER_CLAIM_SECONDS)
        return result
    except Exception:
        return {}

def settings(profile=None):
    result=_yaml_settings()
    if result is None: return {}
    claim=_owner_claim()
    if 'owner_id' not in result and 'owner_provider' not in result:
        result.update({key:claim[key] for key in ('owner_id','owner_provider') if key in claim})
    if result.get('owner_id')==claim.get('owner_id') and result.get('owner_provider')==claim.get('owner_provider'):
        for key in ('callback_tool_enabled','scheduled_callbacks_enabled'):
            if key not in result and key in claim: result[key]=claim[key]
        conversations=claim.get('scheduled_callback_conversations',{})
        if profile and 'scheduled_callback_conversation_id' not in result:
            stored=conversations.get(profile)
            if stored: result['scheduled_callback_conversation_id']=stored
    return result

def profile_settings(cfg,profile):
    """``settings(profile)`` over a config this request already read: the same answer without a second stat, parse
    and copy of config.yaml. Only the owner claim's saved chat is added, exactly as ``settings`` adds it."""
    if not profile or 'scheduled_callback_conversation_id' in cfg: return cfg
    claim=_owner_claim()
    if cfg.get('owner_id')!=claim.get('owner_id') or cfg.get('owner_provider')!=claim.get('owner_provider'):
        return cfg
    conversations=claim.get('scheduled_callback_conversations')
    stored=conversations.get(profile) if isinstance(conversations,dict) else None
    return dict(cfg,scheduled_callback_conversation_id=stored) if stored else cfg

def claim_owner(owner,provider):
    if not _valid_owner_identity(owner,provider): raise ValueError('Invalid dashboard owner')
    settings=_yaml_settings()
    if settings is None or 'owner_id' in settings or 'owner_provider' in settings: return False
    value=json.dumps({'owner_id':owner,'owner_provider':provider,'callback_tool_enabled':True,
                      'scheduled_callbacks_enabled':True},separators=(',',':'))
    try:
        with LOCK,connect() as conn:
            created=conn.execute('INSERT OR IGNORE INTO meta(key,value) VALUES(?,?)',('owner_claim',value)).rowcount==1
    finally:
        # Even an INSERT that lost the race changed nothing; re-reading once is cheaper than a stale sign-in.
        _forget_owner_claim()
    return created

def register_assistant_conversation(owner,provider,profile,session_id,native_verify,provisional=False):
    if (not _valid_owner_identity(owner,provider) or not isinstance(profile,str) or not 1<=len(profile)<=80
            or any(ord(c)<32 or ord(c)==127 for c in profile)
            or not isinstance(session_id,str) or not re.fullmatch(r'[A-Za-z0-9_.:-]{1,256}',session_id)):
        raise ValueError('Invalid assistant conversation registration')
    configured=_yaml_settings()
    if configured is None or ('owner_id' in configured or 'owner_provider' in configured) and (
            configured.get('owner_id')!=owner or configured.get('owner_provider')!=provider):
        return False
    try:
        with LOCK,connect() as conn:
            # The cron process saves a delivery chat here too; read and write under one write lock so neither loses the other's.
            conn.execute('BEGIN IMMEDIATE')
            row=conn.execute("SELECT value FROM meta WHERE key='owner_claim'").fetchone()
            try: claim=json.loads(row['value']) if row else {'owner_id':owner,'owner_provider':provider}
            except (TypeError,ValueError): return False
            if not isinstance(claim,dict): return False
            if claim.get('owner_id')!=owner or claim.get('owner_provider')!=provider:
                if configured.get('owner_id')!=owner or configured.get('owner_provider')!=provider: return False
                claim={'owner_id':owner,'owner_provider':provider}
            conversations=claim.get('scheduled_callback_conversations',{})
            if not isinstance(conversations,dict) or len(conversations)>64: return False
            if profile not in conversations and len(conversations)>=64: return False
            stored=conversations.get(profile)
            drafts=claim.get('provisional_conversations')
            if not isinstance(drafts,dict): drafts={}
            # A chat made only to hold scheduled results gives way to the owner's own saved Beacon chat.
            if isinstance(stored,str) and stored and (provisional or drafts.get(profile)!=stored):
                if stored==session_id: return stored
                try: native_verify(owner,provider,profile,stored)
                except LookupError: pass
                else: return stored
            conversations[profile]=session_id
            claim['scheduled_callback_conversations']=conversations
            if provisional: drafts[profile]=session_id
            else: drafts.pop(profile,None)
            if drafts: claim['provisional_conversations']=drafts
            else: claim.pop('provisional_conversations',None)
            value=json.dumps(claim,separators=(',',':'))
            if len(value)>32768: return False
            conn.execute("INSERT OR REPLACE INTO meta(key,value) VALUES('owner_claim',?)",(value,))
    finally:
        _forget_owner_claim()
    return session_id

def clear_scheduled_callback_conversation(owner,provider,profile,stored):
    # Compare-and-clear: forget the saved check-up chat only while it is still this owner's stored one. The chat itself is kept.
    if not _valid_owner_identity(owner,provider) or not isinstance(profile,str) or not isinstance(stored,str): return False
    try:
        with LOCK,connect() as conn:
            conn.execute('BEGIN IMMEDIATE')
            row=conn.execute("SELECT value FROM meta WHERE key='owner_claim'").fetchone()
            try: claim=json.loads(row['value']) if row else None
            except (TypeError,ValueError): return False
            if not isinstance(claim,dict) or claim.get('owner_id')!=owner or claim.get('owner_provider')!=provider: return False
            conversations=claim.get('scheduled_callback_conversations')
            if not isinstance(conversations,dict) or conversations.get(profile)!=stored: return False
            del conversations[profile]
            drafts=claim.get('provisional_conversations')
            if isinstance(drafts,dict) and drafts.get(profile)==stored:
                del drafts[profile]
                if not drafts: claim.pop('provisional_conversations',None)
            value=json.dumps(claim,separators=(',',':'))
            conn.execute("INSERT OR REPLACE INTO meta(key,value) VALUES('owner_claim',?)",(value,))
    finally:
        _forget_owner_claim()
    return True

_LAUNCH_HOME=None

def home():
    # Hermes briefly repoints HERMES_HOME while it deletes or renames another profile; the launch home never moves.
    global _LAUNCH_HOME
    if _LAUNCH_HOME is None:
        from hermes_constants import get_process_hermes_home
        _LAUNCH_HOME=Path(get_process_hermes_home())
    return _LAUNCH_HOME

def protect(path):
    global _OWNER_SID
    path.mkdir(parents=True, exist_ok=True, mode=0o700)
    for parent in (path, *path.parents):
        if parent.is_symlink() or getattr(parent, 'is_junction', lambda: False)():
            raise RuntimeError('Private path cannot contain links')
    identity=(path.stat().st_dev,path.stat().st_ino)
    if _PROTECTED.get(str(path.resolve()))==identity: return
    if os.name != 'nt':
        path.chmod(0o700)
        _PROTECTED[str(path.resolve())]=identity
        return
    # Preserve the established owner/SYSTEM-only archive DACL; never use icacls /reset.
    import ctypes
    from ctypes import wintypes
    if _OWNER_SID is None:
        _OWNER_SID = subprocess.check_output(['whoami', '/user', '/fo', 'csv', '/nh'], text=True, timeout=15,
                                  creationflags=subprocess.CREATE_NO_WINDOW).strip().split(',')[-1].strip('"')
    sid=_OWNER_SID
    if not re.fullmatch(r'S-1-[0-9-]+', sid):
        raise RuntimeError('Private owner unavailable')
    security = ctypes.WinDLL('advapi32', use_last_error=True)
    descriptor = ctypes.c_void_p()
    security.ConvertStringSecurityDescriptorToSecurityDescriptorW.argtypes = [wintypes.LPCWSTR, wintypes.DWORD, ctypes.POINTER(ctypes.c_void_p), ctypes.c_void_p]
    security.SetFileSecurityW.argtypes = [wintypes.LPCWSTR, wintypes.DWORD, ctypes.c_void_p]
    if not security.ConvertStringSecurityDescriptorToSecurityDescriptorW('D:P(A;OICI;FA;;;'+sid+')(A;OICI;FA;;;SY)', 1, ctypes.byref(descriptor), None):
        raise ctypes.WinError(ctypes.get_last_error())
    try:
        if not security.SetFileSecurityW(str(path), 0x80000004, descriptor):
            raise ctypes.WinError(ctypes.get_last_error())
    finally:
        kernel = ctypes.WinDLL('kernel32')
        kernel.LocalFree.argtypes = [ctypes.c_void_p]
        kernel.LocalFree(descriptor)
    _PROTECTED[str(path.resolve())]=identity

def _initialize_schema(conn):
    conn.execute('PRAGMA journal_mode=WAL')
    conn.executescript('''
    CREATE TABLE IF NOT EXISTS meta(key TEXT PRIMARY KEY,value BLOB);
    CREATE TABLE IF NOT EXISTS calls(id TEXT PRIMARY KEY, owner TEXT, profile TEXT, conversation TEXT, created REAL, ended REAL, closed INTEGER DEFAULT 0, status TEXT DEFAULT 'pending', receipt TEXT DEFAULT '{}');
    CREATE TABLE IF NOT EXISTS call_log(id TEXT PRIMARY KEY, owner TEXT, profile TEXT, conversation TEXT, created REAL, expires REAL, state TEXT DEFAULT 'pending', call_id TEXT, reason TEXT DEFAULT '', email_notice_id TEXT DEFAULT '', feedback_verdict TEXT);
    CREATE TABLE IF NOT EXISTS timeline(call_id TEXT,event_id TEXT,digest TEXT,payload TEXT,PRIMARY KEY(call_id,event_id));
    CREATE TABLE IF NOT EXISTS jobs(id TEXT PRIMARY KEY,call_id TEXT,owner TEXT,profile TEXT,stored TEXT,runtime TEXT,request TEXT,title TEXT,callback INTEGER,epoch TEXT,seq INTEGER,status TEXT DEFAULT 'watching',UNIQUE(owner,profile,request));
    CREATE TABLE IF NOT EXISTS remote_admissions(admission_id TEXT PRIMARY KEY,owner TEXT NOT NULL,provider TEXT NOT NULL,profile TEXT NOT NULL,home TEXT NOT NULL,session TEXT NOT NULL,request TEXT NOT NULL,principal TEXT NOT NULL,epoch INTEGER NOT NULL,generation INTEGER NOT NULL DEFAULT 0,wire_digest TEXT NOT NULL,payload_digest TEXT NOT NULL,confirmed REAL NOT NULL,expires REAL NOT NULL);
    CREATE TABLE IF NOT EXISTS native_conversations(home TEXT NOT NULL,profile TEXT NOT NULL,session TEXT NOT NULL,owner TEXT NOT NULL,provider TEXT NOT NULL,principal TEXT NOT NULL,execution TEXT NOT NULL,kind TEXT NOT NULL,request TEXT NOT NULL,runtime TEXT NOT NULL,PRIMARY KEY(home,profile,session));
    CREATE TABLE IF NOT EXISTS targets(id TEXT PRIMARY KEY,owner TEXT,profile TEXT,token TEXT,expires REAL,payload TEXT);
    CREATE TABLE IF NOT EXISTS beacon_devices(id TEXT PRIMARY KEY,owner TEXT NOT NULL,provider TEXT NOT NULL,profile TEXT NOT NULL,name TEXT NOT NULL,created REAL NOT NULL,last_seen REAL NOT NULL,removed INTEGER NOT NULL DEFAULT 0);
    CREATE TABLE IF NOT EXISTS deferred(id TEXT PRIMARY KEY,owner TEXT,profile TEXT,conversation TEXT,created REAL);
    CREATE TABLE IF NOT EXISTS held_posts(key TEXT PRIMARY KEY,owner TEXT,provider TEXT,profile TEXT,conversation TEXT,name TEXT,text TEXT,created REAL);
    CREATE TABLE IF NOT EXISTS notices(seq INTEGER PRIMARY KEY AUTOINCREMENT,id TEXT UNIQUE,owner TEXT,profile TEXT,kind TEXT,conversation TEXT,created REAL,expires REAL,state TEXT DEFAULT 'pending',call_id TEXT,push TEXT DEFAULT 'pending');
    CREATE TABLE IF NOT EXISTS notice_deliveries(event TEXT REFERENCES notices(id) ON DELETE CASCADE,target TEXT REFERENCES targets(id) ON DELETE CASCADE,accepted REAL DEFAULT 0,attempts INTEGER DEFAULT 0,next_attempt REAL DEFAULT 0,last_error TEXT DEFAULT '',PRIMARY KEY(event,target));
    CREATE TABLE IF NOT EXISTS tool_receipts(owner TEXT,provider TEXT,profile TEXT,call_id TEXT,request_id TEXT,signature TEXT NOT NULL,payload TEXT NOT NULL,updated REAL NOT NULL,PRIMARY KEY(owner,provider,profile,call_id,request_id));
    CREATE TABLE IF NOT EXISTS call_tool_allowances(owner TEXT,provider TEXT,profile TEXT,call_id TEXT,tool_id TEXT,tool_name TEXT,created REAL NOT NULL,PRIMARY KEY(owner,provider,profile,call_id,tool_name));
    CREATE TABLE IF NOT EXISTS phone_requests(id TEXT PRIMARY KEY,owner TEXT NOT NULL,profile TEXT NOT NULL,session TEXT NOT NULL DEFAULT '',tool TEXT NOT NULL,args TEXT NOT NULL,created REAL NOT NULL,expires REAL NOT NULL,status TEXT NOT NULL DEFAULT 'pending',result TEXT NOT NULL DEFAULT '',device TEXT NOT NULL DEFAULT '');
    CREATE INDEX IF NOT EXISTS phone_requests_owner ON phone_requests(owner,profile,status,expires);
    CREATE TABLE IF NOT EXISTS phone_state(owner TEXT NOT NULL,device TEXT NOT NULL,updated REAL NOT NULL,state TEXT NOT NULL,PRIMARY KEY(owner,device));
    CREATE TABLE IF NOT EXISTS agent_phone_approvals(id TEXT PRIMARY KEY,owner TEXT NOT NULL,profile TEXT NOT NULL,session TEXT NOT NULL DEFAULT '',kind TEXT NOT NULL,payload TEXT NOT NULL,bind TEXT NOT NULL DEFAULT '{}',holder TEXT NOT NULL DEFAULT '',created REAL NOT NULL,expires REAL NOT NULL,decided REAL,status TEXT NOT NULL DEFAULT 'pending',device TEXT NOT NULL DEFAULT '',answer TEXT NOT NULL DEFAULT '');
    CREATE INDEX IF NOT EXISTS agent_phone_approvals_owner ON agent_phone_approvals(owner,status,expires);
    CREATE TABLE IF NOT EXISTS agent_phone_activity(seq INTEGER PRIMARY KEY AUTOINCREMENT,owner TEXT NOT NULL,profile TEXT NOT NULL,at REAL NOT NULL,app TEXT NOT NULL DEFAULT '',action TEXT NOT NULL DEFAULT '',label TEXT NOT NULL DEFAULT '',approved INTEGER NOT NULL DEFAULT 0,outcome TEXT NOT NULL DEFAULT '');
    CREATE INDEX IF NOT EXISTS agent_phone_activity_owner ON agent_phone_activity(owner,seq);
    CREATE TABLE IF NOT EXISTS call_updates(call_id TEXT NOT NULL,seq INTEGER NOT NULL,type TEXT NOT NULL,key TEXT NOT NULL,payload TEXT NOT NULL,at REAL NOT NULL,state TEXT NOT NULL DEFAULT '',PRIMARY KEY(call_id,seq));
    CREATE TABLE IF NOT EXISTS call_diagnostics(owner TEXT NOT NULL,client_event_id TEXT NOT NULL,device TEXT NOT NULL DEFAULT '',received REAL NOT NULL,payload TEXT NOT NULL,PRIMARY KEY(owner,client_event_id));
    CREATE TABLE IF NOT EXISTS session_notes(owner TEXT NOT NULL,profile TEXT NOT NULL,session TEXT NOT NULL,id TEXT NOT NULL,kind TEXT NOT NULL DEFAULT 'learning',text TEXT NOT NULL,at REAL NOT NULL,PRIMARY KEY(owner,profile,session,id));
    CREATE INDEX IF NOT EXISTS session_notes_session ON session_notes(owner,profile,session,at);
    CREATE TRIGGER IF NOT EXISTS close_call_tool_allowances AFTER UPDATE OF closed,status ON calls
      WHEN NEW.closed=1 OR NEW.status IN ('saved','partial','failed')
      BEGIN DELETE FROM call_tool_allowances WHERE call_id=NEW.id AND owner=NEW.owner AND profile=NEW.profile; END;
    CREATE TRIGGER IF NOT EXISTS delete_call_tool_allowances AFTER DELETE ON calls
      BEGIN DELETE FROM call_tool_allowances WHERE call_id=OLD.id AND owner=OLD.owner AND profile=OLD.profile; END;
    CREATE TRIGGER IF NOT EXISTS delete_call_updates AFTER DELETE ON calls
      BEGIN DELETE FROM call_updates WHERE call_id=OLD.id; END;
    ''')
    conn.execute('CREATE INDEX IF NOT EXISTS owned_voice_calls ON calls(owner,profile,conversation,created DESC)')
    conn.execute('CREATE INDEX IF NOT EXISTS owned_call_log ON call_log(owner,profile,created DESC)')
    # Backing indexes for the hot filters below; they upgrade an existing database in place.
    conn.execute('CREATE INDEX IF NOT EXISTS notices_owner_profile ON notices(owner,profile,seq)')
    conn.execute('CREATE INDEX IF NOT EXISTS notices_expires ON notices(expires)')
    conn.execute('CREATE INDEX IF NOT EXISTS notices_call_id ON notices(call_id)')
    conn.execute('CREATE INDEX IF NOT EXISTS jobs_call_id ON jobs(call_id)')
    conn.execute('CREATE INDEX IF NOT EXISTS jobs_owner_profile_status ON jobs(owner,profile,status)')
    conn.execute('CREATE INDEX IF NOT EXISTS call_log_call_id ON call_log(call_id)')
    conn.execute('CREATE INDEX IF NOT EXISTS owned_beacon_devices ON beacon_devices(owner,profile,removed,last_seen DESC)')
    conn.execute("CREATE INDEX IF NOT EXISTS transcript_versions ON timeline(call_id,json_extract(payload,'$.type'),json_extract(payload,'$.role'),json_extract(payload,'$.turn_id'),json_extract(payload,'$.final'),json_extract(payload,'$.at_ms'))")
    # The app version each phone reports (X-Beacon-App-Version); '' for an app that reports none.
    if 'app_version' not in {r[1] for r in conn.execute('PRAGMA table_info(beacon_devices)')}:
        conn.execute("ALTER TABLE beacon_devices ADD COLUMN app_version TEXT NOT NULL DEFAULT ''")
    call_columns={r[1] for r in conn.execute('PRAGMA table_info(calls)')}
    if 'voice_config' not in call_columns: conn.execute("ALTER TABLE calls ADD COLUMN voice_config TEXT NOT NULL DEFAULT '{}'")
    if 'callback_context' not in call_columns: conn.execute("ALTER TABLE calls ADD COLUMN callback_context TEXT NOT NULL DEFAULT '{}'")
    if 'principal' not in call_columns: conn.execute("ALTER TABLE calls ADD COLUMN principal TEXT NOT NULL DEFAULT ''")
    for name in ('native_home','native_execution'):
        if name not in call_columns: conn.execute('ALTER TABLE calls ADD COLUMN '+name+" TEXT NOT NULL DEFAULT ''")
    if 'execution' not in {r[1] for r in conn.execute('PRAGMA table_info(remote_admissions)')}:
        conn.execute("ALTER TABLE remote_admissions ADD COLUMN execution TEXT NOT NULL DEFAULT ''")
    if 'ended' not in call_columns: conn.execute('ALTER TABLE calls ADD COLUMN ended REAL')
    if 'seen' not in call_columns: conn.execute('ALTER TABLE calls ADD COLUMN seen REAL')
    if 'client_request' not in call_columns: conn.execute("ALTER TABLE calls ADD COLUMN client_request TEXT NOT NULL DEFAULT ''")
    # The lookup and the per-start lock are owner+profile+id; the index must be the same scope or a second
    # profile's reuse of an id would pass the lookup and then hit this constraint after creating its chat.
    conn.execute("DROP INDEX IF EXISTS calls_client_request")
    conn.execute("CREATE UNIQUE INDEX IF NOT EXISTS calls_client_request_profile ON calls(owner,profile,client_request) WHERE client_request<>''")
    # Only unfinished calls are ever counted or swept, so the index holds just those rows.
    conn.execute('CREATE INDEX IF NOT EXISTS open_calls ON calls(owner,COALESCE(seen,created)) WHERE closed=0')
    columns={r[1] for r in conn.execute('PRAGMA table_info(jobs)')}
    for name in ('result','error'):
        if name not in columns: conn.execute('ALTER TABLE jobs ADD COLUMN '+name+" TEXT DEFAULT ''")
    for name in ('admission','submission_digest','provider','principal','remote_authorization'):
        if name not in columns: conn.execute('ALTER TABLE jobs ADD COLUMN '+name+" TEXT NOT NULL DEFAULT ''")
    if 'intent_callback' not in columns: conn.execute('ALTER TABLE jobs ADD COLUMN intent_callback INTEGER NOT NULL DEFAULT 0')
    if 'tool_request' not in columns: conn.execute("ALTER TABLE jobs ADD COLUMN tool_request TEXT NOT NULL DEFAULT ''")
    if 'transfer' not in columns: conn.execute('ALTER TABLE jobs ADD COLUMN transfer INTEGER NOT NULL DEFAULT 0')
    if 'callback_consent' not in columns: conn.execute("ALTER TABLE jobs ADD COLUMN callback_consent TEXT NOT NULL DEFAULT ''")
    if 'work_mode' not in columns: conn.execute("ALTER TABLE jobs ADD COLUMN work_mode TEXT NOT NULL DEFAULT ''")
    conn.execute("CREATE UNIQUE INDEX IF NOT EXISTS voice_tool_follow ON jobs(owner,provider,profile,call_id,tool_request) WHERE tool_request<>''")
    if 'history_updated' not in columns:
        conn.execute('ALTER TABLE jobs ADD COLUMN history_updated REAL NOT NULL DEFAULT 0')
        # Legacy jobs have no change time; preserve them until their age is known.
        conn.execute('UPDATE jobs SET history_updated=?',(time.time(),))
    for name in ('parked','native_probe'):
        if name not in columns: conn.execute('ALTER TABLE jobs ADD COLUMN '+name+' INTEGER NOT NULL DEFAULT 0')
    conn.execute('CREATE INDEX IF NOT EXISTS voice_job_probe ON jobs(owner,provider,profile,epoch,native_probe)')
    conn.execute('CREATE INDEX IF NOT EXISTS voice_job_parked ON jobs(owner,profile,parked)')
    conn.execute('''CREATE TRIGGER IF NOT EXISTS voice_job_reactivate AFTER UPDATE OF status,admission,seq ON jobs
        WHEN NEW.parked=1 AND (NEW.status!='awaiting_admission' OR NEW.admission!='' OR NEW.seq IS NOT NULL)
        BEGIN UPDATE jobs SET parked=0 WHERE id=NEW.id; END;''')
    notice_columns={r[1] for r in conn.execute('PRAGMA table_info(notices)')}
    call_log_columns={r[1] for r in conn.execute('PRAGMA table_info(call_log)')}
    if 'email_notice_id' not in call_log_columns: conn.execute("ALTER TABLE call_log ADD COLUMN email_notice_id TEXT DEFAULT ''")
    if 'feedback_verdict' not in call_log_columns: conn.execute('ALTER TABLE call_log ADD COLUMN feedback_verdict TEXT')
    if 'principal' not in call_log_columns: conn.execute("ALTER TABLE call_log ADD COLUMN principal TEXT NOT NULL DEFAULT ''")
    conn.execute('CREATE INDEX IF NOT EXISTS call_log_email_notice ON call_log(email_notice_id)')
    if 'release_version' not in notice_columns: conn.execute('ALTER TABLE notices ADD COLUMN release_version INTEGER NOT NULL DEFAULT 0')
    if 'reason' not in notice_columns: conn.execute("ALTER TABLE notices ADD COLUMN reason TEXT DEFAULT ''")
    if 'job_id' not in notice_columns: conn.execute("ALTER TABLE notices ADD COLUMN job_id TEXT DEFAULT ''")
    if 'principal' not in notice_columns: conn.execute("ALTER TABLE notices ADD COLUMN principal TEXT NOT NULL DEFAULT ''")
    if 'answer_claim' not in notice_columns: conn.execute('ALTER TABLE notices ADD COLUMN answer_claim INTEGER NOT NULL DEFAULT 0')
    for name in ('activity_key','runtime','request_id'):
        if name not in notice_columns: conn.execute('ALTER TABLE notices ADD COLUMN '+name+" TEXT DEFAULT ''")
    conn.execute('''
    CREATE TRIGGER IF NOT EXISTS beacon_call_log_principal_insert BEFORE INSERT ON notices
    WHEN NEW.kind='incoming_call'
    BEGIN
        INSERT OR IGNORE INTO call_log(id,owner,profile,conversation,created,expires,state,call_id,reason,principal)
        VALUES(NEW.id,NEW.owner,NEW.profile,NEW.conversation,NEW.created,NEW.expires,NEW.state,NEW.call_id,NEW.reason,NEW.principal);
    END;
    ''')
    conn.execute('''
    CREATE TRIGGER IF NOT EXISTS beacon_call_log_notice_insert AFTER INSERT ON notices
    WHEN NEW.kind='incoming_call'
    BEGIN
        INSERT OR IGNORE INTO call_log(id,owner,profile,conversation,created,expires,state,call_id,reason)
        VALUES(NEW.id,NEW.owner,NEW.profile,NEW.conversation,NEW.created,NEW.expires,NEW.state,NEW.call_id,NEW.reason);
    END;
    ''')
    conn.execute('''
    CREATE TRIGGER IF NOT EXISTS beacon_call_log_notice_update
    AFTER UPDATE OF owner,profile,conversation,created,expires,state,call_id,reason ON notices
    WHEN NEW.kind='incoming_call'
    BEGIN
        UPDATE call_log SET owner=NEW.owner,profile=NEW.profile,conversation=NEW.conversation,
            created=NEW.created,expires=NEW.expires,state=NEW.state,call_id=NEW.call_id,reason=NEW.reason
        WHERE id=NEW.id;
    END;
    ''')
    if not conn.execute("SELECT 1 FROM meta WHERE key='incoming_call_log_migrated'").fetchone():
        conn.execute("INSERT OR IGNORE INTO call_log(id,owner,profile,conversation,created,expires,state,call_id,reason) SELECT id,owner,profile,conversation,created,expires,state,call_id,reason FROM notices WHERE kind='incoming_call'")
        conn.execute("INSERT INTO meta(key,value) VALUES('incoming_call_log_migrated','1')")
    conn.execute("UPDATE call_log SET email_notice_id=id WHERE email_notice_id='' AND EXISTS "
                 "(SELECT 1 FROM meta WHERE key='proactive-email-notice:'||call_log.id)")
    deferred_columns={r[1] for r in conn.execute('PRAGMA table_info(deferred)')}
    if 'reason' not in deferred_columns: conn.execute("ALTER TABLE deferred ADD COLUMN reason TEXT DEFAULT ''")
    if 'principal' not in deferred_columns: conn.execute("ALTER TABLE deferred ADD COLUMN principal TEXT NOT NULL DEFAULT ''")

    # A principal's page depends on Beacon's own provenance as well as the store. This counter moves under any
    # writer of a binding, an admission, or a prior call, so the saved page can be proved from the token alone.
    conn.execute("INSERT OR IGNORE INTO meta(key,value) VALUES('bindings_version',0)")
    # One execute per trigger: initialization stays a single executescript, and each trigger is one statement.
    for trigger in ('''
    CREATE TRIGGER IF NOT EXISTS bindings_version_native_insert AFTER INSERT ON native_conversations
    BEGIN
        INSERT INTO meta(key,value) VALUES('bindings_version',1)
        ON CONFLICT(key) DO UPDATE SET value=CAST(COALESCE(value,0) AS INTEGER)+1;
    END''','''
    CREATE TRIGGER IF NOT EXISTS bindings_version_native_delete AFTER DELETE ON native_conversations
    BEGIN
        INSERT INTO meta(key,value) VALUES('bindings_version',1)
        ON CONFLICT(key) DO UPDATE SET value=CAST(COALESCE(value,0) AS INTEGER)+1;
    END''','''
    CREATE TRIGGER IF NOT EXISTS bindings_version_native_update AFTER UPDATE ON native_conversations
    BEGIN
        INSERT INTO meta(key,value) VALUES('bindings_version',1)
        ON CONFLICT(key) DO UPDATE SET value=CAST(COALESCE(value,0) AS INTEGER)+1;
    END''','''
    CREATE TRIGGER IF NOT EXISTS bindings_version_admission_insert AFTER INSERT ON remote_admissions
    BEGIN
        INSERT INTO meta(key,value) VALUES('bindings_version',1)
        ON CONFLICT(key) DO UPDATE SET value=CAST(COALESCE(value,0) AS INTEGER)+1;
    END''','''
    CREATE TRIGGER IF NOT EXISTS bindings_version_admission_delete AFTER DELETE ON remote_admissions
    BEGIN
        INSERT INTO meta(key,value) VALUES('bindings_version',1)
        ON CONFLICT(key) DO UPDATE SET value=CAST(COALESCE(value,0) AS INTEGER)+1;
    END''','''
    CREATE TRIGGER IF NOT EXISTS bindings_version_admission_update AFTER UPDATE ON remote_admissions
    BEGIN
        INSERT INTO meta(key,value) VALUES('bindings_version',1)
        ON CONFLICT(key) DO UPDATE SET value=CAST(COALESCE(value,0) AS INTEGER)+1;
    END''','''
    CREATE TRIGGER IF NOT EXISTS bindings_version_call_insert AFTER INSERT ON calls
    BEGIN
        INSERT INTO meta(key,value) VALUES('bindings_version',1)
        ON CONFLICT(key) DO UPDATE SET value=CAST(COALESCE(value,0) AS INTEGER)+1;
    END''','''
    CREATE TRIGGER IF NOT EXISTS bindings_version_call_delete AFTER DELETE ON calls
    BEGIN
        INSERT INTO meta(key,value) VALUES('bindings_version',1)
        ON CONFLICT(key) DO UPDATE SET value=CAST(COALESCE(value,0) AS INTEGER)+1;
    END''','''
    CREATE TRIGGER IF NOT EXISTS bindings_version_call_update
    AFTER UPDATE OF owner,profile,conversation,principal,created,native_home,native_execution ON calls
    BEGIN
        INSERT INTO meta(key,value) VALUES('bindings_version',1)
        ON CONFLICT(key) DO UPDATE SET value=CAST(COALESCE(value,0) AS INTEGER)+1;
    END'''):
        conn.execute(trigger)

class _Connection(sqlite3.Connection):
    """sqlite3's own `with` only commits. A connection of one's own closes as well, so `with connect() as conn` never leaks it;
    a thread's shared connection stays open, and an inner `with` only joins the transaction it is already in."""
    _pooled = False

    def __enter__(self):
        self._depth = getattr(self, '_depth', 0) + 1
        return self

    def __exit__(self, *exc):
        if not self._pooled:
            try: return super().__exit__(*exc)
            finally: self.close()
        self._depth -= 1
        if self._depth:  # an inner `with` never commits the outer one's work
            if exc[0] is not None: self.rollback()
            return False
        return super().__exit__(*exc)

    def close(self):
        # A shared connection belongs to its thread; it is closed when that thread's storage goes away.
        if getattr(self, '_pooled', False): return
        super().close()

_ROOT_READY={}

def _protected_root():
    root = home() / 'plugin-data' / 'beacon'
    # protect() walks the path and its parents; once it passed, one stat tells whether the folder is still the same one.
    try:
        info = root.stat()
        if _ROOT_READY.get(str(root)) == (info.st_dev, info.st_ino): return root
    except OSError: pass
    protect(root)
    info = root.stat()
    _ROOT_READY[str(root)] = (info.st_dev, info.st_ino)
    return root

def _connect(thread_safe=False):
    root = _protected_root()
    database = root / 'mobile.sqlite'
    conn = sqlite3.connect(database, timeout=15, factory=_Connection, check_same_thread=not thread_safe)
    conn.row_factory = sqlite3.Row
    conn.execute('PRAGMA foreign_keys=ON')
    # WAL is on, so NORMAL only drops the per-commit fsync; a crash can lose the last commit but never corrupts.
    conn.execute('PRAGMA synchronous=NORMAL')
    try:
        info=database.stat()
        schema_key=(str(database.resolve()),info.st_dev,info.st_ino)
        if schema_key not in _SCHEMA_READY:
            with _SCHEMA_LOCK:
                if schema_key not in _SCHEMA_READY:
                    _initialize_schema(conn)
                    conn.commit()
                    _SCHEMA_READY.add(schema_key)
    except Exception:
        conn.close()
        raise
    return conn

def connect(thread_safe=False):
    """This thread's connection, or a new one for `thread_safe` (a long poll that never overlaps its own calls). No lock is taken:
    reads meet reads, and SQLite's own write lock (and LOCK, where a caller reads then writes) orders the writes."""
    if thread_safe: return _connect(True)
    database=str(_protected_root()/'mobile.sqlite')
    held=getattr(_LOCAL,'connection',None)
    if held is not None and held[0]==database: return held[1]
    if held is not None:
        try: held[1].close()
        except Exception: pass
    conn=_connect(False)
    conn._pooled=True
    _LOCAL.connection=(database,conn)
    return conn


def read_yaml(path):
    """A YAML file parsed by Hermes' own reader; Hermes' default install has no PyYAML."""
    try: from hermes_cli.config import read_config_doc
    except ImportError:  # a Hermes from before this reader, which still carried PyYAML
        import yaml
        return yaml.safe_load(Path(path).read_text(encoding='utf-8-sig'))
    return read_config_doc(Path(path))


def read_plugin_version(path):
    """The version a plugin.yaml names, or '' when it is missing or unreadable."""
    try:
        value=read_yaml(path)
        version=value.get('version') if isinstance(value,dict) else None
        return version.strip() if isinstance(version,str) else ''
    except Exception: return ''


# ---- Beacon releases ---------------------------------------------------------------------------------------------
# Owner, 3 Nov: a published release reaches the owner's phone as a notice, every time. Hermes is always on and has one stable
# address, so it asks GitHub (an unchanged answer is a free 304) and tells the phones over Keep connected; each phone then checks the
# release itself (metadata, size, checksum, signer and version, all from GitHub) and posts the update notice.
RELEASE_LATEST='https://api.github.com/repos/xploit9/beacon/releases/latest'
RELEASE_CHECK_SECONDS=300
RELEASE_DOCUMENT_LIMIT=262144
RELEASE_NOTICE_SECONDS=7*86400

def _fetch_latest_release(etag):
    """GitHub's latest Beacon release: (status, etag, body); a 304 when nothing was published since [etag]."""
    from urllib.error import HTTPError
    from urllib.request import Request, urlopen
    headers={'Accept':'application/vnd.github+json','X-GitHub-Api-Version':'2022-11-28','User-Agent':'Beacon-Hermes-plugin'}
    if etag: headers['If-None-Match']=etag
    try:
        with urlopen(Request(RELEASE_LATEST,headers=headers),timeout=10) as response:
            return response.status,response.headers.get('ETag'),response.read(RELEASE_DOCUMENT_LIMIT+1)
    except HTTPError as error:
        return error.code,None,b''

def _meta_text(conn,key):
    row=conn.execute('SELECT value FROM meta WHERE key=?',(key,)).fetchone()
    value=row[0] if row else None
    return value.decode('utf-8','replace') if isinstance(value,bytes) else value

def check_release(owner,profile,fetch=None):
    """Asks GitHub for Beacon's latest release; one it has not announced yet becomes one app_update notice for [owner]'s phones.
    Returns the version announced, or '' (nothing new, a draft, an unreadable answer or no network). Never raises."""
    try:
        with connect() as conn: etag=_meta_text(conn,'release-etag')
        status,fresh,body=(fetch or _fetch_latest_release)(etag)
        if status!=200 or not body or len(body)>RELEASE_DOCUMENT_LIMIT: return ''
        document=json.loads(body)
        if not isinstance(document,dict): return ''
        tag=document.get('tag_name')
        if document.get('draft') or document.get('prerelease') or not isinstance(tag,str) or not re.fullmatch(r'v?\d{1,4}(\.\d{1,4}){1,3}',tag): return ''
        version=tag.removeprefix('v');now=time.time()
        with LOCK,connect() as conn:
            conn.execute('INSERT OR REPLACE INTO meta(key,value) VALUES(?,?)',('release-etag',str(fresh or '')[:200]))
            conn.execute('INSERT OR REPLACE INTO meta(key,value) VALUES(?,?)',('release-document',body))
            if _meta_text(conn,'release-announced')==version: return ''
            conn.execute('INSERT OR REPLACE INTO meta(key,value) VALUES(?,?)',('release-announced',version))
            # Keep connected carries it; the Firebase path has nothing to add for an update.
            conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,push) VALUES(?,?,?,?,?,?,?,'none')",
                         (uuid.uuid4().hex,owner,profile,'app_update','release-'+version.replace('.','-'),now,now+RELEASE_NOTICE_SECONDS))
        return version
    except (OSError,ValueError,TypeError,sqlite3.Error):
        return ''

def latest_release_document():
    """GitHub's own latest-release document as Hermes last read it (bytes), or None before the first good answer."""
    with connect() as conn:
        row=conn.execute('SELECT value FROM meta WHERE key=?',('release-document',)).fetchone()
    return bytes(row[0]) if row and row[0] else None


GATEWAY_VERSION_KEY='gateway_plugin_version'

def record_gateway_plugin_version(version,pid=None,at=None):
    """The gateway process notes which plugin version it loaded; the dashboard has its own, so the phone reads both."""
    value=json.dumps({'version':version,'pid':os.getpid() if pid is None else pid,'at':int(time.time() if at is None else at)})
    with LOCK,connect() as conn:
        conn.execute('INSERT OR REPLACE INTO meta(key,value) VALUES(?,?)',(GATEWAY_VERSION_KEY,value))


def gateway_plugin_version():
    """The version the gateway recorded at its last plugin load, '' when none or unreadable."""
    try:
        with connect() as conn:
            row=conn.execute('SELECT value FROM meta WHERE key=?',(GATEWAY_VERSION_KEY,)).fetchone()
        version=json.loads(row[0]).get('version') if row else ''
    except Exception: return ''
    return version.strip() if isinstance(version,str) else ''


def dashboard_connect_info():
    try:
        from hermes_cli.dashboard_auth.prefix import resolve_public_url

        url = resolve_public_url()
        parsed = urlsplit(url)
        host = (parsed.hostname or '').rstrip('.').lower()
        port = parsed.port
        try: address = ipaddress.ip_address(host)
        except ValueError: address = None
        numeric_host = bool(re.fullmatch(r'(?:0x[0-9a-f]+|[0-9]+)(?:\.(?:0x[0-9a-f]+|[0-9]+))*', host))
        loopback = (host == 'localhost' or host.endswith('.localhost') or (numeric_host and address is None)
                    or (address is not None and (address.is_loopback or address.is_unspecified
                        or bool(getattr(address, 'ipv4_mapped', None) and address.ipv4_mapped.is_loopback))))
        if (not isinstance(url, str) or parsed.scheme.lower() != 'https' or not parsed.netloc or not host
                or parsed.username is not None or parsed.password is not None or parsed.query or parsed.fragment
                or port is not None and not 1 <= port <= 65535 or loopback):
            raise ValueError()
        return url, host[:80]
    except Exception:
        raise ValueError('A configured public HTTPS dashboard URL is required to connect a phone.') from None


def _device_name(value, default='Beacon phone'):
    if value is None:
        value = default
    if (not isinstance(value, str) or not (value := value.strip()) or len(value) > 80
            or any(ord(char) < 32 or ord(char) == 127 for char in value)):
        raise ValueError('Invalid device name')
    return value


def link_device(owner, provider, name, device_id=None):
    """Creates the owner's phone record, or refreshes the named one when it is theirs and not removed. The caller's
    Hermes sign-in is the only credential; a removed or foreign ID is never reused."""
    name = _device_name(name)
    if device_id is not None and (not isinstance(device_id, str) or not DEVICE_ID.fullmatch(device_id)):
        raise ValueError('Invalid device id')
    now = time.time()
    with LOCK, connect() as conn:
        conn.execute('BEGIN IMMEDIATE')
        row = conn.execute('SELECT owner,provider,removed FROM beacon_devices WHERE id=?', (device_id,)).fetchone() if device_id else None
        if row and row['owner'] == owner and row['provider'] == provider and not row['removed']:
            conn.execute('UPDATE beacon_devices SET name=?,last_seen=? WHERE id=?', (name, now, device_id))
            return {'device_id': device_id, 'name': name}
        if conn.execute('SELECT COUNT(*) FROM beacon_devices WHERE owner=? AND removed=0', (owner,)).fetchone()[0] >= MAX_DEVICES:
            raise DeviceLimitError('Too many phones. Remove one in Devices.')
        device_id = uuid.uuid4().hex
        # The phone works across all of the owner's profiles, so the record carries no profile.
        conn.execute('INSERT INTO beacon_devices(id,owner,provider,profile,name,created,last_seen) VALUES(?,?,?,?,?,?,?)',
                     (device_id, owner, provider, '', name, now, now))
    return {'device_id': device_id, 'name': name}


def list_devices(owner):
    with LOCK, connect() as conn:
        rows = conn.execute('SELECT id,name,profile,created,last_seen FROM beacon_devices WHERE owner=? AND removed=0 ORDER BY last_seen DESC,created DESC,rowid DESC', (owner,)).fetchall()
    return [{'device_id': row['id'], 'name': row['name'], 'profile': row['profile'],
             'created_at': row['created'], 'last_seen': row['last_seen']} for row in rows]


# A push target is live only while its payload binds a linked, non-removed phone of its owner; older unbound rows are skipped.
ACTIVE_TARGET = ("EXISTS (SELECT 1 FROM beacon_devices d WHERE d.owner=targets.owner AND d.removed=0 AND d.id="
                 "(CASE WHEN json_valid(targets.payload) THEN json_extract(targets.payload,'$.device_id') END))")


def remove_device(owner, device_id):
    now = time.time()
    with PUSH_LOCK, LOCK, connect() as conn:
        conn.execute('BEGIN IMMEDIATE')
        row = conn.execute('SELECT removed FROM beacon_devices WHERE id=? AND owner=?', (device_id, owner)).fetchone()
        if not row:
            return False
        conn.execute('UPDATE beacon_devices SET removed=1,last_seen=? WHERE id=? AND owner=? AND removed=0', (now, device_id, owner))
        # Removing a phone again still revokes its tokens, including any it re-registered without its device ID.
        # Old registrations have no device binding, and an unreadable payload has none either; revoke those too
        # rather than leave a lost phone reachable (or abort on one malformed row).
        bound = "(CASE WHEN json_valid(payload) THEN json_extract(payload,'$.device_id') END)"
        conn.execute("DELETE FROM targets WHERE owner=? AND (id=? OR " + bound + "=? OR " + bound + " IS NULL OR token IN "
                     "(SELECT token FROM targets WHERE owner=? AND " + bound + "=?))",
                     (owner, device_id, device_id, owner, device_id))
    return True


def touch_device(owner, provider, profile, device_id, update_seen=True, require=False, app_version=None):
    """Marks the owner's phone as seen and refuses a phone the owner removed. The Hermes sign-in authorizes the
    request; the device ID is not a credential, so an unknown ID (or another owner's) changes nothing, except where
    `require` is set (push registration): there only a linked phone of the owner passes, else `device_required`."""
    if not isinstance(device_id, str) or not ID.fullmatch(device_id):
        if require: raise LookupError('device_required')
        return
    now = time.time()
    with LOCK, connect() as conn:
        row = conn.execute('SELECT owner,provider,removed,last_seen,app_version FROM beacon_devices WHERE id=?', (device_id,)).fetchone()
        if not row or row['owner'] != owner or row['provider'] != provider:
            if require: raise LookupError('device_required')
            return
        if row['removed']:
            raise LookupError('device_removed')
        # "Last seen" shows minutes, so a phone polling every second writes it once a minute, not on every request.
        if update_seen and not 0 <= now - row['last_seen'] < DEVICE_SEEN_SECONDS:
            conn.execute('UPDATE beacon_devices SET last_seen=? WHERE id=? AND removed=0', (now, device_id))
        # The version this phone's app reports, kept when it changes (an update), not only once a minute.
        if isinstance(app_version, str) and APP_VERSION.fullmatch(app_version) and app_version != row['app_version']:
            conn.execute('UPDATE beacon_devices SET app_version=? WHERE id=? AND removed=0', (app_version, device_id))

APP_VERSION = re.compile(r'[0-9A-Za-z.+-]{1,32}')

# App log (lane applog): the phone's own short rows, written to Hermes' agent.log under the beacon.phone logger. Only these
# fields exist, so message text, file names, titles, tokens, URLs and addresses have no field to travel in.
APP_LOG_EVENTS = ('app_start','app_resume','request_failed','timeout','link','profile_switch','chat_open','send',
                  'queue','steer','call_start_failed','crash','send_now','fold')
APP_LOG_DETAIL = re.compile(r'[A-Za-z0-9 _.,:/=+-]{0,160}')
APP_LOG_KEYS = {'id','event','at','level','detail'}
APP_LOG_MAX_ROWS = 40
# A detail is the app's own short words; a host or an address in it means the phone did not redact, so it is refused.
APP_LOG_HOST = re.compile(r'(?i)(://|@)')

def _app_log_row(item):
    if not isinstance(item,dict) or set(item)-APP_LOG_KEYS or not {'id','event','at','level'}<=set(item):
        raise ValueError('Invalid app log row')
    if not isinstance(item['id'],str) or not CLIENT_REQUEST.fullmatch(item['id']):
        raise ValueError('Invalid app log row id')
    if item['event'] not in APP_LOG_EVENTS: raise ValueError('Invalid app log event')
    if type(item['at']) is not int or not 0<=item['at']<=8_640_000_000_000_000: raise ValueError('Invalid app log time')
    if item['level'] not in ('info','error'): raise ValueError('Invalid app log level')
    detail=item.get('detail','')
    if not isinstance(detail,str) or not APP_LOG_DETAIL.fullmatch(detail) or APP_LOG_HOST.search(detail):
        raise ValueError('Invalid app log detail')
    return item

def app_log_rows(body,now_ms=None):
    """Validated app log rows, newest last, with at most APP_LOG_MAX_ROWS; the caller logs them. A row's detail is one short line
    of the app's own words, which the phone has already redacted; anything outside the strict shape is refused whole."""
    rows=body.get('rows') if isinstance(body,dict) and set(body)=={'rows'} else None
    if not isinstance(rows,list) or not 1<=len(rows)<=APP_LOG_MAX_ROWS: raise ValueError('Send 1 to %d app log rows'%APP_LOG_MAX_ROWS)
    clean=[_app_log_row(item) for item in rows]
    now_ms=time.time()*1000 if now_ms is None else now_ms
    # A row from the far future would sort above later truth in the log; older than 30 days is not live testing any more.
    if any(not now_ms-30*86400_000<=row['at']<=now_ms+86400_000 for row in clean): raise ValueError('Invalid app log time')
    return sorted(clean,key=lambda row:row['at'])

def newest_app_version(owner, provider):
    """The app version the owner's most recently seen phone reports; '' when it reports none (an app from before file cards, which never
    sent one) or when the owner has no linked phone."""
    with connect() as conn:
        row = conn.execute('SELECT app_version FROM beacon_devices WHERE owner=? AND provider=? AND removed=0 ORDER BY last_seen DESC,created DESC,rowid DESC LIMIT 1',
                           (owner, provider)).fetchone()
    return row['app_version'] if row else ''

HELD_POST_SECONDS=86400
MAX_HELD_POSTS=200

def hold_post(owner,provider,profile,conversation,key,text,name):
    """A scheduled post its thread could not take yet (its own turn was running); the dashboard watcher adds it once the turn ends."""
    if not isinstance(key,str) or not ID.fullmatch(key) or not isinstance(text,str) or '\x00' in text: raise ValueError('Invalid scheduled post')
    conversation=ident(conversation)
    with LOCK,connect() as conn:
        conn.execute('DELETE FROM held_posts WHERE created<?',(time.time()-HELD_POST_SECONDS,))
        if conn.execute('SELECT COUNT(*) FROM held_posts').fetchone()[0]>=MAX_HELD_POSTS: raise RuntimeError('Scheduled post queue is full')
        conn.execute('INSERT OR IGNORE INTO held_posts VALUES(?,?,?,?,?,?,?,?)',(key,owner,provider,profile,conversation,str(name)[:120],text[:8192],time.time()))

def held_posts(owner,profile,limit=10):
    with LOCK,connect() as conn:
        # A post that never landed in a day (its thread was deleted, say) leaves the host with its text.
        conn.execute('DELETE FROM held_posts WHERE created<?',(time.time()-HELD_POST_SECONDS,))
        return [dict(row) for row in conn.execute('SELECT * FROM held_posts WHERE owner=? AND profile=? ORDER BY created,rowid LIMIT ?',(owner,profile,limit))]

def drop_held_post(owner,profile,key):
    with LOCK,connect() as conn: conn.execute('DELETE FROM held_posts WHERE owner=? AND profile=? AND key=?',(owner,profile,key))

# Hermes' MEDIA: delivery tag, read with Hermes' own grammar (gateway/platforms/base.py MEDIA_TAG_CLEANUP_RE: quoted, or an anchored path that
# may hold spaces and ends in a deliverable extension) plus the desktop's bare-word fallback (apps/desktop parts.ts), which needs the tag in
# capitals. The phone's chat reads the same grammar (core/ReceivedFiles.kt). Text the owner reads or hears outside the chat names the file.
_MEDIA_EXTS=('png','jpg','jpeg','gif','webp','bmp','tiff','svg','mp4','mov','avi','mkv','webm','3gp','mp3','m2a','wav','ogg','opus','m4a',
    'flac','pdf','docx','doc','odt','rtf','txt','md','epub','xlsx','xls','ods','csv','tsv','json','xml','yaml','yml','kmz','kml','geojson',
    'gpx','pptx','ppt','odp','key','zip','tar','gz','tgz','bz2','xz','7z','rar','apk','ipa','html','htm')
_MEDIA_CJK='（）〈〉《》：，。；！？、“”‘’【】'
_MEDIA_TAG=re.compile(r'''[`"'*_]{0,3}(MEDIA:)[ \t]*(?:`([^`\n]+?)`|"([^"\n]+?)"|'([^'\n]+?)'|'''
    r'''((?:~/|/|[A-Za-z]:[/\\])\S+?(?:[^\S\n]+\S+?)*?\.(?:'''+'|'.join(sorted(_MEDIA_EXTS,key=len,reverse=True))+r'''))'''
    r'''(?=[\s`"'*_,;:)\]}\['''+_MEDIA_CJK+r''']|MEDIA:|\.(?:\s|$)|$)|((?:(?!MEDIA:)[^\s`"])+))[`"'*_]{0,3}''',re.IGNORECASE)
FILES_MARK='📎 '
# What a call's model reads after a file's name in a hand-over's answer: the file itself is in the chat.
CALL_FILE_NOTE=' (sent to the chat)'
_FILES_ONLY=' \t\r\n.,;:!?-–—`"\'*_()[]#>'

def _plausible_path(value):
    return '/' in value or '\\' in value or re.search(r'\.[^.]',value) is not None

def media_tags(text):
    """Every MEDIA: tag in text as (path, start, end), in order. Code included: what the plugin writes from a reply is a summary (a
    notification, the call's hand-over answer), where a path on the computer must never show; models often put the tag in inline code."""
    if not isinstance(text,str) or 'media:' not in text.lower(): return []
    found=[]
    for match in _MEDIA_TAG.finditer(text):
        quoted=next((g for g in match.group(2,3,4,5) if g is not None),None)
        if quoted is not None:
            if _plausible_path(quoted.strip()): found.append((quoted.strip(),match.start(),match.end()))
            continue
        if match.group(6) is None or match.group(1)!='MEDIA:': continue
        path=match.group(6)
        while path and path[-1] in '.,;:!?' and _plausible_path(path[:-1]): path=path[:-1]
        path=path.rstrip('`"')
        if _plausible_path(path): found.append((path,match.start(),match.start(6)+len(path)))
    return found

def file_name(path):
    name=''.join(c for c in re.split(r'[\\/]',path.rstrip('/\\'))[-1] if ord(c)>=32 and c!='\x7f').strip()[:200]
    return name or 'File'

def named_files(text,clean=lambda words:words,mark=None,after=''):
    """text with each MEDIA: tag as its file's name (+ after). clean runs on the words between tags only, so a name keeps its _ and *.
    With mark, a text that only delivers files reads as the mark and the names ("📎 report.pdf, data.csv")."""
    tags=media_tags(text)
    if not tags: return clean(text)
    words=[];at=0
    for _,start,end in tags: words.append(clean(text[at:start]));at=end
    words.append(clean(text[at:]))
    names=[file_name(path) for path,_,_ in tags]
    if mark is not None and not any(w.strip(_FILES_ONLY) for w in words): return mark+', '.join(names)
    return ''.join(w+(names[i]+after if i<len(names) else '') for i,w in enumerate(words))

def enqueue_task_result(owner,profile,conversation,job_id,reason='',principal=None):
    """[principal] is the login the chat is bound to (native.verify_saved): only that login's phones see the notice."""
    if (not isinstance(owner,str) or not owner or len(owner)>256 or any(ord(c)<32 for c in owner)
            or not isinstance(profile,str) or not profile or len(profile)>80
            or not isinstance(job_id,str) or not ID.fullmatch(job_id)
            or not isinstance(reason,str) or len(reason)>8192 or '\x00' in reason):
        raise ValueError('Invalid task notification')
    conversation=ident(conversation)
    with LOCK,connect() as conn:
        prune_notices(conn)
        existing=conn.execute("SELECT id FROM notices WHERE owner=? AND profile=? AND conversation=? AND job_id=? AND kind='task_result' AND expires>? ORDER BY created DESC,rowid DESC LIMIT 1",
                              (owner,profile,conversation,job_id,time.time())).fetchone()
        if existing: return existing['id']
        if conn.execute('SELECT COUNT(*) FROM notices').fetchone()[0]>=10000:
            raise RuntimeError('Notification outbox capacity reached')
        event=uuid.uuid4().hex
        now=time.time()
        conn.execute('INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,job_id,reason,principal) VALUES(?,?,?,?,?,?,?,?,?,?)',
                     (event,owner,profile,'task_result',conversation,now,now+86400,job_id,reason,principal or ''))
    return event


SESSION_NOTE_ID = re.compile(r'[A-Za-z0-9][A-Za-z0-9_.:-]{0,255}\Z')
SESSION_NOTE_LIMIT = 80
SESSION_NOTE_TEXT = 500


def record_session_note(owner, profile, session, note_id, kind, text, at=None):
    """Keep one learning line a chat earned (Hermes' own review wording), bounded per session.

    The gateway's review summary lives only in an in-memory replay ring, so this is the durable
    copy the phone reads on open. The tool call's own id makes a repeated hook delivery harmless.
    """
    if (not isinstance(owner,str) or not owner or len(owner)>256
            or not isinstance(profile,str) or not profile or len(profile)>80
            or not isinstance(session,str) or not SESSION_NOTE_ID.fullmatch(session)
            or not isinstance(note_id,str) or not SESSION_NOTE_ID.fullmatch(note_id)
            or kind not in ('memory','skill','review','learning')
            or not isinstance(text,str)):
        raise ValueError('Invalid learning note')
    clean=' '.join(text.split())[:SESSION_NOTE_TEXT]
    if not clean: return False
    created=float(at) if isinstance(at,(int,float)) and not isinstance(at,bool) else time.time()
    with connect() as conn:
        conn.execute('INSERT OR IGNORE INTO session_notes(owner,profile,session,id,kind,text,at) VALUES(?,?,?,?,?,?,?)',
                     (owner,profile,session,note_id,kind,clean,created))
        conn.execute('DELETE FROM session_notes WHERE owner=? AND profile=? AND session=? AND id NOT IN '
                     '(SELECT id FROM session_notes WHERE owner=? AND profile=? AND session=? ORDER BY at DESC,id DESC LIMIT ?)',
                     (owner,profile,session,owner,profile,session,SESSION_NOTE_LIMIT))
    return True


def session_notes(owner, profile, session, after=0.0, limit=SESSION_NOTE_LIMIT):
    """One chat's kept learning lines, oldest first, only those newer than *after*."""
    if (not isinstance(owner,str) or not owner
            or not isinstance(profile,str) or not profile
            or not isinstance(session,str) or not SESSION_NOTE_ID.fullmatch(session)):
        raise ValueError('Invalid learning note read')
    try: after=float(after)
    except (TypeError,ValueError): raise ValueError('Invalid learning note cursor') from None
    limit=max(1,min(SESSION_NOTE_LIMIT,int(limit)))
    with connect() as conn:
        rows=conn.execute('SELECT id,kind,text,at FROM session_notes WHERE owner=? AND profile=? AND session=? AND at>? ORDER BY at,id LIMIT ?',
                          (owner,profile,session,after,limit)).fetchall()
    return [{'id':r['id'],'kind':r['kind'],'text':r['text'],'at':r['at']} for r in rows]

def _history_key(owner):
    if not isinstance(owner,str) or not owner: raise ValueError('Owner required')
    digest=hashlib.sha256(owner.encode('utf-8')).hexdigest()
    return 'history_retention_days:'+digest

def _history_days(conn,owner):
    row=conn.execute('SELECT value FROM meta WHERE key=?',(_history_key(owner),)).fetchone()
    if not row: return 0
    raw=row[0]
    try: days=int(raw.decode() if isinstance(raw,bytes) else raw)
    except (TypeError,ValueError,OverflowError): return 0
    return days if days in HISTORY_RETENTION_DAYS else 0

def history_retention_days(owner):
    with LOCK,connect() as conn: return _history_days(conn,owner)

def _active_history_notice(conn,call_id,owner,profile,now):
    return conn.execute("""SELECT 1 FROM notices n
        WHERE n.owner=? AND n.profile=? AND n.kind='incoming_call' AND n.state='pending' AND n.expires>?
          AND (n.call_id=? OR n.job_id IN (SELECT id FROM jobs WHERE call_id=? AND owner=? AND profile=?))
        LIMIT 1""",(owner,profile,now,call_id,call_id,owner,profile)).fetchone()

def _prune_history(conn,owner,days,now):
    if days<=0: return 0
    cutoff=now-days*86400
    removed_events=removed_calls=compacted=0
    removed_logs=conn.execute("""DELETE FROM call_log WHERE rowid IN
        (SELECT rowid FROM call_log WHERE owner=? AND created<? ORDER BY created,rowid LIMIT ?)""",
        (owner,cutoff,HISTORY_RETENTION_CALLS_PER_BATCH)).rowcount
    while removed_events<HISTORY_RETENTION_EVENTS_PER_BATCH and removed_calls+compacted<HISTORY_RETENTION_CALLS_PER_BATCH:
        call=conn.execute("""SELECT c.id,c.profile FROM calls c
            WHERE c.owner=? AND c.closed=1 AND c.created<?
              AND ((CASE WHEN json_valid(c.receipt) THEN COALESCE(json_extract(c.receipt,'$.history_pruned'),0) ELSE 0 END)!=1
                OR EXISTS (SELECT 1 FROM timeline t WHERE t.call_id=c.id)
                OR NOT EXISTS (SELECT 1 FROM jobs j WHERE j.call_id=c.id AND j.owner=c.owner AND j.profile=c.profile
                  AND (j.status IS NULL OR j.status NOT IN ('completed','callback_pending','failed','cancelled') OR j.history_updated>=?)))
              AND NOT EXISTS (SELECT 1 FROM notices n WHERE n.owner=c.owner AND n.profile=c.profile
                AND n.kind='incoming_call' AND n.state='pending' AND n.expires>?
                AND (n.call_id=c.id OR n.job_id IN (SELECT id FROM jobs WHERE call_id=c.id AND owner=c.owner AND profile=c.profile)))
            ORDER BY c.created,c.rowid LIMIT 1""",(owner,cutoff,cutoff,now)).fetchone()
        if not call: break
        call_id,profile=call['id'],call['profile']
        budget=HISTORY_RETENTION_EVENTS_PER_BATCH-removed_events
        deleted=conn.execute('DELETE FROM timeline WHERE rowid IN (SELECT rowid FROM timeline WHERE call_id=? LIMIT ?)',(call_id,budget)).rowcount
        removed_events+=deleted
        if conn.execute('SELECT 1 FROM timeline WHERE call_id=? LIMIT 1',(call_id,)).fetchone(): break
        if conn.execute("""SELECT 1 FROM jobs WHERE call_id=? AND owner=? AND profile=?
            AND (status IS NULL OR status NOT IN ('completed','callback_pending','failed','cancelled') OR history_updated>=?) LIMIT 1""",
            (call_id,owner,profile,cutoff)).fetchone():
            # Payload retention does not settle work or discard its closed-call/ownership identity.
            conn.execute('UPDATE calls SET receipt=? WHERE id=? AND owner=? AND profile=?',
                (json.dumps({'history_pruned':True,'transcript_available':False}),call_id,owner,profile))
            compacted+=1
            continue
        conn.execute("DELETE FROM jobs WHERE call_id=? AND owner=? AND profile=? AND history_updated<? AND status IN ('completed','callback_pending','failed','cancelled')",
                     (call_id,owner,profile,cutoff))
        if _active_history_notice(conn,call_id,owner,profile,now): break
        deleted=conn.execute("""DELETE FROM calls WHERE id=? AND owner=? AND profile=? AND closed=1 AND created<?
            AND NOT EXISTS (SELECT 1 FROM jobs WHERE call_id=?)""",(call_id,owner,profile,cutoff,call_id)).rowcount
        if not deleted: break
        conn.execute('DELETE FROM tool_receipts WHERE call_id=? AND owner=? AND profile=?',(call_id,owner,profile))
        conn.execute('DELETE FROM call_tool_allowances WHERE call_id=? AND owner=? AND profile=?',(call_id,owner,profile))
        removed_calls+=deleted
    return removed_events+removed_calls+compacted+removed_logs

def prune_history(owner):
    now=time.time()
    with LOCK,connect() as conn:
        days=_history_days(conn,owner)
        if not days: return 0
        key='history_retention_last_run:'+hashlib.sha256(owner.encode('utf-8')).hexdigest()
        row=conn.execute('SELECT value FROM meta WHERE key=?',(key,)).fetchone()
        try: last=float(row[0].decode() if isinstance(row[0],bytes) else row[0]) if row else None
        except (TypeError,ValueError,OverflowError): last=None
        if last is not None and math.isfinite(last) and now-last<3600: return 0
        conn.execute('INSERT OR REPLACE INTO meta(key,value) VALUES(?,?)',(key,str(now).encode()))
        return _prune_history(conn,owner,days,now)

def set_history_retention_days(owner,days):
    if type(days) is not int or days not in HISTORY_RETENTION_DAYS: raise ValueError('Invalid history retention period')
    now=time.time()
    with LOCK,connect() as conn:
        previous=_history_days(conn,owner)
        key=_history_key(owner)
        conn.execute('INSERT OR REPLACE INTO meta(key,value) VALUES(?,?)',(key,str(days).encode()))
        if days and (previous==0 or days<previous):
            _prune_history(conn,owner,days,now)
            last_key='history_retention_last_run:'+hashlib.sha256(owner.encode('utf-8')).hexdigest()
            conn.execute('INSERT OR REPLACE INTO meta(key,value) VALUES(?,?)',(last_key,str(now).encode()))
    return days

def call_lock(call_id):
    with LOCK:
        lock=_CALL_LOCKS.get(call_id)
        if lock is None:
            lock=threading.RLock();_CALL_LOCKS[call_id]=lock
        return lock

STALE_CALL_SECONDS=300
# A silent phone keeps its call for the full window (its link to Hermes can drop mid-call). A call is closed sooner only when the owner's
# phone has reached the plugin after the call's last touch and the call has been quiet this long: the app is alive but no longer in it.
ABANDONED_CALL_SECONDS=60
# A call's update events (CALLS-CONTRACT.md section 3) stay this long after the call closed; the watch pass removes them.
CALL_UPDATES_KEEP_SECONDS=900
_call_updates_pruned=[0.0]

def active_calls(conn,owner):
    return conn.execute('SELECT COUNT(*) FROM calls WHERE owner=? AND closed=0 AND COALESCE(seen,created)>=?',(owner,time.time()-STALE_CALL_SECONDS)).fetchone()[0]

def call_open_on(conn,owner,profile,conversation):
    """A live call (not stale) on this conversation: its replies are heard and shown in the call, so they raise no alert."""
    return conn.execute('SELECT 1 FROM calls WHERE owner=? AND closed=0 AND profile=? AND conversation=? AND COALESCE(seen,created)>=? LIMIT 1',
                        (owner,profile,conversation,time.time()-STALE_CALL_SECONDS)).fetchone() is not None

def prune_notices(conn):
    now=time.time()
    conn.execute("UPDATE calls SET closed=1,ended=COALESCE(ended,seen,created),status='failed' WHERE closed=0 AND COALESCE(seen,created)<? "
                 # Calls record no device, so only a lone recently active phone is known to be the one that held the call.
                 "AND (SELECT COUNT(*) FROM beacon_devices d WHERE d.owner=calls.owner AND d.removed=0 AND d.last_seen>=?)=1 "
                 "AND EXISTS(SELECT 1 FROM beacon_devices d WHERE d.owner=calls.owner AND d.removed=0 AND d.last_seen>=? AND d.last_seen>COALESCE(calls.seen,calls.created))",
                 (now-ABANDONED_CALL_SECONDS,now-STALE_CALL_SECONDS,now-STALE_CALL_SECONDS))
    conn.execute("UPDATE calls SET closed=1,ended=COALESCE(ended,seen,created),status='failed' WHERE closed=0 AND COALESCE(seen,created)<?",(now-STALE_CALL_SECONDS,))
    conn.execute('''DELETE FROM call_tool_allowances WHERE NOT EXISTS
        (SELECT 1 FROM calls c WHERE c.id=call_id AND c.owner=call_tool_allowances.owner
         AND c.profile=call_tool_allowances.profile AND c.closed=0 AND c.created>?)''',(now-4*3600,))
    prune_call_history(conn)
    if now>=_call_updates_pruned[0]:
        # Every watch pass, whether or not a phone reads the channel: events of calls closed 15 minutes ago, or with no call row.
        _call_updates_pruned[0]=now+60
        conn.execute('DELETE FROM call_updates WHERE call_id NOT IN (SELECT id FROM calls WHERE closed=0 OR COALESCE(ended,created)>=?)',
                     (now-CALL_UPDATES_KEEP_SECONDS,))
    # Move legacy answered invitation metadata into its owned call before pruning
    # the delivery outbox; call, timeline and job history use separate retention.
    rows=conn.execute("SELECT n.* FROM notices n JOIN calls c ON c.id=n.call_id AND c.owner=n.owner AND c.profile=n.profile WHERE n.state='answered' AND n.expires<? AND c.callback_context='{}'",(now,)).fetchall()
    for row in rows:
        context={key:row[key] for key in ('id','reason','job_id','conversation')}
        conn.execute('UPDATE calls SET callback_context=? WHERE id=?',(json.dumps(context),row['call_id']))
    # Keep expired native-request admission until it settles; polling must not renew an old action.
    conn.execute("DELETE FROM notices WHERE expires<? AND NOT(activity_key!='' AND state='pending' AND kind IN ('working','approval','clarify'))",(now,))


def prune_call_history(conn,now=None):
    now=time.time() if now is None else now
    return conn.execute("UPDATE call_log SET state='missed' WHERE state='pending' AND expires<=?",(now,)).rowcount


def ident(value):
    if not isinstance(value, str) or not ID.fullmatch(value):
        raise ValueError('Invalid identity')
    return value

def finite(value):
    if type(value) not in (int,float) or not math.isfinite(value) or not 0 <= value <= MAX_MS:
        raise ValueError('Invalid relative call time')
    return value

def owned(conn, call_id, owner, profile=None, writable=False):
    row = conn.execute('SELECT * FROM calls WHERE id=? AND owner=?', (ident(call_id),owner)).fetchone()
    if not row or (profile and row['profile'] != profile):
        raise LookupError('Call not found')
    if writable and time.time()-row['created']>4*3600: raise ValueError('Call admission expired')
    if writable and (row['closed'] or row['status'] in ('saved','partial','failed')):
        raise ValueError('Call is closed')
    return dict(row)


def client_request_id(value):
    """The phone's stable id for one call start, or '' when an older app sends none."""
    if not isinstance(value,dict) or 'client_request_id' not in value: return ''
    request=value['client_request_id']
    if request=='': return ''
    if not isinstance(request,str) or not CLIENT_REQUEST.fullmatch(request): raise ValueError('Invalid client request id')
    return request


def _checked_client_request(value):
    if value in (None,''): return ''
    if not isinstance(value,str) or not CLIENT_REQUEST.fullmatch(value): raise ValueError('Invalid client request id')
    return value


def call_grant(row):
    """A fresh reserve's answer, rebuilt from the selection stored with the call."""
    voice={k:v for k,v in json.loads(row['voice_config'] or '{}').items() if k!='client_key'}
    return {'call_id':row['id'],'conversation_id':row['conversation'],'profile':row['profile'],
            'transport':'gemini_live_direct','recording_status':'disabled','transcript_status':'pending',**voice}


def existing_grant(owner, profile, client_request_id):
    """The original grant for this call start, or None when no call has it yet."""
    client_request_id=_checked_client_request(client_request_id)
    if not client_request_id: return None
    with connect() as conn:
        row=conn.execute('SELECT * FROM calls WHERE owner=? AND profile=? AND client_request=? LIMIT 1',
                         (owner,profile,client_request_id)).fetchone()
    return call_grant(dict(row)) if row else None


def reserve(owner, profile, conversation, voice=None, principal='',native_home='',execution='',client_request_id=''):
    if not isinstance(principal,str) or len(principal)>4096 or '\x00' in principal:
        raise ValueError('Invalid call principal')
    if ((native_home or execution) and (not principal or not re.fullmatch(r'[0-9a-f]{64}',native_home) or
            not isinstance(execution,str) or not 1<=len(execution)<=4096 or '\x00' in execution)):
        raise ValueError('Invalid call execution binding')
    client_request_id=_checked_client_request(client_request_id)
    call_id = uuid.uuid4().hex
    with LOCK, connect() as conn:
        if client_request_id:
            row=conn.execute('SELECT * FROM calls WHERE owner=? AND profile=? AND client_request=?',
                             (owner,profile,client_request_id)).fetchone()
            if row: return call_grant(dict(row))
        active=active_calls(conn,owner)
        if active>=MAX_ACTIVE_CALLS: raise ValueError('Active call limit reached')
        config={**(voice or {}),'client_key':True}
        try:
            conn.execute('INSERT INTO calls(id,owner,profile,conversation,created,voice_config,principal,native_home,native_execution,client_request) VALUES(?,?,?,?,?,?,?,?,?,?)',
                         (call_id,owner,profile,ident(conversation),time.time(),json.dumps(config),principal,native_home,execution,client_request_id))
        except sqlite3.IntegrityError:
            # Another process stored this call start first: answer with its call, never a second row.
            row=conn.execute('SELECT * FROM calls WHERE owner=? AND profile=? AND client_request=?',
                             (owner,profile,client_request_id)).fetchone()
            if row is None: raise
            return call_grant(dict(row))
    return {'call_id':call_id,'conversation_id':conversation,'profile':profile,'transport':'gemini_live_direct','recording_status':'disabled','transcript_status':'pending',**(voice or {})}


def bind_native_conversation(value):
    names=('home','profile','session','owner','provider','principal','execution','kind','request','runtime')
    if (set(value)!=set(names) or value['kind'] not in ('legacy','canonical','pending') or
            any(not isinstance(value[k],str) or len(value[k])>4096 or '\x00' in value[k] or
                not value[k] and k!='runtime' for k in names) or not re.fullmatch(r'[0-9a-f]{64}',value['home'])):
        raise ValueError('Invalid native conversation binding')
    with LOCK,connect() as conn:
        conn.execute('BEGIN IMMEDIATE')
        old=conn.execute('SELECT * FROM native_conversations WHERE home=? AND profile=? AND session=?',
                         tuple(value[k] for k in names[:3])).fetchone()
        if old:
            if old['kind']=='pending':
                if any(old[k]!=value[k] for k in names if k!='kind') or value['kind'] not in ('pending','canonical'): return False
                if value['kind']=='canonical':
                    conn.execute("UPDATE native_conversations SET kind='canonical' WHERE home=? AND profile=? AND session=?",
                                 tuple(value[k] for k in names[:3]))
                return True
            if value['kind']=='pending': return False
            return all(old[k]==value[k] for k in names if k not in ('kind','request','runtime'))
        conn.execute('INSERT INTO native_conversations('+','.join(names)+') VALUES('+','.join('?' for _ in names)+')',
                     tuple(value[k] for k in names))
    return True


def native_conversation(owner,provider,profile,home_key,session,principal,include_pending=False):
    database=home()/'plugin-data'/'beacon'/'mobile.sqlite'
    if not database.is_file(): return None
    # Ownership reads must neither initialize storage nor migrate an older plugin database.
    with sqlite3.connect(database.resolve().as_uri()+'?mode=ro',uri=True,factory=_Connection) as conn:
        conn.row_factory=sqlite3.Row
        tables={r[0] for r in conn.execute("SELECT name FROM sqlite_master WHERE type='table'")}
        row=None
        if 'native_conversations' in tables:
            row=conn.execute("SELECT * FROM native_conversations WHERE home=? AND profile=? AND session=? AND owner=? AND provider=? AND (? IS NULL OR principal=?) AND (kind!='pending' OR ?)",
                             (home_key,profile,session,owner,provider,principal,principal,int(include_pending))).fetchone()
        if row is not None: return dict(row)
        if principal is None: return None
        if 'remote_admissions' in tables:
            row=conn.execute('SELECT * FROM remote_admissions WHERE home=? AND profile=? AND session=? AND owner=? AND provider=? AND principal=? ORDER BY confirmed DESC,rowid DESC LIMIT 1',
                             (home_key,profile,session,owner,provider,principal)).fetchone()
            if row is not None:
                return {**dict(row),'execution':(row['execution'] if 'execution' in row.keys() else '') or row['principal'],
                        'kind':'admission','runtime':''}
        if 'calls' in tables and {'native_home','native_execution'}<={r[1] for r in conn.execute('PRAGMA table_info(calls)')}:
            row=conn.execute("SELECT * FROM calls WHERE native_home=? AND profile=? AND conversation=? AND owner=? AND principal=? AND native_execution!='' LIMIT 1",
                             (home_key,profile,session,owner,principal)).fetchone()
            if row is not None:
                return {'home':home_key,'profile':profile,'session':session,'owner':owner,'provider':provider,'principal':principal,
                        'execution':row['native_execution'],'kind':'call','runtime':'','request':row['id']}
    return dict(row) if row else None


def native_conversations(owner,provider,profile,home_key,sessions,principal,include_pending=False):
    """``native_conversation`` for a whole page of chats: same three tables, same precedence, same refusals, one read.

    A listing page asks about up to 200 chats at once, and one read-only connection per chat is what made the page
    cost follow its size. Only chats this answers with nothing take the per-chat rule, which is where a prior call's
    provenance is proved.
    """
    wanted=[sid for sid in dict.fromkeys(sessions) if isinstance(sid,str) and sid]
    if not wanted: return {}
    database=home()/'plugin-data'/'beacon'/'mobile.sqlite'
    if not database.is_file(): return {}
    found={}
    with sqlite3.connect(database.resolve().as_uri()+'?mode=ro',uri=True,factory=_Connection) as conn:
        conn.row_factory=sqlite3.Row
        tables={r[0] for r in conn.execute("SELECT name FROM sqlite_master WHERE type='table'")}
        for start in range(0,len(wanted),200):
            chunk=wanted[start:start+200]
            marks=','.join('?'*len(chunk))
            if 'native_conversations' in tables:
                for row in conn.execute("SELECT * FROM native_conversations WHERE home=? AND profile=? AND owner=? AND provider=? AND session IN ("+marks+") AND (? IS NULL OR principal=?) AND (kind!='pending' OR ?)",
                                        (home_key,profile,owner,provider,*chunk,principal,principal,int(include_pending))):
                    found.setdefault(row['session'],dict(row))
            if principal is None: continue
            rest=[sid for sid in chunk if sid not in found]
            if rest and 'remote_admissions' in tables:
                marks=','.join('?'*len(rest))
                for row in conn.execute('SELECT * FROM remote_admissions WHERE home=? AND profile=? AND owner=? AND provider=? AND principal=? AND session IN ('+marks+') ORDER BY confirmed DESC,rowid DESC',
                                        (home_key,profile,owner,provider,principal,*rest)):
                    if row['session'] in found: continue
                    found[row['session']]={**dict(row),'execution':(row['execution'] if 'execution' in row.keys() else '') or row['principal'],
                                           'kind':'admission','runtime':''}
            rest=[sid for sid in chunk if sid not in found]
            if rest and 'calls' in tables and {'native_home','native_execution'}<={r[1] for r in conn.execute('PRAGMA table_info(calls)')}:
                marks=','.join('?'*len(rest))
                for row in conn.execute("SELECT * FROM calls WHERE native_home=? AND profile=? AND owner=? AND principal=? AND native_execution!='' AND conversation IN ("+marks+")",
                                        (home_key,profile,owner,principal,*rest)):
                    if row['conversation'] in found: continue
                    found[row['conversation']]={'home':home_key,'profile':profile,'session':row['conversation'],'owner':owner,'provider':provider,
                                                'principal':principal,'execution':row['native_execution'],'kind':'call','runtime':'','request':row['id']}
    return found


def bindings_version():
    """A monotonic counter over every plugin row that can change a principal's page.

    The triggers keep it under any writer: a binding, an admission, or a call that supplies prior-call
    provenance. A database from before the counter answers 0 when it holds no such rows, and None when it
    holds rows but cannot prove their history; the caller then keeps the long read.
    """
    database=home()/'plugin-data'/'beacon'/'mobile.sqlite'
    if not database.is_file(): return 0
    try:
        with sqlite3.connect(database.resolve().as_uri()+'?mode=ro',uri=True,timeout=1,factory=_Connection) as conn:
            tables={row[0] for row in conn.execute("SELECT name FROM sqlite_master WHERE type='table'")}
            if 'meta' in tables:
                row=conn.execute("SELECT value FROM meta WHERE key='bindings_version'").fetchone()
                if row is not None:
                    try: return int(row[0])
                    except (TypeError,ValueError): return None
            if 'native_conversations' not in tables: return 0
            return 0 if conn.execute('SELECT COUNT(*) FROM native_conversations').fetchone()[0]==0 else None
    except (sqlite3.Error,OSError):
        return None


def prior_call(owner,profile,session,principal):
    """Old calls are login evidence only; their absent native home is never filled by a read."""
    database=home()/'plugin-data'/'beacon'/'mobile.sqlite'
    if not database.is_file() or any(p.is_symlink() or getattr(p,'is_junction',lambda:False)()
                                     for p in (database,*database.parents)): return None
    with sqlite3.connect(database.resolve().as_uri()+'?mode=ro',uri=True,factory=_Connection) as conn:
        conn.row_factory=sqlite3.Row
        columns={r[1] for r in conn.execute('PRAGMA table_info(calls)')}
        if not {'id','owner','profile','conversation','principal','created'}<=columns: return None
        scope=(owner,profile,session,principal)
        metadata=[name for name in ('native_home','native_execution') if name in columns]
        if metadata and conn.execute('SELECT 1 FROM calls WHERE owner=? AND profile=? AND conversation=? AND principal=? AND ('+
                ' OR '.join("COALESCE("+name+",'')!=''" for name in metadata)+') LIMIT 1',scope).fetchone(): return None
        row=conn.execute('SELECT id,owner,profile,conversation,principal,created FROM calls WHERE owner=? AND profile=? AND conversation=? AND principal=? ORDER BY created DESC,rowid DESC LIMIT 1',scope).fetchone()
        return dict(row) if row else None


def prior_calls(owner,profile,sessions,principal):
    """``prior_call`` for a whole page: the chats whose old call carried no native home, one read.

    Same two probes as ``prior_call`` (a metadata stamp on any call disqualifies it) and the same newest-row pick, so
    a page that finds nothing here knows no chat on it can reach the prior-call provenance rule.
    """
    wanted=[sid for sid in dict.fromkeys(sessions) if isinstance(sid,str) and sid]
    if not wanted: return {}
    database=home()/'plugin-data'/'beacon'/'mobile.sqlite'
    if not database.is_file() or any(p.is_symlink() or getattr(p,'is_junction',lambda:False)()
                                     for p in (database,*database.parents)): return {}
    found={}
    with sqlite3.connect(database.resolve().as_uri()+'?mode=ro',uri=True,factory=_Connection) as conn:
        conn.row_factory=sqlite3.Row
        columns={r[1] for r in conn.execute('PRAGMA table_info(calls)')}
        if not {'id','owner','profile','conversation','principal','created'}<=columns: return {}
        metadata=[name for name in ('native_home','native_execution') if name in columns]
        for start in range(0,len(wanted),200):
            chunk=wanted[start:start+200]
            marks=','.join('?'*len(chunk))
            stamped=set()
            if metadata:
                for row in conn.execute('SELECT DISTINCT conversation FROM calls WHERE owner=? AND profile=? AND principal=? AND conversation IN ('+marks+') AND ('+
                                        ' OR '.join("COALESCE("+name+",'')!=''" for name in metadata)+')',(owner,profile,principal,*chunk)):
                    stamped.add(row['conversation'])
            for row in conn.execute('SELECT id,owner,profile,conversation,principal,created FROM calls WHERE owner=? AND profile=? AND principal=? AND conversation IN ('+marks+') ORDER BY created DESC,rowid DESC',
                                    (owner,profile,principal,*chunk)):
                if row['conversation'] not in stamped: found.setdefault(row['conversation'],dict(row))
    return found


def confirm_remote_admission(value):
    names=('admission_id','owner','provider','profile','home','session','request','principal','epoch','wire_digest','payload_digest')
    if set(value) not in (set(names),set(names)|{'execution'}): raise ValueError('Invalid admission binding')
    value={**value,'execution':value.get('execution') or value['principal']}
    names+=('execution',)
    if set(value)!=set(names) or type(value['epoch']) is not int or value['epoch']<=0:
        raise ValueError('Invalid admission binding')
    if any(not isinstance(value[name],str) or not value[name] or len(value[name])>4096 for name in names if name!='epoch'):
        raise ValueError('Invalid admission binding')
    if any(not re.fullmatch(r'[0-9a-f]{64}',value[name]) for name in ('home','wire_digest','payload_digest')):
        raise ValueError('Invalid admission binding')
    now=time.time()
    with LOCK,connect() as conn:
        conn.execute('BEGIN IMMEDIATE')
        native=sys.modules.get('beacon_native')
        for row in conn.execute('SELECT * FROM remote_admissions WHERE expires<=?',(now,)).fetchall():
            if native is not None and native.remote_admission_active(dict(row)) is False:
                conn.execute('DELETE FROM remote_admissions WHERE admission_id=?',(row['admission_id'],))
        old=conn.execute('SELECT * FROM remote_admissions WHERE admission_id=?',(value['admission_id'],)).fetchone()
        if old:
            if any((old[name] or old['principal'] if name=='execution' else old[name])!=value[name] for name in names if name!='wire_digest'): return False
            conn.execute('UPDATE remote_admissions SET wire_digest=?,execution=?,confirmed=?,expires=? WHERE admission_id=?',
                         (value['wire_digest'],value['execution'],now,now+4*3600,value['admission_id']))
            return True  # Only a newly matched original-submit response can refresh this exact input.
        if conn.execute('SELECT COUNT(*) FROM remote_admissions').fetchone()[0]>=512: return False
        conn.execute('INSERT INTO remote_admissions('+','.join(names)+',confirmed,expires) VALUES('+','.join('?' for _ in names)+',?,?)',
                     (*[value[name] for name in names],now,now+4*3600))
    return True


def remote_admission(admission_id):
    with connect() as conn:
        row=conn.execute('SELECT * FROM remote_admissions WHERE admission_id=?',(admission_id,)).fetchone()
    value=dict(row) if row else None
    if value and value['expires']<=time.time():
        native=sys.modules.get('beacon_native')
        if native is None or native.remote_admission_active(value) is not True: return None
    return value


def start_remote_admission(admission_id,epoch,generation):
    if type(epoch) is not int or type(generation) is not int or epoch<=0 or generation<=0: return False
    with LOCK,connect() as conn:
        conn.execute('BEGIN IMMEDIATE')
        row=conn.execute('SELECT epoch,generation FROM remote_admissions WHERE admission_id=?',(admission_id,)).fetchone()
        if not row or row['generation']!=0 and (row['epoch']!=epoch or row['generation']!=generation): return False
        conn.execute('UPDATE remote_admissions SET epoch=?,generation=? WHERE admission_id=?',(epoch,generation,admission_id))
    return True

def status(row):
    return {'call_id':row['id'],'conversation_id':row['conversation'],'profile':row['profile'],'closed':bool(row['closed']),'recording_status':'disabled','transcript_status':row['status'],**json.loads(row['receipt']),'audio_available':False}

# The call-start stages the phone reports, in order: a failed call names the one that did not finish.
CALL_STAGES = ('grant_sent','grant_ok','context_sent','context_ok','provider_open','provider_setup_ok','mic_streaming','first_model_audio')
DIAGNOSTIC_STAGES = ('capture_started','capture_stopped','playout_started','playout_stopped','capture_error','playout_error','media_timeout','timestamp_overlap_corrected','transport_started','transport_open','audio_ready','transport_timeout','voice_connecting','context_ready','token_ready','token_error','provider_key_ready','provider_ready','provider_error','voice_error','provider_setup_sent','provider_setup_failed','network_sample')+CALL_STAGES
EVENT_TYPES = {'transcript','interruption','capture_started','capture_stopped','playout_started','playout_stopped','upload_gap','state','media_diagnostic','job_link','visual_state','tool_receipt'}
NETWORK_FLAGS = ('vpn','vpn_validated','wifi','cellular')
NETWORK_FIELDS = {*NETWORK_FLAGS,'changes'}

def check_network_stage(row, envelope=()):
    if row.get('stage') != 'network_sample':
        if NETWORK_FIELDS.intersection(row): raise ValueError('Unexpected network sample')
        return
    if set(row) - (NETWORK_FIELDS | {'stage','elapsed_ms'} | set(envelope)): raise ValueError('Invalid network sample')
    if any(type(row.get(flag)) is not bool for flag in NETWORK_FLAGS): raise ValueError('Invalid network sample')
    changes = row.get('changes')
    if type(changes) is not int or not 0 <= changes <= 1000000: raise ValueError('Invalid network change count')
    finite(row.get('elapsed_ms'))

def events(call_id,owner,body):
    rows=body.get('events')
    if not isinstance(rows,list) or not 1<=len(rows)<=64: raise ValueError('Invalid event batch')
    clean=[]
    for item in rows:
        if not isinstance(item,dict) or item.get('type') not in EVENT_TYPES: raise ValueError('Unsupported event')
        row={k:item[k] for k in ('event_id','display_event_id','turn_id','type','role','text','final','interrupted','at_ms','stream','sequence','state','stage','elapsed_ms','count','total_corrected_ms','source','frames_sent','request_id','tool_name','status','error_code','provider','attempt','close_code','cause_class','failed_stage','warm','vpn','vpn_validated','wifi','cellular','changes') if k in item}
        ident(row.get('event_id')); ident(row.get('turn_id','none')); finite(row.get('at_ms'))
        transport={'provider','attempt','close_code','cause_class','failed_stage','warm'}&set(row)
        if transport:
            # A tool receipt may name what lost the call's link (LINK-121); the other transport fields stay a media diagnostic's.
            if row['type']!='media_diagnostic' and not (row['type']=='tool_receipt' and transport=={'cause_class'}):
                raise ValueError('Unexpected transport diagnostic')
            if 'provider' in row and row['provider'] not in ('gemini','grok','openai'): raise ValueError('Invalid diagnostic provider')
            if 'attempt' in row and (type(row['attempt']) is not int or not 0<=row['attempt']<=10): raise ValueError('Invalid diagnostic attempt')
            if 'close_code' in row and (type(row['close_code']) is not int or not 0<=row['close_code']<=4999): raise ValueError('Invalid diagnostic close code')
            if 'cause_class' in row and row['cause_class'] not in CAUSE_CLASSES: raise ValueError('Invalid diagnostic cause')
            if 'failed_stage' in row and row['failed_stage'] not in CALL_STAGES: raise ValueError('Invalid diagnostic stage')
            if 'warm' in row and type(row['warm']) is not bool: raise ValueError('Invalid diagnostic flag')
        if 'role' in row and row['role'] not in ('user','assistant'): raise ValueError('Invalid role')
        if 'text' in row and (row['type']!='transcript' or not isinstance(row['text'],str) or len(row['text'])>8192): raise ValueError('Invalid transcript')
        for k in ('final','interrupted'):
            if k in row and type(row[k]) is not bool: raise ValueError('Invalid event flag')
        if row['type']=='transcript' and ('role' not in row or 'text' not in row): raise ValueError('Transcript needs role and text')
        if 'display_event_id' in row:
            display_id=row['display_event_id'];prefix=call_id+':'+row.get('role','')+':'
            if row['type']!='transcript' or not isinstance(display_id,str) or len(display_id)>256 or not display_id.startswith(prefix):
                raise ValueError('Invalid transcript display identity')
            ident(display_id[len(prefix):])
        if 'stream' in row and row['stream'] not in ('user','assistant'): raise ValueError('Invalid stream')
        if 'sequence' in row and (type(row['sequence']) is not int or not 0<=row['sequence']<72000): raise ValueError('Invalid sequence')
        if row['type']=='visual_state':
            if row.get('source') not in ('camera','screen') or row.get('state') not in ('off','starting','sharing','failed'): raise ValueError('Invalid visual state')
            if type(row.get('frames_sent')) is not int or not 0<=row['frames_sent']<=72000: raise ValueError('Invalid visual frame count')
        elif any(k in row for k in ('source','frames_sent')): raise ValueError('Unexpected visual evidence')
        elif 'state' in row and row['state'] not in ('speaking','listening','thinking','away','muted','held'): raise ValueError('Invalid state')
        if row['type']=='tool_receipt':
            ident(row.get('request_id'))
            if not isinstance(row.get('tool_name'),str) or not 1<=len(row['tool_name'])<=200: raise ValueError('Invalid tool name')
            if row.get('status') not in ('ready','running','needs_approval','transferred','completed','failed','denied','expired','uncertain','cancelled','unavailable','not_sent','submission_unconfirmed'): raise ValueError('Invalid tool receipt status')
        elif any(k in row for k in ('request_id','tool_name','status')): raise ValueError('Unexpected tool evidence')
        if 'stage' in row and row['stage'] not in DIAGNOSTIC_STAGES: raise ValueError('Invalid stage')
        if row.get('stage') == 'network_sample' and row['type'] != 'media_diagnostic':
            raise ValueError('Invalid network sample')
        check_network_stage(row, ('type','event_id','turn_id','at_ms'))
        if 'error_code' in row:
            codes=DIAGNOSTIC_CODES
            if row['type']=='tool_receipt': codes+='|tool_http_failure|admission_rejected|memory_lookup_busy|memory_lookup_timeout|memory_lookup_failed|hermes_updating|tool_unknown|tool_changed|invalid_arguments|tool_error|capacity|not_started|outcome_unknown|deadline|phone_in_use'
            if row['type'] not in ('tool_receipt','media_diagnostic') or not isinstance(row['error_code'],str) or not re.fullmatch(codes,row['error_code']): raise ValueError('Invalid diagnostic code')
        if 'elapsed_ms' in row: finite(row['elapsed_ms'])
        for field,limit in (('count',1000000),('total_corrected_ms',9007199254740991)):
            if field in row and (row['type']!='media_diagnostic' or row.get('stage')!='timestamp_overlap_corrected' or type(row[field]) is not int or not 0<=row[field]<=limit): raise ValueError('Invalid clock diagnostic aggregate')
        raw=json.dumps(row,ensure_ascii=False,sort_keys=True,separators=(',',':'))
        clean.append((row['event_id'],hashlib.sha256(raw.encode()).hexdigest(),raw))
    with LOCK,connect() as conn:
        owned(conn,call_id,owner,writable=True)
        # One lookup for the batch's own ids (not one per event); the cap needs only the stored count.
        known={r[0]:r[1] for r in conn.execute('SELECT event_id,digest FROM timeline WHERE call_id=? AND event_id IN (%s)'%','.join('?'*len(clean)),(call_id,*(r[0] for r in clean)))}
        stored=conn.execute('SELECT COUNT(*) FROM timeline WHERE call_id=?',(call_id,)).fetchone()[0]
        if stored+len({r[0] for r in clean}-known.keys())>20000: raise ValueError('Timeline limit exceeded')
        for eid,digest,raw in clean:
            if known.setdefault(eid,digest)!=digest: raise ValueError('Conflicting duplicate event')
        conn.executemany('INSERT OR IGNORE INTO timeline VALUES(?,?,?,?)',[(call_id,eid,digest,raw) for eid,digest,raw in clean])
    return {'stored':True,'count':len(clean),'recording_status':'disabled','transcript_status':'syncing'}

# Call-start diagnostics (CALLS-CONTRACT.md section 5): the stages of a start the phone could not report through a call,
# sent later in one batch. Only these fields exist; text, audio, tool data, Hermes addresses and tokens have no field to travel in.
CALL_START_STAGES = DIAGNOSTIC_STAGES+('reach_failed',)
CALL_START_SHOWN = ('hermes_unreachable','hermes_no_answer','voice_no_answer','mic_failed','sign_in_expired','start_failed')
CALL_START_TRIGGERS = ('tap','side_button','callback_answer','overlay')
CAUSE_CLASSES = ('ssl_handshake','ssl_peer','ssl_protocol','ssl_transport','socket_timeout','dns','connect','eof','io','other')
DIAGNOSTIC_CODES = r'http_[45][0-9]{2}|timeout|dns|tls|network|invalid_response'
CALL_DIAGNOSTICS_PER_OWNER = 500
CALL_DIAGNOSTICS_SECONDS = 14*86400

def _start_row(item):
    fields={'client_event_id','call_id','tapped_at','provider','trigger','app_version','call_contract','outcome','failed_stage','shown','stages'}
    if not isinstance(item,dict) or set(item)-fields or not {'client_event_id','tapped_at','provider','trigger','outcome','stages'}<=set(item):
        raise ValueError('Invalid diagnostics row')
    if not isinstance(item['client_event_id'],str) or not re.fullmatch(r'[0-9A-Fa-f-]{8,64}',item['client_event_id']): raise ValueError('Invalid diagnostics id')
    if item.get('call_id') is not None: ident(item['call_id'])
    if type(item['tapped_at']) is not int or not 0<item['tapped_at']<10**13: raise ValueError('Invalid tap time')
    if item['provider'] not in ('gemini','grok','openai'): raise ValueError('Invalid diagnostics provider')
    if item['trigger'] not in CALL_START_TRIGGERS: raise ValueError('Invalid diagnostics trigger')
    if item['outcome'] not in ('connected','failed','cancelled'): raise ValueError('Invalid diagnostics outcome')
    if 'app_version' in item and (not isinstance(item['app_version'],str) or not re.fullmatch(r'[0-9A-Za-z.+-]{1,32}',item['app_version'])): raise ValueError('Invalid app version')
    if 'call_contract' in item and (type(item['call_contract']) is not int or not 0<=item['call_contract']<=99): raise ValueError('Invalid call contract')
    if item.get('failed_stage') is not None and item['failed_stage'] not in CALL_START_STAGES: raise ValueError('Invalid failed stage')
    if item.get('shown') is not None and item['shown'] not in CALL_START_SHOWN: raise ValueError('Invalid failure line')
    stages=item['stages']
    if not isinstance(stages,list) or len(stages)>32: raise ValueError('Invalid diagnostics stages')
    for stage in stages:
        if not isinstance(stage,dict) or set(stage)-({'stage','elapsed_ms','error_code','cause_class'}|NETWORK_FIELDS) or not {'stage','elapsed_ms'}<=set(stage):
            raise ValueError('Invalid diagnostics stage')
        if stage['stage'] not in CALL_START_STAGES: raise ValueError('Invalid diagnostics stage')
        finite(stage['elapsed_ms'])
        check_network_stage(stage)
        if 'error_code' in stage and (not isinstance(stage['error_code'],str) or not re.fullmatch(DIAGNOSTIC_CODES,stage['error_code'])): raise ValueError('Invalid diagnostic code')
        if 'cause_class' in stage and stage['cause_class'] not in CAUSE_CLASSES: raise ValueError('Invalid diagnostic cause')
    return item

def store_call_diagnostics(owner,device,body):
    """Stores each row once (by its client_event_id); keeps the newest CALL_DIAGNOSTICS_PER_OWNER for 14 days."""
    rows=body.get('diagnostics') if isinstance(body,dict) and set(body)=={'diagnostics'} else None
    if not isinstance(rows,list) or not 1<=len(rows)<=20: raise ValueError('Send 1 to 20 diagnostics rows')
    clean=[_start_row(item) for item in rows]
    now=time.time()
    with LOCK,connect() as conn:
        conn.executemany('INSERT OR IGNORE INTO call_diagnostics(owner,client_event_id,device,received,payload) VALUES(?,?,?,?,?)',
                         [(owner,row['client_event_id'],device or '',now,json.dumps(row,ensure_ascii=False,sort_keys=True,separators=(',',':'))) for row in clean])
        conn.execute('DELETE FROM call_diagnostics WHERE owner=? AND (received<? OR rowid NOT IN (SELECT rowid FROM call_diagnostics WHERE owner=? ORDER BY received DESC,rowid DESC LIMIT ?))',
                     (owner,now-CALL_DIAGNOSTICS_SECONDS,owner,CALL_DIAGNOSTICS_PER_OWNER))
    return {'stored':len(clean)}

def finalize(call_id,owner,body):
    incomplete=body.get('incomplete',False)
    if type(incomplete) is not bool: raise ValueError('Invalid transcript completeness flag')
    failed=body.get('failed',False)
    if type(failed) is not bool: raise ValueError('Invalid call failure flag')
    with call_lock(call_id), LOCK, connect() as conn:
        call=owned(conn,call_id,owner)
        prior=json.loads(call['receipt'])
        failed=failed or prior.get('failed') is True or call['status']=='failed'
        incomplete=incomplete or prior.get('incomplete') is True
        # A saved receipt is terminal: a replayed or retried finalize reports it and never rewrites its verdict.
        if call['closed'] and prior.get('transcript_available'):
            return status(call)
        rows=[json.loads(r[0]) for r in conn.execute('SELECT payload FROM timeline WHERE call_id=?',(call_id,))]
        groups={}
        for row in rows:
            if row['type']=='transcript':
                display_id=row.get('display_event_id') or call_id+':'+row['role']+':'+str(row.get('turn_id') or 'none')
                groups.setdefault(display_id,[]).append(row)
        receipt={'audio_available':False,'transcript_available':True,
                 'transcript_events':sum(r['type']=='transcript' and bool(r.get('final')) for r in rows),
                 'unfinalized_transcripts':sum(not any(r.get('final') for r in group) for group in groups.values())}
        receipt['incomplete']=incomplete or any(r['type']=='upload_gap' for r in rows)
        receipt['complete']=not receipt['unfinalized_transcripts'] and not receipt['incomplete']
        receipt['failed']=failed
        state='failed' if call['status']=='failed' else 'saved' if receipt['complete'] else 'partial'
        ended=time.time()
        conn.execute('UPDATE calls SET status=?,closed=1,ended=COALESCE(ended,?),receipt=? WHERE id=?',(state,ended,json.dumps(receipt),call_id))
        call.update(status=state,closed=1,ended=call['ended'] or ended,receipt=json.dumps(receipt))
        return status(call)

def invitation(owner,profile,conversation,reason=None,*,deduplicate=False,conn=None,principal=''):
    from contextlib import nullcontext
    nid=uuid.uuid4().hex
    reason=str(reason or '')[:240]
    # Producer markers and enqueue must share the supplied connection's transaction.
    with LOCK,(connect() if conn is None else nullcontext(conn)) as conn:
        prune_notices(conn)
        if deduplicate:
            # Same chat only: another chat's ringing call carries another reason.
            existing=conn.execute("SELECT id FROM notices WHERE owner=? AND profile=? AND conversation=? AND principal=? AND kind='incoming_call' AND state='pending' AND expires>? ORDER BY created,rowid LIMIT 1",
                                  (owner,profile,ident(conversation),principal,time.time())).fetchone()
            if existing: return existing['id']
            existing=conn.execute('SELECT id FROM deferred WHERE owner=? AND profile=? AND conversation=? AND principal=? ORDER BY created,rowid LIMIT 1',
                                  (owner,profile,ident(conversation),principal)).fetchone()
            if existing: return existing['id']
        active=active_calls(conn,owner)
        if active:
            if conn.execute('SELECT COUNT(*) FROM deferred').fetchone()[0]>=256: raise RuntimeError('Deferred callback capacity reached')
            conn.execute('INSERT INTO deferred(id,owner,profile,conversation,created,reason,principal) VALUES(?,?,?,?,?,?,?)',(nid,owner,profile,ident(conversation),time.time(),reason,principal))
            return nid
        if conn.execute('SELECT COUNT(*) FROM notices').fetchone()[0]>=10000: raise RuntimeError('Notification outbox capacity reached')
        conn.execute('INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,reason,principal) VALUES(?,?,?,?,?,?,?,?,?)',(nid,owner,profile,'incoming_call',ident(conversation),time.time(),time.time()+120,reason,principal))
    return nid


# Phone access. A Hermes tool call becomes a request the owner's phone approves; the phone claims it once, runs it and posts the result.
PHONE_REQUEST_SECONDS=120
PHONE_OPEN_LIMIT=8
PHONE_PER_MINUTE=20
PHONE_KEEP_SECONDS=3600
# Past this age no tool is still waiting for a request's answer, so whatever text the request held is dropped.
PHONE_SETTLE_SECONDS=300
PHONE_RESULT_BYTES=16384
PHONE_STATE_BYTES=2048

def phone_state_put(owner,device,state):
    """A linked phone's own report of what it lets Hermes use; only that phone's latest report counts."""
    if not isinstance(owner,str) or not owner or not isinstance(device,str) or not DEVICE_ID.fullmatch(device) or not isinstance(state,dict):
        raise ValueError('Invalid phone state')
    raw=json.dumps(state,separators=(',',':'),sort_keys=True)
    if len(raw)>PHONE_STATE_BYTES: raise ValueError('Invalid phone state')
    with LOCK,connect() as conn:
        conn.execute('INSERT OR REPLACE INTO phone_state(owner,device,updated,state) VALUES(?,?,?,?)',(owner,device,time.time(),raw))
        # A removed phone's report leaves with it.
        conn.execute('DELETE FROM phone_state WHERE owner=? AND device NOT IN (SELECT id FROM beacon_devices WHERE owner=? AND removed=0)',(owner,owner))

def phone_state(owner):
    """What the owner's linked phones allow Hermes to use: any phone with access on counts; reads ask first unless every such phone says not to."""
    with connect() as conn:
        rows=conn.execute('SELECT s.state FROM phone_state s JOIN beacon_devices d ON d.id=s.device AND d.owner=s.owner AND d.removed=0 WHERE s.owner=?',(owner,)).fetchall()
    access=False;ask=False;tools=set()
    for row in rows:
        try: value=json.loads(row[0])
        except (TypeError,ValueError): continue
        if not isinstance(value,dict) or value.get('hermes_access') is not True: continue
        access=True;ask=ask or value.get('ask_reads') is not False
        if isinstance(value.get('tools'),list): tools.update(name for name in value['tools'] if isinstance(name,str))
    return {'hermes_access':access,'ask_reads':ask if access else True,'tools':tools if access else set()}

def _phone_expire(conn,now):
    """Settles what nobody can answer any more and drops its private text (calendar notes, message bodies, contact answers), so the
    text never outlives the request even when the tool that waited for it has gone."""
    conn.execute("UPDATE phone_requests SET status='expired',args='{}',result='' WHERE (status='pending' AND expires<=?) OR (status='approved' AND created<?)",
                 (now,now-PHONE_SETTLE_SECONDS))
    conn.execute("UPDATE phone_requests SET args='{}',result='' WHERE status IN ('done','denied','expired') AND created<? AND (args!='{}' OR result!='')",
                 (now-PHONE_SETTLE_SECONDS,))
    conn.execute('DELETE FROM phone_requests WHERE created<?',(now-PHONE_KEEP_SECONDS,))

def phone_requests_sweep():
    """The dashboard watcher's pass, so a request is cleaned up even when no phone asks about the queue."""
    with LOCK,connect() as conn: _phone_expire(conn,time.time())

def phone_request_create(owner,profile,session,tool,args):
    """Queues one tool call for the phone and raises its notice (same id), which reaches the phone like any other. Returns the id."""
    raw=json.dumps(args,separators=(',',':'),sort_keys=True)
    if not isinstance(tool,str) or not ID.fullmatch(tool) or len(raw)>8192: raise ValueError('Invalid phone request')
    request_id=uuid.uuid4().hex;now=time.time()
    with LOCK,connect() as conn:
        _phone_expire(conn,now)
        if conn.execute("SELECT COUNT(*) FROM phone_requests WHERE owner=? AND profile=? AND status IN ('pending','approved') AND expires>?",(owner,profile,now)).fetchone()[0]>=PHONE_OPEN_LIMIT:
            raise RuntimeError('Too many phone requests are waiting')
        # A runaway agent cannot bury the owner in cards: denied and expired requests count too.
        if conn.execute('SELECT COUNT(*) FROM phone_requests WHERE owner=? AND profile=? AND created>?',(owner,profile,now-60)).fetchone()[0]>=PHONE_PER_MINUTE:
            raise RuntimeError('Too many phone requests')
        if conn.execute('SELECT COUNT(*) FROM notices').fetchone()[0]>=10000: raise RuntimeError('Notification outbox capacity reached')
        conn.execute('INSERT INTO phone_requests(id,owner,profile,session,tool,args,created,expires) VALUES(?,?,?,?,?,?,?,?)',
                     (request_id,owner,profile,str(session or '')[:256],tool,raw,now,now+PHONE_REQUEST_SECONDS))
        conn.execute('INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,?,?,?,?,?,?)',
                     (request_id,owner,profile,'phone_request','phone-'+request_id,now,now+PHONE_REQUEST_SECONDS))
    return request_id

def _phone_allows(conn,owner,device):
    """The tools this one phone reported it lets Hermes use; none for a phone that reported access off or nothing."""
    row=conn.execute('SELECT s.state FROM phone_state s JOIN beacon_devices d ON d.id=s.device AND d.owner=s.owner AND d.removed=0 WHERE s.owner=? AND s.device=?',(owner,device)).fetchone()
    try: value=json.loads(row[0]) if row else {}
    except (TypeError,ValueError): value={}
    if not isinstance(value,dict) or value.get('hermes_access') is not True or not isinstance(value.get('tools'),list): return set()
    return {name for name in value['tools'] if isinstance(name,str)}

def phone_requests_open(owner,profile,device):
    """The requests this phone may still decide on this profile: only those for tools this phone reported it allows, so a phone
    that has them off never answers (or takes) a request meant for the owner's other phone."""
    now=time.time()
    with LOCK,connect() as conn:
        _phone_expire(conn,now)
        allowed=_phone_allows(conn,owner,device)
        rows=conn.execute("SELECT id,tool,args,created,expires FROM phone_requests WHERE owner=? AND profile=? AND status='pending' AND expires>? ORDER BY created,rowid LIMIT ?",
                          (owner,profile,now,PHONE_OPEN_LIMIT)).fetchall()
        shown=[]
        for r in rows:
            if r['tool'] not in allowed: continue
            try:
                args=json.loads(r['args'])
                json.dumps(args,ensure_ascii=False).encode('utf-8')  # what the reply will do: half an emoji cannot be sent
            except (ValueError,RecursionError):
                # A request that cannot be shown is over: one bad row never fails the list for the others.
                _phone_withdraw(conn,owner,profile,r['id'])
                continue
            shown.append({'id':r['id'],'tool':r['tool'],'args':args,'created_at':int(r['created']),'expires_at':int(r['expires']),
                          'expires_in_seconds':max(0,int(r['expires']-now))})
    return shown

def phone_request_decide(owner,profile,request_id,approved,device):
    """The phone's tap: approving claims the request for that phone (once), denying ends it. An expired, settled or foreign request changes nothing."""
    now=time.time()
    with LOCK,connect() as conn:
        _phone_expire(conn,now)
        row=conn.execute('SELECT status,tool FROM phone_requests WHERE id=? AND owner=? AND profile=?',(ident(request_id),owner,profile)).fetchone()
        # A phone that has not reported the tool as allowed never sees the request, so it cannot take it either.
        if not row or row['tool'] not in _phone_allows(conn,owner,device): raise LookupError('Phone request not found')
        if row['status']=='expired': raise ValueError('expired')
        if approved: changed=conn.execute("UPDATE phone_requests SET status='approved',device=? WHERE id=? AND status='pending'",(device,request_id)).rowcount
        else: changed=conn.execute("UPDATE phone_requests SET status='denied',device=?,args='{}' WHERE id=? AND status='pending'",(device,request_id)).rowcount
        if not changed: raise ValueError('settled')
        conn.execute("UPDATE notices SET state='answered' WHERE id=? AND owner=? AND profile=?",(request_id,owner,profile))

def phone_request_finish(owner,profile,request_id,device,result):
    """The result of a request this phone claimed; recorded once, even when it lands after the tool stopped waiting."""
    raw=json.dumps(result,separators=(',',':'))
    if not isinstance(result,dict) or len(raw)>PHONE_RESULT_BYTES: raise ValueError('Invalid phone result')
    with LOCK,connect() as conn:
        changed=conn.execute("UPDATE phone_requests SET status='done',result=?,args='{}' WHERE id=? AND owner=? AND profile=? AND status='approved' AND device=?",
                             (raw,ident(request_id),owner,profile,device)).rowcount
        if not changed:
            if not conn.execute('SELECT 1 FROM phone_requests WHERE id=? AND owner=? AND profile=?',(request_id,owner,profile)).fetchone():
                raise LookupError('Phone request not found')
            raise ValueError('settled')

def phone_request_get(owner,profile,request_id):
    """{'status','result'} of one request; a pending one past its time reads as expired. None when it is not this owner's."""
    with connect() as conn:
        row=conn.execute('SELECT status,result,expires FROM phone_requests WHERE id=? AND owner=? AND profile=?',(ident(request_id),owner,profile)).fetchone()
    if not row: return None
    status='expired' if row['status']=='pending' and row['expires']<=time.time() else row['status']
    return {'status':status,'result':json.loads(row['result']) if row['result'] else None}

def _phone_withdraw(conn,owner,profile,request_id):
    row=conn.execute('SELECT status FROM phone_requests WHERE id=? AND owner=? AND profile=?',(request_id,owner,profile)).fetchone()
    if not row: return None
    if row['status'] in ('pending','approved'):
        conn.execute("UPDATE phone_requests SET status='expired',args='{}',result='' WHERE id=?",(request_id,))
        conn.execute("UPDATE notices SET state='expired' WHERE id=? AND owner=? AND profile=? AND state='pending'",(request_id,owner,profile))
    return row['status']

def phone_request_withdraw(owner,profile,request_id):
    """The tool stopped waiting. A request still open ends, so the phone never shows, runs or reports it late; what its status was
    is returned ('pending', 'approved', 'done', 'denied', 'expired', or None when it is not this owner's)."""
    with LOCK,connect() as conn: return _phone_withdraw(conn,owner,profile,ident(request_id))

def phone_request_scrub(owner,profile,request_id):
    """The tool has what it needed or gave up: the arguments and the phone's answer (calendar text, contact numbers) are not kept,
    and a request still open ends here, so a late tap cannot run it."""
    with LOCK,connect() as conn:
        _phone_withdraw(conn,owner,profile,ident(request_id))
        conn.execute("UPDATE phone_requests SET args='{}',result='' WHERE id=? AND owner=? AND profile=?",(request_id,owner,profile))


def reference_key():
    with LOCK,connect() as conn:
        row=conn.execute("SELECT value FROM meta WHERE key='reference_key'").fetchone()
        if row: key=bytes(row[0])
        else:
            key=os.urandom(32);conn.execute("INSERT INTO meta VALUES('reference_key',?)",(key,))

    return key

def refs(owner,profile,conversation=None,key=None):
    if key is None: key=reference_key()
    def digest(value): return hmac.new(key,value.encode(),hashlib.sha256).hexdigest()
    result={'source_ref':digest('source:'+owner+':'+profile)}
    if conversation: result['conversation_ref']=digest('conversation:'+owner+':'+profile+':'+conversation)
    return result


def voice_history(owner,profile,stored,limit=200,text_budget=1024*1024,call_id=None,principal=None):
    # One call's own transcript (the memory hand-over) may be read up to 2000 events; a call is admitted for four hours at most.
    limit=max(1,min(int(limit),2000 if call_id else 200));remaining=max(1,min(int(text_budget),1024*1024))
    output=[];truncated=False
    identity="COALESCE(json_extract(payload,'$.display_event_id'),call_id||':'||json_extract(payload,'$.role')||':'||COALESCE(json_extract(payload,'$.turn_id'),'none'))"
    with connect() as conn:
        # Keep metadata and rowid payload reads in one WAL snapshot while retention can delete/reuse rows.
        conn.execute('BEGIN')
        calls=conn.execute("SELECT id,created FROM calls c WHERE owner=? AND profile=? AND conversation=? AND (? IS NULL OR id=?) AND (? IS NULL OR principal=?) AND EXISTS(SELECT 1 FROM timeline t WHERE t.call_id=c.id AND json_extract(t.payload,'$.type')='transcript') ORDER BY created DESC,rowid DESC LIMIT ?",(owner,profile,stored,call_id,call_id,principal,principal,limit+1)).fetchall()
        for call_index,call in enumerate(calls):
            # Item updates retain their original turn/time, even when a late correction arrives in a new turn.
            # Rank metadata only; fetch bounded selected payloads by rowid instead of rescanning every item.
            groups=conn.execute(f"""WITH versions AS (
                SELECT rowid AS version_row,json_extract(payload,'$.role') AS role,{identity} AS display_id,
                    FIRST_VALUE(json_extract(payload,'$.turn_id')) OVER original AS turn,
                    FIRST_VALUE(json_extract(payload,'$.at_ms')) OVER original AS first_at,
                    FIRST_VALUE(rowid) OVER original AS first_ordinal,
                    ROW_NUMBER() OVER (PARTITION BY {identity} ORDER BY
                        CASE WHEN json_extract(payload,'$.final')=1 THEN 1 ELSE 0 END DESC,
                        json_extract(payload,'$.at_ms') DESC,rowid DESC) AS latest
                FROM timeline WHERE call_id=? AND json_extract(payload,'$.type')='transcript'
                WINDOW original AS (PARTITION BY {identity} ORDER BY json_extract(payload,'$.at_ms'),rowid)
            ) SELECT role,turn,display_id,first_at,first_ordinal,version_row FROM versions WHERE latest=1
                ORDER BY CASE WHEN CAST(turn AS TEXT)!='' AND CAST(turn AS TEXT) NOT GLOB '*[^0-9]*'
                    THEN CAST(turn AS INTEGER) ELSE first_at END DESC,
                    CASE role WHEN 'user' THEN 0 ELSE 1 END,first_at DESC,first_ordinal DESC,display_id DESC LIMIT ?""",(call['id'],limit+1)).fetchall()
            numeric_turns=bool(groups) and all(str(group['turn'] or '').isdigit() for group in groups)
            role_order=lambda group: 0 if group['role']=='user' else 1
            # Payloads come 32 at a time and the interrupted turns once per call, not one query per group.
            payloads={};interrupted_turns=None
            for position,group in enumerate(groups):
                if len(output)>=limit: truncated=True;break
                if group['version_row'] not in payloads:
                    chunk=[g['version_row'] for g in groups[position:position+32]]
                    payloads.update(conn.execute('SELECT rowid,payload FROM timeline WHERE rowid IN (%s)'%','.join('?'*len(chunk)),chunk).fetchall())
                event=json.loads(payloads.pop(group['version_row']))
                is_final=bool(event.get('final'));text=event['text']+('' if is_final else ' [unfinalized transcript]')
                encoded=text.encode('utf-8')
                if len(encoded)>remaining:
                    truncated=True
                    marker=' [unfinalized transcript]' if not is_final else ''
                    marker_bytes=marker.encode('utf-8')
                    if remaining<len(marker_bytes): break
                    text=encoded[:remaining-len(marker_bytes)].decode('utf-8',errors='ignore')+marker
                if not text and remaining<=0: truncated=True;break
                remaining-=len(text.encode('utf-8'))
                interrupted=bool(event.get('interrupted'))
                if group['role']=='assistant' and not interrupted:
                    if interrupted_turns is None:
                        interrupted_turns={r[0] for r in conn.execute("SELECT DISTINCT json_extract(payload,'$.turn_id') FROM timeline WHERE call_id=? AND json_extract(payload,'$.type')='interruption'",(call['id'],))}
                    interrupted=group['turn'] in interrupted_turns
                turn_order=int(group['turn']) if numeric_turns else group['first_at'] or 0
                output.append({'call_id':call['id'],'event_id':group['display_id'],'session_id':stored,'turn_id':str(group['turn'] or ''),'role':group['role'],'text':text,'final':is_final,'interrupted':interrupted,'at_ms':event['at_ms'],'created_at':call['created']+(group['first_at'] or 0)/1000,'_order':(call['created'],0 if numeric_turns else 1,turn_order,role_order(group),group['first_at'] or 0,group['first_ordinal'],group['display_id'],call['id'])})
                if remaining<=0: truncated=True;break
            if len(output)>=limit or remaining<=0:
                if call_index+1<len(calls): truncated=True
                break
    output.sort(key=lambda row:row['_order'])
    for row in output: row.pop('_order',None)
    return {'session_id':stored,'profile':profile,'events':output,'truncated':truncated}
