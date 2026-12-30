"""The agent is told how a file reaches the owner's phone: Hermes' own MEDIA: tag, in owned Beacon chats only."""
from types import SimpleNamespace

from test_mobile import harness, load_private


def _owned(plugin, monkeypatch, owned=("owned-chat", "second-chat")):
    def verify(*args):
        if args[3] not in owned:
            raise LookupError("Foreign owner")
    monkeypatch.setattr(plugin, "current_profile", lambda cfg: "default")
    monkeypatch.setattr(plugin.native, "verify", verify)
    _phone_with_file_cards(plugin)
    plugin._FILE_NOTE_SENT.clear()


def _phone_with_file_cards(plugin):
    """The owner's phone runs an app that shows file cards (it reports its version); test_app_version_gate covers the other cases."""
    device = plugin.mobile.link_device("owner", "basic", "Synthetic phone")["device_id"]
    plugin.mobile.touch_device("owner", "basic", "default", device, app_version="1.2.1")


def test_file_delivery_note_is_a_pre_llm_hook(harness):
    plugin = load_private("__init__")
    hooks = []
    plugin.register(SimpleNamespace(register_tool=lambda **kwargs: None,
                                     register_hook=lambda name, handler: hooks.append((name, handler))))
    assert "native_file_delivery_context" in [handler.__name__ for name, handler in hooks if name == "pre_llm_call"]


def test_beacon_files_section_renders_for_a_beacon_client_and_nowhere_else(harness):
    plugin = load_private("__init__")
    assert plugin.native_file_delivery_section({"client": "beacon", "platform": "cli"}) == plugin.BEACON_FILES_SECTION
    # Finding 10: another Android client is not Beacon; only the app's own client label counts.
    assert plugin.native_file_delivery_section({"client": "", "platform": "android"}) == ""
    assert plugin.native_file_delivery_section({"client": "desktop", "platform": "tui"}) == ""
    assert plugin.native_file_delivery_section({"client": "", "platform": ""}) == ""
    assert plugin.native_file_delivery_section(None) == ""
    note = plugin.BEACON_FILES_SECTION
    features = plugin.BEACON_CHAT_FEATURES
    assert [key for key, _ in features] == ["tables", "mermaid", "math", "code", "images", "files"]
    for _, phrase in features:
        assert phrase in note and phrase in plugin.FILE_DELIVERY_NOTE
    assert "open, save or share" in note and "MEDIA:/absolute/path/to/file" in note and note.endswith("Deliver files that way.")


def test_register_adds_the_beacon_files_section_and_keeps_the_file_note(harness, monkeypatch):
    plugin = load_private("__init__")
    _owned(plugin, monkeypatch)
    sections = []
    plugin.register(SimpleNamespace(register_tool=lambda **kwargs: None, register_hook=lambda name, handler: None,
                                    register_system_prompt_section=lambda key, render: sections.append((key, render))))
    assert sections == [("beacon-files", plugin.native_file_delivery_section)]
    assert not hasattr(plugin, "_FILE_SECTION_REGISTERED")
    # Review fix: a chat created before 1.2.11 has no client=beacon label, so the per-turn note must still reach it after the section registers.
    assert plugin.native_file_delivery_context("owned-chat") == {"context": plugin.FILE_DELIVERY_NOTE}
    # An older Hermes has no section registration; the plugin still loads and keeps the per-turn note.
    plugin.register(SimpleNamespace(register_tool=lambda **kwargs: None, register_hook=lambda name, handler: None))
    assert plugin.native_file_delivery_context("second-chat") == {"context": plugin.FILE_DELIVERY_NOTE}


def test_a_turn_with_a_photo_carries_no_repeating_note_and_the_next_plain_one_does(harness, monkeypatch):
    """With a photo Hermes saves a hook's context in the owner's own message, where its apps show it (agent/turn_context.py)."""
    plugin = load_private("__init__")
    _owned(plugin, monkeypatch)
    monkeypatch.setattr(plugin.live_context, "snapshot", lambda *args, **kwargs: "live capabilities")
    photo = [{"role": "user", "content": [{"type": "text", "text": "Look"}, {"type": "image_url", "image_url": {"url": "data:image/png;base64,AA=="}}]}]
    assert plugin.native_file_delivery_context("owned-chat", conversation_history=photo) is None
    assert plugin.native_live_context("owned-chat", conversation_history=photo) is None
    plain = photo + [{"role": "assistant", "content": "A square."}, {"role": "user", "content": "Thanks"}]
    assert plugin.native_file_delivery_context("owned-chat", conversation_history=plain) == {"context": plugin.FILE_DELIVERY_NOTE}
    assert plugin.native_live_context("owned-chat", conversation_history=plain) == {"context": "live capabilities"}


