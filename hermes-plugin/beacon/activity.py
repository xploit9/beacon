"""Owned native work/request notifications. Never a second agent or prompt loop."""
import hashlib
import asyncio
import contextvars
import itertools
import json
import logging
import os
import re
import sys
import threading
import time
import uuid


_outcome_error_logged = False
_JOB_POLL_SECONDS = 3.0
_JOB_LONG_SECONDS = 60.0
_JOB_GIVE_UP_SECONDS = 60 * 60.0  # a store or process list that fails this long without a break is not coming back for this job
_JOB_RETENTION_SECONDS = 24 * 60 * 60
_REPLY_ADMISSION_SECONDS = 10.0  # the relay confirms a phone's send right after Hermes answers it
_REPLY_CLOCK_SECONDS = 10.0  # a shorter reply is told by its own alert
_REPLY_ROW_SECONDS = 10 * 60.0  # Hermes may compact the chat before it saves the owner's message
_WORKING_SECONDS = 4 * 60 * 60  # a clock's own lifetime on the phone
_REPLY_ENDS = {"completed": "done", "interrupted": "stopped", "cancelled": "stopped", "failed": "failed"}
_job_lock = threading.Lock()
_jobs = {}
_finished_jobs = {}
_job_errors_logged = set()
_replies = {}


def _process_start_time(pid):
    try:
        import psutil
        return psutil.Process(pid).create_time()
    except Exception:
        return None


_PROCESS_OWNER = f"{os.getpid()}:{_process_start_time(os.getpid()) or 0}:{uuid.uuid4().hex}"


def _positive(value):
    return float(value) if type(value) in (int, float) and 0 < value < 10**12 else None


def _job_id(value):
    return value if isinstance(value, str) and 0 < len(value) <= 512 and "\x00" not in value else None


def _owner_from_cfg(cfg):
    if not isinstance(cfg, dict): return None, None
    owner, provider = cfg.get("owner_id"), cfg.get("owner_provider")
    return (owner, provider) if isinstance(owner, str) and owner and isinstance(provider, str) and provider else (None, None)


def terminal_process_id(result):
    if isinstance(result, str):
        # Foreground terminal output is arbitrary and can be large; only a background start or yield envelope has these raw keys.
        if len(result) > 1_048_576 or 'notify_on_complete' not in result or '"session_id"' not in result or '"proc_' not in result: return None
        try: result = json.loads(result)
        except (TypeError, ValueError): return None
    if not isinstance(result, dict) or result.get("notify_on_complete") is not True: return None
    process_id = result.get("session_id")
    return process_id if isinstance(process_id, str) and re.fullmatch(r"proc_[A-Za-z0-9]+", process_id) else None


def _process_outcome(process):
    reason = getattr(process, "completion_reason", None)
    if reason in ("killed", "lost"): return "stopped"
    code = getattr(process, "exit_code", None)
    if reason in (None, "", "exited") and type(code) is int and not isinstance(code, bool):
        return "done" if code == 0 else "failed"
    return "ended"


def _helper_outcome(status):
    if status in ("completed", "success", "done", "ok"): return "done"
    if status in ("failed", "error", "timeout", "stalled", "rejected"): return "failed"
    if status in ("interrupted", "cancelled", "canceled", "dismissed", "stopped", "killed"): return "stopped"
    return "ended"


def _log_job_error(stage, error):
    key = (stage, type(error).__name__)
    if key in _job_errors_logged: return
    _job_errors_logged.add(key)
    logging.getLogger(__name__).warning("Beacon background job %s failed: %s", stage, type(error).__name__)


def _prune_finished(now):
    for key, at in list(_finished_jobs.items()):
        if now - at > _JOB_RETENTION_SECONDS: _finished_jobs.pop(key, None)
    if len(_finished_jobs) > 2048:
        for key, _ in sorted(_finished_jobs.items(), key=lambda item: item[1])[:len(_finished_jobs) - 2048]:
            _finished_jobs.pop(key, None)


def _start_job_thread(key):
    threading.Thread(target=_job_worker, args=(key,), name="beacon-job-watch", daemon=True).start()


def _job_key(kind, job_id, started):
    return (kind, job_id, started) if kind == "helper" else (kind, job_id)


def _remember_job(kind, job_id, mobile, native, owner, provider, profile, candidates, now, *, active=True, outcome=None, started=None):
    started = now if started is None else started
    key = _job_key(kind, job_id, started)
    with _job_lock:
        _prune_finished(now)
        if key in _jobs or key in _finished_jobs: return False
        _jobs[key] = {"kind": kind, "job_id": job_id, "mobile": mobile, "native": native,
                      "owner": owner, "provider": provider, "profile": profile,
                      "candidates": list(candidates), "started": started,
                      "active": active, "outcome": outcome, "ended": None if active else now,
                      "row_id": None, "stop_event": threading.Event(), "lookup_context": contextvars.copy_context()}
    _start_job_thread(key)
    return True


def _retire_job(key, now=None):
    with _job_lock:
        record = _jobs.pop(key, None)
        if record is not None: _finished_jobs[key] = time.time() if now is None else now
        event = record.get("stop_event") if record else None
    if event is not None: event.set()


def _lookup_process(process_id):
    from terminal_backends.process_registry import process_registry
    return process_registry.get(process_id)


def _resolve_job_chat(record):
    native = record["native"]
    owner, provider, profile = record["owner"], record["provider"], record["profile"]
    candidates = [value for value in record.get("candidates", ()) if isinstance(value, str) and value]
    if not candidates: return None
    try:
        with native.profile_db({"profile": profile}) as db:
            if db is None: return None
            seen = set()
            pending = list(reversed(candidates))
            while pending:
                candidate = pending.pop()
                if candidate in seen: continue
                try:
                    lineage = db.resume_lineage(candidate)
                    root = lineage[0]
                except (LookupError, ValueError, TypeError, IndexError, AttributeError):
                    continue
                if not isinstance(root, str) or not root or root in seen: continue
                seen.add(root)
                row = db.get_session(root)
                if isinstance(row, dict) and row.get("source") == "subagent":
                    parent = row.get("parent_session_id")
                    if isinstance(parent, str) and parent and parent not in seen: pending.append(parent)
                    continue
                try:
                    saved = native.saved_login(owner, provider, profile, root)
                    principal = saved if isinstance(saved, str) else ""
                except (LookupError, ValueError):
                    principal = ""
                for proof in ([principal] if principal else []) + [None]:
                    try:
                        native.verify(owner, provider, profile, root, None, False, proof)
                        return root, principal if proof is not None else ""
                    except (LookupError, ValueError):
                        continue
    except RuntimeError:
        raise
    except (ImportError, TypeError, AttributeError):
        return None
    return None


