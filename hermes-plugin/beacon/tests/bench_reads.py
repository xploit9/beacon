"""The read benchmark: every plugin read on a tap path, at all three sizes, with time, bytes and SQL statements.

Run it from ``hermes-plugin/beacon`` with the Hermes venv, on the plugin tree as it stands (base or fixed):

    HERMES_DISABLE_LAZY_INSTALLS=1 HERMES_AGENT_SOURCE=<hermes-agent> PYTHONPATH=<hermes-agent> \
        <hermes-agent>/venv/Scripts/python.exe -X utf8 tests/bench_reads.py --size all --runs 20

It prints one JSON line per size plus a markdown table, so a base run and a fixed run compare line for line. The
plugin is served by uvicorn on a loopback port in this process, so a request pays what a phone's request pays —
middleware, identity, the store read, the JSON encode and the response bytes — and a warm connection is reused.

Statement counts come from ``sqlite3.Connection.set_trace_callback``, installed on every connection the process opens,
so a per-chat query shows up as a count in the hundreds. Homes are built under ``--root`` (default: a temporary
directory this run removes) through the real store; every id, title and body is synthetic.
"""
import argparse
import importlib.util
import json
import sqlite3
import statistics
import sys
import tempfile
import threading
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
PLUGIN = HERE.parent

# `dashboard` is the header the stand-in middleware turns into a signed-in dashboard session (an issuer), which is the
# caller the plugin's `voice_principal` fires for. The phone sends none, so it takes the owner-slice read.
ENDPOINTS = [
    ('sessions', '/api/plugins/beacon/mobile/sessions?profile=default&include_archived=0', {}),
    ('sessions-principal', '/api/plugins/beacon/mobile/sessions?profile=default&include_archived=0',
     {'X-Bench-Session': 'dashboard'}),
    ('session', '/api/plugins/beacon/mobile/sessions/{chat}?profile=default', {}),
    ('history', '/api/plugins/beacon/mobile/history?profiles=all&limit=200', {}),
    ('threads', '/api/plugins/beacon/mobile/threads?profile=default', {}),
    ('threads-principal', '/api/plugins/beacon/mobile/threads?profile=default', {'X-Bench-Session': 'dashboard'}),
    ('calls', '/api/plugins/beacon/mobile/calls?profile=default&limit=50', {}),
    ('assistant', '/api/plugins/beacon/mobile/assistant-conversation?profile=default', {}),
    ('devices', '/api/plugins/beacon/devices', {}),
]


class Counter:
    """How many SQL statements the process ran, counted by a trace callback on every connection it opens."""

    def __init__(self):
        self.count = 0
        self._real = None

    def install(self):
        if self._real is not None: return self
        self._real = sqlite3.connect

        def connect(*args, **kwargs):
            connection = self._real(*args, **kwargs)
            connection.set_trace_callback(self.tick)
            return connection
        sqlite3.connect = connect
        return self

    def tick(self, statement):
        self.count += 1

    def reset(self):
        self.count = 0


COUNTER = Counter()


def plugin_api(size, root, profiles, background=False):
    """Load the plugin's dashboard module the way Hermes does (by path), on real stores and a stand-in session.list."""
    sys.path.insert(0, str(HERE))
    import perf_home
    from types import ModuleType
    redaction = ModuleType('agent.redact')
    try: redaction.__dict__.update(vars(importlib.import_module('agent.redact')))
    except ModuleNotFoundError: pass
    redaction.redact_sensitive_text = lambda value, **kwargs: value
    sys.modules['agent.redact'] = redaction
    name = 'bench_beacon_plugin_api'
    spec = importlib.util.spec_from_file_location(name, PLUGIN / 'dashboard' / 'plugin_api.py')
    api = importlib.util.module_from_spec(spec)
    sys.modules[name] = api
    spec.loader.exec_module(api)
    cfg = {'owner_id': 'owner', 'owner_provider': 'basic', 'profiles': profiles,
           'scheduled_callback_conversation_id': 'assistant-chat', 'archive_root': str(root / 'call-recordings')}
    api.mobile.settings = lambda profile=None: cfg
    api.mobile.home = lambda: root
    api.mobile.protect = lambda path: Path(path).mkdir(parents=True, exist_ok=True)
    server, stores = perf_home.server_for(size, root)
    import tui_gateway
    tui_gateway.server = server
    # session.list is Hermes' own bulk read; the plugin only calls it, so the benchmark answers it with the same
    # listing call Hermes makes (perf_home.listing_rows), never with a hand-made list.
    def rpc(owner, provider, method, params, principal=None, transport=None):
        assert method == 'session.list', method
        return perf_home.session_list(stores[params['profile']], params)
    api.native.rpc = rpc
    # The watcher is background work (notices, tool prefetch, call sweeps); a p50/p95 of one read must not include it.
    async def no_watcher(*args, **kwargs): return None
    if not background: api.start_watcher = no_watcher
    return api, stores


