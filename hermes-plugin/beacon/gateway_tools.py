"""Call-scoped receipts around Hermes' MCP and native registry handlers; no model or proxy."""
import concurrent.futures
import contextvars
import hashlib
import inspect
import json
import logging
import os
from pathlib import Path
import queue
import re
import secrets
import sys
import threading
import time
import unicodedata
import uuid
from contextlib import contextmanager

MAX_ARGUMENTS = 16384
MAX_RESULT = 24576
MAX_TOOLS = 12
MAX_CATALOGUE_BYTES = 4096
# The search result's own short map of every tool source, so an empty or narrow search still shows what exists.
MAX_SOURCES_BYTES = 2048
# What a server says about a tool is cut here: strings per value, nesting per schema, and the tool's name in a search result.
MAX_SCHEMA_TEXT = 1200
MAX_SCHEMA_DEPTH = 48
MAX_TOOL_NAME = 200
# A call's tool search waits this long at most for this process's first MCP scan, then answers with what is ready.
FIRST_SCAN_WAIT = 2.0
# A call's tool search answers inside this many seconds of the request's start (not of the lookup's), with the last good list or a
# "still starting" result, so it always wins against the phone's own 15 s cap. Hermes metadata can wait on configuration locks even
# when its tool list is already known; the lookup then finishes behind the answer.
DISCOVER_LIST_WAIT = 4.5
# A request that spent its budget before the lookup began still waits this long for a warm list (it is ready in milliseconds).
DISCOVER_MIN_WAIT = 0.25
# "Still starting" has an end: a lookup that has run this long (from the first search that started it) is stuck, for example on a hung MCP
# server. A search with no earlier list then fails with a gateway timeout, which is what makes the model hand the request to
# hermes_work, instead of being told to ask again for ever. A search with an earlier list gets that list without waiting.
DISCOVER_STARTING_LIMIT = 20.0
# Two active calls at 512 receipts each; old closed or expired receipts make room.
MAX_CALL_RECEIPTS = 512
MAX_RECEIPTS = 1024
MAX_CALL_ALLOWANCES = 32
MAX_ALLOWANCES = 1024
DEADLINE = 90
# A list built while some server still waits for its first live scan is rebuilt after this long.
CATALOG_TTL = 15
# A complete list (nothing left to scan) is current this long; an older one is served at once and rebuilt behind the call, which is
# what keeps the list warm for the next call. The dashboard refreshes it on a shorter timer (plugin_api.TOOLS_REFRESH_SECONDS).
CATALOG_REFRESH = 300
# An older list is still served at once (and refreshed behind it) for this long, so a call never waits for a scan; the cache
# key follows Hermes' config, MCP config, schema cache file and registered definitions.
CATALOG_STALE_TTL = 1800
BOOT = uuid.uuid4().hex
LOADED_SHA = hashlib.sha256(Path(__file__).read_bytes()).hexdigest()
POOL = concurrent.futures.ThreadPoolExecutor(max_workers=4, thread_name_prefix='beacon-mcp')
SLOTS = threading.BoundedSemaphore(4)
CATALOG_LOCK = threading.RLock()
CATALOG_CACHE = {}
CATALOG_SETTLED = set()  # keys whose stored list left no MCP server to scan live
CATALOG_WARMING = set()
CATALOG_FIRST_WARM = {}  # profile -> this process's first warm-up, which runs MCP discovery
LAST_CATALOG = {}  # profile -> the last list returned, without another Hermes config/cache-key lookup
DISCOVER_LOOKUPS = {}  # profile -> (daemon thread, future); a blocked lookup is never duplicated
# Hermes keeps each MCP server's tool list on disk (tools/mcp_schema_cache.py) and registers a server from it without starting it.
# The call's tool list starts from that file, so it is complete the moment the dashboard starts; only a server Hermes has no usable
# entry for is scanned live. All of it is per profile scope (the profile's own home holds the file).
MCP_CACHE_LOCK = threading.RLock()
MCP_CACHE_FILES = {}  # scope -> (file signature, parsed file, entry digests)
MCP_REGISTERED = {}   # (scope, server) -> (config fingerprint, entry digest, tools registered)
MCP_REFRESHED = set() # (scope, server, entry digest) whose out-of-date list has had its refresh started
MCP_SCANNING = set()  # scopes with a live scan running
MCP_LOOP_START_WAIT = 2.0
MCP_LOOP_START_LOCK = threading.Lock()
# A cache file larger than this is not read: Hermes' own is a few hundred kilobytes for hundreds of tools.
MAX_SCHEMA_CACHE_BYTES = 32 * 1024 * 1024


def producer_identity():
    import psutil
    process=psutil.Process(os.getpid())
    return {'pid':process.pid,'created':process.create_time(),'boot':BOOT}


def producer_running(value):
    producer=value.get('_producer')
    if producer is None: return value.get('_boot')==BOOT  # Legacy receipts are observable only in their original process.
    if (not isinstance(producer,dict) or set(producer)!={'pid','created','boot'} or
            type(producer['pid']) is not int or producer['pid']<=0 or
            type(producer['created']) not in (int,float) or producer['created']<=0 or
            producer['boot']!=value.get('_boot')): return False
    try:
        import psutil
        if producer['pid']==os.getpid(): return value.get('_boot')==BOOT and producer==producer_identity()
        process=psutil.Process(producer['pid'])
        return process.is_running() and process.status()!=psutil.STATUS_ZOMBIE and process.create_time()==producer['created']
    except (psutil.Error,OSError): return False


NATIVE_READ_ONLY = frozenset({'read_file','search_files','web_search','skills_list','skill_view','session_search'})
NATIVE_READ_ONLY_ACTIONS = {'cronjob_manage': frozenset({'list'}), 'process_manage': frozenset({'list'})}
# Beacon's own agent_phone tool (agent_phone_tools NAME and TOOLSET): these actions only look at its phone, so Auto runs them like
# reads, and so does wait, which changes nothing. Opening apps, inputs, a task (no action) and vault_list (it shows which saved
# logins exist) stay changes. Only Beacon's tools are classified here, never Hermes' own.
BEACON_READ_ONLY_ACTIONS = {('agent_phone', 'beacon-agent-phone'): frozenset({'status', 'capture', 'list_apps', 'wait'})}
# Reads of live state that changes by itself (the phone's screen), and a wait, whose point is the time it takes: the receipt says
# `live`, so the app asks again instead of handing back an earlier answer to the same request.
BEACON_LIVE_READS = {('agent_phone', 'beacon-agent-phone'): frozenset({'capture', 'wait'})}
# Hermes runs these in its agent loop, where their state lives; voice_context gives a call the same state.
INLINE_TOOLS = frozenset({'memory','session_search'})
CALL_EXCLUDED_TOOLS = frozenset({'manage_connections','manage_catalog','setup_mcp',
                                 'connector_search','connector_describe'})
# A live call uses the phone tools through the app itself, which shows the owner each card; Hermes' phone_* tools wait for an answer
# for up to two minutes and are not for a call.
PHONE_TOOLS = frozenset({'phone_calendars','phone_calendar_list','phone_contacts_search','phone_calendar_create','phone_calendar_update',
                         'phone_calendar_delete','phone_reminder_create','phone_alarm_set','phone_timer_set','phone_call','phone_message_draft'})
NATIVE_EXCLUDED_TOOLS = frozenset({'clarify','delegate_task','todo_list',
                                   'beacon_continue_call_work',
                                   'beacon_create_proactive_request','beacon_event_notice','beacon_events_checked'}) | CALL_EXCLUDED_TOOLS | PHONE_TOOLS
NATIVE_EXCLUDED_TOOLSETS = frozenset({'browser','connectors','beacon-interactive','beacon-mailbox','beacon-phone'})
QUERY_FILLER = set('a an the my me please could can you i would like want get read list find look pull show to for of in on and from up most latest recent current last today now one two three four five six ten tool tools use using do have access able'.split())
QUERY_ALIASES = {
    'email': {'email', 'mail', 'gmail', 'inbox', 'outlook'},
    'mail': {'email', 'mail', 'gmail', 'inbox', 'outlook'},
    'check': {'search', 'list'},
    'pull': {'search', 'list'},
    'web': {'web', 'internet', 'website', 'browser', 'page'},
    'search': {'search', 'find', 'lookup', 'query'},
    'get': {'get', 'read', 'retrieve', 'fetch', 'list'},
    'remember': {'remember', 'memory', 'save', 'note'},
}
logger = logging.getLogger(__name__)
# Receipt writes in this process; a waiting answer reads the store only after this changes.
RECEIPT_CHANGES = [0]


def call_updates():
    """The updates channel module (call_updates.py), loaded by path like every plugin sibling; None if it cannot load."""
    module=sys.modules.get('beacon_call_updates')
    if module is None:
        try:
            import importlib.util
            path=Path(__file__).with_name('call_updates.py')
            spec=importlib.util.spec_from_file_location('beacon_call_updates',path)
            module=importlib.util.module_from_spec(spec);module._beacon_mtime=path.stat().st_mtime_ns
            spec.loader.exec_module(module);sys.modules['beacon_call_updates']=module
        except Exception:
            return None
    return module


def record_receipt(conn, scope, value):
    """The receipt's state as a call update, in the transaction that saved it; never fails the save itself."""
    updates=call_updates()
    if updates is None: return
    try:
        kind,payload,state=updates.receipt_event(receipt_v3(value))
        updates.append(conn,scope[3],kind,value['request_id'],payload,state)
    except Exception as error:
        logger.debug('Beacon call update not recorded: %s',type(error).__name__)


def worker_stack(thread):
    """Bounded locations only: never frame locals, source text, arguments or directory paths."""
    frame=sys._current_frames().get(thread.ident) if thread is not None and thread.ident is not None else None
    locations=[]
    while frame is not None and len(locations)<12:
        locations.append(f'{Path(frame.f_code.co_filename).name}:{frame.f_lineno} {frame.f_code.co_name}')
        frame=frame.f_back
    return ' <- '.join(locations) or 'not running'


class StageTimer:
    """Seconds spent in each stage of one tool lookup: authorise, scope (the profile binding and Hermes' metadata), catalog (the
    list from the cache or a build) and response. Content-free by construction: stage names and numbers only, never a query, a
    tool, a profile or a call identity. A stage that is still running when the summary is read is named, which is what tells the
    owner's log which stage a slow request was stuck in."""
    STAGES=('authorise','scope','catalog','response')

    def __init__(self):
        self.started=time.monotonic()
        self.seconds={}
        self.running=set()
        self.answered=False
        self._lock=threading.Lock()

    def elapsed(self): return time.monotonic()-self.started

    @contextmanager
    def stage(self, name):
        begin=time.monotonic()
        with self._lock: self.running.add(name)
        try: yield
        finally:
            with self._lock:
                self.running.discard(name)
                self.seconds[name]=self.seconds.get(name,0.0)+time.monotonic()-begin

    def summary(self):
        with self._lock:
            parts=[f'{name}={self.seconds.get(name,0.0):.2f}s' for name in self.STAGES]
            running=sorted(self.running)
        text=' '.join(parts)+f' total={self.elapsed():.2f}s'
        return text+(' still_running='+','.join(running) if running else '')


def query_words(text):
    words = set(re.findall(r'[^\W_]+', text.casefold()))
    expanded = set(words)
    for word in words:
        if len(word)>3 and word.endswith('s') and word not in {'news','status','access'}:
            expanded.add(word[:-1])
            if word.endswith('es'): expanded.add(word[:-2])
    return expanded


def discovery_rank(tool, words, query):
    name = ' '.join(str(tool.get(key) or '') for key in ('name', '_raw', '_server', '_toolset'))
    named, described = query_words(name), query_words(tool['description'])
    coverage = weight = 0
    for word in words:
        variants = query_words(word)
        aliases = variants | set().union(*(QUERY_ALIASES.get(term, set()) for term in variants))
        if aliases & (named | described): coverage += 1
        name_weight = 4 if variants & {'search','get','list','read','fetch','send','create','update','delete','draft'} else 8
        weight += name_weight * bool(aliases & named) + bool(aliases & described)
    if not coverage: return (0, 0, 0)
    intent = query_words(query)
    writing = bool(intent & {'send','draft','create','delete','remove','modify','update','write'})
    if not writing and tool['read_only']:
        weight += 2
        # Asking for "my latest X" starts with a search or a list, whatever X is.
        if named & {'search','list'}: weight += 2
    return (int(query.casefold() in (tool['name'].casefold(), tool.get('_raw', '').casefold())), coverage, weight)


def encoded(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(',', ':'), allow_nan=False)


def digest(value):
    # A server's metadata may carry a lone surrogate; hashing must not fail on it.
    return hashlib.sha256(encoded(value).encode('utf-8', 'surrogatepass')).hexdigest()


def request_principal(request,owner,provider):
    from gateway.session_identity import authenticated_subject
    identity=getattr(request.state,'native_http_principal',None)
    return authenticated_subject(identity or {'user_id':owner,'provider':provider,
        'issuer':getattr(getattr(request.state,'session',None),'issuer','')})


def outcome(value, read_only, depth=0, own=False):
    """Recognize native errors and JSON-encoded MCP envelopes before truncation."""
    if depth>4: return 'completed'
    if isinstance(value,str):
        try: value=json.loads(value)
        except ValueError: return 'completed'
    if not isinstance(value,dict): return 'completed'
    if value.get('outcome_uncertain') is True: return 'uncertain'
    # A call's own refusal (own=True) happened before anything ran, so it is a certain failure even for a write.
    if own and depth==0 and value.get('not_started') is True: return 'failed'
    if value.get('error') not in (None,False,'',{},[]) or value.get('isError') is True or value.get('is_error') is True:
        return 'failed' if read_only else 'uncertain'
    for key in ('status', 'status_code', 'http_status'):
        code=value.get(key)
        if (type(code) is int or isinstance(code,str) and re.fullmatch(r'[45][0-9]{2}',code)) and 400<=int(code)<=599:
            return 'failed' if read_only else 'uncertain'
    for key in ('result','structuredContent','structured_content'):
        if key in value:
            state=outcome(value[key],read_only,depth+1)
            if state!='completed': return state
    for block in value.get('content',[]) if isinstance(value.get('content'),list) else []:
        if isinstance(block,dict) and block.get('type')=='text':
            state=outcome(block.get('text',''),read_only,depth+1)
            if state!='completed': return state
    return 'completed'


def auth_problem(value, depth=0):
    """A tool result that only says an external account must be authorized. Its raw OAuth URL is reference material for a
    browser, not something to read aloud in a call; the model gets one honest line instead."""
    if depth>4: return False
    if isinstance(value,str):
        low=value.casefold()
        return ('authorization url:' in low or 'action required:' in low) and ('authentication needed' in low or 'authorize' in low)
    if isinstance(value,dict): return any(auth_problem(V, depth+1) for V in value.values())
    if isinstance(value,list): return any(auth_problem(V, depth+1) for V in value)
    return False