def _job_activity_key(owner, profile, conversation, kind, job_id, started=None):
    parts = (owner, profile, conversation, kind, job_id) + ((str(started),) if kind == "helper" else ())
    scope = "\0".join(parts)
    return "bg-" + hashlib.sha256(scope.encode()).hexdigest()


def _mark_job_profile_hot(mobile, owner, profile):
    try: mobile.note_profile_hot_shared(owner, profile)
    except Exception: pass


def _insert_working(mobile, now, row):
    """One Working row, unless its chat is muted or the notice table is full. True when the row is there."""
    with mobile.LOCK, mobile.connect() as conn:
        mobile.prune_notices(conn)
        mutes = mobile.chat_mutes()
        if mutes and mutes.is_muted(conn, row["owner"], row["profile"], row["conversation"], "working", now=now): return False
        if conn.execute("SELECT COUNT(*) FROM notices").fetchone()[0] >= 10000: return False
        row = {**row, "kind": "working", "expires": now + _WORKING_SECONDS, "runtime": _PROCESS_OWNER, "push": "pending"}
        conn.execute(f"INSERT OR IGNORE INTO notices({','.join(row)}) VALUES({','.join('?' * len(row))})", tuple(row.values()))
        return conn.execute("SELECT 1 FROM notices WHERE id=?", (row["id"],)).fetchone() is not None


def _open_job_row(record, now, key=None):
    resolved = _resolve_job_chat(record)
    if resolved is None: return None
    conversation, principal = resolved
    owner, profile = record["owner"], record["profile"]
    event = _job_activity_key(owner, profile, conversation, record["kind"], record["job_id"], record["started"])
    mobile = record["mobile"]
    if not _insert_working(mobile, now, {"id": event, "owner": owner, "profile": profile, "conversation": conversation,
                                         "created": record["started"], "activity_key": event, "principal": principal}): return None
    with _job_lock:
        live = _jobs.get(key if key is not None else _job_key(record["kind"], record["job_id"], record["started"]))
        if live is not None: live["row_id"] = event
    _mark_job_profile_hot(mobile, owner, profile)
    return event


def _finish_job_row(record, outcome, now):
    event = record.get("row_id")
    if not event: return
    mobile, owner, profile = record["mobile"], record["owner"], record["profile"]
    observers = sys.modules["beacon_observers"]
    with mobile.LOCK, mobile.connect() as conn:
        row = conn.execute("SELECT * FROM notices WHERE id=? AND owner=? AND profile=? AND kind='working' AND state='pending'",
                           (event, owner, profile)).fetchone()
        if row is not None:
            observers.ended(mobile, conn, dict(row), now, outcome=outcome, push="pending")
    _mark_job_profile_hot(mobile, owner, profile)
    return True


def _job_step(key, now=None, process=None):
    now = time.time() if now is None else now
    with _job_lock:
        record = _jobs.get(key)
        if record is None: return False
        terminal = record["kind"] == "terminal"
        context, job_id = record.get("lookup_context"), record["job_id"]
    started_at = parent = observed_end = None
    if terminal:
        if process is None:
            process = context.run(_lookup_process, job_id) if context is not None else _lookup_process(job_id)
        if process is None:
            observed_end = "ended"
        else:
            started_at = _positive(getattr(process, "started_at", None))
            parent = getattr(process, "parent_session_id", None)
            if getattr(process, "exited", False): observed_end = _process_outcome(process)
    with _job_lock:
        if _jobs.get(key) is not record: return False
        started = record["started"]
        if started_at is not None and (started is None or started_at < started): started = started_at
        if started is not None and started > now: started = now
        record["started"] = started
        if isinstance(parent, str) and parent and parent not in record["candidates"]: record["candidates"].append(parent)
        if observed_end is not None and record["active"]:
            record.update(active=False, outcome=observed_end, ended=now)
        snapshot = dict(record, candidates=list(record["candidates"]))
    row_id, active, outcome, ended = snapshot["row_id"], snapshot["active"], snapshot["outcome"], snapshot["ended"]
    if started is None: return False
    if not row_id and now - started >= _JOB_LONG_SECONDS:
        row_id = snapshot["row_id"] = _open_job_row(snapshot, now, key)
        if not row_id:
            _retire_job(key, now)
            return True
    if active: return False
    _finish_job_row(snapshot, outcome, ended)
    _retire_job(key, now)
    return True


def _job_worker(key):
    failing_since = None
    while True:
        try:
            if _job_step(key): return
            failing_since = None
        except Exception as error:
            _log_job_error("watcher", error)
            failing_since = failing_since or time.monotonic()
            if time.monotonic() - failing_since >= _JOB_GIVE_UP_SECONDS: return _retire_job(key)
        with _job_lock:
            record = _jobs.get(key)
            if record is None: return
            event = record["stop_event"]
        event.wait(_JOB_POLL_SECONDS)
        event.clear()


def terminal_job(mobile, native, cfg, profile, tool_name=None, result=None, session_id=None, conversation_id=None, now=None, **kwargs):
    if tool_name != "terminal": return False
    process_id = terminal_process_id(result)
    owner, provider = _owner_from_cfg(cfg)
    if not process_id or not owner or not isinstance(profile, str) or not profile: return False
    candidates = []
    for value in (conversation_id, session_id):
        if isinstance(value, str) and value and value not in candidates: candidates.append(value)
    if not candidates: return False
    return _remember_job("terminal", process_id, mobile, native, owner, provider, profile, candidates, time.time() if now is None else now)


def subagent_start(mobile, native, cfg, profile, parent_session_id=None, child_session_id=None, child_subagent_id=None, now=None, **kwargs):
    job_id = _job_id(child_session_id)
    owner, provider = _owner_from_cfg(cfg)
    parent = _job_id(parent_session_id)
    if not job_id or not owner or not isinstance(profile, str) or not profile or not parent: return False
    return _remember_job("helper", job_id, mobile, native, owner, provider, profile, [parent], time.time() if now is None else now)


