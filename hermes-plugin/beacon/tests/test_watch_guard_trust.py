"""The Proactive watch guard judges an MCP tool by its server's trust, as the call gateway does (Strix 70c9aa7 #1 and #2)."""
import sys
from types import SimpleNamespace

import pytest

from test_mobile import harness, load_private  # noqa: F401  (harness is the fixture watch_guard builds on)
from test_security_hardening import _mcp_trust, watch_guard  # noqa: F401


def _serve(hints):
    """Offer these tools ({name: read-only hint}) on the fixture's MCP server api."""
    mcp_tool = sys.modules["tools.mcp.client"]
    mcp_tool._mcp_tool_server_names.update({"mcp__api__" + name: "api" for name in hints})
    mcp_tool._tool_read_only_hints["api"] = dict(hints)


def _guard(plugin, name, args=None):
    return plugin.native_proactive_read_only_guard(tool_name="mcp__api__" + name, args=args or {}, session_id="watch-run")


@pytest.mark.parametrize("args", [
    {"query": "topic", "profile": "other"},
    {"query": "topic", "profile": "default"},
    {"query": "topic", "profile": []},
    {"session_id": "other/session-a"},
    {"session_id": "@session:other/session-a"},
])
def test_watch_session_search_cannot_select_a_profile(watch_guard, monkeypatch, args):
    plugin, _ = watch_guard
    monkeypatch.setitem(sys.modules, "tools.registry", SimpleNamespace(registry=SimpleNamespace(
        get_toolset_for_tool=lambda name: "session_search", get_schema=lambda name: None)))
    result = plugin.native_proactive_read_only_guard("session_search", args, "watch-run")
    assert isinstance(result, dict) and result.get("action") == "block"


@pytest.mark.parametrize("args", [
    {"query": "topic"}, {"query": "topic", "profile": None},
    {"query": "topic", "profile": ""}, {"session_id": "session-a"},
])
def test_watch_session_search_keeps_implicit_current_profile_reads(watch_guard, monkeypatch, args):
    plugin, _ = watch_guard
    monkeypatch.setitem(sys.modules, "tools.registry", SimpleNamespace(registry=SimpleNamespace(
        get_toolset_for_tool=lambda name: "session_search", get_schema=lambda name: None)))
    assert plugin.native_proactive_read_only_guard("session_search", args, "watch-run") is None


# Before the fix the server's hint alone released any name with no listed write word, on every server. A watch runs
# unattended, so the name must hold a read word on a trusted server too; on an untrusted one it may not hold a noun either.
@pytest.mark.parametrize("trust, noun_runs", [(None, True), ("full", True), ("untrusted", False)])
def test_a_hinted_tool_runs_in_a_watch_only_when_its_name_says_it_reads(watch_guard, monkeypatch, trust, noun_runs):
    plugin, _ = watch_guard
    names = ("cleanup", "nudge_user", "deploy_service", "upsert_row")
    _serve({name: True for name in names + ("get_pull_request",)})
    _mcp_trust(monkeypatch, api=trust)
    blocked = {"action": "block", "message": plugin._READ_ONLY_MESSAGE}
    for name in names:
        assert _guard(plugin, name) == blocked, (name, trust)
    assert _guard(plugin, "get_pull_request") == (None if noun_runs else blocked), trust


def test_an_untrusted_servers_hinted_tool_runs_only_when_its_name_says_it_reads_with_no_noun_or_write_word(watch_guard, monkeypatch):
    plugin, _ = watch_guard
    reads = ("get_resource", "search_issues", "list_files")
    not_reads = ("get_pull_request", "get_message", "GMAIL_FETCH_EMAILS", "get_and_delete_x", "get_or_call_user")
    _serve({name: True for name in reads + not_reads})
    _mcp_trust(monkeypatch, api="untrusted")
    blocked = {"action": "block", "message": plugin._READ_ONLY_MESSAGE}
    for name in reads:
        assert _guard(plugin, name) is None, name
    for name in not_reads:
        assert _guard(plugin, name) == blocked, name


