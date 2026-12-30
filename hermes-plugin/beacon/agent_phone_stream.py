"""The agent phone's setup stream, protocol ``beacon-agent-phone-v1`` (EMU-DESIGN §4.2-§4.5).

Frames (S3): the emulator draws 720x1600 frames into one owner-only file in the phone's ``tmp/AndroidEmulator/`` through gRPC
``streamScreenshot`` with the MMAP transport (only a ``file:///`` handle works on Windows); the server encodes the newest one as JPEG
q70 in memory and sends it as a binary ``0x01`` message. One frame is in flight: the next goes only after the viewer's ``ack``, and
frames in between are dropped to the newest. Sends are at least ``1 / MAX_FPS`` apart (a strict minimum interval, measured from send
to send, so the first frame after a still screen is never held back). The file is deleted when the view closes. A keeper without
confirmed mapped-file cleanup uses authenticated inline RGB for the whole capture.

Input (S4, S5): touches and keys go to gRPC through one FIFO worker thread, so nothing interleaves; touch moves are coalesced (S4 saw
the SystemUI ANR under fast touch streams). Text is routed per message, never per character: a message of printable ASCII is typed as
paced key events; any other message, and every paste, goes whole through the Beacon helper over L9's channel: ``clip_set`` (the clip
marked sensitive by the helper), Ctrl+V through gRPC, then ``clip_clear``. gRPC ``text`` and ``setClipboard`` are never used.

Nothing is recorded: no frame bytes, typed text or pasted text reach a log, a file or an error; logs carry counts and reason words.

The module imports nothing of L1b's or L9's: the API hands it factories (``open_frames``, ``open_control``, ``open_channel``,
``keyboard_probe``), so it runs, and is tested, with fakes.

Binary frame message (server -> app), big-endian:
    u8 type = 0x01 | u32 seq | u16 width | u16 height | u8 rotation (quarter turns, 0-3) | JPEG bytes
Text messages are JSON objects with a ``t`` field; see ``parse_client`` (app -> server) and ``ViewSession`` (server -> app).
"""
import asyncio
import collections
import contextlib
import io
import json
import logging
import math
import mmap
import os
import re
import secrets
import struct
import threading
import time
from pathlib import Path

SUBPROTOCOL = 'beacon-agent-phone-v1'
FRAME_WIDTH, FRAME_HEIGHT = 720, 1600  # both, or the emulator ignores the size (S3)
DEVICE_SIZE = (1080, 2400)  # the phone's screen (§2.4); touches are sent in its pixels
RGB888 = 2  # ImageFormat.RGB888, emulator_controller.proto
QUALITY = {'normal': 70, 'low': 50, 'small': 50}
MAX_FPS = 14.0  # §4.2: the computed cap that keeps a scroll's peak <= 12 Mbps; gate B6 measures it
SMALL_FPS = 4.0  # 253: a view in a small window (picture-in-picture)
ACK_WAIT_SECONDS = 5.0
PRECISE_SECONDS = 0.02  # the last part of a cap's wait is slept on a thread (see ViewSession._wait_until)  # a viewer that never acks does not freeze the view for good
FRAME = struct.Struct('>BIHHB')
FRAME_TYPE = 0x01
TEXT_MAX, PASTE_MAX = 500, 10000
MESSAGE_MAX_BYTES = 128 * 1024  # a 10 000-character paste as escaped JSON (\ud83d\ude00 = 12 bytes)
KEY_PACE_SECONDS = 0.04  # paced per-character keys (S5 proved per-character keys; S4 saw ANRs under fast input)
CLIP_TTL_MS = 10000
CLIP_CLEAR_SECONDS = 0.5  # the app has read the clipboard by then; the helper's own ttl clears it anyway
HELPER_WAIT_SECONDS = 8.0
REVALIDATE_SECONDS = 5.0
LEASE_CHECK_SECONDS = 1.0
ACTIVITY_NOTE_SECONDS = 5.0  # every setup input notes the keeper's activity (L1b's note_activity), written at most this often
KEYBOARD_PROBE_DELAY = 0.6
KEYBOARD_PROBE_GAP = 1.0
ELEMENTS_GAP = 2.0  # the tree is read at most this often while an accessibility service wants it (R2 #298): one adb dump, no more
ELEMENTS_AFTER_INPUT = 0.6  # ... and this long after a finger or a key, as the keyboard probe follows input: the screen changed.
# shortcut: one fixed delay for every app, measured on one phone; upgrade when a slow app's new screen is read too early
TAP_SLOP = 0.02  # a finger shifts by a pixel or two on every tap: within 2% of the screen's width it is still a tap
LONG_PRESS_SECONDS = 0.5  # Android's own ViewConfiguration.getLongPressTimeout()
TEACH_NAME_MAX = 27  # the owner's own name: one limit with the field, and what fits Hermes' sixty-character description
GUARD_SECONDS = 1.0  # the debugging-prompt check while a view is open (Root, 17 Nov) ...
GUARD_AFTER_INPUT = 0.6  # ... and this long after each input
QUEUE_MAX = 1024  # above the largest compliant burst after a stall (touch: 240 + 240 x CATCH_UP_SECONDS)
PRINTABLE = frozenset(chr(c) for c in range(0x20, 0x7F))
KEYS = {'back': 'GoBack', 'home': 'GoHome', 'recents': 'AppSwitch', 'enter': 'Enter', 'backspace': 'Backspace', 'tab': 'Tab',
        'left': 'ArrowLeft', 'right': 'ArrowRight', 'up': 'ArrowUp', 'down': 'ArrowDown'}
KEYDOWN, KEYUP, KEYPRESS = 0, 1, 2
PHASES = ('down', 'move', 'up')
# close codes (RFC 6455): 1000 done, 1008 policy (bad message, rate, refused binding), 1011 the phone failed, 1013 try again
CLOSE_DONE, CLOSE_POLICY, CLOSE_FAILED, CLOSE_AGAIN = 1000, 1008, 1011, 1013
BYE_CODES = {'done': CLOSE_DONE, 'replaced': CLOSE_DONE, 'ended': CLOSE_DONE, 'stopped': CLOSE_DONE, 'removed': CLOSE_POLICY,
             'update': CLOSE_AGAIN, 'error': CLOSE_FAILED}
# per message class: (tokens per second, burst), each at or above the app's own bucket (ViewSocket.kt `Lane`: touch 200/s burst
# 200, key 16/s 16, text 16/s 32, paste 1.5/s 3, ack 50/s 50, control 8/s 8)
# text: the app may send each keystroke of a fast typist as its own message; paste: each one is a helper round trip
RATES = {'touch': (240.0, 240), 'key': (20.0, 20), 'text': (20.0, 40), 'paste': (2.0, 4), 'ack': (60.0, 60), 'control': (10.0, 10)}
# A mobile stall (1.5-2 s measured by L5) holds back what the phone paced correctly and then delivers it at once. Each bucket
# can therefore save up this many seconds of its rate on top of its burst while the phone sends less than that. A real flood
# still ends at burst + rate x CATCH_UP_SECONDS (the hard ceiling) and closes 1008.
CATCH_UP_SECONDS = 2.5
CLASS = {'touch': 'touch', 'key': 'key', 'text': 'text', 'paste': 'paste', 'ack': 'ack', 'quality': 'control', 'refresh': 'control',
         'background': 'control', 'foreground': 'control', 'done': 'control', 'elements': 'control', 'open_app': 'control', 'teach': 'control'}
PACKAGE = re.compile(r'[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+')

log = logging.getLogger('beacon.agent_phone.stream')


class ProtocolError(Exception):
    """The app broke the protocol or its limits: the socket closes 1008. The text is a fixed word, never message content."""


AGENT_INPUT_FILE = 'agent-input.jsonl'
AGENT_INPUT_BYTES = 64 * 1024
AGENT_INPUT_POLL = 0.05
# 427: each kind the watching view draws, and its points. 'waiting' is a tap held for the owner's answer, 'answered' its end.
AGENT_INPUT_KINDS = {'typing': (), 'answered': (), 'tap': ('x', 'y'), 'long_press': ('x', 'y'), 'waiting': ('x', 'y'),
                     'swipe': ('x', 'y', 'x2', 'y2')}


def _input_path(folder):
    return Path(folder) / 'run' / AGENT_INPUT_FILE