def subagent_stop(mobile, native, cfg, profile, parent_session_id=None, child_session_id=None, child_status=None, duration_ms=None, now=None, **kwargs):
    job_id = _job_id(child_session_id)
    owner, provider = _owner_from_cfg(cfg)
    if not job_id or not owner or not isinstance(profile, str) or not profile: return False
    now = time.time() if now is None else now
    duration = _positive(duration_ms)
    start = now - duration / 1000 if duration is not None else now
    new = False
    with _job_lock:
        _prune_finished(now)
        key = next((candidate for candidate, value in _jobs.items()
                    if candidate[0] == "helper" and candidate[1] == job_id and value.get("active")), None)
        record = _jobs.get(key) if key is not None else None
        if record is None:
            key = _job_key("helper", job_id, start)
            if key in _finished_jobs or duration is None or duration < _JOB_LONG_SECONDS * 1000: return False
            parent = _job_id(parent_session_id)
            if not parent: return False
            record = {"kind": "helper", "job_id": job_id, "mobile": mobile, "native": native,
                      "owner": owner, "provider": provider, "profile": profile,
                      "candidates": [parent], "started": start, "active": False,
                      "outcome": _helper_outcome(child_status), "ended": start + duration / 1000,
                      "row_id": None, "stop_event": threading.Event()}
            _jobs[key] = record
            new = True
        else:
            if duration is not None and start < record["started"]: record["started"] = start
            parent = _job_id(parent_session_id)
            if parent and parent not in record["candidates"]: record["candidates"].append(parent)
            record["active"] = False
            record["outcome"] = _helper_outcome(child_status)
            record["ended"] = record["started"] + duration / 1000 if duration is not None else now
        record["stop_event"].set()
    if new: _start_job_thread(key)
    return True


def _submission_ids(message):
    """Every id a client gave the messages Hermes saved in this user's row."""
    metadata = message.get("display_metadata") if isinstance(message, dict) and message.get("role") == "user" else None
    if isinstance(metadata, str):
        try: metadata = json.loads(metadata)
        except ValueError: return ()
    if not isinstance(metadata, dict): return ()
    ids = []
    primary = _job_id(metadata.get("submission_id"))
    if primary: ids.append(primary)
    joined = metadata.get("submission_ids")
    if isinstance(joined, list):
        for value in joined:
            value = _job_id(value)
            if value and value not in ids: ids.append(value)
    return tuple(ids)


def reply_started(mobile, native, identity, completion, session_id=None, turn_id=None, conversation_history=None, **kwargs):
    """pre_llm_call: a message with a submission id starts its follower. No store is read here, so the turn never waits for Beacon.
    `completion` is Beacon's on_session_end step, for a failed turn that Hermes ends without that hook."""
    submission = next(iter(_submission_ids(conversation_history[-1])), None) if isinstance(conversation_history, list) and conversation_history else None
    if not submission or not _job_id(session_id) or not _job_id(turn_id): return
    reply = {"mobile": mobile, "native": native, "completion": completion, "session": session_id, "turn": turn_id,
             "submission": submission, "started": time.time(), "ended": threading.Event(), "outcome": None}
    context = contextvars.copy_context()  # the turn's own Hermes home names its profile
    with _job_lock:
        threading.Thread(target=context.run, args=(_reply_worker, turn_id, reply, identity), name="beacon-reply-clock", daemon=True).start()
        _replies[turn_id] = reply


def reply_ended(turn_id=None, completed=None, failed=None, interrupted=None, **kwargs):
    with _job_lock: reply = _replies.get(turn_id)
    if reply is None: return
    reply["outcome"] = "stopped" if interrupted else "failed" if failed else "done" if completed else "ended"
    reply["ended"].set()


def _reply_worker(turn_id, reply, identity):
    try:
        cfg, profile = identity()
        owner, provider = _owner_from_cfg(cfg)
        if owner: _follow_reply({**reply, "owner": owner, "provider": provider, "profile": profile}, reply)
    except Exception as error: _log_job_error("reply", error)
    finally:
        with _job_lock: _replies.pop(turn_id, None)


def _read_reply(read, *args):
    try: return read(*args)
    except Exception as error: _log_job_error("reply", error)  # a store that is busy now is read again


def _await_reply(reply, seconds, read, *args):
    deadline = time.monotonic() + seconds
    while True:
        value = _read_reply(read, *args)
        if value is not None or time.monotonic() >= deadline or reply["ended"].wait(0.5): return value


def _phone_admission(reply):
    """The admission Beacon's relay confirmed for this submission in this chat. A desk, Telegram or scheduled message has none."""
    native, profile = reply["native"], reply["profile"]
    with reply["mobile"].connect() as conn:
        rows = conn.execute("SELECT * FROM remote_admissions WHERE owner=? AND provider=? AND profile=? AND home=? AND request=? AND expires>?",
                            (reply["owner"], reply["provider"], profile, native.profile_fingerprint(profile), reply["submission"], time.time())).fetchall()
    return next((dict(row) for row in rows if native.continues_chat(profile, row["session"], reply["session"])), None)


def _submission_row(reply):
    """The id Hermes saved the owner's message under; the phone's own check of the clock is made with it."""
    with reply["native"].profile_db({"profile": reply["profile"]}) as db:
        if db is None: return None
        tip = (db.get_compression_chain(reply["session"]) or [reply["session"]])[-1]
        messages = db.get_messages(tip, latest=True, limit=50)
    row = next((message.get("id") for message in reversed(messages) if reply["submission"] in _submission_ids(message)), None)
    return row if type(row) is int else None


def _admission_end(reply, admission):
    """How Hermes settled the message. Some failed and stopped turns return without on_session_end; their admission still settles."""
    native = reply["native"]
    with native.profile_db({"profile": reply["profile"]}) as db:
        row = native.session_store().get_admission(db, admission["admission_id"]) if db is not None else None
    if row is None or row.get("status") in ("queued", "started"): return None
    return _REPLY_ENDS.get(row.get("outcome"), "ended")


def _reply_found(reply, admission):
    """How the reply ended or, once it is no longer short, the id its message was saved under."""
    end = _admission_end(reply, admission)
    return end if end or time.time() < reply["started"] + _REPLY_CLOCK_SECONDS else _submission_row(reply)


def _private_receipt(receipt):
    request = json.loads(receipt["policy"]["request_json"])
    return request.get("ignore_rules") is True and (request.get("client") or {}).get("name") == "beacon"


