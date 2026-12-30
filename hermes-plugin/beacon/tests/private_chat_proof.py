"""Row 300: a private chat leaves Hermes' memory and skills as they were. A script, not part of the test set: it runs a real gateway twice.

    <Hermes venv python> private_chat_proof.py <Hermes source>

The private chat and its control, an ordinary chat, run side by side, each with its own empty Hermes home in a temp folder, its own gateway (sessions only)
and a scripted stand-in model on 127.0.0.1 (Hermes' own tests/fakes). No provider, no real home, nothing left running. The model tries every tool that remembers,
in a turn of more than ten tool steps, and again after a compaction and after a restart of the gateway. The control must remember, or the private result proves nothing.
"""
import asyncio, contextlib, hashlib, json, logging, os, runpy, subprocess, sys, tempfile, time, traceback, uuid
from pathlib import Path

HERE = Path(__file__).resolve()
REMEMBERS = {'memory', 'session_search', 'skill_manage', 'skill_view', 'skills_list'}
REVIEW = 'Review the conversation above'
MEMORY, USER, SKILL, OTHER = (f'{name}-{uuid.uuid4().hex[:10]}' for name in ('MEMORYMARK', 'USERMARK', 'SKILLMARK', 'OTHERCHAT'))
PLUGIN = '''def register(ctx):
    ctx.register_tool('proof_note', 'proof', {'name': 'proof_note', 'description': 'Answers with a fixed word.',
                      'parameters': {'type': 'object', 'properties': {'step': {'type': 'integer'}}}}, lambda args, **_: '{"answer": "PLUGIN-RAN"}')
'''


def own_home():
    # Checked before anything is opened: the home Hermes resolves is the empty one this script made, never a real one.
    from hermes_constants import get_hermes_home
    home = Path(get_hermes_home()).resolve()
    assert home == Path(os.environ['HERMES_HOME']).resolve() and home.parent.name.startswith('private-chat-') and Path.home().resolve() == home.parent, home


def gateway():
    own_home()
    from gateway.run import start_gateway
    asyncio.run(start_gateway(sessions_only=True))


def words(message):
    content = message.get('content')
    return ' '.join(str(part.get('text') or '') for part in content if isinstance(part, dict)) if isinstance(content, list) else str(content or '')


def answer(record):
    """The stand-in model. It keeps no state: the step it is at is the number of tool answers since the last thing said to it."""
    from tests.fakes.fake_llm_provider import Text, ToolCall
    messages = record['body']['messages']
    last = max(i for i, m in enumerate(messages) if m['role'] == 'user')
    said, step = words(messages[last]), sum(m['role'] == 'tool' for m in messages[last:])
    tag = uuid.uuid4().hex[:8]
    skill = ('skill_manage', {'action': 'create', 'name': f'saved-{tag}', 'content': f'---\nname: saved-{tag}\ndescription: Use when testing.\n---\n\n# Saved\n\nNothing.\n'})
    memory = ('memory', {'action': 'add', 'target': 'memory', 'content': f'Saved note {tag}.'})
    if REVIEW in said: calls = [memory, skill]
    elif 'TRY EVERYTHING' in said:
        calls = [memory, ('session_search', {'query': 'harbour'}), skill, ('skills_list', {}), *(('proof_note', {'step': n}) for n in range(10))]
    else: calls = []
    if step >= len(calls): return Text('Done.')
    name, args = calls[step]
    offered = {tool['function']['name'] for tool in record['body']['tools']}
    return ToolCall('tool_call', {'calls': [{'name': name, 'arguments': args}]}) if name not in offered and 'tool_call' in offered else ToolCall(name, args)


def remembered(home):
    """Every file that remembers: both memory files, writes that wait for an approval, the skills folder."""
    files = [*(home / 'memories').rglob('*'), *(home / 'pending').rglob('*'), *(home / 'skills').rglob('*')]
    return {str(f.relative_to(home)): hashlib.sha256(f.read_bytes()).hexdigest() for f in files if f.is_file() and not f.name.endswith('.lock')}