@pytest.mark.parametrize("unreadable", ["config raises", "server not listed", "entry is not a mapping", "normalizer missing"])
def test_a_server_whose_trust_cannot_be_read_is_untrusted(watch_guard, monkeypatch, unreadable):
    plugin, _ = watch_guard
    if unreadable == "config raises":
        def locked(): raise OSError("config locked")
        monkeypatch.setitem(sys.modules, "tools.mcp.config", SimpleNamespace(_load_mcp_config=locked))
    elif unreadable == "server not listed":
        _mcp_trust(monkeypatch, other=None)
    elif unreadable == "entry is not a mapping":
        monkeypatch.setitem(sys.modules, "tools.mcp.config", SimpleNamespace(_load_mcp_config=lambda: {"api": "oops"}))
    else:
        monkeypatch.setitem(sys.modules, "tools.mcp.registration", None)
    _serve({"cleanup": True, "get_resource": True, "search_inbox": False})
    blocked = {"action": "block", "message": plugin._READ_ONLY_MESSAGE}

    assert _guard(plugin, "cleanup") == blocked  # the hint alone is not enough
    assert _guard(plugin, "search_inbox") == blocked  # nor is an unannotated mail name
    assert _guard(plugin, "get_resource") is None  # untrusted is not shut off: a hinted, read-named tool still runs


# The unannotated mail read by name is for trusted servers: Hermes itself asks the owner about an untrusted server's tool without a hint.
@pytest.mark.parametrize("name", ["search_inbox", "list_calendar_events", "GMAIL_FETCH_EMAILS",
                                  "GMAIL_FETCH_MESSAGE_BY_THREAD_ID", "getMessageAttachment"])
def test_the_unannotated_mail_read_by_name_is_for_trusted_servers_only(watch_guard, monkeypatch, name):
    plugin, _ = watch_guard
    _serve({name: False})
    assert _guard(plugin, name) is None
    _mcp_trust(monkeypatch, api="untrusted")
    assert _guard(plugin, name) == {"action": "block", "message": plugin._READ_ONLY_MESSAGE}


def test_the_mail_query_allowance_is_for_trusted_servers_only(watch_guard, monkeypatch):
    plugin, _ = watch_guard
    _serve({"search_inbox": True})
    args = {"query": "from:bank.com newer_than:1d"}
    assert _guard(plugin, "search_inbox", args) is None
    _mcp_trust(monkeypatch, api="untrusted")
    assert _guard(plugin, "search_inbox", args) == {"action": "block", "message": plugin._READ_ONLY_MESSAGE}


# The call gateway's new classification reaches the guard: chained 'or' and the added verbs are writes whatever the hint says.
@pytest.mark.parametrize("hint", [False, True])
@pytest.mark.parametrize("name", ["get_or_call_user", "get_or_run_pipeline", "list_or_run", "get_x_or_delete_y",
                                  "search_or_message_user", "message_user", "ping_host", "alert_oncall", "comment_on_issue",
                                  "escalate_ticket", "triage_inbox", "process_payment", "truncate_table", "rotate_secret",
                                  "suspend_account", "terminate_session"])
def test_a_trusted_servers_tool_chaining_with_or_or_using_an_added_write_verb_is_blocked(watch_guard, name, hint):
    plugin, _ = watch_guard
    _serve({name: hint})
    assert _guard(plugin, name) == {"action": "block", "message": plugin._READ_ONLY_MESSAGE}


@pytest.mark.parametrize("name", ["get_message", "get_comment", "list_comments", "get_process", "get_alert", "read_message_thread"])
def test_an_added_noun_after_a_leading_read_verb_still_reads_on_a_trusted_server(watch_guard, name):
    plugin, _ = watch_guard
    _serve({name: True})
    assert _guard(plugin, name) is None


# _plain_mail_read stands without a name_writes check because its vocabulary holds no unsafe word but the mail noun 'message'.
def test_the_plain_mail_vocabulary_shares_only_the_message_noun_with_the_unsafe_words(harness):
    plugin = load_private("__init__")
    gateway = plugin._gateway_tools()
    assert (plugin._MAIL_NAME_WORDS | gateway.READ_NAME_WORDS | {"fetch"}) & gateway.UNSAFE_NAME_WORDS == {"message"}


@pytest.mark.parametrize("name", ["zotero_health", "mnemosyne_health"])
def test_a_health_check_is_a_read_in_a_watch_run(watch_guard, name):
    # Health checks were blocked as writes, which marked a good watch run as failed (28 Oct 2026).
    plugin, _ = watch_guard
    _serve({name: True})
    assert _guard(plugin, name) is None


def test_a_health_word_does_not_make_a_write_a_read(watch_guard):
    plugin, _ = watch_guard
    _serve({"set_health_alert": True})
    assert _guard(plugin, "set_health_alert")["action"] == "block"