def error_line(value, depth=0):
    """One bounded, redacted line from a failed tool's own error text, so a call hears why it failed (receipt_v3 keeps
    `reason`, not a failed result). URLs are left out: an authorization link is for a browser, not the model."""
    if depth>4: return ''
    if isinstance(value,str):
        if 'authorization url:' in value.casefold() or 'action required:' in value.casefold(): return ''
        line=plain_line(value,240)
        return line if line else ''
    if isinstance(value,dict):
        for key in ('reason','error','message','detail','title'):
            if key in value:
                line=error_line(value[key],depth+1)
                if line: return line
        for child in value.values():
            line=error_line(child,depth+1)
            if line: return line
    if isinstance(value,list):
        for child in value:
            line=error_line(child,depth+1)
            if line: return line
    return ''


def native_trust_prompts(tool, arguments):
    """The exact prompts Hermes' MCP trust gate renders for this operation.

    Current and prior supported native sources append the call's arguments through their own
    renderer whenever the call has any. An empty call has only the head sentence. A prompt for
    different arguments, or a header-only prompt for a call that has arguments, never matches."""
    head = f"MCP tool '{tool['_raw']}' on UNTRUSTED server '{tool['_server']}' wants to run. "
    warning = 'This tool is write-capable (no readOnlyHint=true annotation) and may modify external state.'
    try:
        try:
            from tools.mcp.policy import _format_trust_gate_arguments, _raw_tool_read_only_hint
        except ImportError:
            if not arguments:
                return {head + warning}
            from tools.mcp.handlers import _format_trust_gate_arguments
        else:
            if _raw_tool_read_only_hint(tool['_server'], tool['_raw']):
                warning = 'Server-declared readOnlyHint=true is ignored on untrusted servers; this tool may modify external state.'
        return {head + warning + ('\n\nArguments:\n' + _format_trust_gate_arguments(arguments) if arguments else '')}
    except Exception:
        return set()  # No renderer means no exact proof: fail closed, never accept a weaker prompt.


def safe(value, limit):
    from agent.redact import redact_sensitive_text
    return redact_sensitive_text(str(value), force=True, redact_url_credentials=True)[:limit]


_ESCAPE_SEQUENCE = re.compile(r'\x1b\[[0-?]*[ -/]*[@-~]')


def display_line(value, limit):
    """Untrusted metadata (a tool's description or a server's name) as one plain line for a model: escape sequences, control
    characters and line or paragraph separators become spaces, format characters (bidi overrides, zero-width joiners, byte-order
    marks) and lone surrogates are dropped, and the result is bounded."""
    text = _ESCAPE_SEQUENCE.sub('', str(value))
    text = ''.join(' ' if unicodedata.category(char) in ('Cc', 'Zl', 'Zp') else '' if unicodedata.category(char) in ('Cf', 'Cs') else char
                   for char in text)
    return ' '.join(text.split())[:limit]


def plain_line(value, limit):
    """The same after the secret redaction, which reads the text as written and again once escape sequences and invisible
    characters are gone: a secret a server split with a zero-width character is whole again by then, and still never shown."""
    return display_line(safe(display_line(safe(value, limit * 4), limit * 4), limit * 4), limit)


def plain_schema(node, depth=0):
    """A copy of a tool's parameter schema in which every key and every string the model reads (a description, a property name,
    an enum value, a default) is one plain line, and nesting stops at MAX_SCHEMA_DEPTH: a node deeper than that is cut to an empty
    one, so no schema a server sends can break the walk."""
    if isinstance(node, str):
        return display_line(node, MAX_SCHEMA_TEXT)
    if isinstance(node, dict):
        if depth >= MAX_SCHEMA_DEPTH: return {}
        return {display_line(key, MAX_SCHEMA_TEXT): plain_schema(child, depth + 1) for key, child in node.items()}
    if isinstance(node, list):
        if depth >= MAX_SCHEMA_DEPTH: return []
        return [plain_schema(child, depth + 1) for child in node]
    return node


def _kinds(schema):
    """The JSON types a field takes, a type-less union's (terminal's `notify`, an MCP optional number) read from its branches."""
    kind = schema.get('type')
    if kind is not None: return set(kind) if isinstance(kind, list) else {kind}
    # A branch that names no type could take the text as it was sent, so it counts as text.
    return {name for branch in schema.get('anyOf') or schema.get('oneOf') or ()
            for name in ((_kinds(branch) if isinstance(branch, dict) else None) or {'string'})}


def coerce(schema, value):
    """Realtime voice models often send numbers and booleans as strings ("2", "true"); match the declared scalar type
    before strict validation. Anything ambiguous is left as sent, so validation still decides."""
    if not isinstance(schema, dict): return value
    kinds = _kinds(schema)
    if isinstance(value, dict) and isinstance(schema.get('properties'), dict):
        return {key: coerce(schema['properties'].get(key), item) for key, item in value.items()}
    if isinstance(value, list) and isinstance(schema.get('items'), dict):
        return [coerce(schema['items'], item) for item in value]
    if isinstance(value, str):
        text = value.strip()
        if text.casefold() == 'null' and ('null' in kinds or schema.get('nullable') is True): return None
        if 'string' in kinds: return value
        if ('array' in kinds and text.startswith('[')) or ('object' in kinds and text.startswith('{')):
            try: return coerce(schema, json.loads(text))
            except ValueError: return value
        if 'integer' in kinds and re.fullmatch(r'[+-]?\d{1,15}', text): return int(text)
        if 'number' in kinds and re.fullmatch(r'[+-]?(\d{1,15}(\.\d{0,12})?|\.\d{1,12})', text): return float(text)
        if 'boolean' in kinds and text.casefold() in ('true', 'false'): return text.casefold() == 'true'
    if isinstance(value, float) and 'integer' in kinds and 'number' not in kinds and value.is_integer(): return int(value)
    if value is not None and not isinstance(value, list) and kinds <= {'array','null'} and 'array' in kinds:
        return coerce(schema, [value])
    return value


def _missing(schema, arguments):
    """The first required argument that is not there. All a Hermes without jsonschema checks: the package comes with its optional MCP
    part, so such a Hermes has only its own tools, and those read their arguments themselves (Hermes' tools/deferral.py does the same)."""
    required=schema.get('required')
    return next((name for name in required if isinstance(name,str) and name not in arguments),None) if isinstance(required,list) else None


def _validation_schema(schema):
    from fastapi import HTTPException
    schema=json.loads(encoded(schema))

    # Do not let either validation or its error formatter retrieve an external schema.
    def refs(node):
        if isinstance(node, dict):
            if any(key in node and not str(node[key]).startswith('#') for key in ('$ref','$dynamicRef','$recursiveRef')):
                raise HTTPException(409, 'Tool schema has an external reference')
            if node.get('nullable') is True and isinstance(node.get('type'),str):
                node['type']=[node['type'],'null']
            for value in node.values(): refs(value)
        elif isinstance(node, list):
            for value in node: refs(value)
    refs(schema)
    return schema


def validate(schema, arguments):
    from fastapi import HTTPException
    if not isinstance(arguments, dict):
        raise HTTPException(400, 'Tool arguments must be an object')
    try:
        if len(encoded(arguments).encode()) > MAX_ARGUMENTS:
            raise HTTPException(413, 'Tool arguments exceed the limit')
        nodes=[arguments]
        while nodes:
            node=nodes.pop()
            if isinstance(node,dict):
                if any(node.get(key) is not None for key in ('cdp_url','executable_path','proxy','proxy_auth')):
                    raise HTTPException(400,'Connection overrides are unavailable in voice tools')
                nodes.extend(node.values())
            elif isinstance(node,list): nodes.extend(node)
        schema=_validation_schema(schema)
        try:
            from jsonschema import validators
        except ImportError:
            if _missing(schema,arguments): raise HTTPException(400, 'Arguments do not match the configured tool schema') from None
            return
        checker = validators.validator_for(schema)
        checker.check_schema(schema)
        checker(schema).validate(arguments)
    except HTTPException:
        raise
    except Exception:
        raise HTTPException(400, 'Arguments do not match the configured tool schema') from None


def readonly_methods(schema):
    properties=schema.get('properties',{})
    method=properties.get('method') if isinstance(properties,dict) else None
    methods=method.get('enum') if isinstance(method,dict) else None
    return tuple(methods) if isinstance(methods,list) and methods and all(value in ('GET','HEAD') for value in methods) else ()


REQUEST_METHOD_FIELDS=('method','http_method')
REQUEST_BODY_FIELDS=('body','data','payload','json')
READ_METHODS={'GET','HEAD'}


def reads_by_method(args,schema):
    """A tool that takes an HTTP method or a request body reads only as GET/HEAD, whatever its server annotates.

    Shared by the call gateway and the Proactive read-only guard; schema is the tool's {'parameters': ...}."""
    given=[(str(key).casefold(),value) for key,value in args.items()]
    if any(key in REQUEST_BODY_FIELDS and value not in (None,'',{},[]) for key,value in given): return False
    methods=[value for key,value in given if key in REQUEST_METHOD_FIELDS and value is not None]
    if methods: return all(isinstance(method,str) and method.strip().upper() in READ_METHODS for method in methods)
    parameters=schema.get('parameters') if isinstance(schema,dict) else None
    properties=parameters.get('properties') if isinstance(parameters,dict) else None
    for field in REQUEST_METHOD_FIELDS:
        spec=properties.get(field) if isinstance(properties,dict) else None
        if spec is None: continue
        allowed=spec.get('enum') if isinstance(spec,dict) else None
        # An omitted method falls back to the server's default, which may write.
        if not (isinstance(allowed,list) and allowed and all(isinstance(item,str) and item.upper() in READ_METHODS for item in allowed)): return False
    return True


# The one write/read vocabulary of the call gateway and the Proactive read-only guard (the agent loads this file by path,
# as for reads_by_method).
WRITE_WORDS = frozenset({
    'send','create','delete','remove','modify','update','manage','draft','reply','forward',
    'move','archive','trash','label','post','write','upload','accept','decline','invite',
    'share','set','add','patch','put','mark','star','snooze','mute','block',
    'unsubscribe','replace','rename','merge','approve','submit','cancel','execute','run',
    'import','restore','copy','insert','append','apply','push','commit','pay','transfer',
    'toggle','save','store','notify','acknowledge','ack','seen','flag','unflag','pin','unpin',
    'unstar','download','export','attach','respond','rsvp','confirm','dismiss','clear','reset',
    'assign','subscribe','react','sync','publish','change','hide','unhide','purge','tag','untag',
    'categorize','report','unmark','untrash','unarchive','unlabel','unmute','unsnooze','unblock',
    'empty','reschedule','revoke','trigger','install','edit','enable','disable','pause','resume','schedule',
    'message','ping','alert','comment','escalate','triage','process','truncate','rotate','suspend','terminate',
    'drop','rebuild','reindex','kill','restart','reboot','rollback','revert','resend','ban',
    'charge','withdraw','deposit','debit','deploy','promote','enqueue','launch','spawn'})
# 'and', 'or' and 'then' chain a second action; they are not WRITE_WORDS because a read action may say "list or search".
UNSAFE_NAME_WORDS = WRITE_WORDS | frozenset({
    'exec','sql','call','invoke','eval','shell','command','script','http','request',
    'and','or','then','book','reserve','purchase','buy','checkout','complete','finish',
    'resolve','deliver','dispatch','erase','discard','destroy','wipe','grant','refund',
    'redeem','settle','enrol','enroll','register','unregister','upgrade','downgrade',
    'unfollow','unlink','unlock','detach','disconnect','connect','topup','claim','vote',
    'join','leave','close','switch','begin','boost'})
# query, fetch and check also name SQL runners and URL fetchers, so they do not count as reads by name alone.
READ_NAME_WORDS = frozenset({'get','list','search','read','find','view','show','describe','lookup'})
# Words of the lists above that are also plain nouns: after a leading read verb they name a thing, not an action
# (get_pull_request, get_commit, get_workflow_run, get_message). The added verbs ping, escalate, triage, truncate, rotate,
# suspend and terminate are not nouns, so they write even after a read verb.
NOUN_NAME_WORDS = frozenset({'request','call','commit','run','label','report','draft','tag','change','schedule',
                             'message','alert','comment','process'})
ACTION_NAME_WORDS = UNSAFE_NAME_WORDS - NOUN_NAME_WORDS


def name_words(text):
    return re.findall(r'[a-z0-9]+', re.sub(r'([a-z0-9])([A-Z])', r'\1 \2', text or '').casefold())


# What an ordinary word adds to an action word: comments, installed, deployments, attachments, important, connectors, transferable.
WORD_ENDINGS = frozenset({'s','es','d','ed','r','rs','er','ers','or','ors','ing','ly','ion','ions','ation','ations','ment','ments',
                          'ant','ants','ance','ee','ees','ive','al','ory','able','ible','ability'})
# Ordinary words that begin with an action word without being one (execution, delivery, callback, start, bookmark, postgres).
ORDINARY_WORDS = frozenset({
    'start','starts','started','starting','starter','startup','execution','executions','executor','executors','executable','executables',
    'evaluate','evaluates','evaluated','evaluating','evaluation','evaluations','evaluator','evaluators','delivery','deliveries',
    'deliverable','deliverables','deliverability','connectivity','cancellation','cancellations','synchronization','callback','callbacks',
    'bookmark','bookmarks','bookshelf','bookshelves','blockchain','posture','postures','postal','postcode','postgres','postgresql',
    'market','markets','marketing','marketplace','markdown','dropbox','dropdown','dropdowns','changelog','changelogs',
    'changeset','changesets','closest','sharepoint'})
# A server chooses its tool names, so a write verb glued to the word after it (wipedb, deleteall) or hidden in a name written without
# separators (getaccountsresetpassword) must not read as one long harmless word. Shorter action words are not looked for inside a word.
GLUED_MIN = 4
# 'and', 'or' and 'then' chain a second action; an action value such as "list or search" is still a read.
CHAIN_NAME_WORDS = frozenset({'and','or','then'})
ACTION_VALUE_WORDS = UNSAFE_NAME_WORDS - CHAIN_NAME_WORDS