def _append_input(folder, message):
    """The gateway and dashboard are separate processes: a phone-local log carries only fixed kinds and numbers."""
    path = _input_path(folder)
    try:
        path.parent.mkdir(parents=True, exist_ok=True)
        try:
            if path.stat().st_size > AGENT_INPUT_BYTES:
                with open(path, 'wb'):
                    pass
        except OSError:
            pass
        with open(path, 'ab') as fh:
            fh.write(json.dumps(message, separators=(',', ':')).encode('utf-8') + b'\n')
    except OSError:  # a ghost trace never fails the phone action that made it
        pass


def _parse_agent_input(line):
    try:
        message = json.loads(line.decode('utf-8'))
    except (UnicodeDecodeError, json.JSONDecodeError):
        return None
    if not isinstance(message, dict) or message.get('t') != 'agent_input':
        return None
    kind = message.get('kind')
    if not isinstance(kind, str) or kind not in AGENT_INPUT_KINDS:
        return None
    points = {name: message.get(name) for name in AGENT_INPUT_KINDS[kind]}
    if any(isinstance(v, bool) or not isinstance(v, (int, float)) or not 0 <= v <= 1 for v in points.values()):
        return None
    return {'t': 'agent_input', 'kind': kind, **{name: float(v) for name, v in points.items()}}


def agent_input(folder, *, kind, width=None, height=None, seconds=0, **points):
    """Write a normalized ghost point, swipe or text-free cue for watching views. ``seconds``: how long a 'waiting' tap can wait."""
    if kind not in AGENT_INPUT_KINDS:
        raise ValueError('kind')
    message = {'t': 'agent_input', 'kind': kind}
    if AGENT_INPUT_KINDS[kind]:
        if (width is None or height is None or not 0 < width < 1 << 20 or not 0 < height < 1 << 20
                or any(points.get(name) is None for name in AGENT_INPUT_KINDS[kind])):
            raise ValueError('point')
        for name in AGENT_INPUT_KINDS[kind]:
            message[name] = round(max(0.0, min(1.0, points[name] / (width if name[0] == 'x' else height))), 4)
    if kind == 'waiting':
        message['until'] = time.time() + seconds  # for a view opened during the wait; never sent on
    if folder is not None:
        _append_input(folder, message)


def _input_start(folder):
    """Where a view that opens now starts reading: after everything old, except a tap still waiting for the owner (the last line)."""
    try:
        data = _input_path(folder).read_bytes()
    except OSError:
        return 0
    last = data[:-1].rfind(b'\n') + 1
    try:
        message = json.loads(data[last:])
        if message['kind'] == 'waiting' and message['until'] > time.time():
            return last
    except (ValueError, KeyError, TypeError):
        pass
    return len(data)


def agent_typing(folder):
    agent_input(folder, kind='typing')


# -- pure pieces -----------------------------------------------------------------------------------------------------------

def frame_message(seq, width, height, rotation, jpeg):
    return FRAME.pack(FRAME_TYPE, seq & 0xFFFFFFFF, width, height, rotation & 3) + jpeg


def rotation_of(value):
    """The quarter turns in an Image's ``format.rotation``: a ``Rotation`` message (field 1, SkinRotation) as bytes, or an int."""
    if isinstance(value, int):
        return value & 3
    data = bytes(value or b'')
    i = 0
    while i < len(data):
        key = data[i]
        i += 1
        if key == 0x08:  # field 1, varint
            n = shift = 0
            while i < len(data):
                b = data[i]
                i += 1
                n |= (b & 0x7F) << shift
                shift += 7
                if not b & 0x80:
                    break
            return n & 3
        wire = key & 7
        if wire == 1:
            i += 8
        elif wire == 5:
            i += 4
        elif wire == 0:
            while i < len(data) and data[i] & 0x80:
                i += 1
            i += 1
        else:
            return 0
    return 0


def is_printable_ascii(text):
    return bool(text) and all(c in PRINTABLE for c in text)


def route_text(text):
    """'keys' for a message of printable ASCII (typed as paced keys), else 'helper' (the whole message through the channel)."""
    return 'keys' if is_printable_ascii(text) else 'helper'


def to_device(x, y, rotation=0, size=DEVICE_SIZE):
    """A point given as 0-1 of the frame as shown into the phone's own pixels (its natural portrait orientation).

    Rotation 0 is the measured case (S3, S5). Rotations 1-3 follow the frame being the natural screen turned by that many quarter
    turns; not measured on a phone yet."""
    w, h = size
    x, y = min(max(float(x), 0.0), 1.0), min(max(float(y), 0.0), 1.0)
    rotation &= 3
    if rotation == 1:
        x, y = 1.0 - y, x
    elif rotation == 2:
        x, y = 1.0 - x, 1.0 - y
    elif rotation == 3:
        x, y = y, 1.0 - x
    return min(w - 1, max(0, round(x * w))), min(h - 1, max(0, round(y * h)))


def _no_duplicates(pairs):
    out = {}
    for key, value in pairs:
        if key in out:
            raise ProtocolError('message')
        out[key] = value
    return out


def _unit(value):
    return type(value) in (int, float) and math.isfinite(value) and 0.0 <= value <= 1.0


def _text(value, limit):
    return isinstance(value, str) and 1 <= len(value) <= limit and '\x00' not in value


FIELDS = {'ack': {'seq'}, 'touch': {'points'}, 'key': {'key'}, 'text': {'text'}, 'paste': {'text'}, 'quality': {'level'},
          'refresh': set(), 'background': set(), 'foreground': set(), 'done': set(), 'elements': {'on'}, 'open_app': {'package'},
          'teach': {'action'}}


def parse_client(raw):
    """One app -> server message, checked exactly; ProtocolError for anything else."""
    if not isinstance(raw, str) or len(raw.encode('utf-8')) > MESSAGE_MAX_BYTES:
        raise ProtocolError('message')
    try:
        message = json.loads(raw, object_pairs_hook=_no_duplicates, parse_constant=lambda _: (_ for _ in ()).throw(ValueError()))
    except (ValueError, RecursionError):
        raise ProtocolError('message') from None
    allowed = FIELDS.get(message.get('t'), set()) | {'t'} if isinstance(message, dict) else set()
    optional = {'name'} if isinstance(message, dict) and message.get('t') == 'teach' else set()
    if (not isinstance(message, dict) or message.get('t') not in FIELDS
            or not set(message) <= allowed | optional or allowed - optional - set(message)):
        raise ProtocolError('message')  # 'name' is the owner's own name for the errand, sent with Finish when they type one
    t = message['t']
    if t == 'ack' and not (type(message['seq']) is int and 0 <= message['seq'] <= 0xFFFFFFFF):
        raise ProtocolError('message')
    if t == 'touch':
        points = message['points']
        if not isinstance(points, list) or not 1 <= len(points) <= 10:
            raise ProtocolError('message')
        ids = set()
        for p in points:
            if (not isinstance(p, dict) or set(p) != {'id', 'x', 'y', 'phase'} or type(p['id']) is not int or not 0 <= p['id'] <= 9
                    or p['id'] in ids or not _unit(p['x']) or not _unit(p['y']) or p['phase'] not in PHASES):
                raise ProtocolError('message')
            ids.add(p['id'])
    if t == 'key' and message['key'] not in KEYS:
        raise ProtocolError('message')
    if t == 'text' and not _text(message['text'], TEXT_MAX):
        raise ProtocolError('message')
    if t == 'paste' and not _text(message['text'], PASTE_MAX):
        raise ProtocolError('message')
    if t == 'quality' and message['level'] not in QUALITY:
        raise ProtocolError('message')
    if t == 'elements' and type(message['on']) is not bool:
        raise ProtocolError('message')
    if t == 'teach' and (message['action'] not in ('start', 'finish', 'cancel')
                         or 'name' in message and not _text(message['name'], TEACH_NAME_MAX)):
        raise ProtocolError('message')
    if t == 'open_app' and not (isinstance(message['package'], str) and len(message['package']) <= 150 and PACKAGE.fullmatch(message['package'])):
        raise ProtocolError('message')
    return message


class TokenBucket:
    def __init__(self, rate, burst, clock=time.monotonic, catch_up=CATCH_UP_SECONDS):
        self.rate, self.burst, self.clock = rate, burst, clock
        self.capacity = burst + rate * catch_up  # the hard ceiling: the most a burst after a stall may hold
        self.tokens, self.at = float(self.capacity), clock()

    def take(self):
        now = self.clock()
        self.tokens = min(self.capacity, self.tokens + (now - self.at) * self.rate)
        self.at = now
        if self.tokens < 1.0:
            return False
        self.tokens -= 1.0
        return True