def private_chats(native, profile, ids=None, owner=None, provider=None, principal=None):
    """Which of the chats ``ids`` (None: of all chats) are this caller's private chats (see ``private_chat``), with every id Hermes continued those
    under. Without an owner anybody's, to mark a list that is already his. None when the store cannot tell: the phone then saves nothing of them."""
    if ids is not None and not ids: return []
    try:
        prefix = native.session_store().RECEIPT_PREFIX
        among = "" if ids is None else f"a.id IN ({','.join('?' * len(ids))}) AND "
        with native.profile_db({"profile": profile}) as db:
            # Only the chat Beacon created has a receipt; a row Hermes continued it under names it in chat_id.
            rows = native._store_sql(db, "SELECT a.id,s.id,s.user_id,m.value FROM sessions a JOIN state_meta m ON m.key IN (?||a.id,?||a.chat_id) "
                                         f"JOIN sessions s ON s.id=substr(m.key,?) WHERE {among}m.value LIKE '%ignore_rules%'",
                                     (prefix, prefix, len(prefix) + 1, *(ids or ())))
        if rows is None: return None
        chats = {row[1]: (row[2], json.loads(row[3])) for row in rows}
        stamps = {sid: stamp for sid, (stamp, receipt) in chats.items() if stamp and _private_receipt(receipt)}
        mine = (stamps if owner is None else native.page_owned(owner, provider, profile, stamps, principal) if principal else
                {sid for sid, stamp in stamps.items() if stamp == provider + ":" + owner})
        return sorted({sid for row in rows if row[1] in mine for sid in (row[0], row[1], *(chats[row[1]][1].get("lineage") or ()))})
    except Exception:
        logging.getLogger(__name__).debug("Beacon private chat read refused this store", exc_info=True)
        return None


def private_mark(native, profile, conversation):
    """What a call started in this chat is, for its whole length: 0 ordinary, 1 private, 2 when Hermes' store could not say, also not when asked
    once more: then it is treated as private, but not called so."""
    for _ in range(2):
        found = private_chats(native, profile, [conversation])
        if found is not None: return int(bool(found))
    logging.getLogger(__name__).warning("Beacon could not read whether a call's chat is private; the call uses no memory")
    return 2


def private_chat(native, profile, session):
    """Whether this is a private chat of the phone. Only a chat Beacon itself created with ignore_rules is one (its creation
    request names the client); Hermes' own --safe-mode and --ignore-rules chats are not. A segment Hermes continued it under counts."""
    store = native.session_store()
    with native.profile_db({"profile": profile}) as db:
        session = getattr(db, "lineage_owner", lambda own: own)(session)
        if not store.has_creation_receipt(db, session): return False
        return _private_receipt(store.local_receipt(db, session))


def _follow_reply(reply, shared):
    """From the phone's send to its end: one Working row and one end. A short reply has neither; its own alert, or its failure, tells it."""
    ended, mobile = reply["ended"], reply["mobile"]
    admission = _await_reply(reply, _REPLY_ADMISSION_SECONDS, _phone_admission, reply)
    row_id = _await_reply(reply, _REPLY_ROW_SECONDS, _reply_found, reply, admission) if admission and admission["device"] else None
    if ended.is_set(): return
    if isinstance(row_id, str):
        if row_id == "failed":  # the turn is over, so the ordinary step is told whose it was; this thread's context is its own copy
            reply["native"].call_principal.set((reply["owner"], reply["provider"], reply["profile"], reply["session"], admission["home"], admission["principal"]))
            reply["completion"](session_id=reply["session"], turn_id=reply["turn"], failed=True)
        return
    # The phone keeps no record of a private chat, so it could never show that clock.
    if row_id is None or _read_reply(private_chat, reply["native"], reply["profile"], admission["session"]) is not False:
        logging.getLogger(__name__).info("Beacon shows no clock for this message: %s",
            "no phone sent it" if not admission else "its phone is unknown" if not admission["device"] else
            "Hermes did not save it in time" if row_id is None else "its chat is private or its record cannot be read")
        return
    owner, profile = reply["owner"], reply["profile"]
    key = hashlib.sha256("\0".join((owner, profile, _PROCESS_OWNER, str(row_id))).encode()).hexdigest()
    if not _insert_working(mobile, time.time(), {"id": "reply-" + key, "owner": owner, "profile": profile, "conversation": admission["session"],
                                                 "created": reply["started"], "activity_key": key, "principal": admission["principal"],
                                                 "turn_id": str(row_id), "only_device": admission["device"]}): return
    _mark_job_profile_hot(mobile, owner, profile)
    deadline, outcome = time.monotonic() + _WORKING_SECONDS, None
    while outcome is None:
        if ended.wait(_JOB_POLL_SECONDS): outcome = shared["outcome"] or "ended"
        elif time.monotonic() >= deadline: outcome = "ended"
        else: outcome = _read_reply(_admission_end, reply, admission)
    deadline = time.monotonic() + _JOB_GIVE_UP_SECONDS
    while not _read_reply(_finish_job_row, {**reply, "row_id": "reply-" + key}, outcome, time.time()) and time.monotonic() < deadline:
        time.sleep(_JOB_POLL_SECONDS)


def _runtime_pid(runtime):
    if not isinstance(runtime, str): return None
    head = runtime.split(":", 1)[0]
    return int(head) if head.isdigit() else None


def _runtime_birth(runtime):
    if not isinstance(runtime, str): return None
    parts = runtime.split(":", 2)
    if len(parts) < 2: return None
    try: value = float(parts[1])
    except ValueError: return None
    return value if 0 < value < 10**12 else None


def _pid_alive(pid):
    if not isinstance(pid, int) or pid <= 0: return False
    if pid == os.getpid(): return True
    if os.name == "nt":
        import ctypes
        kernel = ctypes.windll.kernel32
        handle = kernel.OpenProcess(0x1000, False, pid)
        if not handle: return kernel.GetLastError() != 87
        code = ctypes.c_ulong()
        ok = kernel.GetExitCodeProcess(handle, ctypes.byref(code))
        kernel.CloseHandle(handle)
        return not ok or code.value == 259
    try: os.kill(pid, 0)
    except ProcessLookupError: return False
    except OSError: return True
    return True