def test_file_delivery_note_uses_hermes_media_wording_once_per_owned_chat(harness, monkeypatch):
    plugin = load_private("__init__")
    _owned(plugin, monkeypatch)

    first = plugin.native_file_delivery_context("owned-chat")
    assert first == {"context": plugin.FILE_DELIVERY_NOTE}
    # One short sentence stating the surface as a fact, in Hermes' own framing of a note in the owner's turn and its desktop file wording.
    # It names no hint, terminal, tag or instruction, so a reply has nothing to reconcile in front of the owner.
    note = first["context"]
    assert note.startswith("[System: In the Beacon phone app, this chat renders ") and note.endswith("]")
    assert "MEDIA:/absolute/path/to/file" in note and "open, save or share" in note and "deliver files that way" in note
    assert not any(word in note.lower() for word in ("terminal", "tui", "hint", "instruction", "intercept", "tag", "literal"))
    assert note.count(". ") == 0 and len(note) < 280
    # Never Hermes' own surface-switch prefix, which Hermes parses back as a change of interface.
    assert "now being answered on a different interface" not in note
    # Hermes replays the turn's context, so the same chat is not told again right away; another chat is.
    assert plugin.native_file_delivery_context("owned-chat") is None
    assert plugin.native_file_delivery_context("second-chat") == first


def test_file_delivery_note_is_repeated_after_the_window(harness, monkeypatch):
    plugin = load_private("__init__")
    _owned(plugin, monkeypatch)
    clock = [1000.0]
    monkeypatch.setattr(plugin.time, "monotonic", lambda: clock[0])

    assert plugin.native_file_delivery_context("owned-chat") is not None
    clock[0] += plugin.FILE_NOTE_REPEAT_SECONDS - 1
    assert plugin.native_file_delivery_context("owned-chat") is None
    clock[0] += 2
    assert plugin.native_file_delivery_context("owned-chat") is not None


def test_file_delivery_note_skips_foreign_and_unnamed_sessions(harness, monkeypatch):
    plugin = load_private("__init__")
    _owned(plugin, monkeypatch)

    assert plugin.native_file_delivery_context("foreign-chat") is None
    assert plugin.native_file_delivery_context(None) is None
    assert plugin.native_file_delivery_context("") is None
    assert "foreign-chat" not in plugin._FILE_NOTE_SENT


def test_file_delivery_note_checks_ownership_only_when_a_note_is_due(harness, monkeypatch):
    # REVIEW-RECV P3-3: the note goes once per 30 minutes, so the state.db ownership reads must not run on every turn.
    plugin = load_private("__init__")
    checks = []
    monkeypatch.setattr(plugin, "current_profile", lambda cfg: "default")
    monkeypatch.setattr(plugin.native, "verify", lambda *args: checks.append(args[3]))
    _phone_with_file_cards(plugin)
    plugin._FILE_NOTE_SENT.clear()

    notes = [plugin.native_file_delivery_context("owned-chat") for _ in range(10)]
    assert sum(note is not None for note in notes) == 1
    assert checks == ["owned-chat"]


def test_a_failed_ownership_check_does_not_silence_the_note(harness, monkeypatch):
    plugin = load_private("__init__")
    owned = {"yes": False}

    def verify(*args):
        if not owned["yes"]:
            raise LookupError("Not proven yet")
    monkeypatch.setattr(plugin, "current_profile", lambda cfg: "default")
    monkeypatch.setattr(plugin.native, "verify", verify)
    _phone_with_file_cards(plugin)
    plugin._FILE_NOTE_SENT.clear()

    assert plugin.native_file_delivery_context("owned-chat") is None
    owned["yes"] = True
    assert plugin.native_file_delivery_context("owned-chat") == {"context": plugin.FILE_DELIVERY_NOTE}