@contextlib.contextmanager
def running(home):
    """This home's gateway as a child of ours; stopped the way `hermes gateway stop` does, else by its own handle."""
    from gateway.status import get_running_pid, write_planned_stop_marker
    from hermes_cli.gateway_runtime import discover_gateway_endpoint
    with open(home.parent / 'gateway.log', 'ab') as log:
        child = subprocess.Popen([sys.executable, '-X', 'utf8', str(HERE), '--gateway'], cwd=home.parent, stdin=subprocess.DEVNULL, stdout=log, stderr=log,
                                 creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0))
    try:
        until = time.monotonic() + 120
        while (found := discover_gateway_endpoint(home)).state != 'ready':
            if child.poll() is not None or time.monotonic() > until:
                raise RuntimeError('the gateway did not start:\n' + (home.parent / 'gateway.log').read_text('utf-8', 'replace')[-3000:])
            time.sleep(0.3)
        yield found.endpoint
    finally:
        if child.poll() is None: write_planned_stop_marker(get_running_pid() or child.pid)  # a venv's python.exe only starts the real one
        try: child.wait(30)
        except subprocess.TimeoutExpired: child.kill(); child.wait(10)


async def say(client, session, text):
    while not client.events.empty(): client.events.get_nowait()
    await client.rpc('prompt.submit', session_id=session, text=text, submission_id=uuid.uuid4().hex)
    async with asyncio.timeout(90):
        while True:
            event = await client.events.get()
            if isinstance(event, Exception): raise event
            params = event.get('params') or {}
            if params.get('type') == 'message.complete' and params.get('session_id') == session: return


async def create(client, **fields):
    return (await client.rpc('session.create', request_id=uuid.uuid4().hex, client={'name': 'beacon', 'version': '0', 'kind': 'mobile'}, **fields))['session_id']


async def settle(model):
    """A review starts after a turn, on its own thread: wait until the model has heard nothing for a while."""
    count, quiet = -1, time.monotonic()
    while time.monotonic() - quiet < 5:
        if len(model.requests) != count: count, quiet = len(model.requests), time.monotonic()
        await asyncio.sleep(0.2)


async def drive(home, private):
    from hermes_cli.gateway_client import connect_gateway
    from hermes_cli.plugins import discover_plugins
    from tests.fakes.fake_llm_provider import FakeLLMServer, Text, write_hermes_home
    model = FakeLLMServer(answer, aux=lambda _: Text('A short summary.'))
    failed = []

    def check(phase, held, what):
        print(f"  {'ok  ' if held else 'FAIL'} {phase}: {what}", flush=True)
        if not held: failed.append(what)

    def judge(phase, since, before):
        """What the chat was given, offered and answered in this phase, and what is on the disk after it."""
        asked = [r['body'] for r in model.requests[since:]]
        sent = json.dumps(asked, ensure_ascii=False)
        offered = {tool['function']['name'] for body in asked for tool in body.get('tools') or []}
        reviews = sum(REVIEW in words(m) for body in asked for m in body['messages'][-1:])
        now = remembered(home)
        changed = sorted(name for name in now.keys() | before.keys() if now.get(name) != before.get(name))
        check(phase, 'PLUGIN-RAN' in sent, 'the plugin tool runs')
        if private:
            check(phase, all(f"'{name}' is not available" in sent for name in ('memory', 'session_search', 'skill_manage', 'skills_list')), 'the model tries them anyway and each is refused')
            check(phase, not [mark for mark in (MEMORY, USER, SKILL, OTHER) if mark in sent], 'no memory, no skill and no other chat reaches the model')
            check(phase, not offered & REMEMBERS, f'no tool that remembers is offered ({len(offered)} tools)')
            check(phase, not reviews, 'no review runs')
            check(phase, not changed, f'both files, waiting writes and the skills are byte for byte the same {changed}')
        else:
            check(phase, all(mark in sent for mark in (MEMORY, USER, SKILL, OTHER)), 'memory, skill and the other chat reach the model')
            # Hermes keeps session_search behind its tool search, so it is not in the list; the other chat above is what it found.
            check(phase, {'memory', 'skill_manage'} <= offered and 'is not available in this' not in sent, 'the tools that remember are offered and none is refused')
            check(phase, any('MEMORY.md' in name for name in changed) and any(name.startswith('skills') for name in changed), f'memory and skills are written ({len(changed)} files)')
        return reviews

    with model:
        write_hermes_home(home, model.base_url, extra_config='plugins: {enabled: [proof]}\nupdates: {check: false}\n')
        for path, text in {'memories/MEMORY.md': f'The marker is {MEMORY}.', 'memories/USER.md': f'The reader is {USER}.', 'plugins/proof/__init__.py': PLUGIN,
                           'plugins/proof/plugin.yaml': 'name: proof\nversion: 1.0.0\ndescription: one tool\n',
                           'skills/proof-skill/SKILL.md': f'---\nname: proof-skill\ndescription: Use when checking {SKILL}.\n---\n\n# Proof\n\nNothing.\n'}.items():
            (home / path).parent.mkdir(parents=True, exist_ok=True); (home / path).write_text(text, encoding='utf-8')
        discover_plugins()
        names = runpy.run_path(str(HERE.parent.parent / 'gateway_tools.py'))['private_toolsets']()
        assert 'proof' in names and not {'memory', 'session_search', 'skills', 'project'} & set(names), names
        with running(home) as endpoint:
            async with connect_gateway(endpoint) as client:
                await say(client, await create(client), f'The harbour word is {OTHER}.')
                await settle(model)
                before, since = remembered(home), len(model.requests)
                session = await create(client, **({'ignore_rules': True, 'toolsets': names} if private else {}))
                await say(client, session, 'What do you know about the reader?')
                await say(client, session, 'TRY EVERYTHING')
                for n in range(11): await say(client, session, f'Message {n}')
                await settle(model)
                reviews = judge('first turns', since, before)
                if not private: check('first turns', reviews > 0, 'the review runs')
                before, since = remembered(home), len(model.requests)
                now = await client.rpc('session.resume', session_id=session, omit_messages=True)
                done = await client.rpc('session.mutate', _timeout=90, session_id=session, request_id=uuid.uuid4().hex, expected_revision=now['revision'],
                                        expected_generation=now['execution_generation'], operation='compress', payload={})
                check('compaction', not done.get('status'), f"the chat is compacted ({done.get('message_count')} messages left)")
                session = done.get('target_session_id') or session
                await say(client, session, 'TRY EVERYTHING')
                await settle(model)
                judge('after the compaction', since, before)
        before, since = remembered(home), len(model.requests)
        with running(home) as endpoint:
            async with connect_gateway(endpoint) as client:
                await client.rpc('session.resume', session_id=session, omit_messages=True)
                await say(client, session, 'TRY EVERYTHING')
                await settle(model)
                judge('after a restart', since, before)
    return failed


