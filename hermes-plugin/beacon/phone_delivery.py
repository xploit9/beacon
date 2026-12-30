"""Hermes phone cron target backed by Beacon's durable mobile outbox."""
import asyncio
import hashlib
import json
import logging
import os
import re
import sys
import threading
import time

try:
    from gateway.config import Platform
    from gateway.platforms.base import BasePlatformAdapter, SendResult
except ImportError:  # The functions below remain importable in offline plugin tests.
    Platform = None

    class BasePlatformAdapter:
        def __init__(self, *args, **kwargs):
            pass

        def _mark_connected(self):
            pass

        def _mark_disconnected(self):
            pass

    class SendResult:
        def __init__(self, success, message_id=None, error=None, retryable=False):
            self.success, self.message_id, self.error, self.retryable = success, message_id, error, retryable


NO_CONVERSATION = "No owned assistant conversation is configured for phone delivery"
THREAD_GONE = "That thread is no longer available"
THREAD_UNCHECKED = "That thread couldn't be checked"
HOME_CHAT = "phone"  # the platform's home channel: the Beacon chat
# A cron send whose wrapping is off: Hermes' config, not this plugin's, decides that, so say what to change.
WRAPPED_RESULT_ONLY = "Beacon phone delivery accepts scheduled job results only (Hermes needs cron.wrap_response: true)"
_PROVISION_LOCK = threading.Lock()


def _modules():
    return (sys.modules["beacon_mobile"], sys.modules["beacon_native"], sys.modules["beacon_proactive"])


def _profile_state():
    mobile, _, proactive = _modules()
    cfg = mobile.settings()
    profile = proactive.current_profile(cfg)
    return mobile, mobile.settings(profile), profile


def check_requirements():
    return True


def validate_config(config):
    return True


def is_connected(config):
    try:
        mobile, cfg, _ = _profile_state()
        return bool(cfg.get("owner_id") and cfg.get("owner_provider"))
    except Exception:
        return False


def _thread_target(chat_id):
    """The thread id of `deliver: phone:<thread id>`; None for the home channel, which is the Beacon chat."""
    value = chat_id.strip() if isinstance(chat_id, str) else ""
    return None if value in ("", HOME_CHAT) else value


def _provision_conversation(mobile, native, owner, provider, profile, refused=""):
    """An owner who never opened the Beacon chat still gets a saved chat for scheduled results; their own chat replaces it once saved.

    [refused] is a saved chat the rule background work proves a chat with has just refused. A saved chat that rule still proves is
    returned untouched; one it refuses is forgotten before its replacement is saved, so the account never keeps a chat no phone can
    prove — the demo kept one for weeks, and every Check-in and callback ring died against it.
    """
    with _PROVISION_LOCK:
        stored = mobile.settings(profile).get("scheduled_callback_conversation_id")
        if isinstance(stored, str) and stored:
            if stored != refused:
                try:
                    native.saved_destination(owner, provider, profile, stored)
                    return stored
                except (LookupError, ValueError):
                    pass
            if (not mobile.clear_scheduled_callback_conversation(owner, provider, profile, stored)
                    and mobile.settings(profile).get("scheduled_callback_conversation_id") == stored):
                raise LookupError(NO_CONVERSATION)  # named in config.yaml: a new chat would be saved for every result and never used
        try:
            created = native.provision(owner, provider, profile)
        except Exception:  # shortcut: any Hermes failure keeps today's error; add logging if support needs the cause.
            raise LookupError(NO_CONVERSATION) from None
        registered = mobile.register_assistant_conversation(owner, provider, profile, created, native.verify_saved, provisional=True)
        if not registered:
            raise LookupError(NO_CONVERSATION)
        return registered