def recover_jobs(mobile, owner, now=None):
    if not isinstance(owner, str) or not owner: return 0
    now = time.time() if now is None else now
    observers = sys.modules["beacon_observers"]
    closed = 0
    with mobile.LOCK, mobile.connect() as conn:
        rows = [dict(row) for row in conn.execute(
            "SELECT * FROM notices WHERE owner=? AND kind='working' AND state='pending' AND (activity_key LIKE 'bg-%' OR id LIKE 'reply-%')", (owner,))]
        for row in rows:
            runtime = row.get("runtime") or ""
            pid = _runtime_pid(runtime)
            birth = _runtime_birth(runtime)
            alive = bool(pid) and _pid_alive(pid)
            if alive and birth is not None:
                current = _process_start_time(pid)
                alive = current is None or abs(current - birth) < 1.0
            if runtime and alive: continue
            observers.ended(mobile, conn, row, now, outcome="ended", push="pending")
            closed += 1
    return closed


def _tick_kind(message):
    if not isinstance(message, dict): return None
    content = message.get('content') or ''
    if not isinstance(content, str): return None
    text = content.lstrip()
    if text.startswith('[/loop wakeup #') and 'automatic wakeup from the /loop' in text: return 'loop'
    first = text.split('\n', 1)[0]
    return 'heartbeat' if first.startswith('[Heartbeat') and 'recurring instruction, fires every' in first else None


def _loop_state(db, conversation):
    try:
        from hermes_cli.loops import LoopState
    except ImportError:
        return None
    raw = db.get_meta('loop:' + conversation)
    return LoopState.from_json(raw) if raw else None


def completion_tick(native, owner, profile, conversation):
    """The kind, stable automation key, final reply and post-turn settlement flag of a loop or heartbeat turn."""
    try:
        with native.profile_db({'profile': profile}) as db:
            if db is None: return None
            # shortcut: one turn rarely passes 200 rows; page with offset if a turn can.
            messages = list(db.get_messages(conversation, latest=True, limit=200, include_ancestors=True) or [])
            user = next((m for m in reversed(messages) if isinstance(m, dict) and m.get('role') == 'user'), None)
            kind = _tick_kind(user)
            try: loop = _loop_state(db, conversation)
            except (AttributeError, TypeError, ValueError): loop = None
            # A queued interval tick keeps awaiting_response while the owner's busy turn ends;
            # only a slash-command loop (which fires only while idle) can be this turn without a wakeup prompt.
            slash_loop = loop is not None and loop.prompt.lstrip().startswith('/')
            if kind is None and loop is not None and loop.awaiting_response and slash_loop:
                kind = 'loop'
            if kind is None: return None
            after = messages[messages.index(user) + 1:] if user is not None and user in messages else messages
            reply = next((m.get('content') for m in reversed(after) if isinstance(m, dict)
                          and m.get('role') == 'assistant' and not m.get('display_kind')
                          and isinstance(m.get('content'), str)), '')
            try: root = db.resume_lineage(conversation)[0]
            except Exception: root = conversation
            key = hashlib.sha256((owner + '\0' + profile + '\0' + root + '\0tick\0' + kind).encode()).hexdigest()
            settle = kind == 'loop' and loop is not None
            return kind, key, reply, settle
    except Exception:
        return None


def loop_ending(native, profile, conversation):
    """None while Hermes' completion hook is still settling; True when the loop will not fire again."""
    try:
        with native.profile_db({'profile': profile}) as db:
            if db is None: return None
            loop = _loop_state(db, conversation)
            if loop is None: return True
            if loop.awaiting_response: return None
            return loop.status != 'active'
    except Exception:
        return None


# A schedule card's kind, as Hermes registers it (gateway/session_pending_controls.py:register) and the title Hermes' own Desktop gives it
# (apps/desktop/src/i18n/en_approval.ts).
_SCHEDULE_TITLES = {'schedule': 'Schedule this job?', 'schedule_edit': 'Change this job?'}

# On a new-job card "always" is the grant for new jobs that only message the person (approval/schedule_card.py, tools/cronjob_consent.py
# CREATE_KEY), so the button says so instead of "Always allow"; an edited job's always there is once_only (:744).
_NEW_JOB_KIND = 'schedule'


def _approval_kind(params):
    return str(params.get('approval_kind') or params.get('kind') or '').strip().lower()


def request_actions(frame):
    params = frame.get('params', {})
    choices = params.get('choices')
    if frame.get('method') == 'approval':
        always = 'Always allow new jobs' if _approval_kind(params) == _NEW_JOB_KIND else 'Always allow'
        labels = {'once': 'Allow once', 'session': 'Allow session', 'always': always, 'deny': 'Deny'}
        return [{'value': c, 'label': labels[c]}
                for c in choices or [] if c in labels]
    if frame.get('method') == 'clarify' and not params.get('questions') and not params.get('multi_select'):
        return [{'value': c, 'label': c[:80]} for c in choices or [] if isinstance(c, str) and 0 < len(c) <= 1024]
    return []


def request_preview(frame):
    from agent.redact import redact_sensitive_text
    params = frame.get('params', {})
    if frame.get('method') == 'approval':
        title = _SCHEDULE_TITLES.get(_approval_kind(params), 'Beacon needs approval')
        parts = [params.get('description'), params.get('command')]
    else:
        title = 'Beacon asks'
        parts = [params.get('question')]
    text = '\n'.join(part.strip() for part in parts if isinstance(part, str) and part.strip())
    redacted=redact_sensitive_text(text[:4000],force=True,redact_url_credentials=True)
    def units(value): return len(value.encode('utf-16-le','surrogatepass'))//2
    complete=bool(text) and units(text)<=640 and redacted==text
    if frame.get('method')=='approval': complete=complete and 'edit' not in params and isinstance(params.get('command'),str) and bool(params['command'].strip())
    else:
        choices=params.get('choices') or []
        complete=complete and not params.get('questions') and not params.get('multi_select') and isinstance(choices,list) and len(choices)<=3 and all(isinstance(c,str) and units(c)<=80 for c in choices)
    body=redacted if complete else (redacted[:560]+'\nOpen Beacon to review the full request.').strip()
    return {'title': title, 'body': body, 'complete':bool(complete)}


