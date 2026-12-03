"""Locate real Hermes MCP modules and source on either supported layout."""
from importlib import import_module


def legacy_name(component):
    if component == 'client':
        return 'mcp_tool'
    if component == 'schema_cache':
        return 'mcp_schema_cache'
    return f'mcp_tool_{component}'


def native_mcp(component):
    try:
        return import_module(f'tools.mcp.{component}')
    except ModuleNotFoundError as error:
        if error.name != 'tools.mcp':
            raise
    return import_module(f'tools.{legacy_name(component)}')


def mcp_source(root, component):
    package = root / 'tools/mcp'
    if (package / '__init__.py').is_file():
        return package / f'{component}.py'
    return root / 'tools' / f'{legacy_name(component)}.py'
