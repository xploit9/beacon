"""Locate real Hermes MCP modules and source on either supported layout."""
from importlib import import_module
import sys
from types import ModuleType


MANAGER_MODULES = {
    'common': 'models', 'config': 'transport', 'discovery': 'manager',
    'loop': 'runtime', 'registration': 'handlers', 'schema_cache': 'schema', 'scope': 'models',
}


class RuntimeFixture:
    """Let the existing fixture reset the real manager store through its legacy ledger names."""
    fields = {
        '_lock': 'lock', '_mcp_loop': 'loop', '_mcp_thread': 'thread',
        '_servers': 'servers', '_lazy_server_configs': 'lazy_configs',
        '_lazy_server_fingerprints': 'lazy_fingerprints', '_lazy_server_tool_names': 'lazy_tool_names',
        '_server_trust_levels': 'trust_levels', '_tool_read_only_hints': 'tool_read_only_hints',
        '_mcp_tool_server_names': 'tool_server_names', '_server_cost_policies': 'cost_policies',
        '_server_tool_scopes': 'tool_scopes', '_server_scope_keys': 'scope_keys',
        '_server_connecting': 'connecting', '_server_connect_errors': 'connect_errors',
        '_server_connect_retry_after': 'connect_retry_after', '_server_connect_failures': 'connect_failures',
    }

    def __init__(self, store):
        object.__setattr__(self, 'store', store)

    def __getattr__(self, name):
        if name in self.fields:
            return getattr(self.store, self.fields[name])
        if name in ('MCPServerTask', '_ensure_mcp_sdk'):
            return getattr(import_module('tools.mcp.connection'), name)
        return getattr(import_module('tools.mcp.models'), name)

    def __setattr__(self, name, value):
        setattr(self.store, self.fields[name], value)


def manager_layout(root):
    return (root / 'tools/mcp/manager.py').is_file()


def use_package_mcp(monkeypatch):
    """Isolate middle-layout fakes from any real Hermes MCP package already imported."""
    for name in tuple(sys.modules):
        if name == 'tools.mcp' or name.startswith('tools.mcp.'):
            monkeypatch.setitem(sys.modules, name, None)
    package = ModuleType('tools.mcp')
    package.__path__ = []
    monkeypatch.setitem(sys.modules, 'tools.mcp', package)
    tools = sys.modules.get('tools')
    if tools is not None:
        monkeypatch.setattr(tools, 'mcp', package, raising=False)


def legacy_name(component):
    if component == 'client':
        return 'mcp_tool'
    if component == 'schema_cache':
        return 'mcp_schema_cache'
    return f'mcp_tool_{component}'


def native_mcp(component):
    try:
        from tools.mcp import get_runtime_store
    except ImportError:
        pass
    else:
        if component == 'client':
            return RuntimeFixture(get_runtime_store())
        return import_module(f'tools.mcp.{MANAGER_MODULES.get(component, component)}')
    if component == 'policy':
        component = 'handlers'
    try:
        return import_module(f'tools.mcp.{component}')
    except ModuleNotFoundError as error:
        if error.name not in ('tools.mcp', f'tools.mcp.{component}'):
            raise
    return import_module(f'tools.{legacy_name(component)}')


def mcp_source(root, component):
    package = root / 'tools/mcp'
    if manager_layout(root):
        return package / f'{MANAGER_MODULES.get(component, component)}.py'
    if (package / '__init__.py').is_file():
        return package / f'{component}.py'
    return root / 'tools' / f'{legacy_name(component)}.py'