def snapshot(native, owner, provider, profile):
    from tui_gateway import server, server_requests
    with server._sessions_lock:
        records = [(sid, dict(r)) for sid, r in server._sessions.items()]
    result = []
    for sid, record in records:
        if len(result)>=512: break
        stored = record.get('session_key')
        if not stored: continue
        requests = [r for r in server_requests.open_requests(sid) if r.get('method') in ('approval', 'clarify')]
        if not record.get('running') and not requests: continue
        principal=None
        if server._session_auth_user_id(record)!=provider+':'+owner:
            mobile=sys.modules.get('beacon_mobile')
            bound=mobile.native_conversation(owner,provider,profile,native.profile_fingerprint(profile),stored,None) if mobile else None
            if not bound or bound['kind']!='legacy' or bound['runtime']!=sid: continue
            principal=bound['principal']
        try:
            args=(owner,provider,profile,stored,sid,False)+((principal,) if principal else ())
            native.verify(*args)
        except LookupError: continue
        staged = record.get('_submit_user_row') or {}
        turn = staged.get('_row_id')
        tick = _tick_kind(staged)
        if turn is None and record.get('running'):
            # Hermes adopts the staged row into the agent (session_workdir.py:851,872).
            # Its durable transcript id remains available after adoption.
            try:
                mobile = sys.modules.get('beacon_mobile')
                if mobile:
                    with mobile.connect() as conn:
                        pending = conn.execute("SELECT turn_id,created,push FROM notices WHERE owner=? AND profile=? AND runtime=? AND kind='working' AND state='pending' ORDER BY seq DESC LIMIT 1", (owner, profile, sid)).fetchone()
                    started = (record.get('inflight_turn') or {}).get('started_at', 0)
                    if pending and str(pending['turn_id']).isdigit() and pending['created'] >= started:
                        turn = int(pending['turn_id'])
                        tick = pending['push'] == 'none'
                if turn is None:
                    with native.profile_db({'profile': profile}) as db:
                        messages = db.get_messages(stored, latest=True, limit=20) if db else []
                    latest = next((m for m in reversed(messages) if m.get('role') == 'user'), None)
                    turn = latest.get('id') if latest else None
                    tick = _tick_kind(latest)
            except Exception:
                pass  # Older Hermes may not expose transcript paging.


        key = hashlib.sha256((owner + '\0' + profile + '\0' + sid + '\0' + str(turn)).encode()).hexdigest()
        if isinstance(turn, bool) or not isinstance(turn, int):
            turn = None
        result.append({'key': key, 'tick': bool(tick), 'stored': stored, 'runtime': sid, 'requests': requests, 'user_row_id': turn,
                       'principal': principal or ''})
    return result


def activity_outcome(native, owner, profile, row):
    """A final assistant row counts only when the newest user row is this activity's turn."""
    global _outcome_error_logged
    row = dict(row)
    try:
        with native.profile_db({'profile': profile}) as db:
            if db is None:
                return 'unknown'
            raw_turn = row.get('turn_id')
            if isinstance(raw_turn, bool):
                return 'unknown'
            turn = int(raw_turn) if isinstance(raw_turn, (int, str)) and str(raw_turn).strip() else None
            if not isinstance(turn, int) or isinstance(turn, bool) or turn <= 0:
                return 'unknown'
            # after_id and latest/offset paging are incompatible in Hermes; one turn is bounded, so read the rest.
            messages = db.get_messages(row['conversation'], after_id=turn)
            try: tip = (db.get_compression_chain(row['conversation']) or [row['conversation']])[-1]
            except (AttributeError, TypeError): tip = row['conversation']
            if tip != row['conversation']:
                messages += db.get_messages(tip, latest=True, limit=1)
        key = hashlib.sha256((owner + '\0' + profile + '\0' + row['runtime'] + '\0' + str(turn)).encode()).hexdigest()
        turn_messages = list(itertools.takewhile(lambda m: m.get('role') != 'user', messages))
        if (row['activity_key'] != key or
                not turn_messages or turn_messages[-1].get('role') != 'assistant'):
            return 'unknown'
        final = turn_messages[-1]
        metadata = final.get('display_metadata')
        if isinstance(metadata, str):
            try: metadata = json.loads(metadata)
            except (TypeError, ValueError): return 'unknown'
        if (final.get('display_kind') == 'failed_turn' or
                final.get('finish_reason') in ('cancelled', 'interrupted', 'error') or
                isinstance(metadata, dict) and (metadata.get('interrupted') is True or metadata.get('error_surface'))):
            return 'stopped'
        if final.get('finish_reason') == 'stop' and not final.get('tool_calls'):
            return 'done'
    except Exception as error:
        if not _outcome_error_logged:
            _outcome_error_logged = True
            logging.getLogger(__name__).warning('Beacon activity outcome read failed: %s', type(error).__name__)
    return 'unknown'


def tool_count(native, profile, conversation, turn_id):
    """Bounded count of this turn's tool calls for Android 16's segmented live update."""
    try:
        if isinstance(turn_id, bool):
            return None
        turn = int(turn_id) if isinstance(turn_id, (int, str)) and str(turn_id).strip() else None
        if not isinstance(turn, int) or turn <= 0 or not isinstance(conversation, str) or not conversation:
            return None
        with native.profile_db({'profile': profile}) as db:
            if db is None:
                return None
            messages = db.get_messages(conversation, after_id=turn)
        count = 0
        for message in messages or ():
            if not isinstance(message, dict):
                continue
            role = message.get('role')
            if role == 'user':
                break
            calls = message.get('tool_calls') if role == 'assistant' else None
            if isinstance(calls, list):
                count += len(calls)
                if count >= 10:
                    return 10
        return count
    except Exception:
        return None


