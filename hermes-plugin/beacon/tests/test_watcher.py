import asyncio
import subprocess
import sys
import threading
from pathlib import Path
from types import SimpleNamespace

import pytest
from test_mobile import harness

ROOT = Path(__file__).resolve().parents[1]


@pytest.mark.asyncio
async def test_watcher_pushes_later_profiles_after_one_profile_raises(harness,monkeypatch):
    api,_,cfg,_,_=harness
    cfg['profiles']=['first','second']
    pushed=[];second_push=threading.Event()
    monkeypatch.setattr(api.mobile,'settings',lambda profile=None:cfg)
    monkeypatch.setattr(api,'_warm_profile',lambda *_args:None)
    def watch(owner,provider,profile):
        if profile=='first': raise RuntimeError('first profile failed')
    def push(owner,profile,ring):
        pushed.append((profile,ring))
        if profile=='second': second_push.set()
    monkeypatch.setattr(api,'watch',watch)
    monkeypatch.setattr(api,'push',push)
    api._jobs_warming.clear()
    await api.start_watcher()
    try:
        # Waits for the real condition: the later profile's push. One pass reads settings, the jobs version, watch and push for
        # each profile on worker threads beside the start's own background work, so on a loaded machine it can take well over a second.
        assert await asyncio.to_thread(second_push.wait,10)
    finally:
        await api.stop_watcher()

    assert pushed[:2]==[('first',True),('second',False)]  # the failed watch rang nothing, so its push does


def test_failed_proactive_rebuild_waits_ten_minutes_before_retry(harness,monkeypatch):
    api=harness[0]
    profile=('owner','default')
    api._jobs_retry_after={}
    api._jobs_warming.add(profile)
    attempts=[]
    def fail_rebuild(*args):
        attempts.append(True)
        raise RuntimeError('rebuild failed')
    monkeypatch.setattr(api.proactive,'upgrade_jobs',fail_rebuild)

    api._warm_profile(*profile)
    api._warm_profile(*profile)

    assert profile not in api._jobs_warming
    assert len(attempts)==1
    assert api._jobs_retry_after[profile]-api.time.monotonic()>590


@pytest.mark.asyncio
async def test_live_watcher_resumes_jobs_after_native_disable_reenable(harness,monkeypatch):
    from test_mobile import load_private
    from test_proactive import _fake_cron
    api,_,cfg,home,_=harness
    jobs,_=_fake_cron(api,monkeypatch,home)
    cron=sys.modules['hermes_cli.web_server_cron'];mutate=cron._mutate_cron_for_profile
    def change(profile,action,job_id,changes=None):
        if action=='pause_job':
            next(job for job in jobs if job['id']==job_id)['enabled']=False
            return True
        return mutate(profile,action,job_id,changes)
    monkeypatch.setattr(cron,'_mutate_cron_for_profile',change)
    monkeypatch.setitem(sys.modules,'cron.notepad',SimpleNamespace(get_note=lambda *args:None,set_note=lambda *args:None))
    for name in ('enabled','setup_complete'):
        api.proactive._meta_set(api.mobile,api.proactive._key('owner','default',name),'1')
    plugin=load_private('__init__')
    ticks=asyncio.Queue();steps=asyncio.Queue();warmed=threading.Event()
    async def tick(_delay):
        ticks.put_nowait(None)
        await steps.get()
    monkeypatch.setattr(api,'asyncio',SimpleNamespace(create_task=asyncio.create_task,to_thread=asyncio.to_thread,
        sleep=tick,CancelledError=asyncio.CancelledError))
    for name in ('watch','push'):
        monkeypatch.setattr(api,name,lambda *args:None)
    warm=api._warm_profile
    def warm_profile(*args):
        warm(*args)
        warmed.set()
    monkeypatch.setattr(api,'_warm_profile',warm_profile)
    await api.start_watcher()
    try:
        await asyncio.wait_for(ticks.get(),2)
        assert await asyncio.to_thread(warmed.wait,2)
        assert len(jobs)==2 and all(job['enabled'] for job in jobs)
        saved=dict(cfg);cfg.clear()
        plugin.pause_proactive_jobs()
        assert all(not job['enabled'] for job in jobs)
        assert api.proactive._meta_get(api.mobile,api.proactive._key('owner','default','jobs-version')) is None
        steps.put_nowait(None)
        await asyncio.wait_for(ticks.get(),2)
        assert all(not job['enabled'] for job in jobs)
        warmed.clear();cfg.update(saved)
        steps.put_nowait(None)
        await asyncio.wait_for(ticks.get(),2)
        assert await asyncio.to_thread(warmed.wait,2)
        assert len(jobs)==2 and all(job['enabled'] for job in jobs)
    finally:
        await api.stop_watcher()