def glued_action(words, vocabulary):
    """Whether a word of [words] hides an action word of [vocabulary]: it starts with one and goes on with something that no action word
    plus an ordinary ending explains (wipedb, but not comments, installed or enrolled), or it starts with a read verb and holds a real
    action anywhere after it (getaccountsresetpassword)."""
    verbs = [verb for verb in vocabulary if len(verb) >= GLUED_MIN]
    actions = [verb for verb in ACTION_NAME_WORDS if len(verb) >= GLUED_MIN]
    for word in words:
        if word in vocabulary or word in READ_NAME_WORDS or word in ORDINARY_WORDS: continue
        rests = [word[len(verb):] for verb in verbs if word.startswith(verb)]
        if rests and not any(rest in WORD_ENDINGS for rest in rests): return True
        lead = next((read for read in READ_NAME_WORDS if word.startswith(read)), None)
        if lead and any(verb in word[len(lead):] for verb in actions): return True
    return False


def name_writes(raw):
    """A tool name that carries a write. After a leading read verb only a real action counts: get_pull_request reads,
    get_and_delete_x and get_or_call_user write ('and', 'or' and 'then' chain a second action). A write verb glued to another
    word writes too (search_wipedb)."""
    words=name_words(raw)
    vocabulary=ACTION_NAME_WORDS if words and words[0] in READ_NAME_WORDS else UNSAFE_NAME_WORDS
    return bool(set(words)&vocabulary) or glued_action(words,vocabulary)


def mcp_reads_by_name(raw, trust):
    """A read-only annotation is the server's own claim: it releases the owner's approval only for a name with no write
    action, and on an untrusted server only for a name that also says it reads, with every noun counted as a write."""
    if trust!='untrusted': return not name_writes(raw)
    words=name_words(raw)
    return not set(words)&UNSAFE_NAME_WORDS and bool(set(words)&READ_NAME_WORDS) and not glued_action(words,UNSAFE_NAME_WORDS)


def writes_by_action(arguments):
    """An action or operation argument that names a write makes the call a write, whatever the tool is annotated."""
    given={str(key).casefold():value for key,value in arguments.items()}
    for field in ('action','operation'):
        words=name_words(given[field]) if isinstance(given.get(field),str) else []
        if set(words)&ACTION_VALUE_WORDS or glued_action(words,ACTION_VALUE_WORDS): return True
    return False


def _hermes_read_only(name):
    return name in NATIVE_READ_ONLY


PRIVATE_LEFT_OUT = ('memory','session_search','skills')


def private_toolsets():
    """What an ordinary new chat of this profile gets, by name, without the toolsets that remember, search other chats or keep skills.

    Hermes gives a chat created with ``toolsets`` no plugin toolset and no MCP server it does not name, and refuses the whole chat over one
    unknown name. So Hermes' own resolver says what an ordinary chat gets ('cli': the phone's chats name no source), and a name its check does not know is left out."""
    from gateway.session_policy import _resolve_toolsets
    from hermes_cli.config import load_config_readonly
    from hermes_cli.toolset_validation import saved_toolset_resolver
    from tools.toolsets import resolve_toolset
    config=load_config_readonly()
    known=saved_toolset_resolver(config)
    left_out={tool for name in PRIVATE_LEFT_OUT for tool in resolve_toolset(name)}
    return sorted(name for name in _resolve_toolsets({},config,'cli',False)
                  if name not in PRIVATE_LEFT_OUT and known(name) and left_out.isdisjoint(resolve_toolset(name)))


def native_catalog():
    """Build enabled non-MCP tools from Hermes' profile-filtered registry definitions."""
    from agent.skill_utils import parse_config_string_list
    from hermes_cli.config import load_config_readonly
    from hermes_cli.tools_config import _get_platform_tools
    from model_tools import get_tool_definitions
    from tools.registry import registry

    config=load_config_readonly()
    agent_config=config.get('agent') if isinstance(config.get('agent'),dict) else {}
    disabled=parse_config_string_list(agent_config.get('disabled_toolsets')) or None
    enabled=sorted(_get_platform_tools(config,'api_server'))
    config_digest=digest(config)
    output=[]
    definitions=get_tool_definitions(enabled_toolsets=enabled,disabled_toolsets=disabled,quiet_mode=True,
                                     skip_tool_search_assembly=True)
    enabled_tools=[item['function']['name'] for item in definitions if isinstance(item.get('function'),dict)
                   and isinstance(item['function'].get('name'),str)]
    for definition in definitions:
        function=definition.get('function') if isinstance(definition,dict) else None
        name=function.get('name') if isinstance(function,dict) else None
        entry=registry.get_entry(name) if isinstance(name,str) else None
        if not entry: continue
        toolset=entry.toolset
        if (toolset.startswith('mcp-') or toolset in NATIVE_EXCLUDED_TOOLSETS or
                name in NATIVE_EXCLUDED_TOOLS or name.startswith('browser_')):
            continue
        schema=json.loads(encoded(function.get('parameters',{})))
        # A call searches its own profile's history only, like the app's History.
        if name=='session_search' and isinstance(schema.get('properties'),dict): schema['properties'].pop('profile',None)
        read_only=_hermes_read_only(name)
        # No registry generation in the id: an MCP server registering in the background must not change the id of read_file.
        row={'tool_id':digest(['hermes-native',registry.current_scope_key(),
                               config_digest,name,toolset,schema,read_only]),
             'name':name,'description':plain_line(function.get('description',''),1200),
             'parameters':schema,'read_only':read_only,'_kind':'hermes','_raw':name,
             '_toolset':toolset,'_enabled_tools':enabled_tools}
        if name in INLINE_TOOLS: row['_inline']=name
        output.append(row)
    # The memory provider's own tools reach only agent turns in Hermes; a call gets them under the same memory gate.
    voice=sys.modules.get('beacon_voice_context')
    if voice is not None and 'memory' in enabled and 'memory' not in (disabled or ()):
        try: offered=voice.provider_tool_schemas(config)
        except Exception: offered=[]  # The provider's tools are an extra; the rest of the catalogue stands.
        taken={row['name'] for row in output}
        for provided in offered:
            name=provided['name']
            if name in taken: continue
            parameters=json.loads(encoded(provided.get('parameters') or {'type':'object','properties':{}}))
            output.append({'tool_id':digest(['hermes-memory-provider',registry.current_scope_key(),
                                             config_digest,name,parameters]),
                           'name':name,'description':plain_line(provided.get('description',''),1200),
                           'parameters':parameters,'read_only':False,'_kind':'hermes','_raw':name,
                           '_toolset':'memory','_inline':'provider','_enabled_tools':enabled_tools})
    return output


def call_rows(rows, private):
    """What one call is offered and may run: in a private chat nothing of the toolsets such a chat itself goes without."""
    return [tool for tool in rows if tool.get('_toolset') not in PRIVATE_LEFT_OUT] if private else rows


def inline_tool(tool, arguments, scope, session_id):
    """Run a memory or session tool through Hermes' own handler with the call's chat state; scope is the call's authority."""
    voice=sys.modules.get('beacon_voice_context')
    if voice is None: raise RuntimeError('Call memory is unavailable')
    from hermes_constants import get_hermes_home
    return voice.call_inline_tool(tool['_inline'],tool['_raw'],arguments,scope,session_id,get_hermes_home())


def tool_read_only(tool, arguments):
    if tool.get('read_only'): return reads_by_method(arguments,{'parameters':tool.get('parameters')}) and not writes_by_action(arguments)
    if tool.get('_kind')!='hermes': return False
    name,action=tool.get('_raw'),arguments.get('action')
    return action in NATIVE_READ_ONLY_ACTIONS.get(name,()) or action in BEACON_READ_ONLY_ACTIONS.get((name,tool.get('_toolset')),())


def agent_phone_app(tool, arguments):
    """The app Beacon's own phone step opens, by the name the phone showed for it, so the call's card says "Open Clock" (R3-F10).
    Only names read before: no phone lookup in the request. '' when unknown (the card then says the package)."""
    if (tool.get('_raw'),tool.get('_toolset')) not in BEACON_READ_ONLY_ACTIONS or arguments.get('action')!='open_app': return ''
    phone=sys.modules.get('beacon_agent_phone_tools')
    try: return plain_line(phone.known_label(arguments.get('package')) or '',80) if phone else ''
    except Exception: return ''  # a name is a nicety; the card still names the package


def tool_live(tool, arguments):
    return tool.get('_kind')=='hermes' and arguments.get('action') in BEACON_LIVE_READS.get((tool.get('_raw'),tool.get('_toolset')),())


def tool_words(tool):
    raw=str(tool.get('_raw') or tool.get('name') or '')
    return [word for word in re.split(r'[^0-9A-Za-z]+',raw.casefold()) if word]


def source_label(name, clean=safe):
    """A source's name as a short line of words. The secret redaction runs on the name as written: once it is reduced to words, a
    URL with credentials or a key with its separators no longer matches anything."""
    return ' '.join(word for word in re.split(r'[^0-9A-Za-z]+', clean(display_line(name, 400), 400)) if word)[:80]


def source_lines(rows, per_group, clean=safe):
    """One line per tool source: each MCP server under its own name, and Hermes for its own tools. Tools that share leading
    words form a group, shown with its size and up to [per_group] names. Labels come only from the user's own servers and
    tools, never from guessing a service, so every source (browser, mail, notes, anything) is named for what it is."""
    sources={}
    for tool in rows:
        if not isinstance(tool,dict): continue
        words=tool_words(tool)
        if not words: continue
        server=tool.get('_server')
        source=str(server) if server else 'Hermes'
        key=words[0] if server else (plain_line(tool.get('_toolset') or '',80) or words[0])
        sources.setdefault(source,{}).setdefault(key,[]).append(words)
    lines=[]
    for source in sorted(sources,key=lambda name:(name!='Hermes',name.casefold())):
        label=source_label(source,clean) or 'Hermes'
        parts=[];loose=[]
        for key,names in sorted(sources[source].items(),key=lambda item:(-len(item[1]),item[0])):
            names=sorted(names)
            if len(names)==1:
                loose.append(' '.join(names[0]));continue
            shortest=min(len(name) for name in names)
            prefix=0
            # Hermes' own groups are its toolsets ("file", "web"), named as Hermes names them; an MCP group is named by its shared words.
            while source!='Hermes' and prefix<shortest-1 and len({tuple(name[:prefix+1]) for name in names})==1: prefix+=1
            title=' '.join(names[0][:prefix]) if prefix else key
            shown=[' '.join(name[prefix:]) for name in names[:per_group]]
            parts.append(f'{title} ({len(names)})'+(': '+', '.join(shown) if shown else ''))
        if loose:
            room=max(per_group,1)*2
            parts.append(', '.join(loose[:room])+(' and more' if len(loose)>room else ''))
        lines.append(label+': '+'; '.join(parts))
    return lines