class Limits:
    def __init__(self, clock=time.monotonic, rates=None):
        self.buckets = {name: TokenBucket(rate, burst, clock) for name, (rate, burst) in (rates or RATES).items()}

    def admit(self, t):
        if not self.buckets[CLASS[t]].take():
            raise ProtocolError('rate')


def encode_jpeg(pixels, width, height, quality):
    """RGB888 pixels -> JPEG bytes, in memory only (Pillow is a Hermes core dependency)."""
    from PIL import Image

    image = Image.frombuffer('RGB', (width, height), pixels, 'raw', 'RGB', 0, 1)
    out = io.BytesIO()
    image.save(out, 'JPEG', quality=quality, optimize=False)
    return out.getvalue()


_warmed = threading.Event()


def warm():
    """Pillow's JPEG encoder costs ~1.5 s on its first use in a process (measured on the B6 phone's host); the API runs this when it
    issues a view ticket, so the first frame of the first view after a dashboard start is not late."""
    if not _warmed.is_set():
        encode_jpeg(bytes(3 * 64), 8, 8, QUALITY['normal'])
        _warmed.set()


# -- frames through the MMAP transport ------------------------------------------------------------------------------------

class Latest:
    __slots__ = ('seq', 'width', 'height', 'rotation', 'image')

    def __init__(self, seq, width, height, rotation, image=b''):
        self.seq, self.width, self.height, self.rotation = seq, width, height, rotation
        self.image = image


def _abort(client):
    """Breaks a gRPC stream that sits in ``recv`` on another thread (L1b's client holds its lock for the stream's life)."""
    client.cancel()


def frame_directory_for_view(folder):
    """Use mapped pixels only when the registered keeper's live worker can clean them without the plugin."""
    try:
        import psutil

        proof = json.loads((folder.run / 'mmap-cleaner-v1.json').read_text(encoding='utf-8'))
        if Path(proof['folder']) != folder.root.resolve():
            return None
        worker = psutil.Process(proof['worker'][0])
        if proof['worker'] != [worker.pid, worker.create_time()] or worker.status() in (psutil.STATUS_ZOMBIE, psutil.STATUS_DEAD):
            return None
        launcher = worker
        if worker.pid != proof['launcher'][0]:
            launcher = worker.parent() if os.name == 'nt' else None
        if launcher and [launcher.pid, launcher.create_time()] == proof['launcher']:
            conf = json.loads(folder.keeper_conf.read_text(encoding='utf-8'))
            if [conf['pid'], conf['create_time']] == proof['launcher']:
                return folder.frames
    except Exception:  # health: allow BLE001 -- missing, unreadable or superseded identity selects inline pixels
        pass
    return None


class MmapFrames:
    """The emulator's frames for one view. ``open_client()`` returns a connected gRPC client of its own (L1b's EmulatorGrpc), used
    only for this stream. A supplied directory enables an owner-only MMAP file; None requests inline RGB without creating a file.
    ``latest()`` names the newest frame; ``pixels(latest)`` copies it out; ``stop()`` ends the stream and deletes the file."""

    def __init__(self, open_client, run_dir, tag, width=FRAME_WIDTH, height=FRAME_HEIGHT, on_frame=None):
        self.open_client, self.run_dir, self.tag = open_client, Path(run_dir) if run_dir is not None else None, str(tag)
        self.width, self.height = width, height
        self.on_frame = on_frame
        self.path = None
        self.failed = None
        self._mm = self._fd = self._client = self._thread = None
        self._latest = None
        self._lock = threading.Lock()
        self._stopping = threading.Event()
        self.frames = 0

    def start(self):
        if self.run_dir is not None:
            self.run_dir.mkdir(mode=0o700, parents=True, exist_ok=True)
            self.path = self.run_dir / f'frames-{self.tag}-{secrets.token_hex(4)}.bin'
            size = self.width * self.height * 4  # room for RGBA, as the spike sized it (S3)
            flags = os.O_RDWR | os.O_CREAT | os.O_EXCL | getattr(os, 'O_BINARY', 0)
            self._fd = os.open(self.path, flags, 0o600)
            try:
                os.ftruncate(self._fd, size)
                self._mm = mmap.mmap(self._fd, size)
            except BaseException:
                self._release_file()
                raise
        self._thread = threading.Thread(target=self._read, name='beacon-agent-phone-frames', daemon=True)
        self._thread.start()
        return self

    def _images(self, client):
        args = dict(width=self.width, height=self.height)
        if self.path is not None:
            try:
                yield from client.screenshots(RGB888, **args, mmap_path=self.path)
                return
            except Exception as exc:
                status = getattr(exc, 'status', None)
                if self.frames or self._stopping.is_set() or status not in (3, 9):
                    raise
                log.info('agent phone stream: mapped capture refused (grpc=%d), trying inline pixels', status)
        for image in client.screenshots(RGB888, **args):
            if image.get('width') and image.get('height') and len(image.get('image', b'')) != self._pixel_size(image['width'], image['height']):
                raise ValueError('Invalid inline frame')
            yield image

    def _pixel_size(self, width, height):
        if type(width) is not int or type(height) is not int or not (0 < width <= 65535 and 0 < height <= 65535):
            raise ValueError('Invalid frame size')
        size = width * height * 3
        if size > self.width * self.height * 4:
            raise ValueError('Invalid frame size')
        return size

    def _read(self):
        client = None
        try:
            client = self._client = self.open_client()
            if self._stopping.is_set():
                return
            for image in self._images(client):
                if self._stopping.is_set():
                    break
                if not image.get('width') or not image.get('height'):
                    continue
                self._pixel_size(image['width'], image['height'])
                with self._lock:
                    self.frames += 1
                    self._latest = Latest(self.frames, int(image['width']), int(image['height']), rotation_of(image.get('rotation')), image.get('image', b''))
                if self.on_frame is not None:
                    self.on_frame()
        except Exception as exc:  # health: allow BLE001 -- the view reports "frames stopped"; nothing of the error is shown
            if not self._stopping.is_set():
                self.failed = type(exc).__name__
                status = getattr(exc, 'status', None)
                log.info('agent phone stream: frames stopped (%s, grpc=%s)', self.failed, status if type(status) is int else '-')
                if self.on_frame is not None:
                    self.on_frame()
        finally:
            if client is not None:
                with contextlib.suppress(Exception):  # health: allow BLE001 -- closing a broken connection
                    client.close()

    def latest(self):
        with self._lock:
            return self._latest

    def pixels(self, latest):
        n = self._pixel_size(latest.width, latest.height)
        if latest.image:
            if len(latest.image) != n:
                raise ValueError('Invalid inline frame')
            return latest.image
        if self._mm is None or n > len(self._mm):
            raise ValueError('frame larger than the map')
        return self._mm[:n]

    def _release_file(self):
        if self._mm is not None:
            with contextlib.suppress(Exception):  # health: allow BLE001 -- already closed
                self._mm.close()
            self._mm = None
        if self._fd is not None:
            with contextlib.suppress(OSError):
                os.close(self._fd)
            self._fd = None

    def stop(self, wait=5.0, delete_seconds=3.0):
        """Ends the stream, closes the mapping and deletes the file; True when the file is gone."""
        self._stopping.set()
        if self._client is not None:
            _abort(self._client)
        if self._thread is not None:
            self._thread.join(wait)
        self._release_file()
        if self.path is None:
            return True
        deadline = time.monotonic() + delete_seconds
        while True:
            try:
                self.path.unlink()
                return True
            except FileNotFoundError:
                return True
            except OSError:  # Windows: the emulator may still map it for a moment after the stream ended
                if time.monotonic() >= deadline:
                    log.info('agent phone stream: frame file still in use; the next start removes it')
                    return False
                time.sleep(0.05)


# -- input ---------------------------------------------------------------------------------------------------------------