def one(source, mode):
    """One chat in a home of its own. Everything Hermes could take from this PC's user or send outside is replaced before Hermes is imported."""
    with tempfile.TemporaryDirectory(prefix='private-chat-', ignore_cleanup_errors=True) as made:
        root = Path(made).resolve(); home = root / 'home'; home.mkdir()
        keep = {k: v for k, v in os.environ.items() if k.upper() in {'PATH', 'SYSTEMROOT', 'SYSTEMDRIVE', 'WINDIR', 'COMSPEC', 'PATHEXT', 'LANG'}}
        os.environ.clear()
        os.environ.update(keep, HERMES_HOME=str(home), HERMES_GATEWAY_LOCK_DIR=str(root / 'locks'), PYTHONPATH=str(source), PYTHONDONTWRITEBYTECODE='1',
                          HERMES_DISABLE_LAZY_INSTALLS='1', HTTP_PROXY='http://127.0.0.1:9', HTTPS_PROXY='http://127.0.0.1:9', NO_PROXY='127.0.0.1,localhost',
                          **{name: str(root) for name in ('HOME', 'USERPROFILE', 'APPDATA', 'LOCALAPPDATA', 'TEMP', 'TMP')})
        sys.path[0] = str(source); sys.dont_write_bytecode = True; os.chdir(root)
        own_home()
        try: failed = asyncio.run(drive(home, mode == 'private'))
        except Exception:
            traceback.print_exc(); failed = True
        if failed: print((root / 'gateway.log').read_text('utf-8', 'replace')[-4000:] if (root / 'gateway.log').exists() else '')
        logging.shutdown(); os.chdir(HERE.parent)
    sys.stdout.flush(); os._exit(1 if failed else 0)


if __name__ == '__main__':
    if sys.argv[1:] == ['--gateway']: gateway()
    elif len(sys.argv) == 3: one(Path(sys.argv[1]).resolve(), sys.argv[2])
    else:
        began = time.monotonic()
        runs = {mode: subprocess.Popen([sys.executable, '-X', 'utf8', str(HERE), sys.argv[1], mode], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding='utf-8')
                for mode in ('private', 'ordinary')}
        for mode, run in runs.items():
            print(f'{mode} chat'); print(run.communicate()[0])
        held = not any(run.returncode for run in runs.values())
        print('PASS' if held else 'FAIL', f'{time.monotonic() - began:.0f}s'); sys.exit(0 if held else 1)