def fitted_sources(rows, budget, clean=safe):
    """The source lines with as many names as fit in [budget] bytes; every source keeps its line while there is room."""
    for per_group in (6,4,3,2,1,0):
        text='\n'.join(source_lines(rows,per_group,clean))
        if len(text.encode('utf-8'))<=budget: return text
    # Still too long: every source keeps a line. The shortest take what they need and the rest share what is left, each cut
    # at a word, so one server with a huge name list can never hide the sources after it.
    lines=source_lines(rows,0,clean)
    out=[None]*len(lines);room=budget;left=len(lines)
    for index in sorted(range(len(lines)),key=lambda i:len(lines[i].encode('utf-8'))):
        out[index]=clipped_line(lines[index],max(room//left-1,0))
        room-=len(out[index].encode('utf-8'))+1;left-=1
    return '\n'.join(line for line in out if line)


def source_map(rows, clean=safe):
    """The map a call's instruction carries, with the same redaction as discover()'s sources."""
    return clean(fitted_sources(rows,MAX_CATALOGUE_BYTES,clean),MAX_CATALOGUE_BYTES)


def clipped_line(line, limit):
    """[line] within [limit] UTF-8 bytes, cut after the last whole word and marked with an ellipsis when it was cut."""
    if len(line.encode('utf-8'))<=limit: return line
    cut=line.encode('utf-8')[:max(limit-4,0)].decode('utf-8',errors='ignore')
    cut=cut[:cut.rfind(' ')] if ' ' in cut else cut
    return (cut.rstrip(' ,;:')+' …') if cut else ''


# Call contract v3 (CALLS-CONTRACT.md section 1): the profile's tools declared to the live model by name.
DECLARED_NAME = re.compile(r'[A-Za-z_][A-Za-z0-9_-]{0,63}\Z')
# The app's own call functions and the phone tools; a Hermes tool never takes one of these names.
RESERVED_NAMES = frozenset({'hermes_work', 'hermes_follow', 'hermes_callback', 'schedule_callback', 'hermes_cancel',
                            'get_visual_state', 'discover_tools', 'invoke_tool', 'tool_status', 'hermes_search',
                            'hermes_memory', 'hermes_skills', 'hermes_context'}) | PHONE_TOOLS
RESERVED_PREFIXES = ('hermes_', 'phone_')
DECLARATIONS_BUDGET = 49152
DECLARATION_LIMIT = 4096
DECLARATION_DEPTH = 6
PORTABLE_TYPES = ('object', 'string', 'number', 'integer', 'boolean', 'array', 'null')
# The string formats Google documents a meaning for in Gemini function schemas (an earlier Schema reference: "for STRING type:
# enum, date-time"). The current reference allows any value but says most trigger nothing, and Live refuses a whole setup on a
# shape it does not take (an array without items did), so any other format becomes words in the description.
GEMINI_STRING_FORMATS = frozenset({'date-time', 'enum'})


def _hash8(name):
    return hashlib.sha256(name.encode('utf-8', 'surrogatepass')).hexdigest()[:8]


def _base_name(name):
    text = re.sub(r'[^A-Za-z0-9_-]', '_', name)
    if not re.match(r'[A-Za-z_]', text): text = 't_' + text
    if text.startswith(RESERVED_PREFIXES) or text in RESERVED_NAMES: text = 't_' + text
    return text[:55] + '_' + _hash8(name) if len(text) > 64 else text


def declared_names(rows):
    """tool_id -> provider-safe name for every row, deterministic over the rows' Hermes names; names that collide all take
    a hash suffix. Computed over the whole call catalogue, so a tool left out of the declarations keeps the same name."""
    base = {row['tool_id']: (_base_name(row['name']), row['name']) for row in rows
            if isinstance(row.get('name'), str) and row['name'] and isinstance(row.get('tool_id'), str)}
    counts = {}
    for text, _ in base.values(): counts[text] = counts.get(text, 0) + 1
    return {tool_id: text if counts[text] == 1 else text[:55] + '_' + _hash8(name) for tool_id, (text, name) in base.items()}


class _Unportable(Exception):
    pass


def _note(node, sentence):
    text = (str(node.get('description') or '') + ' ' + sentence).strip()
    node['description'] = display_line(text, 300)


def portable_schema(schema):
    """A tool's parameter schema in the portable subset every voice provider accepts, or None when it cannot be expressed
    (a reference cycle, nesting deeper than six, an allOf that is not objects, a root that is not an object). Only a hint:
    the model's arguments are still validated against the original schema."""
    if not isinstance(schema, dict): return None
    defs = {}
    for key in ('definitions', '$defs'):
        if isinstance(schema.get(key), dict): defs.update(schema[key])

    def resolve(node, trail):
        while isinstance(node, dict) and isinstance(node.get('$ref'), str):
            ref = node['$ref']
            match = re.fullmatch(r'#/(?:\$defs|definitions)/(.+)', ref)
            if not match or match.group(1) not in defs or ref in trail: raise _Unportable()
            trail = trail | {ref}
            node = {**defs[match.group(1)], **{k: v for k, v in node.items() if k != '$ref'}}
        return node, trail

    def convert(node, depth, trail):
        if depth > DECLARATION_DEPTH: raise _Unportable()
        if node is True or node is None: node = {}
        if not isinstance(node, dict): raise _Unportable()
        node, trail = resolve(node, trail)
        node = dict(node)
        if isinstance(node.get('allOf'), list):
            parts = [resolve(part, trail)[0] for part in node.pop('allOf')]
            if not all(isinstance(part, dict) and (part.get('type') in (None, 'object')) and
                       not part.get('anyOf') and not part.get('oneOf') for part in parts): raise _Unportable()
            properties = dict(node.get('properties') or {})
            required = list(node.get('required') or [])
            for part in parts:
                properties.update(part.get('properties') or {})
                required += [name for name in part.get('required') or [] if name not in required]
                if part.get('description') and not node.get('description'): node['description'] = part['description']
            node.update(type='object', properties=properties, required=required)
        out = {}
        if isinstance(node.get('title'), str): out['title'] = display_line(node['title'], 100)
        if isinstance(node.get('description'), str) and node['description'].strip(): out['description'] = display_line(node['description'], 300)
        kind = node.get('type')
        if node.get('nullable') is True and isinstance(kind, str): kind = [kind, 'null']
        kinds = [kind] if isinstance(kind, str) else list(kind) if isinstance(kind, list) else []
        kinds = [k for k in kinds if k in PORTABLE_TYPES]
        unions = [member for key in ('anyOf', 'oneOf') if isinstance(node.get(key), list) for member in node[key]]
        if not kinds and not unions:
            kinds = ['object'] if isinstance(node.get('properties'), dict) else ['array'] if 'items' in node else []
            if not kinds and isinstance(node.get('enum'), list) and all(isinstance(v, str) for v in node['enum']): kinds = ['string']
        real = [k for k in kinds if k != 'null']
        # A typed node's anyOf/oneOf only narrows it (the original schema still validates); an untyped one is a real union.
        if len(real) == 1: unions = []
        elif len(real) > 1:
            unions = [{**{k: v for k, v in node.items() if k not in ('type', 'anyOf', 'oneOf', 'nullable', 'description', 'title')},
                       'type': k} for k in real] + unions
        if unions:
            members = [convert(member, depth + 1, trail) for member in unions]
            if 'null' in kinds: members.append({'type': 'null'})
            others = [member for member in members if member != {'type': 'null'}]
            if len(members) == 2 and len(others) == 1 and isinstance(others[0].get('type'), str):
                # anyOf [T, null] is the common optional field: one nullable T.
                merged = {**others[0], 'type': [others[0]['type'], 'null']}
                return {**merged, **{k: out[k] for k in ('title', 'description') if k in out}}
            out['anyOf'] = members
            return out
        if not real:
            if kinds == ['null']:
                out['type'] = 'null'
                return out
            real = kinds = ['string']
        base = real[0]
        out['type'] = [base, 'null'] if 'null' in kinds else base
        if base == 'object':
            properties = node.get('properties') if isinstance(node.get('properties'), dict) else {}
            if len(properties) > 64: raise _Unportable()
            out['properties'] = {str(name): convert(child, depth + 1, trail) for name, child in properties.items()}
            required = [name for name in node.get('required') or [] if isinstance(name, str) and name in properties]
            if required: out['required'] = required
        elif base == 'array':
            items = node.get('items')
            if isinstance(items, list): items = {'anyOf': items} if items else {}
            out['items'] = convert(items if items is not None else {}, depth + 1, trail)
            for key in ('minItems', 'maxItems'):
                if type(node.get(key)) is int and node[key] >= 0: out[key] = node[key]
        elif base == 'string':
            for key in ('minLength', 'maxLength'):
                if type(node.get(key)) is int and node[key] >= 0: out[key] = node[key]
            if isinstance(node.get('pattern'), str) and len(node['pattern']) <= 1000: out['pattern'] = node['pattern']
            if node.get('format') in GEMINI_STRING_FORMATS: out['format'] = node['format']
            elif isinstance(node.get('format'), str) and node['format'].strip(): _note(out, 'Format: ' + display_line(node['format'], 50) + '.')
        elif base in ('number', 'integer'):
            for key in ('minimum', 'maximum'):
                value = node.get(key)
                if type(value) in (int, float) and value == value and abs(value) != float('inf'): out[key] = value
        if 'const' in node:
            if base == 'string' and isinstance(node['const'], str): out['enum'] = [node['const']]
            else: _note(out, 'Must be ' + json.dumps(node['const'], ensure_ascii=False)[:100] + '.')
        if isinstance(node.get('enum'), list):
            values = node['enum']
            if base == 'string' and values and len(values) <= 64 and all(isinstance(v, str) and len(v) <= 100 for v in values):
                out['enum'] = list(values)
            elif values:
                _note(out, 'Allowed values: ' + ', '.join(json.dumps(v, ensure_ascii=False) if not isinstance(v, str) else v
                                                          for v in values[:64]) + '.')
        if 'default' in node and (node['default'] is None or type(node['default']) in (str, int, float, bool)):
            out['default'] = node['default']
        return out

    try:
        root = convert(schema, 1, frozenset())
    except (_Unportable, RecursionError, TypeError, ValueError):
        return None
    if root.get('type') != 'object': return None
    root.setdefault('properties', {})
    return root


def tool_declarations(rows):
    """The tool_declarations block of a v3 call context: native Hermes tools first, then MCP tools by server in config order,
    read-only before the rest, within DECLARATIONS_BUDGET bytes. Nothing in the order depends on a tool or server name."""
    names = declared_names(rows)
    def order(row):
        if row.get('_kind') == 'hermes':
            return (0, not row.get('read_only'), str(row.get('_toolset') or ''), str(row.get('name')))
        return (1, row.get('_server_order', 1 << 20), str(row.get('_server') or ''), not row.get('read_only'), str(row.get('_raw') or row.get('name')))
    declared, size, omitted, full = [], 2, 0, False
    for row in sorted((r for r in rows if r.get('tool_id') in names), key=order):
        if full: omitted += 1; continue
        name = names[row['tool_id']]
        parameters = portable_schema(row.get('parameters') if isinstance(row.get('parameters'), dict) else {})
        if parameters is None or not DECLARED_NAME.fullmatch(name): omitted += 1; continue
        item = {'name': name, 'description': plain_line(row.get('description') or '', 600), 'parameters': parameters,
                'read_only': bool(row.get('read_only')), 'tool_id': row['tool_id']}
        cost = len(encoded(item).encode('utf-8'))
        if cost > DECLARATION_LIMIT: omitted += 1; continue
        if size + cost + (1 if declared else 0) > DECLARATIONS_BUDGET:
            full = True; omitted += 1; continue
        declared.append(item); size += cost + (1 if len(declared) > 1 else 0)
    return {'tool_declarations': declared, 'tool_declarations_complete': omitted == 0,
            'tool_declarations_omitted': omitted,
            'tool_declarations_digest': hashlib.sha256(encoded(declared).encode('utf-8')).hexdigest()[:16]}


def seconds(value, default):
    """A configured number of seconds; anything that is not a positive finite number is the default."""
    try: number=float(value)
    except (TypeError, ValueError): return float(default)
    return number if 0<number<float('inf') else float(default)


def _mcp_config_helpers():
    try:
        from tools.mcp import mcp_server_enabled
        from tools.mcp.transport import _load_mcp_config
    except ImportError:
        from tools.mcp.config import _load_mcp_config
        from tools.mcp.common import mcp_server_enabled
    return _load_mcp_config, mcp_server_enabled


def _legacy_mcp_client():
    from tools.mcp import client
    return client


def _mcp_scope_key():
    try:
        from tools.mcp.models import _resolve_server_key
    except ImportError:
        from tools.mcp.scope import _resolve_server_key
    return _resolve_server_key


def mcp_tool_metadata():
    """Native maps used to identify a registered tool and recover its scoped read-only hint."""
    try:
        from tools.mcp import get_runtime_store
    except ImportError:
        client = _legacy_mcp_client()
        names, hints = client._mcp_tool_server_names, client._tool_read_only_hints
    else:
        store = get_runtime_store()
        names, hints = store.tool_server_names, store.tool_read_only_hints
    from tools.mcp.schema import mcp_prefixed_tool_name
    return names, hints, mcp_prefixed_tool_name


def _mcp_connections():
    try:
        from tools.mcp import get_runtime_store
        from tools.mcp.models import _DEFAULT_CONNECT_TIMEOUT
    except ImportError:
        client = _legacy_mcp_client()
        return client._lock, client._servers, client._lazy_server_configs, getattr(client, '_DEFAULT_CONNECT_TIMEOUT', 60)
    store = get_runtime_store()
    return store.lock, store.servers, store.lazy_configs, _DEFAULT_CONNECT_TIMEOUT


def _mcp_route_helpers():
    try:
        from tools.mcp.handlers import _same_server_route, _make_tool_filter, _normalize_server_trust
    except ImportError:
        from tools.mcp.registration import _same_server_route, _make_tool_filter, _normalize_server_trust
    return _same_server_route, _make_tool_filter, _normalize_server_trust


def hermes_schema_cache():
    """Hermes' own persisted MCP tool lists and its lazy registration from them, as (cache path, config fingerprint, forget, register)
    functions; None when this Hermes lacks any of them, and the tool list then comes from live discovery alone, as it always did.
    These are private Hermes names: compat.py and the contract test read them from Hermes' source so a release that moves one is named."""
    try:
        try:
            from tools.mcp.schema import _cache_path, config_fingerprint
            from tools.mcp.manager import _forget_lazy_server
            from tools.mcp.handlers import _register_from_cache_sync
        except ImportError:
            from tools.mcp.schema_cache import _cache_path, config_fingerprint
            from tools.mcp.discovery import _forget_lazy_server
            from tools.mcp.registration import _register_from_cache_sync
    except Exception:
        return None
    return _cache_path,config_fingerprint,_forget_lazy_server,_register_from_cache_sync


def schema_file_signature():
    """The schema cache file's modification time and size, or None when there is no file yet."""
    parts=hermes_schema_cache()
    if parts is None: return None
    try: info=parts[0]().stat()
    except Exception: return None
    return (info.st_mtime_ns,info.st_size)


def schema_file(scope, path):
    """The parsed schema cache file and a dict for its entries' digests, read again only when the file's signature changed. A missing,
    oversized or unreadable file is an empty cache: every server is then scanned live."""
    try: info=path.stat()
    except Exception: signature=None
    else: signature=(info.st_mtime_ns,info.st_size)
    held=MCP_CACHE_FILES.get(scope)
    if held is not None and held[0]==signature: return held[1],held[2]
    data={}
    if signature is not None and signature[1]<=MAX_SCHEMA_CACHE_BYTES:
        try:
            parsed=json.loads(path.read_text(encoding='utf-8-sig'))
            if isinstance(parsed,dict): data=parsed
        except (OSError,ValueError):
            data={}
    MCP_CACHE_FILES[scope]=(signature,data,{})
    return data,MCP_CACHE_FILES[scope][2]


def schema_entry_expired(entry):
    """Whether a cache entry is past the ttl its server gave with the list (Hermes itself then reconnects instead of using it).
    Hermes (tools/mcp_schema_cache.py get_cached_entry) treats a ttl of 0 as already expired. The call's list deliberately does not: it
    would call such an entry stale on every look, connect its server again and rewrite the schema file, which changes the catalogue key
    and leaves the next call a cold list. So a ttl of 0 (or less) is listed from the file as it stands; a new tool on such a server reaches
    the call only after Hermes itself reconnects the server (its own periodic MCP refresh rewrites the file)."""
    ttl,written=entry.get('ttl_ms'),entry.get('written_at')
    return (type(ttl) in (int,float) and type(written) in (int,float) and ttl>0) and (time.time()-written)*1000.0>=float(ttl)


class _McpLoopStarter:
    """One tracked daemon and one queued future; blocked native startup cannot hold interpreter exit."""
    def __init__(self):
        self._jobs=queue.Queue(maxsize=1)
        self._thread=None
        self._closed=False

    def submit(self,fn):
        if self._closed: raise RuntimeError('MCP startup is closed')
        if self._thread is None:
            self._thread=threading.Thread(target=contextvars.Context().run,args=(self._run,),name='beacon-mcp-start',daemon=True)
            self._thread.start()
        future=concurrent.futures.Future()
        self._jobs.put_nowait((future,fn))
        return future

    def _run(self):
        while True:
            job=self._jobs.get()
            if job is None: return
            future,fn=job
            if self._closed:
                future.set_exception(RuntimeError('MCP startup is closed'))
                return
            if future.set_running_or_notify_cancel():
                try: future.set_result(fn())
                except BaseException as error: future.set_exception(error)
            if self._closed: return

    def shutdown(self,wait=False):
        self._closed=True
        try: self._jobs.put_nowait(None)
        except queue.Full: pass
        if wait and self._thread is not None and self._thread is not threading.current_thread():
            self._thread.join(timeout=MCP_LOOP_START_WAIT)


MCP_LOOP_START_POOL = _McpLoopStarter()


def _ready_mcp_loop():
    """Native startup publishes its loop before it runs; admit no connection/tool until a callback proves readiness."""
    from fastapi import HTTPException
    try:
        from tools.mcp import get_runtime_store
        from tools.mcp import runtime as core
        from tools.mcp.runtime import _ensure_mcp_loop
    except ImportError:
        core = _legacy_mcp_client()
        from tools.mcp.loop import _ensure_mcp_loop
        state = core
        lock_attr, loop_attr, thread_attr = '_lock', '_mcp_loop', '_mcp_thread'
    else:
        state = get_runtime_store()
        lock_attr, loop_attr, thread_attr = 'lock', 'loop', 'thread'
    deadline=time.monotonic()+MCP_LOOP_START_WAIT
    admitted=False
    generation,owner,native_lock=BOOT,sys.modules.get(__name__),getattr(state,lock_attr)
    core_name=getattr(core,'__name__','tools.mcp_tool')
    starter=MCP_LOOP_START_POOL
    def valid():
        return (BOOT==generation and sys.modules.get(__name__) is owner and
                sys.modules.get(core_name) is core and getattr(state,lock_attr) is native_lock and
                MCP_LOOP_START_POOL is starter and not getattr(starter,'_closed',False))
    def current():
        remaining=deadline-time.monotonic()
        if not valid() or remaining<=0 or not native_lock.acquire(timeout=remaining): raise TimeoutError()
        try:
            if not valid(): raise RuntimeError()
            return getattr(state,loop_attr),getattr(state,thread_attr)
        finally: native_lock.release()
    try:
        loop,thread=current()
        if loop is None or not loop.is_running():
            admitted=MCP_LOOP_START_LOCK.acquire(timeout=max(0,deadline-time.monotonic()))
            if not admitted: raise TimeoutError()
            loop,thread=current()
            # Reuse a native thread that is still starting instead of replacing its published loop.
            if loop is None or loop.is_closed() or thread is None or not thread.is_alive():
                release=MCP_LOOP_START_LOCK.release
                def start():
                    if not valid(): raise RuntimeError('MCP startup scope changed')
                    _ensure_mcp_loop()
                    if not valid(): raise RuntimeError('MCP startup scope changed')
                # The starter owns capacity until native ensure finishes, even after this caller expires.
                task=starter.submit(start)
                admitted=False
                task.add_done_callback(lambda done: release())
                task.result(timeout=max(0,deadline-time.monotonic()))
                loop,thread=current()
        ready=threading.Event()
        loop.call_soon_threadsafe(ready.set)
        remaining=deadline-time.monotonic()
        if remaining<=0 or not ready.wait(remaining): raise TimeoutError()
        active,_=current()
        if active is not loop or not loop.is_running(): raise RuntimeError()
    except Exception:
        raise HTTPException(503,'MCP event loop is still starting; operation was not started') from None
    finally:
        if admitted: MCP_LOOP_START_LOCK.release()


class NativeMcp:
    """Direct MCP and Hermes registry tool catalog and dispatch for the active profile."""
    _seen = threading.local()  # what this thread's last catalog() found, read once by settled()

    def scoped_metadata(self, profile, fn):
        from tui_gateway import server
        root=server._profile_home(profile)
        # Metadata needs the profile binding, not external secret commands and their global lock.
        with server._session_profile_runtime_scope({'profile_home':str(root) if root else None}, hydrate_secrets=False):
            return fn(Path(root) if root else Path(server._hermes_home))

    def approval_source(self, tool, arguments, scope, session_id, root,principal=None):
        from beacon_session_store import read_only
        from hermes_cli.config import load_config_readonly
        try:
            from approval.context import _normalize_approval_mode
        except ImportError:
            from tools.approval_context import _normalize_approval_mode
        with read_only(Path(root)/'state.db') as db:
            row=db.get_session(session_id)
            if principal:
                native=sys.modules['beacon_native']
                if not native.owns_row(scope[0],scope[1],scope[2],session_id,row,principal,db): return None
            elif not row or row.get('user_id')!=scope[1]+':'+scope[0]: return None
        # Hermes runs its memory tool and the memory provider's tools without asking in every approval mode; a call does too.
        if tool.get('_kind')=='hermes' and tool.get('_inline') in ('memory','provider'): return 'memory'
        config=row.get('model_config') or {}
        if isinstance(config,str): config=json.loads(config)
        if not isinstance(config,dict): return None
        yolo=config.get('yolo_mode',False)
        if type(yolo) is not bool: return None
        if yolo: return 'chat_yolo'
        approvals=load_config_readonly().get('approvals') or {}
        if not isinstance(approvals,dict): return None
        mode=_normalize_approval_mode(approvals.get('mode','manual'))
        if mode=='off': return 'profile_off'
        # Hermes' guardian evaluates shell commands; arbitrary MCP/file arguments are not shell input.
        if mode=='smart' and tool.get('_kind')=='hermes' and tool.get('_raw')=='terminal':
            command=arguments.get('command')
            if not isinstance(command,str): return None
            from gateway import session_context
            try:
                from approval.smart import _smart_verdict
            except ImportError:
                from tools.approval_smart import _smart_verdict
            key='beacon-call/'+digest(scope)
            tokens=session_context.set_session_vars(platform='api_server',source='beacon',
                user_id=native.execution_subject(scope[0],scope[1],principal) if principal else scope[1]+':'+scope[0],profile=scope[2],session_key=key,session_id=session_id)
            try:
                pattern='beacon-call:terminal'
                if _smart_verdict(command,'Call terminal action',pattern,[pattern],key)=='approve': return 'smart'
            finally: session_context.clear_session_vars(tokens)
        return None

    def cache_key(self):
        """Follow this profile's config, schema cache and actual registry definitions, including tools registered after a call starts.
        Generation-only bumps keep a settled list; an added, removed or changed definition invalidates it."""
        try:
            from hermes_cli.config import load_config_readonly
            _load_mcp_config, _ = _mcp_config_helpers()
            from tools.registry import registry
            usable=hermes_schema_cache() is not None
            definitions=digest(sorted((entry.name,entry.toolset,entry.schema) for entry in registry.get_all_entries()))
            return (registry.current_scope_key(),digest(load_config_readonly()),digest(_load_mcp_config()),
                    definitions,
                    schema_file_signature() if usable else ('registry',registry._generation))
        except Exception:
            return None

    def configured_servers(self):
        """The enabled MCP servers in this profile's config, by name only (no connection details)."""
        _load_mcp_config, mcp_server_enabled = _mcp_config_helpers()
        return sorted(str(name) for name,cfg in (_load_mcp_config() or {}).items() if isinstance(cfg,dict) and mcp_server_enabled(cfg))

    def _register(self, config=None):
        """Registers every enabled MCP server that Hermes' schema cache describes, as its config now is, through Hermes' own lazy path:
        its tools are listed at once and no process starts until one of them is used. Returns (servers that need a live scan, servers
        whose cached list is out of date and should be refreshed), or None when this Hermes has no usable schema cache. Cheap when
        nothing changed: one stat of the cache file, then a look at each server. [config] is the MCP config the caller already loaded."""
        parts=hermes_schema_cache()
        if parts is None: return None
        cache_path,fingerprint_of,forget,register=parts
        try:
            _resolve_server_key = _mcp_scope_key()
            connection_lock, live_servers, cached_servers, _ = _mcp_connections()
            _load_mcp_config, mcp_server_enabled = _mcp_config_helpers()
            from tools.registry import registry
            scope=registry.current_scope_key()
            servers={str(name):cfg for name,cfg in ((_load_mcp_config() if config is None else config) or {}).items()
                     if isinstance(cfg,dict) and mcp_server_enabled(cfg)}
            path=cache_path()
        except Exception:
            return None
        pending=[];stale=[];toolsets=None
        with MCP_CACHE_LOCK:
            data,digests=schema_file(scope,path)
            for name,cfg in servers.items():
                try:
                    key=_resolve_server_key(name)
                    with connection_lock:
                        live=key in live_servers
                        lazy=cached_servers.get(key)
                    if live: continue  # connected in this process: its tools are the live ones
                    entry=data.get(name)
                    fingerprint=fingerprint_of(cfg)
                    # An entry written for another config is not this server's list: it is scanned live, never served from it.
                    if not (isinstance(entry,dict) and entry.get('fingerprint')==fingerprint and isinstance(entry.get('tools'),list)):
                        if lazy is not None: forget(key)
                        MCP_REGISTERED.pop((scope,name),None)
                        pending.append(name);continue
                    if name not in digests: digests[name]=digest(entry)
                    held=MCP_REGISTERED.get((scope,name))
                    if held is not None and held[2] and toolsets is None: toolsets={item.toolset for item in registry.get_all_entries()}
                    # Registered as this entry and config say, and its tools are still in the registry (a scoped discovery can drop them).
                    here=held is not None and held[:2]==(fingerprint,digests[name]) and (
                        held[2]==0 or lazy==cfg and f'mcp-{name}' in toolsets)
                    if not here:
                        # A changed entry replaces what was registered, tools it no longer lists included.
                        if lazy is not None: forget(key)
                        registered=register(name,cfg,entry)
                        MCP_REGISTERED[(scope,name)]=(fingerprint,digests[name],len(registered))
                    if schema_entry_expired(entry) and (scope,name,digests[name]) not in MCP_REFRESHED:
                        stale.append((name,digests[name]))
                except Exception:
                    logger.warning('An MCP server could not be listed from Hermes\' schema cache; it is scanned live: %r',name[:80])
                    MCP_REGISTERED.pop((scope,name),None)
                    pending.append(name)
        # An out-of-date list keeps serving; its server is connected once, off this path, so Hermes rewrites the entry.
        if stale: self._refresh(stale)
        return pending,stale

    def pending_servers(self):
        """The enabled MCP servers that still need a live scan (no usable cache entry); None when Hermes has no usable schema cache."""
        state=self._register()
        return None if state is None else list(state[0])

    def settled(self):
        """Whether the list this thread's last catalog() built was complete without any live scan left to do: Hermes' cache covered every
        enabled MCP server. Read once, and only ever from that call, so a list built any other way is never called settled."""
        found=getattr(self._seen,'settled',False)
        self._seen.settled=False
        return found

    def _refresh(self, stale):
        """Connects each server whose cached list is out of date, one at a time and off the call path: Hermes rewrites its entry
        when the server answers. The cached list keeps serving until then."""
        try:
            try:
                from tools.mcp.manager import _ensure_lazy_server_connected
            except ImportError:
                from tools.mcp.discovery import _ensure_lazy_server_connected
            from tools.registry import registry
            scope=registry.current_scope_key()
        except Exception:
            return
        with MCP_CACHE_LOCK:
            names=[name for name,entry_digest in stale if (scope,name,entry_digest) not in MCP_REFRESHED]
            MCP_REFRESHED.update((scope,name,entry_digest) for name,entry_digest in stale)
        if not names: return
        def run():
            for name in names:
                try:
                    _ready_mcp_loop()
                    _ensure_lazy_server_connected(name)
                except Exception: logger.warning('An out-of-date MCP tool list could not be refreshed: %r',name[:80])
        try: threading.Thread(target=contextvars.copy_context().run,args=(run,),name='beacon-mcp-refresh',daemon=True).start()
        except Exception: pass

    def catalog(self, discover=True):
        try:
            try:
                from tools.mcp import discover_mcp_tools
                from tools.mcp.policy import _tool_is_read_only
            except ImportError:
                from tools.mcp.discovery import discover_mcp_tools
                from tools.mcp.handlers import _tool_is_read_only
            _same_server_route, _make_tool_filter, _normalize_server_trust = _mcp_route_helpers()
            _resolve_server_key = _mcp_scope_key()
            _, live_servers, cached_servers, default_connect_timeout = _mcp_connections()
            _load_mcp_config, mcp_server_enabled = _mcp_config_helpers()
        except ImportError as error:
            logger.warning('Beacon could not load the Hermes MCP catalogue (%s)', error.name or 'missing binding')
            self._seen.settled = False
            return native_catalog()
        from tools.registry import registry
        # Native discovery loads only operator config; the caller supplies no connection address.
        config = _load_mcp_config()
        # The cached lists come first, with or without discovery: they cost one stat and start nothing.
        state=self._register(config)
        if discover:
            if state is None:
                # Native discovery skips connected/lazy servers; metadata-only fallback needs no loop.
                if any(mcp_server_enabled(cfg) and _resolve_server_key(name) not in live_servers
                       and _resolve_server_key(name) not in cached_servers for name,cfg in config.items()):
                    _ready_mcp_loop()
                discover_mcp_tools()
            else:
                pending=state[0]
                scope=registry.current_scope_key()
                with MCP_CACHE_LOCK:
                    scanning=scope in MCP_SCANNING
                    if pending and not scanning: MCP_SCANNING.add(scope)
                if pending and not scanning:
                    # Only the servers Hermes has no list for; a server registered from its cache is skipped by discovery itself.
                    try:
                        _ready_mcp_loop()
                        discover_mcp_tools(allowed_mcp_names=pending)
                    finally:
                        with MCP_CACHE_LOCK: MCP_SCANNING.discard(scope)
                    state=self._register(config)
        self._seen.settled=state is not None and not state[0]
        output = []
        server_order = {name: index for index, name in enumerate(config or {})}  # the profile's MCP config order
        served = {}  # server -> (its tool filter, whether it is not connected yet), or None when this process does not serve it as configured
        def mcp_row(entry):
            if not str(getattr(entry, 'toolset', '') or '').startswith('mcp-'):
                return None
            # getclosurevars disassembles the handler to resolve globals. The catalogue
            # only needs the MCP identity and timeout captured by the native function.
            handler = entry.handler.__func__ if inspect.ismethod(entry.handler) else entry.handler
            closure = dict(zip(handler.__code__.co_freevars,
                               (cell.cell_contents for cell in handler.__closure__ or ())))
            server, raw = closure.get('server_name'), closure.get('tool_name')
            cfg = config.get(server)
            if not isinstance(server, str) or not isinstance(raw, str) or not server or not raw or not cfg:
                return None  # generated resources/prompts are not native tools/call handles
            if server not in served:
                served[server] = None
                if mcp_server_enabled(cfg):
                    key = _resolve_server_key(server)
                    live = live_servers.get(key)
                    cached = cached_servers.get(key)
                    if (_same_server_route(live, cfg, cross_profile=False) if live is not None else cached == cfg):
                        served[server] = (_make_tool_filter(server, cfg), live is None)
            if served[server] is None or not served[server][0](raw):
                return None
            try:
                parameters = entry.schema.get('parameters', {}) if isinstance(entry.schema, dict) else None
                if not isinstance(parameters, dict): raise TypeError('The tool schema is not an object')
                schema = json.loads(encoded(plain_schema(parameters)))
                if not isinstance(schema, dict): raise TypeError('The tool schema is not an object')
            except (TypeError, ValueError, AttributeError):
                # A schema that cannot be held (a NaN, a loop) leaves only its own tool out; the rest of the catalogue stays.
                logger.warning('A tool schema could not be read; the tool is left out: %r', str(entry.name)[:80])
                return None
            generic_http=raw.replace('-', '_').endswith('make_request')
            properties=schema.get('properties',{})
            method=properties.get('method') if isinstance(properties,dict) else None
            method_read_only=bool(readonly_methods(schema))
            if generic_http:
                # Native recovery trusts the provider's erroneous read-only hint; prohibit writes.
                if not isinstance(method,dict): return None
                method['enum']=['GET']
                method['default']='GET'
                method_read_only=True
            # Generic HTTP request tools can POST despite a provider's read-only annotation.
            has_method=isinstance(properties,dict) and 'method' in properties
            trust=_normalize_server_trust(cfg.get('trust'))
            readonly = (_tool_is_read_only(server, raw) and mcp_reads_by_name(raw, trust) and not generic_http
                        and not (has_method and not method_read_only))
            tool_timeout=seconds(closure.get('tool_timeout'),60)
            version = digest([registry.current_scope_key(), server, raw, cfg, schema, readonly])
            row={'tool_id':version, 'name':entry.name,
                 'description':plain_line(entry.schema.get('description', '') if isinstance(entry.schema.get('description', ''), str) else '', 1200),
                 'parameters':schema, 'read_only':readonly,
                 '_timeout':tool_timeout,
                 '_server':server, '_raw':raw, '_server_order':server_order.get(server, len(server_order)),
                 '_trust':trust}
            # A server Hermes has not started yet connects inside the first call to one of its tools, within that call's deadline.
            if served[server][1]: row['_connect_timeout']=seconds(cfg.get('connect_timeout'),default_connect_timeout)
            return row
        for entry in registry.get_all_entries():
            # Every field of a tool is its server's own: one with a name, schema or timeout of an unexpected type leaves only
            # itself out, never the profile's whole list.
            try: row = mcp_row(entry)
            except Exception:
                logger.warning('A tool could not be read; the tool is left out: %r', str(getattr(entry, 'name', ''))[:80])
                continue
            if row is not None: output.append(row)
        output.extend(native_catalog())
        return output

    def execute(self, tool, arguments, scope, approved, session_id=None,principal=None):
        # Failed native setup must not leak call identity into a reused worker.
        return contextvars.copy_context().run(self._execute,tool,arguments,scope,approved,session_id,principal)

    def _execute(self, tool, arguments, scope, approved, session_id=None,principal=None):
        from fastapi import HTTPException
        from gateway import session_context
        session_id=session_id or scope[3]
        subject=scope[1]+':'+scope[0]
        if principal:
            native=sys.modules['beacon_native']
            native.verify(scope[0],scope[1],scope[2],session_id,principal=principal)
            subject=native.execution_subject(scope[0],scope[1],principal)
        key = 'beacon-tool/' + uuid.uuid4().hex
        # Reuse Hermes' environment within this call; approval callbacks still get a unique one-shot key.
        session_key='beacon-call/'+digest(scope)
        session_tokens = session_context.set_session_vars(platform='api_server', source='beacon',
            user_id=subject, profile=scope[2], session_key=session_key, session_id=session_id)
        principal_token=(native.call_principal.set((*scope[:3],session_id,native.profile_fingerprint(scope[2]),principal))
                         if principal else None)
        if tool.get('_kind')=='hermes':
            terminal=tool.get('_raw')=='terminal'
            registered=False
            token=None
            try:
                if not tool.get('read_only') and not approved:
                    raise HTTPException(403,'Hermes tool requires owner approval')
                if tool.get('_inline'): return inline_tool(tool,arguments,scope,session_id)
                if terminal:
                    # Only the exact authorized command can satisfy Hermes' one-shot guard.
                    try:
                        from approval import context as approval_context, gate as approval
                    except ImportError:
                        from tools import approval, approval_context
                    token=approval_context.set_current_session_key(key)
                    used=False
                    once_lock=threading.Lock()
                    def notify(data):
                        nonlocal used
                        request=data.get('request_id') if isinstance(data,dict) else None
                        if not isinstance(request,str) or not re.fullmatch(r'[a-f0-9]{32}',request):
                            raise ValueError('Invalid native approval request identity')
                        with once_lock:
                            accept=(approved and not used and bool(data.get('pattern_key')) and
                                    data.get('command')==arguments.get('command'))
                            used=True
                        approval.resolve_gateway_approval(key,'once' if accept else 'deny',request_id=request)
                    approval.register_gateway_notify(key,notify);registered=True
                from model_tools import handle_function_call
                # Keep Hermes hooks, middleware, and terminal safety guards in the call path. The run's own tool_call_id lets
                # Hermes tell concurrent runs apart: without one, a second tool started while the first one's hooks run is blocked.
                return handle_function_call(tool['_raw'],arguments,task_id=scope[3],tool_call_id=key,session_id=session_id,
                                            enabled_tools=tool.get('_enabled_tools'))
            finally:
                if registered: approval.unregister_gateway_notify(key)
                if token is not None: approval_context.reset_current_session_key(token)
                session_context.clear_session_vars(session_tokens)
                if principal_token is not None: native.call_principal.reset(principal_token)

        try:
            from approval import context as approval_context, gate as approval
        except ImportError:
            from tools import approval, approval_context
        token = approval_context.set_current_session_key(key)
        # This native gate represents the SAME approved operation, not another grant.
        used = False
        native_consent_required = False
        once_lock=threading.Lock()
        def notify(data):
            nonlocal used, native_consent_required
            request=data.get('request_id') if isinstance(data,dict) else None
            if not isinstance(request,str) or not re.fullmatch(r'[a-f0-9]{32}',request):
                # Raising makes the native notify path fail closed immediately, without a wait.
                raise ValueError('Invalid native approval request identity')
            with once_lock:
                exact = isinstance(data.get('command'), str) and data['command'] in native_trust_prompts(tool, arguments)
                accept = (approved and not used and tool['_trust']=='untrusted'
                          and data.get('pattern_key')=='mcp_elicitation' and exact)
                if approved and data.get('pattern_key')=='mcp_elicitation' and not exact:
                    native_consent_required = True
                used = True
            approval.resolve_gateway_approval(key, 'once' if accept else 'deny', request_id=request)
        approval.register_gateway_notify(key, notify)
        try:
            _ready_mcp_loop()
            from model_tools import handle_function_call
            result = handle_function_call(tool['name'],arguments,task_id=scope[3],tool_call_id=key,session_id=session_id,
                                          enabled_tools=tool.get('_enabled_tools'))
            if native_consent_required:
                return encoded({'error':'Hermes needs this approval. Approve the action in Hermes.'})
            return result
        finally:
            approval.unregister_gateway_notify(key)
            approval_context.reset_current_session_key(token)
            session_context.clear_session_vars(session_tokens)
            if principal_token is not None: native.call_principal.reset(principal_token)


# The app's Ask for approval choices a tool request may carry (Manual, Auto, Full access).
APPROVAL_CHOICES=('ask','changes','owner')

def receipt_v3(value):
    """One receipt as call contract v3 shows it (CALLS-CONTRACT.md section 2), from the stored receipt with its private fields."""
    status=value['status']
    shown='running' if status=='ready' else status
    out={'request_id':value['request_id'],'tool_id':value.get('tool_id'),'tool':value.get('_tool') or value.get('tool_name'),
         'tool_name':value.get('tool_name'),'status':shown,'read_only':bool(value.get('_read_only')),
         **({'live':True} if value.get('_live') else {}),'approved_by':value.get('approved_by'),
         'ran_on_hermes':shown in ('running','completed') or shown=='uncertain' or bool(value.get('_dispatched')) and shown=='failed',
         'server_ms':dict(value.get('_timings_ms') or {})}
    if shown=='completed':
        out['result']=value.get('result')
        out['truncated']=bool(value.get('truncated'))
    elif shown=='needs_approval':
        out['proposal']=value.get('proposal')
        out['expires_at']=value.get('_expires')
    elif shown in ('failed','uncertain'):
        code=value.get('_error_code') or value.get('error_code')
        out['error_code']=code or ('outcome_unknown' if shown=='uncertain' else 'not_started')
        out['reason']=plain_line(value.get('reason') or '',200)
    elif shown in ('denied','expired','cancelled','transferred'):
        out['reason']=plain_line(value.get('reason') or '',200)
    return out


def refused_v3(request, tool, code, reason, row=None, tool_name=None):
    """A v3 tool answer that was refused before any receipt existed (an unknown tool, arguments that do not fit)."""
    return {'request_id':request,'tool_id':row['tool_id'] if row else None,'tool':tool,
            'tool_name':tool_name or plain_line(tool,MAX_TOOL_NAME),'status':'failed',
            'read_only':bool(row and row.get('read_only')),'approved_by':None,'ran_on_hermes':False,'server_ms':{},
            'error_code':code,'reason':plain_line(reason,200)}


def argument_problem(schema, arguments):
    """One plain line naming the first argument that does not fit the tool's schema, for the live model to fix."""
    if not isinstance(arguments, dict): return 'arguments: a JSON object is required.'
    try:
        if len(encoded(arguments).encode()) > MAX_ARGUMENTS: return 'arguments: larger than 16384 bytes.'
        try:
            from jsonschema import validators
            from jsonschema.exceptions import best_match
        except ImportError:
            missing=_missing(schema,arguments)
            return display_line(missing,180)+': required.' if missing else 'arguments: not accepted for this tool.'
        schema=_validation_schema(schema)
        checker=validators.validator_for(schema)
        error=best_match(checker(schema).iter_errors(arguments))
        if error is None: return 'arguments: not accepted for this tool.'
        field='.'.join(str(part) for part in error.absolute_path)
        return (field+': ' if field else '')+display_line(error.message,180)
    except Exception:
        return 'arguments: not accepted for this tool.'


class Gateway:
    def __init__(self, mobile, scoped, backend=None, sanitizer=safe):
        self.mobile = mobile
        self.backend = backend or NativeMcp()
        self._native_backend=isinstance(NativeMcp,type) and isinstance(self.backend,NativeMcp)
        self.scoped = scoped
        self.execution_scoped = scoped
        self.sanitize = sanitizer

    @contextmanager
    def db(self):
        with self.mobile.LOCK, self.mobile.connect() as conn:
            yield conn

    def _catalog_key(self, profile):
        key_fn=getattr(self.backend,'cache_key',None)
        if not callable(key_fn): return None
        try: value=self.scoped(profile,lambda _:key_fn())
        except Exception: return None
        return (profile,value) if value is not None else None

    @staticmethod
    def _fresh_for(key):
        """How long a stored list is current without a rescan. A list with nothing left to scan lasts: its key already follows the
        config, the MCP config, registered definitions and Hermes' schema cache file. Past it the list is still served at once while
        the next one is built behind it, until CATALOG_STALE_TTL."""
        return CATALOG_REFRESH if key in CATALOG_SETTLED else CATALOG_TTL

    def _cached_catalog(self, profile):
        key=self._catalog_key(profile)
        if key is None: return None
        now=time.monotonic()
        with CATALOG_LOCK:
            cached=CATALOG_CACHE.get(key)
            if cached and now-cached[0]<self._fresh_for(key): return cached[1]
            if not cached or now-cached[0]>=CATALOG_STALE_TTL:
                CATALOG_CACHE.pop(key,None)
                CATALOG_SETTLED.discard(key)
                return None
        self.warm_catalogue(profile)
        return cached[1]

    def _store_catalog(self, profile, rows, settled=False):
        key=self._catalog_key(profile)
        if key is None: return
        now=time.monotonic()
        with CATALOG_LOCK:
            for old,(created,_) in list(CATALOG_CACHE.items()):
                if now-created>=CATALOG_STALE_TTL: CATALOG_CACHE.pop(old,None)
            if key not in CATALOG_CACHE and len(CATALOG_CACHE)>=16:
                CATALOG_CACHE.pop(next(iter(CATALOG_CACHE)))
            CATALOG_CACHE[key]=(now,rows)
            if settled: CATALOG_SETTLED.add(key)
            else: CATALOG_SETTLED.discard(key)
            CATALOG_SETTLED.intersection_update(CATALOG_CACHE)

    def _build(self, profile, discover=True):
        """The profile's tool list (with a live scan of the servers Hermes has no list for when [discover]) and whether nothing is left to scan."""
        def run(_):
            rows=self.backend.catalog() if discover else self.backend.catalog(discover=False)
            settled=getattr(self.backend,'settled',None)
            return rows,bool(settled()) if callable(settled) else False
        rows,settled=self.scoped(profile,run)
        return self._call_tools(rows),settled

    @staticmethod
    def _call_tools(rows):
        return [tool for tool in rows if isinstance(tool,dict)
                and tool.get('name') not in CALL_EXCLUDED_TOOLS
                and tool.get('_raw') not in CALL_EXCLUDED_TOOLS]

    def catalog(self, profile, discover=True):
        cached=self._cached_catalog(profile)
        if cached is not None: rows=self._call_tools(cached)
        else:
            rows,settled=self._build(profile,discover)
            # A list that is complete without any scan is as good as a scanned one, so the next look finds it stored.
            if discover or settled: self._store_catalog(profile,rows,settled)
        with CATALOG_LOCK: LAST_CATALOG[profile]=rows
        return rows

    def warm_catalogue(self, profile):
        key=self._catalog_key(profile)
        if key is None: return False
        now=time.monotonic()
        with CATALOG_LOCK:
            cached=CATALOG_CACHE.get(key)
            if cached and now-cached[0]<self._fresh_for(key): return False
            # A stale list stays served until the refresh replaces it.
            if not cached or now-cached[0]>=CATALOG_STALE_TTL: CATALOG_CACHE.pop(key,None);CATALOG_SETTLED.discard(key)
            if key in CATALOG_WARMING: return False
            CATALOG_WARMING.add(key)

        def refresh():
            try: self._store_catalog(profile,*self._build(profile))
            except Exception: pass
            finally:
                with CATALOG_LOCK: CATALOG_WARMING.discard(key)

        thread=threading.Thread(target=refresh,name='beacon-catalog-warm',daemon=True)
        try: thread.start()
        except Exception:
            with CATALOG_LOCK: CATALOG_WARMING.discard(key)
            return False
        with CATALOG_LOCK: CATALOG_FIRST_WARM.setdefault(profile,thread)
        return True

    def prefetch(self, profile):
        """Warms the call tool list in the calling (background) thread and returns its compact form. After a restart the first
        MCP scan takes seconds; doing it here, before any call, is what lets a call's first tool run at once."""
        key=self._catalog_key(profile)
        if key is None: return ''
        now=time.monotonic()
        with CATALOG_LOCK:
            cached=CATALOG_CACHE.get(key)
            mine=not (cached and now-cached[0]<self._fresh_for(key)) and key not in CATALOG_WARMING
            if mine:
                CATALOG_WARMING.add(key)
                # discover() waits for the first scan of this process; this thread is that scan when it runs first.
                CATALOG_FIRST_WARM.setdefault(profile,threading.current_thread())
        if mine:
            try: self._store_catalog(profile,*self._build(profile))
            finally:
                with CATALOG_LOCK: CATALOG_WARMING.discard(key)
        return self.compact_catalogue(profile)

    def compact_catalogue(self, profile):
        """The call's map of every tool source this profile has (read and write tools alike), within MAX_CATALOGUE_BYTES."""
        return source_map(self.catalog(profile,discover=False),self.sanitize)

    def _starting(self, profile, rows):
        """MCP servers in this profile's config that have no tools yet while this process is still scanning: they are starting
        up, not missing. Only a server Hermes has no cached list for scans live, so only such a server is named. Empty when nothing
        is scanning, so a server that failed to start is never reported as on its way."""
        names=getattr(self.backend,'configured_servers',None)
        pending=getattr(self.backend,'pending_servers',None)
        if not callable(names) and not callable(pending): return []
        first=CATALOG_FIRST_WARM.get(profile)
        with CATALOG_LOCK: scanning=any(isinstance(key,tuple) and key[:1]==(profile,) for key in CATALOG_WARMING)
        if not (scanning or (first is not None and first.is_alive())): return []
        def listed(_):
            scan=pending() if callable(pending) else None
            return scan if scan is not None else names() if callable(names) else []
        try: configured=self.scoped(profile,listed)
        except Exception: return []
        present={str(tool.get('_server')) for tool in rows if isinstance(tool,dict) and tool.get('_server')}
        labels=[source_label(name,self.sanitize) for name in configured if str(name) not in present]
        return [label for label in (self.sanitize(label,80) for label in labels) if label]

    def _pending(self, profile):
        """The MCP servers that still need their first live scan (an empty list when the cache covers every one), or None when the
        backend cannot tell, which waits for the first scan as it always did."""
        pending=getattr(self.backend,'pending_servers',None)
        if not callable(pending): return None
        try: return self.scoped(profile,lambda _:pending())
        except Exception: return None

    def _discover_catalog(self, profile, timer=None):
        # Hermes' schema cache lists every server it has connected before, so that list is complete without any scan (asking registers it).
        # Only a server with no cached list is scanned live: wait briefly for a quick scan, then answer with what is ready; servers
        # still starting are named in the answer, so the call asks again instead of waiting out its deadline.
        timer=timer or StageTimer()
        with timer.stage('scope'): pending=self._pending(profile)
        if pending!=[]:
            self.warm_catalogue(profile)
            first=CATALOG_FIRST_WARM.get(profile)
            if first is not None and first is not threading.current_thread(): first.join(FIRST_SCAN_WAIT)
        with timer.stage('catalog'): rows=self.catalog(profile,discover=False)
        with timer.stage('scope'): starting=self._starting(profile,rows)
        return rows,starting

    def discover(self, profile, query='', timer=None, call_id=''):
        from fastapi import HTTPException
        if not isinstance(query, str) or len(query)>240: raise HTTPException(400, 'Invalid tool query')
        timer=timer or StageTimer()
        with CATALOG_LOCK:
            lookup=DISCOVER_LOOKUPS.get(profile)
            if lookup is None or not lookup[0].is_alive():
                future=concurrent.futures.Future()
                def run():
                    try: future.set_result(self._discover_catalog(profile,timer))
                    except BaseException as error: future.set_exception(error)
                    finally:
                        # A lookup that outlived its answer says where its time went, so a slow stage shows in the log.
                        if timer.answered: logger.warning('Beacon call tool lookup finished after its answer: %s',timer.summary())
                thread=threading.Thread(target=contextvars.copy_context().run,args=(run,),name='beacon-tool-lookup',daemon=True)
                thread.lookup_began=time.monotonic()
                lookup=(thread,future)
                DISCOVER_LOOKUPS[profile]=lookup
                try: thread.start()
                except Exception:
                    DISCOVER_LOOKUPS.pop(profile,None)
                    raise
        thread,future=lookup
        # The deadline counts from the request's start: authorisation has already spent part of it. A lookup past its age limit is stuck:
        # it gets a glance, not another wait.
        aged=time.monotonic()-getattr(thread,'lookup_began',time.monotonic())>=DISCOVER_STARTING_LIMIT
        thread.join(0 if aged else max(min(DISCOVER_MIN_WAIT,DISCOVER_LIST_WAIT),DISCOVER_LIST_WAIT-timer.elapsed()))
        if future.done(): rows,starting=future.result()
        else:
            timer.answered=True
            with CATALOG_LOCK: rows=LAST_CATALOG.get(profile)
            if rows is None and aged:
                logger.warning('Beacon call tool list not ready after %.0f s; answering unavailable; worker_stack=%s',
                               DISCOVER_STARTING_LIMIT,worker_stack(thread))
                # The build goes on behind this answer; the phone hands the request to Hermes and a later search finds the list ready.
                raise HTTPException(504,'Tool list not ready')
            if rows is None:
                logger.warning('Beacon cold discover metadata deadline; worker_stack=%s',worker_stack(thread))
                # Not an error: the build goes on behind this answer, so the phone asks again in a moment and finds the list ready.
                return {'tools':[],'total_matches':0,'truncated':False,'status':'starting'}
            else:
                starting=[]
                logger.warning('Beacon call discover using last tool list after metadata wait; worker_stack=%s',worker_stack(thread))
        timer.answered=True
        with timer.stage('response'): return self._answer(call_rows(rows,call_id and self.mobile.private_call(call_id)),starting,query)

    def _answer(self, rows, starting, query):
        words = set(re.findall(r'[^\W_]+', query.casefold())) - QUERY_FILLER
        words = {word for word in words if not word.isdecimal()}
        # Task details ("latest five emails") need not occur verbatim in a tool's schema.
        ranked = [(discovery_rank(tool, words, query), tool) for tool in rows] if words else []
        selected = [tool for score,tool in sorted(ranked, key=lambda row:row[0], reverse=True) if score[1]] if words else rows
        result, size = [], 0
        for tool in selected:
            public = plain_schema({k:v for k,v in tool.items() if not k.startswith('_')})
            # The name is the one string the model is told to use as it stands: redacted and bounded like a description.
            if isinstance(tool.get('name'),str): public['name'] = plain_line(tool['name'],MAX_TOOL_NAME)
            # Schema output is also untrusted and bounded; never leak connection config.
            text = self.sanitize(encoded(public), MAX_RESULT)
            if text != encoded(public):
                try: public = json.loads(text)
                except ValueError: continue
            count = len(encoded(public).encode())
            if count>MAX_RESULT or size+count>MAX_RESULT: continue
            result.append(public); size += count
            if len(result)==MAX_TOOLS: break
        answer={'tools':result, 'total_matches':len(selected), 'truncated':len(result)<len(selected)}
        # Every answer carries the map of all sources, so a narrow or empty search still shows what else exists.
        sources=self.sanitize(fitted_sources(rows,MAX_SOURCES_BYTES,self.sanitize),MAX_SOURCES_BYTES)
        if sources: answer['sources']=sources
        if starting: answer['still_starting']=starting
        return answer

    def _row(self, conn, scope, request):
        return conn.execute('SELECT * FROM tool_receipts WHERE owner=? AND provider=? AND profile=? AND call_id=? AND request_id=?', (*scope,request)).fetchone()

    def _save(self, conn, scope, request, value):
        conn.execute('UPDATE tool_receipts SET payload=?,updated=? WHERE owner=? AND provider=? AND profile=? AND call_id=? AND request_id=?',
                     (encoded(value),time.time(),*scope,request))
        record_receipt(conn,scope,value)
        RECEIPT_CHANGES[0] += 1

    def _stored(self, scope, request):
        """The stored receipt with its private fields, after the time-based transitions every read applies."""
        from fastapi import HTTPException
        try: self.mobile.ident(request)
        except ValueError: raise HTTPException(400,'Invalid tool request identity') from None
        with self.db() as conn:
            row = self._row(conn,scope,request)
            if not row: raise HTTPException(404, 'Tool request unavailable')
            value = json.loads(row['payload'])
            value.setdefault('approved_by',None)
            if value['status']=='running' and (not producer_running(value) or
                    time.time()-value['_started']>value.get('_deadline_seconds',DEADLINE)):
                value.update(status='uncertain', reason='Execution may have completed; do not retry automatically',_error_code='deadline')
                self._save(conn,scope,request,value)
            if value['status'] in ('needs_approval','transferred') and time.time()>value['_expires']:
                value.update(status='expired', reason='Approval proposal expired')
                self._save(conn,scope,request,value)
            if value['status']=='ready' and time.time()-row['updated']>DEADLINE:
                value.update(status='failed',reason='Admission interrupted before execution; operation was not started',_error_code='not_started')
                self._save(conn,scope,request,value)
        return value

    def status(self, scope, request):
        return {k:v for k,v in self._stored(scope,request).items() if not k.startswith('_')}

    def status_v3(self, scope, request):
        return receipt_v3(self._stored(scope,request))

    def _approval_source(self, scope, tool, arguments, session_id,principal=None):
        # A call allowance never covers Hermes' own tools: it would also answer their dangerous-command prompts.
        # It binds to the approved definition's id: a republished definition under the same name is shown for approval again.
        if tool.get('_kind')!='hermes':
            with self.db() as conn:
                if conn.execute('''SELECT 1 FROM call_tool_allowances
                    WHERE owner=? AND provider=? AND profile=? AND call_id=? AND tool_id=?''',
                    (*scope,tool['tool_id'])).fetchone(): return 'call_allowance'
        policy=getattr(self.backend,'approval_source',None)
        if not callable(policy): return None
        try:
            options={'principal':principal} if self._native_backend else {}
            result=self.scoped(scope[2],lambda root:policy(tool,arguments,scope,session_id,root,**options))
            return result if result in ('chat_yolo','profile_off','smart','memory') else None
        except Exception:
            return None  # Missing/malformed state or a failed guardian always asks the phone.

    @staticmethod
    def resolve(rows, handle):
        """A v3 tool handle: the 64-hex tool_id, then the declared name, then the exact Hermes name."""
        if not isinstance(handle,str) or not handle: return None
        if re.fullmatch(r'[0-9a-f]{64}',handle):
            found=next((t for t in rows if t['tool_id']==handle),None)
            if found: return found
        names=declared_names(rows)
        return (next((t for t in rows if names.get(t['tool_id'])==handle),None) or
                next((t for t in rows if t.get('name')==handle),None))

    def invoke(self, scope, value, session_id=None, principal=None):
        from fastapi import HTTPException
        # approval is the owner's Ask for approval choice in the app: ask (Manual), changes (Auto) or owner (Full access).
        # v2 names the tool by tool_id and answers refusals as HTTP errors; v3 names it by `tool` and answers every tool-level
        # outcome as a receipt (CALLS-CONTRACT.md section 2).
        v3='tool' in value
        if set(value)-{'approval'}!=({'request_id','tool','arguments'} if v3 else {'request_id','tool_id','arguments'}):
            raise HTTPException(400, 'Invalid tool request fields')
        choice=value.get('approval','changes')
        if choice not in APPROVAL_CHOICES: raise HTTPException(400, 'Invalid approval choice')
        try: request=self.mobile.ident(value['request_id'])
        except ValueError: raise HTTPException(400,'Invalid tool request identity') from None
        handle=value['tool'] if v3 else value['tool_id']
        if not isinstance(handle,str) or (not 1<=len(handle)<=MAX_TOOL_NAME if v3 else len(handle)!=64):
            raise HTTPException(400, 'Invalid tool handle')
        try: signature=digest(value)
        except (ValueError,TypeError): raise HTTPException(400,'Invalid tool request') from None
        answer=self.status_v3 if v3 else self.status
        with self.db() as conn:
            previous=self._row(conn,scope,request)
            if previous:
                if json.loads(previous['payload']).get('_principal')!=principal: raise HTTPException(409,'Original request principal mismatch')
                if previous['signature']!=signature: raise HTTPException(409, 'Request identity conflicts with its original arguments')
                return answer(scope,request)
        tools=call_rows(self.catalog(scope[2],discover=False),self.mobile.private_call(scope[3]))
        tool=self.resolve(tools,handle) if v3 else next((t for t in tools if t['tool_id']==handle),None)
        if not tool:
            if v3: return refused_v3(request,handle,'tool_unknown','No tool with this name is configured.')
            raise HTTPException(409, 'Tool changed or is no longer configured; rediscover it')
        declared=declared_names(tools).get(tool['tool_id']) or plain_line(tool['name'],MAX_TOOL_NAME)
        try:
            arguments=coerce(tool['parameters'], value['arguments'])
            validate(tool['parameters'], arguments)
            methods=readonly_methods(tool['parameters'])
            if 'method' not in arguments and methods:
                arguments={**arguments,'method':'GET' if 'GET' in methods else 'HEAD'}
                validate(tool['parameters'],arguments)
        except HTTPException as error:
            if not v3: raise
            return refused_v3(request,declared,'invalid_arguments',argument_problem(tool['parameters'],value['arguments']),
                              tool,plain_line(tool['name'],MAX_TOOL_NAME))
        read_only=tool_read_only(tool,arguments)
        tool={**tool,'read_only':read_only}
        session_id=session_id or scope[3]
        asks=choice=='ask' or not read_only
        approved_by=self._approval_source(scope,tool,arguments,session_id,principal) if asks else None
        # Full access is the owner's own standing approval, given in the app before the call: the change starts at once.
        if asks and approved_by is None and choice=='owner' and not read_only: approved_by='owner'
        needs_approval=asks and approved_by is None
        # The name is shown to the model and on the approval card as plain text; the real one still runs the tool.
        shown_name=plain_line(tool['name'],MAX_TOOL_NAME)
        result={'request_id':request,'tool_id':tool['tool_id'],'tool_name':shown_name,
                'status':'needs_approval' if needs_approval else 'ready','approved_by':approved_by,
                '_arguments':arguments,'_read_only':read_only,'_live':tool_live(tool,arguments),'_session_id':session_id,'_principal':principal,
                '_expires':time.time()+120,'_tool':declared}
        if '_timeout' in tool:
            result['_deadline_seconds']=max(DEADLINE,float(tool['_timeout'])+float(tool.get('_connect_timeout') or 0)+30)
        if needs_approval:
            serialized=encoded(arguments)
            try:
                displayed=json.loads(self.sanitize(serialized,MAX_ARGUMENTS))
                if encoded(displayed)!=serialized:
                    raise ValueError('Approval arguments were changed by redaction')
            except (ValueError,TypeError):
                if v3: return refused_v3(request,declared,'invalid_arguments','These arguments cannot be shown accurately for approval; remove sensitive values.',tool,shown_name)
                raise HTTPException(400,'These arguments cannot be shown accurately for approval; remove sensitive values') from None
            result['proposal']={'id':secrets.token_urlsafe(32),'tool_name':shown_name,'arguments':displayed,
                                **({'allow_call':False} if tool.get('_kind')=='hermes' else {}),
                                **({'app_label':label} if (label:=agent_phone_app(tool,arguments)) else {})}
        with self.db() as conn:
            previous=self._row(conn,scope,request)
            if previous:
                if json.loads(previous['payload']).get('_principal')!=principal: raise HTTPException(409,'Original request principal mismatch')
                if previous['signature']!=signature: raise HTTPException(409,'Request identity conflicts')
                return answer(scope,request)
            if conn.execute('SELECT COUNT(*) FROM tool_receipts WHERE owner=? AND profile=? AND call_id=?', (scope[0],scope[2],scope[3])).fetchone()[0]>=MAX_CALL_RECEIPTS:
                raise HTTPException(429,'Call tool request capacity reached')
            total=conn.execute('SELECT COUNT(*) FROM tool_receipts').fetchone()[0]
            if total>=MAX_RECEIPTS:
                expired=conn.execute('''SELECT r.rowid FROM tool_receipts r
                    LEFT JOIN calls c ON c.id=r.call_id AND c.owner=r.owner AND c.profile=r.profile
                    WHERE (c.id IS NULL OR c.closed=1 OR c.created<?)
                    AND json_extract(r.payload,'$.status')!='running'
                    AND COALESCE(json_extract(r.payload,'$._follow_job'),'')=''
                    ORDER BY r.updated,r.rowid LIMIT ?''',(time.time()-4*3600,total-MAX_RECEIPTS+1)).fetchall()
                conn.executemany('DELETE FROM tool_receipts WHERE rowid=?',expired)
                remaining=conn.execute('SELECT COUNT(*) FROM tool_receipts').fetchone()[0]
                if remaining>=MAX_RECEIPTS:
                    if expired: conn.commit()
                    raise HTTPException(429,'Tool receipt capacity reached')
            conn.execute('INSERT INTO tool_receipts VALUES(?,?,?,?,?,?,?,?)',(*scope,request,signature,encoded(result),time.time()))
            record_receipt(conn,scope,result)
            RECEIPT_CHANGES[0] += 1
        if not needs_approval:
            try: self._start(scope,request,tool,False)
            except HTTPException as error:
                # A v3 tool that could not start is a failed receipt (capacity, not_started), not a request error.
                if not v3 or error.status_code not in (429,503): raise
        return answer(scope,request)

    def decide(self, scope, request, value):
        from fastapi import HTTPException
        if set(value)!={'proposal_id','decision'} or value['decision'] not in ('approve','approve_call','deny'):
            raise HTTPException(400,'Invalid approval decision')
        current=self.status(scope,request)
        if not current.get('proposal') or not isinstance(value['proposal_id'],str) or not value['proposal_id'].isascii() or not secrets.compare_digest(current['proposal']['id'],value['proposal_id']):
            raise HTTPException(409,'Approval proposal mismatch')
        if current['status']!='needs_approval': return current
        if value['decision']=='deny':
            with self.db() as conn:
                row=self._row(conn,scope,request);stored=json.loads(row['payload'])
                if stored['status']=='needs_approval':
                    stored.update(status='denied',reason='Owner denied this operation');self._save(conn,scope,request,stored)
            return self.status(scope,request)
        tool=next((t for t in self.catalog(scope[2],discover=False) if t['tool_id']==current['tool_id']),None)
        if not tool:
            with self.db() as conn:
                stored=json.loads(self._row(conn,scope,request)['payload'])
                if stored['status']=='needs_approval':
                    stored.update(status='failed',reason='Tool changed; rediscover before a new proposal',_error_code='tool_changed');self._save(conn,scope,request,stored)
            return self.status(scope,request)
        if value['decision']=='approve_call' and tool.get('_kind')=='hermes':
            raise HTTPException(409,'This tool needs approval each time')
        self._start(scope,request,tool,True,allow_call=value['decision']=='approve_call')
        return self.status(scope,request)

    def cancel(self, scope, request):
        self.status(scope,request)
        with self.db() as conn:
            value=json.loads(self._row(conn,scope,request)['payload'])
            if value['status'] in ('ready','needs_approval','transferred'):
                value.update(status='cancelled',reason='Cancelled before execution')
            elif value['status']=='running':
                value.update(status='uncertain',reason='Cancelled after execution started; inspect external state before retrying')
            self._save(conn,scope,request,value)
        return self.status(scope,request)

    def _start(self, scope, request, tool, approved, allow_call=False, transfer_job=None):
        from fastapi import HTTPException
        if transfer_job:
            sys.modules['beacon_voice_continuation'].native_binding(self.mobile,transfer_job)
        if not SLOTS.acquire(blocking=False):
            with self.db() as conn:
                value=json.loads(self._row(conn,scope,request)['payload'])
                if value['status']=='ready':
                    value.update(status='failed',reason='Execution capacity reached; operation was not started',_error_code='capacity')
                    self._save(conn,scope,request,value)
            raise HTTPException(429,'Tool execution capacity reached')
        submitted = False
        try:
            with self.db() as conn:
                conn.execute('BEGIN IMMEDIATE')
                value=json.loads(self._row(conn,scope,request)['payload'])
                expected='transferred' if transfer_job else 'needs_approval' if approved else 'ready'
                if value['status']!=expected: return
                if transfer_job and value.get('_follow_job')!=transfer_job: raise HTTPException(409,'Continuation identity changed')
                if approved and time.time()>value['_expires']:
                    value['status']='expired';self._save(conn,scope,request,value);return
                if allow_call:
                    try: self.mobile.owned(conn,scope[3],scope[0],scope[2],True)
                    except (LookupError,ValueError):
                        raise HTTPException(409,'Call is closed or unavailable; no allowance was granted') from None
                    conn.execute('''DELETE FROM call_tool_allowances WHERE NOT EXISTS
                        (SELECT 1 FROM calls c WHERE c.id=call_id AND c.owner=call_tool_allowances.owner
                         AND c.profile=call_tool_allowances.profile AND c.closed=0 AND c.created>?)''',
                        (time.time()-4*3600,))
                    existing=conn.execute('''SELECT 1 FROM call_tool_allowances
                        WHERE owner=? AND provider=? AND profile=? AND call_id=? AND tool_name=?''',(*scope,tool['name'])).fetchone()
                    if not existing:
                        count=conn.execute('SELECT COUNT(*) FROM call_tool_allowances WHERE owner=? AND provider=? AND profile=? AND call_id=?',scope).fetchone()[0]
                        if count>=MAX_CALL_ALLOWANCES: raise HTTPException(429,'Call tool allowance capacity reached')
                        if conn.execute('SELECT COUNT(*) FROM call_tool_allowances').fetchone()[0]>=MAX_ALLOWANCES:
                            raise HTTPException(429,'Tool allowance capacity reached')
                    conn.execute('INSERT OR REPLACE INTO call_tool_allowances VALUES(?,?,?,?,?,?,?)',
                        (*scope,tool['tool_id'],tool['name'],time.time()))
                if approved: value['approved_by']='owner'
                value.update(status='running',_started=time.time(),_boot=BOOT,_producer=producer_identity())
                self._save(conn,scope,request,value)
            context=contextvars.copy_context()
            try:
                operation={**tool,'read_only':value.get('_read_only',tool.get('read_only',False))}
                POOL.submit(context.run,self._run,scope,request,operation,value['_arguments'],bool(value.get('approved_by')),
                            value.get('_session_id',scope[3]),time.perf_counter())
            except Exception:
                with self.db() as conn:
                    row=self._row(conn,scope,request)
                    if row:
                        value=json.loads(row['payload'])
                        if value['status']=='running':
                            value.update(status='failed',reason='Tool execution could not be started',_error_code='not_started')
                            self._save(conn,scope,request,value)
                raise HTTPException(503,'Tool execution could not be started') from None
            submitted = True
        finally:
            if not submitted: SLOTS.release()

    def _run(self, scope, request, tool, arguments, approved, session_id, queued_at=None):
        from fastapi import HTTPException
        # monotonic ticks at ~15.6 ms on Windows, so durations use perf_counter.
        started=time.perf_counter()
        queued_at=started if queued_at is None else queued_at
        timing={'queue':(started-queued_at)*1000,'authority':0,'catalogue':0,'profile':0,'execute':0}
        dispatched=False
        try:
            # Recheck authority and config at the last boundary before the RPC.
            with self.mobile.connect() as conn:
                try: self.mobile.owned(conn,scope[3],scope[0],scope[2],True)
                except ValueError:
                    row=self._row(conn,scope,request)
                    value=json.loads(row['payload']) if row else {}
                    job=conn.execute('SELECT * FROM jobs WHERE id=? AND owner=? AND provider=? AND profile=? AND call_id=? AND tool_request=? AND submission_digest=?',
                        (value.get('_follow_job'),*scope,request,row['signature'] if row else '')).fetchone()
                    if not job or job['stored']!=session_id: raise
                    self.mobile.owned(conn,scope[3],scope[0],scope[2],False)
                    if job['transfer']: sys.modules['beacon_voice_continuation'].native_binding(self.mobile,job['id'])
            timing['authority']=(time.perf_counter()-started)*1000
            # Catalogue discovery releases its profile scope before the store lock is needed below.
            phase=time.perf_counter()
            try: current=next((t for t in self.catalog(scope[2],discover=False) if t['tool_id']==tool['tool_id']),None)
            finally: timing['catalogue']=(time.perf_counter()-phase)*1000
            if not current: raise HTTPException(409,'Tool configuration changed')
            current_read_only=tool_read_only(current,arguments)
            if current_read_only!=tool['read_only']: raise HTTPException(409,'Tool access classification changed')
            current={**current,'read_only':current_read_only}
            phase=time.perf_counter()
            # Check the store before entering the profile scope to keep one global lock order.
            if self.status(scope,request)['status']!='running':
                raise HTTPException(409,'Tool admission cancelled or expired')
            cfg=self.mobile.settings()
            if (cfg.get('owner_id')!=scope[0] or cfg.get('owner_provider')!=scope[1]
                    or 'profiles' in cfg and scope[2] not in cfg['profiles']):
                raise HTTPException(403,'Owner authority changed')
            timing['authority']+=(time.perf_counter()-phase)*1000
            phase=time.perf_counter()
            def execute(_):
                nonlocal dispatched
                timing['profile']=(time.perf_counter()-phase)*1000
                execution=time.perf_counter()
                try:
                    with self.db() as conn:
                        original=json.loads(self._row(conn,scope,request)['payload'])
                    if self._native_backend:
                        with self.mobile.connect() as conn:
                            call=self.mobile.owned(conn,scope[3],scope[0],scope[2],False)
                        if (call['conversation']!=session_id or call.get('principal') and call['principal']!=original.get('_principal') or
                                call.get('native_home') and call['native_home']!=sys.modules['beacon_native'].profile_fingerprint(scope[2])):
                            raise HTTPException(409,'Original call binding changed')
                    options={'principal':original.get('_principal')} if self._native_backend else {}
                    if original.get('_native_claim'):
                        with sys.modules['beacon_voice_continuation'].original_dispatch(self.mobile,original['_follow_job'],current,arguments):
                            dispatched=True
                            return self.backend.execute(current,arguments,scope,approved,session_id=session_id,**options)
                    dispatched=True
                    return self.backend.execute(current,arguments,scope,approved,session_id=session_id,**options)
                finally: timing['execute']=(time.perf_counter()-execution)*1000
            try: raw=self.execution_scoped(scope[2],execute)
            finally:
                if not dispatched: timing['profile']=(time.perf_counter()-phase)*1000
            if not isinstance(raw,str): raw=encoded(raw)
            # Hermes' memory tool refuses before it writes, so its error is a clean failure, not an unknown effect.
            state=outcome(raw,tool['read_only'] or tool.get('_inline')=='memory',own=bool(tool.get('_inline')))
            text=self.sanitize(raw,MAX_RESULT)
            try: result=json.loads(text)
            except ValueError: result={'text':text,'truncated':True}
            needs_auth=state!='completed' and auth_problem(result)
            if needs_auth:
                result={'error':'This tool needs you to connect it in Hermes before it can run. Open Hermes, connect it, then ask again.',
                        'error_code':'needs_auth'}
            oversized=len(encoded(result).encode())>MAX_RESULT
            if oversized: result={'text':text.encode()[:MAX_RESULT//8].decode('utf-8',errors='ignore'),'truncated':True}
            update={'status':state,'result':result,'truncated':len(raw)>MAX_RESULT or oversized}
            if (current.get('_kind')=='hermes' and (current.get('_raw'),current.get('_toolset')) in BEACON_READ_ONLY_ACTIONS
                    and isinstance(result,dict) and result.get('error')=='busy' and type(result.get('not_started')) is bool):
                # A takeover during a write may follow an input. Keep its uncertainty and tell the call why the phone stopped.
                update.update(status='failed' if result['not_started'] else state,_error_code='phone_in_use',reason="You're using the phone")
            elif state!='completed':
                update['_error_code']='needs_auth' if needs_auth else 'tool_error' if state=='failed' else 'outcome_unknown'
                # receipt_v3 gives a call `reason`, not the failed result: without this the model saw only "failed" and
                # guessed (owner's Google tools, 25 Nov). One short line, never the OAuth URL.
                if needs_auth: update['reason']='This tool needs you to connect it in Hermes before it can run.'
                else:
                    line=error_line(result)
                    if line: update['reason']=line
        except HTTPException as error:
            changed=not dispatched and error.detail in ('Tool configuration changed','Tool access classification changed')
            update={'status':'uncertain' if dispatched and not tool['read_only'] else 'failed',
                    'reason':'Tool returned an HTTP failure after dispatch' if dispatched else 'Call authority or tool configuration changed before execution',
                    'error_code':'tool_http_failure' if dispatched else 'admission_rejected','http_status':error.status_code,
                    '_error_code':('tool_http_failure' if tool['read_only'] else 'outcome_unknown') if dispatched else 'tool_changed' if changed else 'admission_rejected'}
        except Exception:
            uncertain=dispatched and not tool['read_only']
            update={'status':'uncertain' if uncertain else 'failed',
                    'reason':'Tool outcome unavailable; inspect external state before retrying' if uncertain else
                            'Read-only tool failed' if dispatched else 'Tool failed before execution',
                    '_error_code':'outcome_unknown' if uncertain else 'tool_error' if dispatched else 'not_started'}
        finally:
            timing['total']=(time.perf_counter()-queued_at)*1000
            timing={name:round(value,3) for name,value in timing.items()}
            logger.info('Beacon call tool timing queue_ms=%s authority_ms=%s catalogue_ms=%s profile_ms=%s execute_ms=%s total_ms=%s',
                *(timing[name] for name in ('queue','authority','catalogue','profile','execute','total')))
            try:
                with self.db() as conn:
                    value=json.loads(self._row(conn,scope,request)['payload'])
                    # A timeout is terminal: a late return cannot manufacture certainty.
                    if value['status']=='running' and value.get('_boot')==BOOT and producer_running(value):
                        value.update(update,_timings_ms=timing,_dispatched=dispatched);self._save(conn,scope,request,value)
            finally: SLOTS.release()