class InputWorker:
    """One thread runs every input in order against the phone's gRPC control client (its own connection, not the stream's).

    ``open_control()`` returns a connected client; ``helper(wait)`` returns the linked channel session or None; ``refused(what,
    why)`` tells the view that a text or paste could not be delivered (called on this thread)."""

    def __init__(self, open_control, helper=None, refused=None, size=DEVICE_SIZE, pace=KEY_PACE_SECONDS, sleep=time.sleep):
        self.open_control, self.helper, self.refused = open_control, helper, refused
        self.size, self.pace, self.sleep = size, pace, sleep
        self._ops = collections.deque()
        self._cond = threading.Condition()
        self._closed = False
        self._client = None
        self._thread = threading.Thread(target=self._run, name='beacon-agent-phone-input', daemon=True)
        self.done = 0

    def start(self):
        self._thread.start()
        return self

    def put(self, op):
        """Queues an op; a touch move replaces a queued move of the same pointers (coalescing). False when the queue is full."""
        with self._cond:
            if self._closed:
                return True
            if (op[0] == 'touch' and _all_moves(op[1]) and self._ops and self._ops[-1][0] == 'touch'
                    and _all_moves(self._ops[-1][1]) and _ids(self._ops[-1][1]) == _ids(op[1])):
                self._ops[-1] = op
                return True
            if len(self._ops) >= QUEUE_MAX:
                return False
            self._ops.append(op)
            self._cond.notify()
            return True

    def pending(self):
        with self._cond:
            return len(self._ops)

    def stop(self, wait=5.0):
        with self._cond:
            self._closed = True
            self._ops.clear()
            self._cond.notify()
        if self._thread.is_alive() and threading.current_thread() is not self._thread:
            self._thread.join(wait)
        if self._client is not None:
            with contextlib.suppress(Exception):  # health: allow BLE001 -- closing a broken connection
                self._client.close()
            self._client = None

    def _run(self):
        while True:
            with self._cond:
                while not self._ops and not self._closed:
                    self._cond.wait()
                if self._closed:
                    return
                op = self._ops.popleft()
            try:
                self._do(op)
            except Exception as exc:  # health: allow BLE001 -- one failed input never ends the view; reconnect for the next
                log.info('agent phone stream: an input failed (%s)', type(exc).__name__)
                client, self._client = self._client, None
                if client is not None:
                    with contextlib.suppress(Exception):  # health: allow BLE001 -- closing a broken connection
                        client.close()
            self.done += 1

    def _control(self):
        if self._client is None:
            self._client = self.open_control()
        return self._client

    def _do(self, op):
        kind = op[0]
        if kind == 'touch':
            rotation = op[2] if len(op) > 2 else 0
            touches = []
            for p in op[1]:
                x, y = to_device(p['x'], p['y'], rotation, self.size)
                touches.append((x, y, p['id'], 0 if p['phase'] == 'up' else 1024))
            self._control().touch(touches)
        elif kind == 'key':
            self._control().key(key=KEYS[op[1]])
        elif kind == 'keys':
            control = self._control()
            for i, ch in enumerate(op[1]):
                if self._closed:
                    return
                if i:
                    self.sleep(self.pace)
                control.key(key=ch)
        elif kind == 'helper':
            self._through_helper(op[1], op[2])

    def _through_helper(self, text, what):
        session = self.helper(HELPER_WAIT_SECONDS) if self.helper else None
        if session is None:
            self._refuse(what, 'helper')
            return
        placed = False
        try:
            reply = session.request('clip_set', text=text, ttl_ms=CLIP_TTL_MS)
            if reply.get('t') != 'ack':
                self._refuse(what, 'clipboard')
                return
            placed = True
            control = self._control()
            control.key(key='Control', event_type=KEYDOWN)
            control.key(key='v', event_type=KEYPRESS)
            control.key(key='Control', event_type=KEYUP)
            self.sleep(CLIP_CLEAR_SECONDS)
        except Exception as exc:  # health: allow BLE001 -- a broken link or control call refuses this message only
            log.info('agent phone stream: text through the helper failed (%s)', type(exc).__name__)
            self._refuse(what, 'helper')
        finally:
            if placed:
                with contextlib.suppress(Exception):  # health: allow BLE001 -- the helper's own ttl clears it then
                    session.request('clip_clear')

    def _refuse(self, what, why):
        if self.refused is not None:
            self.refused(what, why)


def _all_moves(points):
    return all(p['phase'] == 'move' for p in points)


def _ids(points):
    return tuple(sorted(p['id'] for p in points))


# -- the view session ----------------------------------------------------------------------------------------------------

class _NoFrames:
    """Stands in while the frames are paused."""
    failed = None

    def latest(self):
        return None

    def pixels(self, latest):
        raise ValueError('paused')

    def stop(self):
        return True


class Probes:
    """The view's one thread for checks that run a command on the phone, so they never overlap or pile up:
    - Android's "Allow USB debugging?" / wireless debugging prompt (Root's rule, 17 Nov): every ``GUARD_SECONDS`` and
      ``GUARD_AFTER_INPUT`` after each input (``guard()`` -> 'usb' | 'wifi' | None, results to ``on_guard``);
    - the keyboard: ``KEYBOARD_PROBE_DELAY`` after a tap or a key, at most every ``KEYBOARD_PROBE_GAP`` (results to ``on_keyboard``);
    - the screen's labelled elements for an accessibility service (R2 #298): at most every ``ELEMENTS_GAP``, and only while a
      viewer asked for them (results to ``on_elements``).
    A check that raises is skipped; the next one runs on time."""

    def __init__(self, keyboard=None, on_keyboard=None, guard=None, on_guard=None, elements=None, on_elements=None,
                 clock=time.monotonic):
        self.keyboard, self.on_keyboard, self.guard, self.on_guard, self.clock = keyboard, on_keyboard, guard, on_guard, clock
        self.elements, self.on_elements = elements, on_elements
        self._cond = threading.Condition()
        self._stopping = False
        self._keyboard_due = self._keyboard_last = self._guard_due = self._elements_due = None
        self._elements_wanted = False
        self._elements_once = None
        self._thread = None
        self.guard_runs = self.keyboard_runs = self.elements_runs = 0

    def start(self):
        if self.keyboard is None and self.guard is None and self.elements is None:
            return self
        if self.guard is not None:
            self._guard_due = self.clock() + GUARD_SECONDS
        self._thread = threading.Thread(target=self._run, name='beacon-agent-phone-probes', daemon=True)
        self._thread.start()
        return self

    def elements_wanted(self, on=True):
        """A viewer wants the screen's elements (or stops wanting them). On: a read at once, then one every ``ELEMENTS_GAP``."""
        if self.elements is None:
            return
        with self._cond:
            self._elements_wanted = on
            self._elements_due = self.clock() if on else None
            self._cond.notify()

    def keyboard_wanted(self):
        if self.keyboard is None:
            return
        with self._cond:
            due = self.clock() + KEYBOARD_PROBE_DELAY
            if self._keyboard_last is not None:
                due = max(due, self._keyboard_last + KEYBOARD_PROBE_GAP)
            if self._keyboard_due is None:
                self._keyboard_due = due
                self._cond.notify()

    def elements_once(self, deliver, delay=0):
        """Teach needs a settled screen, on the same thread as the accessibility read."""
        with self._cond:
            self._elements_once = (self.clock() + delay, deliver) if deliver is not None else None
            self._cond.notify()

    def input_seen(self):
        """A finger or a key reached the phone: the debugging prompt is checked shortly, and the screen's elements are read again
        (the screen has changed; the viewer's list was dropped when the input went out)."""
        if self.guard is None and not self._elements_wanted:
            return
        with self._cond:
            due = self.clock() + GUARD_AFTER_INPUT
            if self.guard is not None and (self._guard_due is None or due < self._guard_due):
                self._guard_due = due
                self._cond.notify()
            if self._elements_wanted and self.elements is not None:
                soon = self.clock() + ELEMENTS_AFTER_INPUT
                if self._elements_due is None or soon < self._elements_due:
                    self._elements_due = soon
                    self._cond.notify()

    def stop(self, wait=3.0):
        with self._cond:
            self._stopping = True
            self._cond.notify()
        if self._thread is not None and threading.current_thread() is not self._thread:
            self._thread.join(wait)

    def _run(self):
        while True:
            with self._cond:
                while not self._stopping:
                    once_due = self._elements_once[0] if self._elements_once is not None else None
                    dues = [d for d in (self._keyboard_due, self._guard_due, self._elements_due, once_due) if d is not None]
                    wait = min(dues) - self.clock() if dues else None
                    if wait is not None and wait <= 0:
                        break
                    self._cond.wait(wait)
                if self._stopping:
                    return
                now = self.clock()
                run_guard = self._guard_due is not None and self._guard_due <= now
                run_keyboard = self._keyboard_due is not None and self._keyboard_due <= now
                run_elements = self._elements_due is not None and self._elements_due <= now
                once = None
                if self._elements_once is not None and self._elements_once[0] <= now:
                    _, once = self._elements_once
                    self._elements_once = None
                if run_guard:
                    self._guard_due = now + GUARD_SECONDS
                if run_keyboard:
                    self._keyboard_due, self._keyboard_last = None, now
                if run_elements:
                    self._elements_due = now + ELEMENTS_GAP
            if run_guard:
                self.guard_runs += 1
                self._call(self.guard, self.on_guard)
            if run_keyboard:
                self.keyboard_runs += 1
                self._call(self.keyboard, self.on_keyboard)
            if run_elements or once is not None:
                self.elements_runs += 1
                def deliver(found):
                    if once is not None:
                        once(found)
                    if run_elements and found is not None and self.on_elements is not None:
                        self.on_elements(found)
                if once is not None:  # teach's own read wants every control; an accessibility service gets the list it had
                    self._call(lambda: self.elements(teach=True), deliver, deliver_failure=True)
                else:
                    self._call(self.elements, deliver, deliver_failure=True)

    @staticmethod
    def _call(check, deliver, *, deliver_failure=False):
        try:
            found = check()
        except Exception as exc:  # health: allow BLE001 -- a check that failed this time; the next one runs on time
            log.info('agent phone stream: a phone check failed (%s)', type(exc).__name__)
            if not deliver_failure:
                return
            found = None
        if deliver is not None:
            deliver(found)