def serve(api):
    """Serve the plugin router on a loopback port with a synthetic verified session, as Hermes serves it."""
    from fastapi import FastAPI, Request
    from types import SimpleNamespace
    import uvicorn
    app = FastAPI()
    app.state.auth_required = True

    @app.middleware('http')
    async def session(request: Request, call_next):
        # The benchmark's own verification: the plugin never sees this in production, Hermes sets request.state.session.
        # The dashboard rows carry the issuer Hermes' verified login puts on a session, which is what makes the plugin's
        # voice_principal fire; the phone's rows carry none.
        issuer = 'dashboard' if request.headers.get('x-bench-session') == 'dashboard' else None
        request.state.session = SimpleNamespace(user_id='owner', provider='basic', display_name='Benchmark',
                                                issuer=issuer)
        return await call_next(request)

    app.include_router(api.router, prefix='/api/plugins/beacon')
    config = uvicorn.Config(app, host='127.0.0.1', port=0, log_level='error', lifespan='on')
    server = uvicorn.Server(config)
    thread = threading.Thread(target=server.run, name='bench-uvicorn', daemon=True)
    thread.start()
    deadline = time.monotonic() + 30
    while not server.started:
        if time.monotonic() > deadline: raise RuntimeError('benchmark server did not start')
        time.sleep(0.02)
    port = server.servers[0].sockets[0].getsockname()[1]
    return server, port


def get(connection, path, headers=None):
    """One GET over the warm connection: status, the bytes as sent, and the counter around the request."""
    connection.request('GET', path, headers=headers or {})
    response = connection.getresponse()
    body = response.read()
    return response, body


def measure(connection, path, runs, headers=None, warmup=3, before=None):
    """p50/p95 milliseconds, bytes on the wire, and SQL statements per request, over ``runs`` measured requests.

    ``before`` runs just before each measured request: the cold rows drop the plugin's saved answer first, so a
    first read after a chat changed is measured rather than the cache hit that follows it.
    """
    import gzip
    for _ in range(warmup):
        get(connection, path, headers)
    times, sizes, statements, statuses, payloads = [], [], [], set(), []
    for _ in range(runs):
        if before: before()
        COUNTER.reset()
        started = time.perf_counter()
        response, body = get(connection, path, headers)
        times.append((time.perf_counter() - started) * 1000)
        statuses.add(response.status)
        sizes.append(len(body))
        statements.append(COUNTER.count)
        if response.getheader('content-encoding') == 'gzip': body = gzip.decompress(body)
        payloads.append(len(body))
    return {'p50_ms': round(statistics.median(times), 2),
            'p95_ms': round(sorted(times)[max(0, int(len(times) * 0.95) - 1)], 2),
            'bytes': max(sizes), 'payload_bytes': max(payloads), 'sql': max(statements),
            'status': sorted(statuses), 'runs_ms': [round(value, 2) for value in times]}