@pytest.mark.asyncio
async def test_live_watcher_keeps_one_warm_in_flight_while_version_is_invalid(harness,monkeypatch):
    api=harness[0]
    ticks=asyncio.Queue();steps=asyncio.Queue();entered=threading.Event();release=threading.Event();finished=threading.Event()
    attempts=[]
    def upgrade(*args):
        attempts.append(True);entered.set()
        try:
            if not release.wait(3): raise TimeoutError('fixture warm release timeout')
        finally:
            finished.set()
    async def tick(_delay):
        ticks.put_nowait(None)
        await steps.get()
    monkeypatch.setattr(api,'asyncio',SimpleNamespace(create_task=asyncio.create_task,to_thread=asyncio.to_thread,
        sleep=tick,CancelledError=asyncio.CancelledError))
    monkeypatch.setattr(api.proactive,'upgrade_jobs',upgrade)
    for name in ('watch','push'):
        monkeypatch.setattr(api,name,lambda *args:None)
    await api.start_watcher()
    try:
        await asyncio.wait_for(ticks.get(),2)
        assert await asyncio.to_thread(entered.wait,1)
        for _ in range(2):
            steps.put_nowait(None)
            await asyncio.wait_for(ticks.get(),2)
        assert attempts==[True]
    finally:
        release.set()
        await asyncio.to_thread(finished.wait,2)
        await api.stop_watcher()


def forget_profile_pace(pace):
    """Start from a cold watcher."""
    pace._PROFILE_HOT.clear(); pace._PROFILE_PASSED.clear()


def test_an_idle_profile_is_watched_every_fifteen_seconds(harness):
    """209: the watcher ran the slow reads for every profile every 3 s, seven queries each, with no phone anywhere near.

    A profile with no phone and no turn for ten minutes runs them every fifteen seconds; a phone poll or a hook makes it hot at once."""
    api = harness[0]
    pace = api.mobile
    forget_profile_pace(pace)
    owner, profile = 'owner', 'default'
    now = api.time.time()

    # A profile nothing has marked yet counts as hot for this process's first ten minutes, so a restart behaves as before.
    assert pace.profile_pass_due(owner, 'fresh', {}, at=now)
    pace.note_profile_pass(owner, 'fresh', at=now)
    assert pace.profile_pass_due(owner, 'fresh', {}, at=now + 3)

    # Ten minutes with no phone and no turn: every three seconds no longer runs them, every fifteen does.
    idle = {profile: now - pace.IDLE_PROFILE_SECONDS - 1}
    assert pace.profile_pass_due(owner, profile, idle, at=now)
    pace.note_profile_pass(owner, profile, at=now)
    assert not pace.profile_pass_due(owner, profile, idle, at=now + 3)
    assert not pace.profile_pass_due(owner, profile, idle, at=now + 14)
    assert pace.profile_pass_due(owner, profile, idle, at=now + 15)

    # A phone poll makes it hot: the very next pass runs them.
    pace.note_profile_hot(owner, profile, at=now + 16)
    assert pace.profile_pass_due(owner, profile, idle, at=now + 17)


def test_a_phone_poll_keeps_its_profiles_hot(harness):
    api, client, _, _, _ = harness
    pace = api.mobile
    forget_profile_pace(pace)
    owner = api.mobile.settings().get('owner_id') or ''
    now = api.time.time()
    idle = {'default': now - pace.IDLE_PROFILE_SECONDS - 1}
    pace.note_profile_pass(owner, 'default', at=now)
    assert not pace.profile_pass_due(owner, 'default', idle, at=now)

    client.get('/api/plugins/beacon/mobile/notifications/events')

    assert pace.profile_pass_due(owner, 'default', idle, at=api.time.time() + 1)