class ViewSession:
    """One open setup view: frames out, input in, the lease held, the helper channel open for its whole length (§4.3).

    ``socket``: ``send_bytes``, ``send_text``, ``receive`` (ASGI message dicts) and ``close(code)``, as Starlette's WebSocket.
    ``lease``: agent_phone_lease.PhoneLease. ``viewer``: the lease's viewer id. ``open_frames(on_frame)`` returns an unstarted
    frame source (``MmapFrames``). ``open_control()`` returns a connected gRPC client. ``open_channel()`` returns a linked channel
    session or None (it runs on its own thread). ``keyboard_probe()`` returns True/False/None. ``revalidate()`` raises when the
    ticket's binding no longer holds (device removed, owner or profile changed). ``note_activity()`` keeps the keeper from
    stopping the phone (L1b). ``phone_running()`` False ends the view with ``stopped``, and so does ``phone_stopping()`` True: a
    stop under way ends the view as stopped, not as the error its frames run into first (L5 live, Root msg_53a63d3021ad). ``debug_prompt()`` returns 'usb' |
    'wifi' | None and ``deny_prompt()`` answers it No (L3's agent_phone_guard); while one shows, the state says ``prompt:
    usb_debugging`` and every input but Back is dropped.
    """

    def __init__(self, socket, lease, viewer, *, epoch, watching=False, open_frames, open_control, open_channel=None, keyboard_probe=None,
                 revalidate=None, note_activity=None, phone_running=None, update_in_progress=None, size=DEVICE_SIZE,
                 max_fps=MAX_FPS, clock=time.perf_counter, limits=None, revalidate_seconds=None, lease_check_seconds=None,
                 pace=KEY_PACE_SECONDS, debug_prompt=None, deny_prompt=None, phone_stopping=None, elements=None, open_app=None,
                 folder=None, teach_factory=None):
        self.socket, self.lease, self.viewer = socket, lease, viewer
        self.epoch, self.watching = epoch, watching
        self.folder = folder
        self.open_frames, self.open_control, self.open_channel = open_frames, open_control, open_channel
        self.keyboard_probe, self.revalidate, self.note_activity = keyboard_probe, revalidate, note_activity
        self.debug_prompt, self.deny_prompt = debug_prompt, deny_prompt
        self.elements = elements  # the screen's elements for an accessibility service (R2 #298), read only while asked for
        self.open_app = open_app  # the setup view's Go: existing open_app action for one validated package
        self.teach_factory = teach_factory
        self._teach = self._teach_read = None
        self._teach_saving = None
        self._elements = False
        self._elements_last = None
        self.probes = None
        self._prompt = None
        self.denied = 0
        self.phone_running, self.update_in_progress = phone_running, update_in_progress
        self.phone_stopping = phone_stopping
        self.size, self.clock = size, clock
        self.min_interval = self.full_interval = 1.0 / max_fps if max_fps else 0.0
        self.limits = limits or Limits(clock)
        self.revalidate_seconds = REVALIDATE_SECONDS if revalidate_seconds is None else revalidate_seconds
        self.lease_check_seconds = LEASE_CHECK_SECONDS if lease_check_seconds is None else lease_check_seconds
        self.pace = pace
        self.quality = QUALITY['normal']
        self.frames = None
        self.worker = None
        self.channel = None
        self._channel_ready = threading.Event()
        self._frame_ready = asyncio.Event()
        self._acked = asyncio.Event()
        self._in_flight = None
        self._seq = 0
        self._refresh = False
        self._paused = False
        self._state = {}
        self._noted = None
        self._activity_at = None
        self._fingers = {}  # pointer id -> (x, y, when) at its down, while it is down: an up is a tap, a long press or a swipe
        self._pairs = set()  # pointer ids down together: their ups are one two-finger gesture, not a tap or a swipe each
        self._down = {}  # pointer id -> its last point, while it is down on the phone (lifted when a debugging prompt blocks input)
        self._down_lock = threading.Lock()
        self._loop = None
        self._closing = self._stopped = False
        self._parts_lock = threading.Lock()
        self.reason = None
        self.sent = self.sent_bytes = self.received = 0
        self.send_times = []  # send instants on ``clock`` (bounded), for the cap's tests and B6
        # perf_counter, not monotonic: Windows' monotonic clock ticks every ~15.6 ms, too coarse for a strict send interval

    # -- lifecycle --
    async def run(self):
        """Run a controlling view with its lease, or an observer bound to the original agent epoch."""
        self._loop = asyncio.get_running_loop()
        if self.watching and self.folder is not None:
            self._agent_input_offset = _input_start(self.folder)
        tasks = []
        code = CLOSE_DONE
        try:
            try:
                await asyncio.to_thread(self._start_parts)
            except Exception as exc:  # health: allow BLE001 -- the phone's frames or input could not start: the view says so
                log.info('agent phone stream: the view could not start (%s)', type(exc).__name__)
                self.reason = 'error'
                return self.reason
            if self.open_channel is not None:
                threading.Thread(target=self._open_channel, name='beacon-agent-phone-helper-open', daemon=True).start()
            else:
                self._channel_ready.set()
            await self._send_state(helper='starting' if self.open_channel else 'off')
            tasks = [asyncio.create_task(self._receive()), asyncio.create_task(self._send_frames()),
                     asyncio.create_task(self._watch())]
            if self.watching and self.folder is not None:
                tasks.append(asyncio.create_task(self._agent_inputs()))
            done, _ = await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
            for task in done:
                try:
                    self.reason = task.result() or self.reason or 'gone'
                except ProtocolError as exc:
                    self.reason, code = 'violation', CLOSE_POLICY
                    log.info('agent phone stream: closed for %s', exc)
                except Exception as exc:  # health: allow BLE001 -- a send to a closed socket or a failed part
                    self.reason = self.reason or 'gone'
                    log.info('agent phone stream: ended (%s)', type(exc).__name__)
        finally:
            self._closing = True
            self._discard_teach()
            if self._teach_saving is not None:
                tasks.append(self._teach_saving)
            for task in tasks:
                task.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)
            await asyncio.to_thread(self._stop_parts)
            await asyncio.to_thread(self._settle_lease)
            if self.reason in BYE_CODES:
                code = BYE_CODES[self.reason]
                with contextlib.suppress(Exception):  # health: allow BLE001 -- the socket may already be gone
                    await self.socket.send_text(json.dumps({'t': 'bye', 'reason': self.reason}))
            with contextlib.suppress(Exception):  # health: allow BLE001 -- the socket may already be gone
                await self.socket.close(code=code)
        log.info('agent phone stream: view closed (%s; %d frames, %d inputs)', self.reason, self.sent, self.received)
        return self.reason

    def _stopping(self):
        if self.phone_stopping is None:
            return False
        try:
            return bool(self.phone_stopping())
        except Exception:  # health: allow BLE001 -- unknown means not stopping: the frames' failure stays an error
            return False

    def _start_parts(self):
        if not self.watching:
            self.worker = InputWorker(self.open_control, helper=self._helper, refused=self._refused, size=self.size,
                                      pace=self.pace).start()
        # A watching view runs no probe at all: the tree can be dumped once at a time on a phone and the agent's own reads come from
        # the gateway process, so an element read here would collide with the agent's and leave it an unreadable screen (review 3).
        # Its picture keeps the one description it had; elements are read on the view whose owner holds the phone.
        self.probes = None if self.watching else Probes(keyboard=self.keyboard_probe, on_keyboard=self._keyboard_seen,
                                                        guard=self.debug_prompt, on_guard=self._guard_seen,
                                                        elements=self.elements, on_elements=self._elements_seen).start()
        self.frames = self.open_frames(self._on_frame).start()

    def _stop_parts(self):
        if self.probes is not None:
            self.probes.stop()
        if self.worker is not None:
            self.worker.stop()
        if self.frames is not None:
            self.frames.stop()
        with self._parts_lock:
            self._stopped = True
            channel, self.channel = self.channel, None
        if channel is not None:
            with contextlib.suppress(Exception):  # health: allow BLE001 -- the link may already be closed
                channel.close('done')

    def _settle_lease(self):
        if self.watching:
            return
        try:
            if self.reason in ('done', 'removed', 'stopped'):
                self.lease.release(self.viewer, self.epoch)
            elif self.reason not in ('replaced', 'ended'):
                self.lease.went_away(self.viewer, self.epoch)  # dropped, backgrounded or broken: kept 5 min (§4.3)
        except OSError:
            log.info('agent phone stream: the lease could not be updated')

    def _open_channel(self):
        channel = None
        try:
            channel = self.open_channel()
        except Exception as exc:  # health: allow BLE001 -- no helper: text and paste are refused plainly, the view goes on
            log.info('agent phone stream: helper channel unavailable (%s)', type(exc).__name__)
        with self._parts_lock:
            if self._stopped and channel is not None:  # the view ended while the helper was starting: its session ends now
                with contextlib.suppress(Exception):  # health: allow BLE001 -- the link may already be closed
                    channel.close('done')
                channel = None
            self.channel = channel
        self._channel_ready.set()
        self._from_thread(self._send_state(helper='ready' if channel else 'off'))

    def _from_thread(self, coroutine):
        """Runs a send on the view's loop from a worker thread; dropped once the view is closing."""
        if self._loop is None or self._closing:
            coroutine.close()
            return
        future = asyncio.run_coroutine_threadsafe(coroutine, self._loop)
        future.add_done_callback(lambda f: f.cancelled() or f.exception())

    def _helper(self, wait):
        self._channel_ready.wait(wait)
        channel = self.channel
        return channel if channel is not None and getattr(channel, 'ready', None) is not None and channel.ready.is_set() else None

    def _refused(self, what, why):
        self._from_thread(self._send_json({'t': 'refused', 'what': what, 'reason': why}))
        if why == 'helper' and self._state.get('helper') != 'off':
            self._from_thread(self._send_state(helper='off'))  # the link ended (bye, idle, error): the app stops offering Paste

    def notice(self, kind, line, reason=None, args=None):
        """A plain line for the owner from the vault during setup ("Saved: Kanto Foods · k@example.com"), from any thread, with
        its code and the names in it (contract revision 5 §11.1): the app shows its own words for a known code."""
        message = {'t': 'notice', 'kind': kind, 'line': line[:200], 'reason': reason}
        if args:
            message['args'] = {k: str(v)[:120] for k, v in args.items()}
        self._from_thread(self._send_json(message))

    async def _agent_inputs(self):
        """Relay fresh ghost points written by the gateway process; old events are never replayed."""
        path = _input_path(self.folder)
        offset = getattr(self, '_agent_input_offset', 0)
        while not self._closing:
            await asyncio.sleep(AGENT_INPUT_POLL)
            try:
                size = path.stat().st_size
            except OSError:
                continue
            if size < offset:
                offset = 0
            if size == offset:
                continue
            try:
                with open(path, 'rb') as fh:
                    fh.seek(offset)
                    data = fh.read(AGENT_INPUT_BYTES)
            except OSError:
                continue
            end = data.rfind(b'\n')
            if end < 0:
                if len(data) == AGENT_INPUT_BYTES:
                    offset += len(data)
                continue
            complete = data[:end + 1]
            offset += len(complete)
            for line in complete.splitlines():
                message = _parse_agent_input(line)
                if message is not None:
                    await self._send_json(message)

    def _on_frame(self):
        if self._loop is not None:
            self._loop.call_soon_threadsafe(self._frame_ready.set)

    def _elements_seen(self, found):
        """The elements probe's result, on the probe's thread: sent only when the screen's tree changed, so a still screen sends
        nothing (R2 #298)."""
        if not self._elements or not isinstance(found, dict) or found == self._elements_last:
            return
        self._elements_last = found
        self._from_thread(self._send_json(dict(found, t='elements')))

    async def _send_json(self, value):
        await self.socket.send_text(json.dumps(value, separators=(',', ':')))

    async def _send_state(self, **changes):
        state = dict(self._state)
        state.update(changes)
        state.setdefault('keyboard', False)
        state.setdefault('rotation', 0)
        state.setdefault('helper', 'off')
        state.setdefault('prompt', None)
        state['lease'] = 'watch' if self.watching else 'you'
        state['small'] = True  # this Hermes knows the small window's quality level; an older one closes the view on it
        if not self.watching:
            state['epoch'] = self.epoch
        if self.open_app is not None and not self.watching:
            state['open_app'] = True
        if self.teach_factory is not None and self.elements is not None and not self.watching:
            state['teach'] = True
        if state != self._state:
            self._state = state
            await self._send_json({'t': 'state', **state})

    # -- frames out --
    async def _send_frames(self):
        last_send = None
        sent_seq = None
        while True:
            await self._frame_ready.wait()
            self._frame_ready.clear()
            if self.frames.failed:
                # The owner's stop takes the emulator down before the lease goes back, so the frames fail first.
                self.reason = 'stopped' if self._stopping() else 'error'
                return self.reason
            if self._paused:
                continue
            if self._in_flight is not None:
                try:
                    async with asyncio.timeout(ACK_WAIT_SECONDS):  # wait_for on 3.11 swallows a cancel that lands with the ack
                        await self._acked.wait()
                except asyncio.TimeoutError:
                    log.info('agent phone stream: no ack in time; sending the next frame')
                self._in_flight = None
            self._acked.clear()
            if last_send is not None and self.min_interval:
                await self._wait_until(last_send + self.min_interval)
            frames = self.frames
            latest = frames.latest()
            if latest is None or (latest.seq == sent_seq and not self._refresh) or self._paused:
                continue
            self._refresh = False
            try:
                jpeg = await asyncio.to_thread(self._encode, frames, latest)
            except (ValueError, OSError):  # the frames were paused or stopped meanwhile
                continue
            if last_send is not None and self.min_interval:
                await self._wait_until(last_send + self.min_interval)
            if self.watching:
                current = await asyncio.to_thread(self.lease.get)
                if current.holder != 'agent' or current.epoch != self.epoch:
                    return 'replaced'
            self._seq += 1
            self._in_flight = self._seq
            await self.socket.send_bytes(frame_message(self._seq, latest.width, latest.height, latest.rotation, jpeg))
            last_send = self.clock()
            sent_seq = latest.seq
            self.sent += 1
            self.sent_bytes += FRAME.size + len(jpeg)
            if len(self.send_times) < 100000:
                self.send_times.append(last_send)
            if latest.rotation != self._state.get('rotation', 0):
                await self._send_state(rotation=latest.rotation)

    async def _wait_until(self, deadline):
        """Waits until ``clock()`` reaches ``deadline``. asyncio runs a timer up to one clock tick early (its ``clock_resolution``,
        ~15.6 ms on Windows), so the last stretch is a precise thread sleep: without it a 14 fps cap lets ~17 fps through."""
        while True:
            left = deadline - self.clock()
            if left <= 0:
                return
            if left > PRECISE_SECONDS:
                await asyncio.sleep(left - PRECISE_SECONDS)
            else:
                await asyncio.to_thread(time.sleep, left)

    def _encode(self, frames, latest):
        return encode_jpeg(frames.pixels(latest), latest.width, latest.height, self.quality)

    # -- input in --
    async def _receive(self):
        while True:
            message = await self.socket.receive()
            if message.get('type') == 'websocket.disconnect':
                return 'gone'
            if message.get('bytes') is not None or message.get('text') is None:
                raise ProtocolError('message')
            value = parse_client(message['text'])
            self.limits.admit(value['t'])
            self.received += 1
            reason = await self._handle(value)
            if reason:
                return reason

    async def _handle(self, value):
        t = value['t']
        if t == 'ack':
            if self._in_flight is None or value['seq'] > self._in_flight:
                if value['seq'] > self._seq:
                    raise ProtocolError('ack')
                return None  # a late ack of a frame already given up on
            if value['seq'] == self._in_flight:
                self._acked.set()
            return None
        if t == 'done':
            return 'done'
        if t == 'refresh':
            self._refresh = True
            self._frame_ready.set()
            return None
        if t == 'quality':
            self.quality = QUALITY[value['level']]
            self.min_interval = 1.0 / SMALL_FPS if value['level'] == 'small' else self.full_interval
            self._refresh = True
            self._frame_ready.set()
            return None
        if t == 'background':
            if not self._paused:
                self._paused = True
                self._fingers, self._pairs = {}, set()  # a finger left down never lifts: its up would be dropped with the rest
                if self._teach is not None:
                    self._discard_teach()
                    await self._teach_receipt('cancelled')
                await asyncio.to_thread(self._pause_frames)
                if not self.watching:
                    await asyncio.to_thread(self.lease.went_away, self.viewer, self.epoch)
            return None
        if t == 'foreground':
            if not self._paused:
                return None
            if not self.watching:
                holds, _ = await asyncio.to_thread(self.lease.note_input, self.viewer, epoch=self.epoch)
                if not holds:
                    return 'replaced'
            await asyncio.to_thread(self._resume_frames)
            self._paused = False
            self._refresh = True
            self._frame_ready.set()
            return None
        if t == 'elements':
            # An accessibility service wants the screen's labelled elements (R2 #298): the tree is read while it does, and the
            # viewer is told the list is gone when it stops. A watching view has no probe, so it reads nothing (review 3).
            self._elements = value['on']
            if self.probes is not None:
                self.probes.elements_wanted(self._elements)
            if not self._elements and self._elements_last is not None:
                self._elements_last = None
                await self._send_json({'t': 'elements', 'w': 0, 'h': 0, 'items': []})
            return None
        if t == 'teach':
            return await self._teach_command(value['action'], value.get('name') or '')
        if self.watching:
            await self._send_json({'t': 'refused', 'what': t, 'reason': 'read_only'})
            return None
        if self._paused:
            return None  # input from a backgrounded view is dropped
        if self._prompt is not None and not (t == 'key' and value['key'] == 'back' or t == 'touch' and self._all_up(value['points'])):
            return None  # a debugging prompt is up: only Back, and fingers lifting, reach the phone until it is gone (Root, 17 Nov)
        if not await self._noted_input():
            return 'replaced'
        if t == 'open_app':
            if self.open_app is None:
                await self._send_json({'t': 'refused', 'what': t, 'reason': 'unavailable'})
                return None
            result = await asyncio.to_thread(self.open_app, value['package'])
            if isinstance(result, dict) and result.get('success') is False:
                line = result.get('message') if isinstance(result.get('message'), str) else "The app didn't open."
                await self._send_json({'t': 'notice', 'kind': 'failed', 'line': line[:200], 'reason': result.get('reason')})
            else:
                self._record_teach_input(t, value, [])
                self._capture_teach(ELEMENTS_AFTER_INPUT)
            return None
        if t == 'touch':
            # Under the pointer lock, as the block's lift is: a touch is either queued before the lift (and lifted by it) or sees
            # the block and is dropped; never a down queued after the lift's up, which would leave a finger pressed.
            with self._down_lock:
                points = value['points']
                if self._prompt is not None:  # the block started meanwhile: only lifts of fingers still down get through
                    points = [p for p in points if p['phase'] == 'up' and p['id'] in self._down] if self._all_up(points) else []
                for p in points:
                    if p['phase'] == 'up':
                        self._down.pop(p['id'], None)
                    else:
                        self._down[p['id']] = p
                if not points:
                    return None
                if not self.worker.put(('touch', points, self._state.get('rotation', 0))):
                    raise ProtocolError('queue')
            op = None
        elif t == 'key':
            op = ('key', value['key'])
        elif t == 'text' and route_text(value['text']) == 'keys':
            op = ('keys', value['text'])
        else:
            op = ('helper', value['text'], t)  # the whole message, never split (S5)
        if op is not None and not self.worker.put(op):
            raise ProtocolError('queue')
        self.probes.input_seen()
        gestures = self._gestures(value['points']) if t == 'touch' else []  # once: it also owns the finger bookkeeping
        if t != 'touch' or self._all_up(value['points']):
            self._capture_teach(ELEMENTS_AFTER_INPUT)
        self._record_teach_input(t, value, gestures)
        if t == 'key' or any(kind != 'swipe' for kind, *_ in gestures):
            self.probes.keyboard_wanted()  # a tap can open the keyboard and a key can close it; a swipe does neither
        moved = t == 'touch' and all(p['phase'] == 'move' for p in value['points'])
        if self._elements and self._elements_last is not None and not moved:
            # The screen has changed: the nodes go at once, so nothing focuses "Place order" from the screen that is gone and a
            # double-tap cannot send the old spot (review 6). A move alone changes nothing. The probe reads again after this input.
            self._elements_last = None
            await self._send_json({'t': 'elements', 'w': 0, 'h': 0, 'items': []})
        return None

    async def _teach_receipt(self, state, reason=None, recording=None):
        recording = self._teach if recording is None else recording
        value = {'t': 'teach', 'state': state, 'steps': recording.steps if recording is not None else 0}
        if reason is not None:
            value['reason'] = reason
        await self._send_json(value)

    def _discard_teach(self):
        if self._teach_read is not None:
            self._teach_read.cancel()
        if self._teach is not None and self.probes is not None:
            self.probes.elements_once(None)
        self._teach = self._teach_read = None

    def _capture_teach(self, delay=0):
        recording = self._teach
        if recording is None or recording.closed or recording.full or self._teach_saving is not None:
            return
        if self._teach_read is not None:
            self._teach_read.cancel()
        read = self._teach_read = asyncio.get_running_loop().create_future()

        def found(elements):
            try:
                snapshot = recording.snapshot(elements) if self._prompt is None else None
            except Exception as exc:  # health: allow BLE001 -- a bad tree is reported without breaking the probe
                log.info('agent phone teach: unreadable screen (%s)', type(exc).__name__)
                snapshot = None
            self._from_thread(self._record_teach(read, snapshot))

        self.probes.elements_once(found, delay)

    async def _record_teach(self, read, snapshot):
        if read is not self._teach_read or read.done():
            return
        read.set_result(None)
        held = any(self.clock() - down[2] >= LONG_PRESS_SECONDS for down in self._fingers.values())
        if self._fingers and (self._teach.hits or held) and snapshot is not None:
            # A finger still down (a long press) opens menus: this screen is not where the press lands, so it is not kept, and the
            # phone is asked again when the next gap is due. A read that failed is still the screen it was.
            self._capture_teach(ELEMENTS_GAP)
            return
        self._teach.record(snapshot)
        await self._teach_receipt('recording', self._teach.reason)
        # A page that draws itself slowly, or a scroll, changes where the controls are: read again every ``ELEMENTS_GAP`` while
        # the recording is open, as the accessibility path does, and stop at Finish, at Cancel, and when the view ends.
        self._capture_teach(ELEMENTS_GAP)

    async def _teach_available(self):
        if self._paused or self._prompt is not None:
            return 'unavailable'
        if self.update_in_progress is not None and await asyncio.to_thread(self.update_in_progress):
            return 'update'
        if self._stopping() or self.phone_running is not None and not await asyncio.to_thread(self.phone_running):
            return 'off'
        if self.revalidate is not None:
            try:
                await asyncio.to_thread(self.revalidate)
            except Exception:  # health: allow BLE001 -- changed binding ends the view
                return 'removed'
        holds, _ = await asyncio.to_thread(self.lease.note_input, self.viewer, epoch=self.epoch)
        return None if holds else 'replaced'

    async def _teach_command(self, action, name=''):
        if self.watching or self.teach_factory is None or self.elements is None or self.probes is None:
            await self._teach_receipt('failed', 'unavailable')
            return None
        saving = self._teach_saving
        if saving is not None and not saving.done():
            return None
        self._teach_saving = None
        if action == 'cancel':
            self._discard_teach()
            await self._teach_receipt('cancelled')
            return None
        reason = await self._teach_available()
        if reason is not None:
            self._discard_teach()
            await self._teach_receipt('failed', reason)
            return reason if reason in ('removed', 'replaced') else None
        if action == 'start':
            self._teach = self.teach_factory()  # always a new, empty recording: Retry sends Finish again, never Start
            await self._teach_receipt('recording', self._teach.reason)
            self._capture_teach()
        elif self._teach is None:
            await self._teach_receipt('failed', 'inactive')
        else:
            self._teach_saving = asyncio.create_task(self._finish_teach(self._teach, self._teach_read, name))
        return None

    async def _finish_teach(self, recording, read, name):
        recording.closed = True  # Finish stops the reads, Cancel and the view's end go through _discard_teach
        if read is not None and not read.done():
            read.cancel()  # a screen read on its way is not needed: every step already has its label, and a screen without a
            self.probes.elements_once(None)  # step is dropped from the skill whatever it says
        reason = await self._teach_available()
        if self._teach is not recording:
            return
        if reason is None:
            saved, reason = await asyncio.to_thread(recording.finish, name)
        else:
            saved = False
        self._teach_saving = None
        if saved or reason != 'failed':
            self._discard_teach()  # a retry keeps the recording Hermes refused, so the owner does not redo the errand
        await self._teach_receipt('saved' if saved else 'failed', reason, recording)

    def _record_teach_input(self, t, value, gestures):
        """The owner's own action while teaching: the control under a tap, a key press, or typing (the text itself is never kept)."""
        if self._teach is None or self._teach.closed or self._prompt is not None or self._teach_saving is not None:
            return  # a save was asked for: the steps are settled
        if t == 'touch':
            if not self._all_up(value['points']):
                return
            for kind, *rest in gestures:
                if kind == 'swipe':
                    self._teach.swipe(rest[0])
                elif kind == 'two':
                    self._teach.two_fingers()
                else:
                    self._teach.tap(*to_device(rest[0], rest[1], 0,
                                                self.size[::-1] if self._state.get('rotation', 0) & 1 else self.size),
                                    long=kind == 'long')
        elif t == 'key':
            self._teach.press(value['key'])
        elif t == 'text' or t == 'paste':
            self._teach.typed(value['text'])
        elif t == 'open_app':
            self._teach.opened(value['package'])
        self._teach.hits = []  # every finished input ends the read it was placed by: no step is ever placed by the screen before

    def _gestures(self, points):
        """What each finger finished this message: a tap, a long press, or swipe the way it went. Two fingers down together are one
        ``two``, never two taps and never two swipes: a pinch or a scroll is not an errand's step."""
        out = []
        for p in points:
            if p['phase'] == 'down':
                self._fingers[p['id']] = (p['x'], p['y'], self.clock())
                if len(self._fingers) > 1:
                    self._pairs.update(self._fingers)  # every finger down at once belongs to the same two-finger gesture
            elif p['phase'] == 'up':
                start = self._fingers.pop(p['id'], None)
                if start is None:
                    continue
                if p['id'] in self._pairs:
                    self._pairs.discard(p['id'])
                    if not self._pairs and not self._fingers:
                        out.append(('two',))
                else:
                    out.append(self._gesture(start, p))
        return out

    def _gesture(self, start, up):
        """A finger that went down at start and up here: a tap within 2% of the screen's width of where it landed, a long
        press held past Android's own 500 ms, or a swipe the way it went."""
        w, h = self.size[::-1] if self._state.get('rotation', 0) & 1 else self.size
        dx, dy = (up['x'] - start[0]) * w, (up['y'] - start[1]) * h
        if max(abs(dx), abs(dy)) < TAP_SLOP * w:
            return ('long' if self.clock() - start[2] >= LONG_PRESS_SECONDS else 'tap', up['x'], up['y'])
        return ('swipe', ('right' if dx > 0 else 'left') if abs(dx) > abs(dy) else ('down' if dy > 0 else 'up'))

    def _pause_frames(self):
        """Frames stop while the app is in the background (§4.3), and the frame file goes with them."""
        frames, self.frames = self.frames, _NoFrames()
        if frames is not None:
            frames.stop()

    def _resume_frames(self):
        self.frames = self.open_frames(self._on_frame).start()

    async def _noted_input(self):
        """Keeps the lease's input time (at most every 10 s) and the keeper's activity file (every 5 s); False when the lease is
        no longer this viewer's."""
        now = self.clock()
        if self._noted is None or now - self._noted >= 10.0:
            holds, _ = await asyncio.to_thread(self.lease.note_input, self.viewer, epoch=self.epoch)
            if not holds:
                return False
            self._noted = now
        if self.note_activity is not None and (self._activity_at is None or now - self._activity_at >= ACTIVITY_NOTE_SECONDS):
            self._activity_at = now
            with contextlib.suppress(Exception):  # health: allow BLE001 -- the keeper's activity file is best effort
                await asyncio.to_thread(self.note_activity)
        return True

    @staticmethod
    def _all_up(points):
        return all(p['phase'] == 'up' for p in points)

    def _block(self):
        """The prompt starts blocking input: under the pointer lock, the block is set and every finger still down on the phone is
        lifted where it last was, so none stays pressed while the owner's touches are dropped (L5, via Root). True when this call
        started the block."""
        with self._down_lock:
            if self._prompt is not None:
                return False
            self._prompt = 'usb_debugging'
            down, self._down = list(self._down.values()), {}
            if down and self.worker is not None:
                self.worker.put(('touch', [dict(p, phase='up') for p in down], self._state.get('rotation', 0)))
        return True

    async def _prompt_shown(self):
        """The debugging prompt is up, on the view's own loop: a finger still down from before it never lifts, so it is forgotten
        before the app is told the input is blocked."""
        self._fingers, self._pairs = {}, set()
        await self._send_state(prompt='usb_debugging')

    def _keyboard_seen(self, shown):
        """The probe's answer: False, True, or 'password' (the field the keyboard serves is a password field, read from Android's
        own field info, never from text; contract revision 5 §11.2). None changes nothing."""
        if shown is not None:
            self._from_thread(self._send_state(keyboard='password' if shown == 'password' else bool(shown)))

    def _guard_seen(self, kind):
        """On the probe thread: a debugging prompt is answered No at once and the view says so until it is gone."""
        if kind in ('usb', 'wifi'):
            if self._block():  # first block input and tell the app, then answer (L3's deny() takes a second or two)
                self._from_thread(self._prompt_shown())
            if self.deny_prompt is not None:
                try:
                    self.deny_prompt()
                except Exception as exc:  # health: allow BLE001 -- the next probe, a second later, tries again
                    log.info('agent phone stream: the debugging prompt could not be answered (%s)', type(exc).__name__)
            self.denied += 1
            log.info('agent phone stream: a debugging prompt was answered No')
        elif kind is None and self._prompt is not None:
            with self._down_lock:
                self._prompt = None
            self._from_thread(self._send_state(prompt=None))

    # -- the binding, the lease, the phone --
    async def _watch(self):
        next_check = self.clock() + self.revalidate_seconds
        while True:
            await asyncio.sleep(self.lease_check_seconds)
            if self._stopping():
                return 'stopped'
            lease = await asyncio.to_thread(self.lease.get)
            if self.watching:
                if lease.holder != 'agent' or lease.epoch != self.epoch:
                    return 'replaced'
            elif lease.holder != 'human' or lease.viewer_id != self.viewer or lease.epoch != self.epoch:
                return 'replaced' if lease.holder == 'human' else 'ended'
            if self.clock() >= next_check:
                next_check = self.clock() + self.revalidate_seconds
                if self.update_in_progress is not None and await asyncio.to_thread(self.update_in_progress):
                    return 'update'
                if self.revalidate is not None:
                    try:
                        await asyncio.to_thread(self.revalidate)
                    except Exception:  # health: allow BLE001 -- any refusal ends the view; nothing of it is shown
                        return 'removed'
                if self.phone_running is not None and not await asyncio.to_thread(self.phone_running):
                    return 'stopped'
