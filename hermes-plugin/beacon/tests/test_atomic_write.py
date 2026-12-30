"""A save that lands whole, and a read that keeps its answer, while Windows holds the file open for a moment.

Join8 (10 Dec) failed one phone test with ``PermissionError: [WinError 5] Access is denied`` at the ``os.replace`` inside
``agent_phone_install._write_json``: on Windows a replace fails while another process (an antivirus scanner, the search
indexer, a reader thread) has the target open for a moment, and owners run Hermes on Windows too. Then a save landing on the
phone's pointer made a read of it look like "no phone is set up", and a task failed with "This chat no longer has access to
this phone" while the save was in flight (11 Dec). Every save and every read of a file the plugin replaces goes through
``atomic_write.py`` now: a temp file unique to the writing thread, a bounded retry of that one Windows hold, then the error
itself, and no temp file left behind.

These tests hold the file the way such a process does, so the retry is proven rather than assumed: the same replace and the
same read fail at once while the hold lasts, and both land as soon as it is released.
"""
import contextlib
import ctypes
import importlib.util
import json
import os
import sys
import threading
import time
from pathlib import Path

import pytest

PLUGIN = Path(__file__).resolve().parents[1]
WINDOWS = pytest.mark.skipif(os.name != 'nt', reason='a Windows sharing violation is what this covers')


def _load(name):
    key = 'beacon_' + name
    if key not in sys.modules:
        spec = importlib.util.spec_from_file_location(key, PLUGIN / f'{name}.py')
        module = importlib.util.module_from_spec(spec)
        sys.modules[key] = module
        spec.loader.exec_module(module)
    return sys.modules[key]


inst = _load('agent_phone_install')


@contextlib.contextmanager
def _held(path):
    """``path`` open with no sharing at all: every other open of it, the one ``os.replace`` needs included, fails until this closes.

    Yields an idempotent release, so a timer can release the hold in the middle of a write.
    """
    from ctypes import wintypes
    kernel32 = ctypes.WinDLL('kernel32', use_last_error=True)
    kernel32.CreateFileW.argtypes = [wintypes.LPCWSTR, wintypes.DWORD, wintypes.DWORD, ctypes.c_void_p, wintypes.DWORD,
                                     wintypes.DWORD, wintypes.HANDLE]
    kernel32.CreateFileW.restype = wintypes.HANDLE
    kernel32.CloseHandle.argtypes = [wintypes.HANDLE]
    handle = kernel32.CreateFileW(str(path), 0x80000000, 0, None, 3, 0, None)  # GENERIC_READ, no sharing, OPEN_EXISTING
    if handle == wintypes.HANDLE(-1).value:
        raise ctypes.WinError(ctypes.get_last_error())
    closed = []

    def release():
        if not closed:
            closed.append(True)
            kernel32.CloseHandle(handle)

    try:
        yield release
    finally:
        release()


@WINDOWS
def test_a_phone_save_lands_when_the_target_is_held_for_a_moment(tmp_path):
    """Join8's failure itself: the target held exactly while a save puts its new copy in place."""
    target = tmp_path / 'run' / 'agent-phone.json'
    target.parent.mkdir(parents=True)
    target.write_text('{"old": true}', encoding='utf-8')
    other = tmp_path / 'other.json'
    other.write_text('{"other": true}', encoding='utf-8')
    with _held(target) as release:
        with pytest.raises(PermissionError):  # the hold really does refuse a replace: the call join8 failed on, same file
            os.replace(other, target)
        threading.Timer(0.3, release).start()
        inst._write_json(target, {'new': True})
    assert json.loads(target.read_text(encoding='utf-8')) == {'new': True}
    assert sorted(path.name for path in tmp_path.rglob('*')) == ['agent-phone.json', 'other.json', 'run']  # no temp left


@WINDOWS
def test_a_save_gives_up_at_its_bound_and_leaves_no_temp_behind(tmp_path):
    """A target held for longer than the bound: the save raises what it would have raised, and its temp file goes with it,
    so a file someone else holds open cannot fill the folder with copies of it."""
    target = tmp_path / 'agent-phone.json'
    target.write_text('{"old": true}', encoding='utf-8')
    started = time.monotonic()
    with _held(target):
        with pytest.raises(PermissionError):
            inst._write_json(target, {'new': True})
    assert 0.5 <= time.monotonic() - started < 5, 'the write retried for a while and then gave up'
    assert json.loads(target.read_text(encoding='utf-8')) == {'old': True}  # the copy on disk is still whole
    assert [path.name for path in tmp_path.iterdir()] == ['agent-phone.json']


def test_each_thread_gets_its_own_temp_file_name(tmp_path):
    """Two threads saving one target at once must not share a temp file: each would write into the other's copy."""
    atomic = _load('atomic_write')
    target = tmp_path / 'state.json'
    names = []

    def take():
        names.append(atomic.temp(target))

    threads = [threading.Thread(target=take) for _ in range(4)]
    for thread in threads:
        thread.start()
    for thread in threads:
        thread.join()
    names.append(atomic.temp(target))
    assert len(set(names)) == 5, names
    assert all(name.parent == target.parent and name.name.startswith('state.json') and name.name.endswith('.tmp')
               for name in names)


def test_write_without_parents_refuses_a_missing_folder_instead_of_recreating_it(tmp_path):
    atomic = _load('atomic_write')
    target = tmp_path / 'removed-profile' / 'plugins' / 'beacon' / '__init__.py'
    with pytest.raises(FileNotFoundError):
        atomic.write(target, 'data', parents=False)
    assert not (tmp_path / 'removed-profile').exists()


def test_no_module_keeps_its_own_replace():
    """One put-in-place, used everywhere: a save site written later cannot quietly skip the retry."""
    keeps = []
    for folder in (PLUGIN, PLUGIN / 'dashboard', PLUGIN / 'install'):
        for path in sorted(folder.glob('*.py')):
            if path.name != 'atomic_write.py' and 'os.replace(' in path.read_text(encoding='utf-8-sig'):
                keeps.append(path.relative_to(PLUGIN).as_posix())
    assert keeps == []


@WINDOWS
def test_a_read_waits_out_a_target_another_handle_holds(tmp_path):
    """The other face of the same moment: a save landing on the pointer made a read of it look like "no phone is set up",
    and a task failed with "This chat no longer has access to this phone" while the save was in flight."""
    target = tmp_path / 'agent-phone.json'
    target.write_text('{"folder": "phone", "profile": "default"}', encoding='utf-8')
    with _held(target) as release:
        with pytest.raises(PermissionError):  # the hold refuses a plain read too: the same call the driver's read failed on
            target.read_text(encoding='utf-8')
        threading.Timer(0.3, release).start()
        assert inst._host_module().read_json(target) == {'folder': 'phone', 'profile': 'default'}


@WINDOWS
def test_a_read_gives_up_at_its_bound_and_says_nothing_about_what_it_saw(tmp_path):
    """Held longer than the bound, the read answers what it always answered for an unreadable file (None, never half a
    record), after waiting about a second rather than at once."""
    target = tmp_path / 'agent-phone.json'
    target.write_text('{"folder": "phone"}', encoding='utf-8')
    started = time.monotonic()
    with _held(target):
        assert inst._host_module().read_json(target) is None
    assert 0.5 <= time.monotonic() - started < 5, 'the read waited for the hold and then gave up'