def test_a_hermes_hook_leaves_a_mark_the_watcher_reads(harness, monkeypatch):
    """209's Hermes half: the hooks for a turn in a profile (completion, question, approval) leave a mark in the store, not in memory.

    Cron and the other platforms fire those hooks in the gateway's own process (gateway/run_bootstrap.py:486), whose memory the dashboard
    never reads, so the mark has to be the meta row the watcher's pass reads."""
    from test_mobile import load_private
    api, _, cfg, _, _ = harness
    pace = api.mobile
    forget_profile_pace(pace)
    entry = load_private('__init__')
    monkeypatch.setattr(entry, 'current_profile', lambda settings: 'default')
    monkeypatch.setattr(entry, '_desk_can_alert', lambda: True)  # keeps the completion off the phone, which this test does not read
    owner = cfg.get('owner_id') or ''
    now = api.time.time()
    idle = {'default': now - pace.IDLE_PROFILE_SECONDS - 1}
    pace.note_profile_pass(owner, 'default', at=now)
    assert not pace.profile_pass_due(owner, 'default', idle, at=now)

    entry.native_completion(session_id='owned-chat', turn_id='turn', completed=True)

    marks = pace.profile_hot_marks(owner)
    assert marks.get('default', 0) >= now
    assert pace.profile_pass_due(owner, 'default', marks, at=api.time.time() + 1)


def test_a_hot_mark_written_by_another_process_is_seen_by_the_next_pass(harness):
    """209: `_PROFILE_HOT` lived in memory, so a cron job finishing in the gateway process marked a dict the dashboard never read.

    The second process is a real Python: it opens the same store and leaves the mark through the plugin's own writer."""
    api = harness[0]
    pace = api.mobile
    forget_profile_pace(pace)
    owner, profile = 'owner', 'default'
    now = api.time.time()
    idle = {profile: now - pace.IDLE_PROFILE_SECONDS - 1}
    pace.note_profile_pass(owner, profile, at=now)
    assert not pace.profile_pass_due(owner, profile, idle, at=now)

    script = ('import sys; sys.path.insert(0, %r); import mobile; '
              'mobile.protect = lambda path: path.mkdir(parents=True, exist_ok=True); '
              'mobile.note_profile_hot_shared(%r, %r)' % (str(ROOT), owner, profile))
    ran = subprocess.run([sys.executable, '-c', script], capture_output=True, text=True, timeout=120)
    assert ran.returncode == 0, ran.stderr[-400:]

    marks = pace.profile_hot_marks(owner)
    assert marks.get(profile, 0) >= now
    assert pace.profile_pass_due(owner, profile, marks, at=api.time.time() + 3)


@pytest.mark.asyncio
async def test_an_idle_profile_is_still_pushed_on_every_pass(harness, monkeypatch):
    """209: an idle profile skipped the whole pass, so a phone living on FCM waited out fifteen seconds for a notice already written.

    Push, held posts and unended calls carry work that is already done and run every pass; only the two slow reads wait for the pace."""
    api, _, cfg, _, _ = harness
    pace = api.mobile
    forget_profile_pace(pace)
    owner = cfg['owner_id']
    now = api.time.time()
    pace.note_profile_pass(owner, 'default', at=now)
    marks = {'default': now - pace.IDLE_PROFILE_SECONDS - 1}
    monkeypatch.setattr(api.mobile, 'profile_hot_marks', lambda owner: marks)
    calls = {'watch': 0, 'chats': 0, 'push': 0, 'sweep': 0, 'flush': 0}
    for name, label in (('watch', 'watch'), ('_watch_chats', 'chats'), ('push', 'push'),
                        ('sweep_unended_calls', 'sweep'), ('flush_held_posts', 'flush')):
        monkeypatch.setattr(api, name, lambda *args, _label=label: calls.__setitem__(_label, calls[_label] + 1))
    monkeypatch.setattr(api.mobile, 'phone_requests_sweep', lambda: None)
    monkeypatch.setattr(api.sys.modules['beacon_agent_phone_api'], 'sweep_approvals', lambda *args: None)
    monkeypatch.setattr(api.mobile, 'check_release', lambda *args: None)
    monkeypatch.setattr(api.admin, 'turn_on_for_profiles', lambda profiles: None)
    ticks = asyncio.Queue(); steps = asyncio.Queue()

    async def tick(_delay):
        ticks.put_nowait(None)
        await steps.get()
    monkeypatch.setattr(api, 'asyncio', SimpleNamespace(create_task=asyncio.create_task, to_thread=asyncio.to_thread,
                                                        sleep=tick, CancelledError=asyncio.CancelledError))
    await api.start_watcher()
    try:
        for _ in range(3):
            await asyncio.wait_for(ticks.get(), 5)
            steps.put_nowait(None)
    finally:
        await api.stop_watcher()

    assert calls == {'push': 3, 'sweep': 3, 'flush': 3, 'watch': 0, 'chats': 0}