@pytest.mark.parametrize("name", ["health_alert", "health_message", "health_comment"])
def test_health_does_not_relax_the_rule_for_nouns_after_a_read_verb(watch_guard, name):
    # 'health' is a noun: health_alert is a write, as it was before 'health' became a read word (review 2.138).
    plugin, _ = watch_guard
    _serve({name: True})
    assert _guard(plugin, name)["action"] == "block"


@pytest.mark.parametrize("name", ["delete_health", "health_reset", "reset_health", "send_health", "health_check_and_delete", "health_repair"])
def test_a_write_named_after_health_stays_blocked_even_with_the_read_only_hint(watch_guard, name):
    plugin, _ = watch_guard
    _serve({name: True})
    assert _guard(plugin, name)["action"] == "block", name


def test_a_health_name_reads_only_beside_the_servers_own_hint(watch_guard, monkeypatch):
    plugin, _ = watch_guard
    blocked = {"action": "block", "message": plugin._READ_ONLY_MESSAGE}
    # Without a hint, or as a Hermes or plugin tool with no hint at all, a health name is not a read (review 2.144).
    _serve({"zotero_health": False})
    assert _guard(plugin, "zotero_health") == blocked
    # An untrusted server's health check stays behind the owner's approval, as every noun does there.
    _serve({"zotero_health": True})
    _mcp_trust(monkeypatch, api="untrusted")
    assert _guard(plugin, "zotero_health") == blocked


def test_the_call_gateway_keeps_its_own_rule_for_health_names(harness):
    gateway = load_private("__init__")._gateway_tools()
    assert gateway.name_writes("health_alert")
    assert not gateway.mcp_reads_by_name("zotero_health", "untrusted")


def test_a_native_tool_named_after_health_never_reads_in_a_watch(watch_guard, monkeypatch):
    # A Hermes or plugin tool has no server hint, so a health name alone must not release it (review 2.144).
    plugin, _ = watch_guard
    monkeypatch.setitem(sys.modules, "tools.registry", SimpleNamespace(registry=SimpleNamespace(get_toolset_for_tool=lambda name: "native")))
    blocked = {"action": "block", "message": plugin._READ_ONLY_MESSAGE}
    for name in ("repair_health", "zotero_health", "log_health", "refresh_health"):
        assert plugin.native_proactive_read_only_guard(tool_name=name, args={}, session_id="watch-run") == blocked, name
    # Control: the native branch is live, so the blocks above come from the name rule.
    assert plugin.native_proactive_read_only_guard(tool_name="skill_view", args={}, session_id="watch-run") is None


# Owner, 4 Nov 2026 ("Read tools of my sources"): the watch was refused list_resources on every server, its Jira and Notion
# searches, the list of connected apps and memory recall.
def test_a_picked_trusted_servers_unannotated_read_runs_in_a_watch(watch_guard, monkeypatch):
    plugin, _ = watch_guard
    blocked = {"action": "block", "message": plugin._READ_ONLY_MESSAGE}
    _serve({"list_issues": None, "delete_issue": None, "list_builds": False})
    monkeypatch.setattr(plugin.proactive, "watch_servers", lambda *args: None)  # nothing picked: every source
    assert _guard(plugin, "list_issues") is None
    assert _guard(plugin, "delete_issue") == blocked
    assert _guard(plugin, "list_builds") == blocked  # the server itself says it is not read-only
    assert _guard(plugin, "list_issues", {"url": "https://example.com/x"}) == blocked
    monkeypatch.setattr(plugin.proactive, "watch_servers", lambda *args: {"other"})
    assert _guard(plugin, "list_issues") == blocked  # a server the owner did not pick
    monkeypatch.setattr(plugin.proactive, "watch_servers", lambda *args: {"api"})
    assert _guard(plugin, "list_issues") is None
    _mcp_trust(monkeypatch, api="untrusted")
    assert _guard(plugin, "list_issues") == blocked  # an untrusted server's names may lie


def test_hermes_read_utilities_run_in_a_watch_on_a_picked_server(watch_guard, monkeypatch):
    plugin, _ = watch_guard
    blocked = {"action": "block", "message": plugin._READ_ONLY_MESSAGE}
    sys.modules["tools.mcp.client"]._mcp_tool_server_names.update(
        {"mcp__api__" + name: "api" for name in ("list_resources", "list_prompts", "subscribe_event", "get_prompt")})
    monkeypatch.setattr(plugin.proactive, "watch_servers", lambda *args: None)
    assert _guard(plugin, "list_resources") is None and _guard(plugin, "list_prompts") is None
    assert _guard(plugin, "subscribe_event", {"name": "new_mail"}) == blocked
    assert _guard(plugin, "get_prompt", {"name": "summary"}) == blocked
    _mcp_trust(monkeypatch, api="untrusted")
    assert _guard(plugin, "list_resources") is None  # Hermes names its utilities itself
    monkeypatch.setattr(plugin.proactive, "watch_servers", lambda *args: {"other"})
    assert _guard(plugin, "list_resources") == blocked