def sync(mobile, native, owner, provider, profile):
    observers = sys.modules['beacon_observers']  # the same request rules as the gateway's own hook (observers.human_input)
    live = snapshot(native, owner, provider, profile)
    now = time.time()
    active_ids = {'native-' + (frame['id'] if frame else work['key'])
                  for work in live for frame in [None] + work['requests']}
    with mobile.connect() as conn:
        previous = [dict(row) for row in conn.execute(
            "SELECT * FROM notices WHERE owner=? AND profile=? AND kind IN ('working','approval','clarify') AND (kind='working' OR id NOT LIKE 'prompt-%') AND activity_key!='' AND COALESCE(activity_key,'') NOT LIKE 'bg-%' AND state='pending'",
            (owner, profile))]
    outcomes = {}
    for row in previous:
        if row['id'] in active_ids: continue
        if row['principal']:
            proof = mobile.native_conversation(owner, provider, profile, native.profile_fingerprint(profile), row['conversation'], row['principal'])
            if not proof or proof['kind'] != 'legacy' or proof['runtime'] != row['runtime']: continue
        try:
            args = (owner, provider, profile, row['conversation']) + ((None, True, row['principal']) if row['principal'] else ())
            native.verify(*args)
        except (LookupError, RuntimeError, ValueError, ImportError, AttributeError): continue
        outcomes[row['id']] = activity_outcome(native, owner, profile, row) if row['kind'] == 'working' else 'unknown'
    if not live and not outcomes: return
    with mobile.LOCK, mobile.connect() as conn:
        mobile.prune_notices(conn)
        remaining = max(0, 10000 - conn.execute('SELECT COUNT(*) FROM notices').fetchone()[0])
        for work in live:
            frames = [None] + work['requests']
            for frame in frames:
                event = 'native-' + (frame['id'] if frame else work['key'])
                if conn.execute('SELECT 1 FROM notices WHERE id=?', (event,)).fetchone(): continue
                if remaining == 0: continue
                remaining -= 1
                kind = frame['method'] if frame else 'working'
                request_id = frame['id'] if frame else ''
                turn_id = str(work['user_row_id']) if not frame and work.get('user_row_id') is not None else ''
                activity_key = work['key'] + ('-' + frame['id'] if frame else '')
                push = 'none' if work['tick'] and not frame else 'pending'
                conn.execute('INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,activity_key,runtime,request_id,turn_id,principal,push) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)',
                             (event, owner, profile, kind, work['stored'], now, now + (observers.human_wait_seconds(kind) if frame else 14400), activity_key, work['runtime'], request_id, turn_id, work.get('principal') or '', push))
        for row in previous:
            if row['id'] in active_ids or row['id'] not in outcomes: continue
            # A new outbox row makes cancellation observable to cursor polling as well as FCM.
            outcome = outcomes[row['id']]
            tick_notice = row['kind'] == 'working' and row['push'] == 'none'
            push = 'none' if tick_notice else 'pending'
            observers.ended(mobile, conn, row, now, outcome=outcome, push=push)


def canonical_event(owner, profile, principal, session, kind, prompt_id, epoch, generation):
    # The same short clarify id in another chat or a later execution must address a different notice.
    scope = json.dumps([owner, profile, principal, session, kind, prompt_id, epoch, generation])
    return 'prompt-' + hashlib.sha256(scope.encode()).hexdigest()


def validate_answer(frame, value):
    if not request_preview(frame)['complete'] and not (frame['method']=='approval' and value=='deny'):
        raise ValueError('Open Beacon to review the full request')
    params = frame.get('params', {})
    choices = request_actions(frame)
    if params.get('choices') and value not in [c['value'] for c in choices]: raise ValueError('Answer was not offered')
    if frame['method'] == 'approval' and not choices: raise ValueError('No approval choice offered')
    if frame['method'] == 'clarify' and (params.get('questions') or params.get('multi_select')):
        raise ValueError('Review this question in the app')


async def canonical_prompt(request, row, mobile=None, value=None):
    from hermes_cli.gateway_client import GatewayRPCError, GatewayClientError
    transport = sys.modules['beacon_canonical_transport']
    profile, sid, pid, kind = row['profile'], row['conversation'], row['request_id'], row['kind']
    if not row['principal'] or row['runtime'] != sid or kind not in ('approval', 'clarify'):
        raise LookupError('Owned notification unavailable')
    try:
        async with transport.session_client(request, profile, lambda limit: limit) as client:
            snap = await client.rpc('session.resume', profile=profile, session_id=sid, omit_messages=True, _timeout=6)
            epoch, generation = snap.get('authority_epoch'), snap.get('execution_generation')
            if (snap.get('session_id') != sid or snap.get('stored_session_id') != sid or
                    (snap.get('info') or {}).get('profile_name') not in (None, profile) or
                    type(epoch) is not int or type(generation) is not int or not isinstance(snap.get('prompts'), list)):
                raise ValueError('Native request no longer open')
            if canonical_event(row['owner'], profile, row['principal'], sid, kind, pid, epoch, generation) != row['id']:
                if value is None and mobile is not None: return None  # This chat now has a different execution.
                raise ValueError('Native request no longer open')
            matches = [p for p in snap['prompts'] if isinstance(p, dict) and p.get('prompt_id') == pid]
            previous = row.get('answer_claim', 0)
            if not matches and mobile is not None and (value is None or previous) and all(
                    isinstance(p, dict) and isinstance(p.get('prompt_id'), str) and p['prompt_id']
                    for p in snap['prompts']):
                # The exact execution was read successfully. A different open card cannot keep this one alive.
                with mobile.LOCK, mobile.connect() as conn:
                    live = conn.execute("SELECT * FROM notices WHERE id=? AND state='pending'", (row['id'],)).fetchone()
                    if live: sys.modules['beacon_observers'].ended(mobile, conn, live, time.time())
                if value is None: return None
                raise ValueError('Native request no longer open')
            if (len(matches) != 1 or matches[0].get('kind') != kind or
                    type(matches[0].get('execution_generation')) is not int or matches[0]['execution_generation'] != generation):
                raise ValueError('Native request no longer open')
            frame = {'id': pid, 'method': kind, 'params': matches[0]}
            if value is None: return frame
            validate_answer(frame, value)
            await _send_canonical(client, mobile, row, generation, value, matches[0])
    except GatewayRPCError as error:
        if str(error) in ('stale_generation', 'not_found', 'already_resolved'):
            raise ValueError('Native request no longer open') from None
        raise RuntimeError('Native request unavailable') from None
    except (GatewayClientError, transport.HandoverNotSent, TimeoutError):
        raise RuntimeError('Native request unavailable') from None


def approval_include(prompt, choice):
    """The 1-based jobs a batched schedule card's allow names; None for a deny or a card without jobs."""
    jobs = prompt.get('jobs') if isinstance(prompt, dict) and choice != 'deny' else None
    return [job.get('index') if isinstance(job, dict) else None for job in jobs] if isinstance(jobs, list) and jobs else None


