"""One put-in-place for every file this plugin saves, and the short wait Windows needs while another process holds that file.

A save writes a temp file beside its target and replaces the target with it, so a reader sees the old file or the new one and
never half of either. On Windows a replace and a read both fail while another process has the same file open for a moment (an
antivirus scanner, the search indexer, a reader thread, a save landing): ``PermissionError: [WinError 5] Access is denied``,
32 (sharing violation) or 33 (lock violation). Join8 (10 Dec) failed a save that way, then a read of the same pointer while a
save was landing looked like "no phone is set up" (11 Dec, this lane).

``replace`` and ``read_text`` retry only that hold - those three errors, and the bare ``EACCES`` a Windows ``open`` for
reading reports instead of them - ten times about a tenth of a second apart, and then raise the error the caller would have
got; every other error goes straight through, and on POSIX, which has no ``winerror``, both are ``os``'s own call unchanged.
``write`` is the whole save: a temp name no other thread or process writing that target will pick, the file written there,
``replace``, and the temp removed if anything fails, so a failed save leaves no copy behind and no write is dropped quietly.
"""
import contextlib
import errno
import os
import threading
import time
from pathlib import Path

# The three Windows errors another process's hold on a file gives, in place of the replace or the read.
HELD_OPEN = frozenset({5, 32, 33})
ATTEMPTS = 10
PAUSE = 0.1  # about a second in all: longer than any scanner's hold on one file, short enough to give up on a real lock


def _held(error):
    """Another process having the file open, in either of Windows' spellings: the native error, or the C runtime's EACCES.

    ``os.replace`` keeps the native code (5, 32 or 33); an ``open`` for reading goes through the C runtime, which reports only
    EACCES, so an ACL denial is retried too: it comes back as the same error about a second later.
    """
    return getattr(error, 'winerror', None) in HELD_OPEN or (os.name == 'nt' and error.errno == errno.EACCES)


def _attempt(call):
    """``call()``, retried while Windows reports the file held open by another process; then the error itself."""
    for attempt in range(1, ATTEMPTS + 1):
        try:
            return call()
        except OSError as error:
            if attempt == ATTEMPTS or not _held(error):
                raise
            time.sleep(PAUSE)


def replace(src, dst):
    """``os.replace``, retried while Windows says another process holds the target; then the error itself."""
    _attempt(lambda: os.replace(src, dst))


def read_text(path, encoding='utf-8'):
    """The text at ``path``, retried while Windows says another process holds the file for a moment."""
    return _attempt(lambda: Path(path).read_text(encoding=encoding))


def temp(path):
    """A temp name for ``path`` that no other thread or process saving the same target will pick."""
    path = Path(path)
    return path.with_name(f'{path.name}.{os.getpid()}.{threading.get_ident()}.tmp')


def write(path, data, mode=None, parents=True):
    """Writes ``data`` (str as UTF-8, or bytes) at ``path`` in one step; ``mode`` is the new file's permissions at its creation;
    ``parents=False`` requires the folder to exist and never recreates it."""
    path = Path(path)
    if parents:
        path.parent.mkdir(parents=True, exist_ok=True)
    tmp = temp(path)
    try:
        payload = data.encode('utf-8') if isinstance(data, str) else data
        handle = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC | getattr(os, 'O_BINARY', 0),
                         0o666 if mode is None else mode)
        with os.fdopen(handle, 'wb') as out:
            out.write(payload)
        replace(tmp, path)
    except BaseException:
        with contextlib.suppress(OSError):
            tmp.unlink()
        raise