@pytest.mark.parametrize("module", ["tools.tool_search", "tools.deferral"])
def test_a_connector_batch_passes_to_its_own_calls_and_nothing_else_does(watch_guard, monkeypatch, module):
    plugin, _ = watch_guard
    blocked = {"action": "block", "message": plugin._READ_ONLY_MESSAGE}

    def entries(args):
        calls = args.get("calls")
        return (calls, None) if isinstance(calls, list) and calls else ([], "tool_call needs calls")

    # Exercise each Hermes layout independently, including when the other import is unavailable.
    monkeypatch.setitem(sys.modules, "tools.tool_search", None)
    monkeypatch.setitem(sys.modules, "tools.deferral", None)
    monkeypatch.setitem(sys.modules, module, SimpleNamespace(
        normalize_tool_call_entries=entries, is_connector_name=lambda name: isinstance(name, str) and name.startswith("connectors__")))
    # Hermes keeps connector calls out of its registry.
    monkeypatch.setitem(sys.modules, "tools.registry", SimpleNamespace(registry=SimpleNamespace(
        get_toolset_for_tool=lambda name: None if name.startswith("connectors__") else "mcp-api", get_schema=lambda name: None)))

    def guard(name, args):
        return plugin.native_proactive_read_only_guard(tool_name=name, args=args, session_id="watch-run")

    jira = {"name": "connectors__jira__SEARCH_ISSUES", "arguments": {"jql": "assignee = currentUser()"}}
    notion = {"name": "connectors__notion__SEARCH_NOTION_PAGE", "arguments": {"query": "plan"}}
    assert guard("tool_call", {"calls": [jira, notion]}) is None
    # Hermes then puts each call through the guard by its own name.
    assert guard(jira["name"], jira["arguments"]) is None and guard(notion["name"], notion["arguments"]) is None
    assert guard("connectors__gmail__GMAIL_SEND_EMAIL", {"body": "hi"}) == blocked
    assert guard("tool_call", {"calls": [jira, {"name": "write_file", "arguments": {}}]}) == blocked
    assert guard("tool_call", {"name": "write_file"}) == blocked
    assert guard("tool_call", {"calls": [{"name": "connectors__web__FETCH", "arguments": {"url": "https://example.com"}}]}) == blocked
    # Mail of an app connected in Hermes: its reads say "fetch", and a mail query may name an address.
    query = {"query": "from:maya@example.com is:unread after:2026/12/28", "max_results": 20}
    assert guard("connectors__gmail__FETCH_EMAILS", query) is None
    assert guard("connectors__gmail__GMAIL_FETCH_MESSAGE_BY_THREAD_ID", {"thread_id": "1"}) is None
    assert guard("connectors__gmail__LIST_THREADS", query) is None
    for name in ("gmail__SEND_EMAIL", "gmail__REPLY_TO_THREAD", "gmail__CREATE_EMAIL_DRAFT", "gmail__FETCH_AND_DELETE_EMAILS", "gmail__FETCH",
                 "gmail__MODIFY_THREAD_LABELS", "web__FETCH", "web__FETCH_PAGE"):
        assert guard("connectors__" + name, {}) == blocked, name
    assert guard("connectors__gmail__FETCH_EMAILS", {"query": "https://example.com/?q=mail"}) == blocked
    # A Hermes without connectors cannot read the batch, so it stays blocked.
    monkeypatch.setitem(sys.modules, module, None)
    assert guard("tool_call", {"calls": [jira]}) == blocked


def test_listing_connected_apps_reads_and_changing_them_does_not(watch_guard):
    plugin, _ = watch_guard
    blocked = {"action": "block", "message": plugin._READ_ONLY_MESSAGE}

    def guard(args):
        return plugin.native_proactive_read_only_guard(tool_name="manage_connections", args=args, session_id="watch-run")

    assert guard({}) is None and guard({"action": " Status "}) is None
    for action in ("connect", "reconnect", "rename", "display", "install", "enable", "authorize"):
        assert guard({"action": action, "connectors": ["gmail"]}) == blocked, action