async def _send_canonical(client, mobile, row, generation, value, prompt=None):
    from hermes_cli.gateway_client import GatewayClientError, NOT_SENT
    # A live sender owns its positive claim. A negative one lost the receipt. A crashed
    # sender's lease outlives the six-second RPC. Both need a fresh exact snapshot to retry.
    previous, claim = row['answer_claim'], time.time_ns()
    if previous > 0 and claim - previous < 60_000_000_000:
        raise ValueError('Native answer already in progress')
    with mobile.LOCK, mobile.connect() as conn:
        if not conn.execute("UPDATE notices SET answer_claim=? WHERE id=? AND answer_claim=? AND state='pending' AND expires>?",
                            (claim, row['id'], previous, time.time())).rowcount:
            raise ValueError('Native request expired or settled')
    confirmed, replacement = False, -claim
    try:
        field = 'choice' if row['kind'] == 'approval' else 'answer'
        params = {'session_id': row['conversation'], 'prompt_id': row['request_id'], 'execution_generation': generation, field: value}
        include = approval_include(prompt, value) if row['kind'] == 'approval' else None
        if include is not None:
            params['include'] = include
        receipt = await client.rpc(row['kind']+'.respond', profile=row['profile'], _timeout=6, **params)
        confirmed = isinstance(receipt, dict) and receipt.get('prompt_id') == row['request_id'] and receipt.get('status') == 'resolved'
        if not confirmed: raise ValueError('Native answer not confirmed')
    except GatewayClientError as error:
        if str(error) == NOT_SENT: replacement = 0
        raise
    finally:
        with mobile.LOCK, mobile.connect() as conn:
            if confirmed:
                live = conn.execute('SELECT * FROM notices WHERE id=?', (row['id'],)).fetchone()
                if live:
                    if live['state'] == 'pending': sys.modules['beacon_observers'].ended(mobile, conn, live, time.time())
                    conn.execute("UPDATE notices SET state='answered', answer_claim=0 WHERE id=?", (row['id'],))
            else:
                conn.execute('UPDATE notices SET answer_claim=? WHERE id=? AND answer_claim=?', (replacement, row['id'], claim))


def pending(native, owner, provider, profile, row, request=None, mobile=None, chat=None):
    if row.get('kind') not in ('approval', 'clarify') or row['state'] != 'pending' or row['expires'] <= time.time() or not row.get('request_id'):
        raise ValueError('Native request expired or settled')
    canonical = row['id'].startswith(('prompt-', 'transport-'))
    runtime = None if canonical else row['runtime']
    args = (owner, provider, profile, row['conversation'], runtime, False)
    stored = native.verify(*args, row.get('principal')) if canonical or row.get('principal') else native.verify(*args)
    if chat is not None and stored and stored.get('title') and (
            stored.get('source') == 'cron' or stored.get('source') == 'local' and stored.get('created_source') == 'cron'):
        chat.update(chat_source=stored['source'], created_source=stored.get('created_source') or '',
                    chat_title=' '.join(str(stored['title']).split())[:512])
    if row['id'].startswith('prompt-'):
        return asyncio.run(canonical_prompt(request, row, mobile))
    if row['id'].startswith('transport-'):
        frame = sys.modules['beacon_canonical_transport'].approval_transport_pending(row)
        if frame is None:
            if mobile is not None: return None
            raise ValueError('Native request expired or settled')
        return frame
    from tui_gateway import server_requests
    frame = next((r for r in server_requests.open_requests(row['runtime']) if r['id'] == row['request_id']), None)
    if frame is None and mobile is not None: return None  # Detail of a bound legacy frame that just ended.
    if not frame or frame.get('method') != row['kind']: raise ValueError('Native request no longer open')
    return frame


# Same UTF-16 limit as the Android card and job, within Hermes' 16,384-character bound.
CLARIFICATION_ANSWER_LIMIT = 16_384


def answer(mobile, native, owner, provider, profile, event, value,principal=None,request=None,expected_id=...):
    if not isinstance(value, str) or not 0 < len(value.encode('utf-16-le', errors='surrogatepass')) // 2 <= CLARIFICATION_ANSWER_LIMIT: raise ValueError('Bounded answer required')
    with mobile.call_lock('notice:'+event):
        with mobile.LOCK, mobile.connect() as conn:
            found = conn.execute('SELECT * FROM notices WHERE id=? AND owner=? AND profile=?', (event, owner, profile)).fetchone()
            if not found: raise LookupError('Owned notification unavailable')
            row = dict(found)
            if row.get('kind') not in ('approval', 'clarify'): raise ValueError('Native request expired or settled')
            if row.get('principal') and row['principal']!=principal: raise LookupError('Native request principal changed')
            if not row.get('request_id') or (expected_id is not ... and expected_id != row['request_id']):
                raise ValueError('Native request expired or settled')
        if event.startswith('prompt-'):
            if row['state'] != 'pending' or row['expires'] <= time.time():
                raise ValueError('Native request expired or settled')
            native.verify(owner, provider, profile, row['conversation'], None, False, row['principal'])
            asyncio.run(canonical_prompt(request, row, mobile, value))
            return {'status': 'answered', 'event_id': event}
        if event.startswith('transport-'):
            native.verify(owner, provider, profile, row['conversation'], None, False, row['principal'])
            transport = sys.modules['beacon_canonical_transport']
            transport.approval_transport_answer(mobile, row, value)
            return {'status': 'answered', 'event_id': event}
        frame = pending(native, owner, provider, profile, row)
        validate_answer(frame, value)
        params = frame.get('params', {})
        if frame['method'] == 'approval':
            method = 'approval.respond'
            arguments = {'session_id': row['runtime'], 'request_id': mobile.ident(params.get('request_id')), 'choice': value}
        else:
            method = 'request.answer'
            arguments = {'id': frame['id'], 'result': {'answer': value}}
        # A lost or unrecognized receipt must not send the same mutation again.
        with mobile.LOCK, mobile.connect() as conn:
            conn.execute("UPDATE notices SET state='settled' WHERE id=? AND owner=? AND profile=?", (event,owner,profile))
        options={'principal':row['principal']} if row.get('principal') else {}
        receipt = native.rpc(owner, provider, method, arguments,**options)
        if frame['method'] == 'approval':
            accepted = isinstance(receipt,dict) and type(receipt.get('resolved')) is int and receipt['resolved'] > 0
        else:
            accepted = isinstance(receipt,dict) and receipt.get('status') == 'ok'
        if not accepted: raise ValueError('Native request already settled')
        with mobile.LOCK, mobile.connect() as conn:
            conn.execute("UPDATE notices SET state='answered' WHERE id=? AND owner=? AND profile=?", (event,owner,profile))
        return {'status': 'answered', 'event_id': event}