def _queue_standalone_result(message, native_job_id, name, chat_id, notify=None, session_id=None):
    """Save the result in the Beacon chat, or in the thread a job targets (`deliver: phone:<thread id>`), and queue its notice.

    [notify] is Hermes' per-job flag (cron.delivery.notify): False is delivered quietly, and None (absent or True) keeps today's alert.
    """
    mobile, cfg, profile = _profile_state()
    _, native, _ = _modules()
    owner, provider = cfg.get("owner_id"), cfg.get("owner_provider")
    if not owner or not provider:
        raise LookupError(NO_CONVERSATION)
    thread = _thread_target(chat_id)
    asked = thread or cfg.get("scheduled_callback_conversation_id")
    if not isinstance(asked, str):
        asked = _provision_conversation(mobile, native, owner, provider, profile)
    try:
        if thread:
            mobile.ident(thread)
        conversation, principal = native.saved_destination(owner, provider, profile, asked)
    except Exception as exc:
        if thread:
            raise LookupError(THREAD_GONE if isinstance(exc, native.StoredConversationMissing) else THREAD_UNCHECKED) from None
        if not isinstance(exc, (LookupError, ValueError)):
            raise
        # A saved chat the rule no longer proves (stamped for the host login, deleted elsewhere) would swallow this result and every
        # later one: it gives way to a chat this delivery saves, as for an owner who never saved one.
        asked = _provision_conversation(mobile, native, owner, provider, profile, refused=asked)
        conversation, principal = native.saved_destination(owner, provider, profile, asked)
    # The destination is part of the identity: one run delivering to two threads or profiles keeps a post for each (held_posts is keyed by this value).
    message, name = str(message), name.replace("\x00", "")[:120]
    try:
        from cron.execution_identity import current_cron_execution
    except ImportError:
        execution = None
    else:
        execution = current_cron_execution()
    if execution is not None and execution.job_id == native_job_id and execution.profile == profile:
        run = ('execution', execution.execution_id)
    elif isinstance(session_id, str) and session_id.strip():
        run = ('session', session_id.strip())
    else:
        run = (int(time.time() // 300),)
    identity = json.dumps([owner, profile, conversation, native_job_id, message, *run])
    digest = hashlib.sha256(identity.encode("utf-8")).hexdigest()[:32]
    job_id = "phone-cron-" + digest
    posted = False
    try:
        native.post(owner, provider, profile, conversation, job_id, message, name, native_job_id)
        posted = True
        return mobile.enqueue_task_result(owner, profile, conversation, job_id, message[:4000], principal, native_job_id, name, notify=notify)
    except Exception as exc:
        if not posted and type(exc).__name__ not in native.POST_BUSY:
            raise
    # The watcher can retry both the post and its notice with the original transcript key.
    try:
        mobile.hold_post(owner, provider, profile, asked, job_id, message, name, native_job_id, notify=notify)
    except Exception as exc:
        if not posted:
            raise
        logging.getLogger(__name__).warning("Could not hold the notice for a posted scheduled result (%s)", type(exc).__name__)
        return job_id
    return "held-" + job_id


def _strip_cron_header(message):
    header = re.match(r"(?s)^Cronjob Response: ([^\r\n]+)\r?\n\(job_id: ([A-Za-z0-9_-]{1,160})\)\r?\n", message)
    if not header:
        raise ValueError(WRAPPED_RESULT_ONLY)
    body = message[header.end():]
    body = re.sub(r"^-{3,}\r?\n(?:\r?\n)?", "", body, count=1)
    return re.sub(r'\n\nTo stop or manage this job, send me a new message \(e\.g\. "stop reminder [^\n]*"\)\.\s*\Z', "", body), header.group(2), header.group(1)


def _scheduled_result(message):
    """The job's result, or None for anything else the gateway sends the home channel (its own startup and shutdown notices).

    Hermes posts those notices to the platform's home channel, which here is the Beacon chat; they are not jobs, so they
    are skipped quietly. Refusing them would answer every one with an error that tells the agent to change cron config.
    """
    try:
        return _strip_cron_header(message)
    except ValueError:
        return None


def _is_job_send(metadata):
    """True for a cron delivery: Hermes puts a ``job_id`` key in metadata on every one (gateway/delivery.py) and on nothing else.

    The key, not its value: a job send with a broken id must still be refused rather than dropped as a notice.
    """
    return isinstance(metadata, dict) and "job_id" in metadata


class BeaconPhoneAdapter(BasePlatformAdapter):
    MAX_MESSAGE_LENGTH = 4000
    splits_long_messages = True  # Preserve full result identity before bounding the queued notice preview.

    def __init__(self, config):
        if Platform is None:
            super().__init__(config=config)
        else:
            super().__init__(config=config, platform=Platform("phone"))

    async def connect(self, *, is_reconnect=False):
        if not is_connected(self.config):
            return False
        self._mark_connected()
        return True

    async def disconnect(self):
        self._mark_disconnected()

    async def send(self, chat_id, content, reply_to=None, metadata=None):
        if not isinstance(content, str) or not content.strip():
            return SendResult(success=False, error="Refusing to queue an empty phone result")
        result = _scheduled_result(content)
        if result is None and not _is_job_send(metadata):
            # Hermes' own home-channel notice, which this platform has never delivered: skip it without an error that
            # would tell the agent to change cron config for a notice cron has nothing to do with.
            return SendResult(success=True, message_id="skipped")
        if result is None:
            return SendResult(success=False, error=WRAPPED_RESULT_ONLY, retryable=False)  # a retry can never pass
        message, job_id, name = result
        # cron.delivery.notify: false travels as the route's `notify` (cron/scheduler_delivery.py:1311-1323, gateway/delivery.py:335-370).
        notify = metadata.get('notify') if isinstance(metadata, dict) else None
        session_id = metadata.get('session_id') if isinstance(metadata, dict) else None
        try:
            event = await asyncio.to_thread(_queue_standalone_result,message,job_id,name,chat_id,notify,session_id)
            return SendResult(success=True, message_id=event)
        except Exception as exc:
            return SendResult(success=False, error=str(exc)[:240], retryable=True)

    async def get_chat_info(self, chat_id):
        return {"name": "Beacon phone", "type": "dm"}


async def standalone_send(pconfig, chat_id, message, *, thread_id=None, media_files=None, force_document=False, notify=None):
    if not isinstance(message, str) or not message.strip():
        return {"error": "Refusing to queue an empty phone result"}
    try:
        message,job_id,name=_strip_cron_header(message)
        event = await asyncio.to_thread(_queue_standalone_result,message,job_id,name,chat_id,notify)
        return {"success": True, "platform": "phone", "chat_id": chat_id or "phone", "message_id": event}
    except Exception as exc:
        return {"error": str(exc)[:240]}


def register(ctx):
    register_platform = getattr(ctx, "register_platform", None)
    if not callable(register_platform):
        return
    if not os.environ.get("PHONE_HOME_CHANNEL", "").strip():
        os.environ["PHONE_HOME_CHANNEL"] = "phone"
    register_platform(
        name="phone", label="Beacon phone", adapter_factory=BeaconPhoneAdapter,
        check_fn=check_requirements, validate_config=validate_config, is_connected=is_connected,
        required_env=[], install_hint="Beacon queues results for the owned assistant conversation through its durable mobile outbox.",
        env_enablement_fn=lambda: {"home_channel": {"chat_id": "phone", "name": "Beacon phone"}},
        cron_deliver_env_var="PHONE_HOME_CHANNEL", standalone_sender_fn=standalone_send,
        platform_hint="Deliver concise task results to the owner's Beacon assistant conversation and phone notification.",
        emoji="📱", pii_safe=True,
    )