def run(size, runs, root, args):
    import http.client
    import perf_home
    build_root = Path(root) / size
    started = time.perf_counter()
    perf_home.build(size, build_root)
    build_seconds = time.perf_counter() - started
    api, stores = plugin_api(size, build_root, perf_home.profile_names(size), args.background)
    foreign_write.stores = stores
    server, port = serve(api)
    connection = http.client.HTTPConnection('127.0.0.1', port, timeout=60)
    chat = 'chat-default-00000'
    rows = []
    try:
        for name, path, extra in ENDPOINTS:
            path = path.format(chat=chat)
            for label, headers in (('', dict(extra)), ('+gzip', {'Accept-Encoding': 'gzip', **extra})):
                result = measure(connection, path, runs, headers)
                result.update(endpoint=name + label, path=path, size=size)
                rows.append(result)
            # An unchanged re-read: the same read twice, the second time with the tag the first answer carried.
            response, _ = get(connection, path)
            tag = response.getheader('etag')
            if tag:
                again = measure(connection, path, runs, {'If-None-Match': tag})
                again.update(endpoint=name + '+etag', path=path, size=size, tag=tag)
                rows.append(again)
                if size in ('crowded', 'crowded-children') and name in ('sessions', 'history', 'sessions-principal'):
                    # The store moves before each read: the honest cost of the 304 the phone repeats on a busy store.
                    busy = measure(connection, path, runs, {'If-None-Match': tag}, before=lambda: foreign_write(api, size))
                    busy.update(endpoint=name + '+etag-busy', path=path, size=size, tag=tag)
                    rows.append(busy)
            if name in ('sessions', 'history'):
                cold = measure(connection, path, runs, before=api._read_cache.clear)
                cold.update(endpoint=name + '+cold', path=path, size=size)
                rows.append(cold)
            if name in ('sessions', 'history') and size in ('crowded', 'crowded-children'):
                # A store another identity keeps writing: what round 1 paid for the whole store on every read.
                busy = measure(connection, path, runs, before=lambda: foreign_write(api, size))
                busy.update(endpoint=name + '+busy', path=path, size=size)
                rows.append(busy)
    finally:
        connection.close()
        server.should_exit = True
        perf_home.close_stores(stores)
    print(json.dumps({'size': size, 'build_seconds': round(build_seconds, 1), 'results': rows}, sort_keys=True))
    print(markdown(rows))
    return rows


def foreign_write(api, size):
    """One more chat for another identity, before a measured read: the store moves, this owner's chats do not."""
    import itertools
    counter = foreign_write.counter = getattr(foreign_write, 'counter', itertools.count())
    from persistence.conversation.sessions import NewSession
    store = foreign_write.stores['default']
    store.sessions.create(NewSession(session_id='chat-default-busy-%05d' % next(counter), source='local',
                                     user_id='basic:someone-else'))


def markdown(rows):
    lines = ['| endpoint | status | p50 ms | p95 ms | bytes | payload bytes | SQL/req |', '|---|---|---|---|---|---|---|']
    for row in rows:
        lines.append('| %s | %s | %s | %s | %d | %d | %d |' % (
            row['endpoint'], ','.join(str(code) for code in row['status']), row['p50_ms'], row['p95_ms'],
            row['bytes'], row['payload_bytes'], row['sql']))
    return '\n'.join(lines)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--size', choices=['small', 'medium', 'large', 'crowded', 'crowded-children', 'all'], default='small')
    parser.add_argument('--runs', type=int, default=20)
    parser.add_argument('--root', default=None, help='where the synthetic homes are built (temporary by default)')
    parser.add_argument('--json-out', default=None, help='write every result line to this file as JSON')
    parser.add_argument('--background', action='store_true', help='leave the dashboard watcher running during the run')
    args = parser.parse_args(argv)
    COUNTER.install()
    sizes = ['small', 'medium', 'large', 'crowded', 'crowded-children'] if args.size == 'all' else [args.size]
    temporary = None if args.root else tempfile.TemporaryDirectory(prefix='beacon-perf-', ignore_cleanup_errors=True)
    root = Path(args.root or temporary.name)
    collected = []
    try:
        for size in sizes:
            collected.extend(run(size, args.runs, root, args))
    finally:
        if temporary is not None: temporary.cleanup()
    if args.json_out:
        Path(args.json_out).write_text(json.dumps(collected, indent=1), encoding='utf-8')


if __name__ == '__main__':
    main()
