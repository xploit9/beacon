"""Beacon reads its manifest and profile config on a Hermes without PyYAML.

Hermes' default install (extras [all]) ships ruamel.yaml, not PyYAML (install-123: a fresh [all] environment
answered /mobile/plugin/version with running='' and installed=''). PyYAML only arrives with optional extras,
so Beacon reads the manifest and effective profile settings through Hermes' readers.
"""
from pathlib import Path
import sys

import pytest
from test_mobile import harness

ROOT = Path(__file__).resolve().parents[1]
VERSION = next(line.split(':', 1)[1].strip() for line in (ROOT / 'plugin.yaml').read_text(encoding='utf-8').splitlines()
               if line.startswith('version:'))


@pytest.fixture
def no_pyyaml(monkeypatch):
    monkeypatch.setitem(sys.modules, 'yaml', None)


def test_the_version_route_reports_the_installed_release_without_pyyaml(harness, no_pyyaml):
    api, client, _, _, _ = harness
    assert api.mobile.read_plugin_version(ROOT / 'plugin.yaml') == VERSION
    assert client.get('/api/plugins/beacon/mobile/plugin/version').json()['installed'] == VERSION


def test_profile_config_reads_without_pyyaml_as_hermes_reads_it(harness, no_pyyaml, tmp_path):
    from hermes_constants import reset_hermes_home_override, set_hermes_home_override

    (tmp_path / 'config.yaml').write_text('memory:\n  memory_enabled: false\nvoice:\n  language: ar\n',
                                          encoding='utf-8')
    token = set_hermes_home_override(str(tmp_path))
    try:
        config = harness[0].voice_context.config(tmp_path)
    finally:
        reset_hermes_home_override(token)
    assert config['memory']['memory_enabled'] is False
    assert config['voice']['language'] == 'ar'


def test_the_manifest_still_reads_with_pyyaml_when_the_native_reader_is_missing(harness, monkeypatch):
    pytest.importorskip('yaml')
    monkeypatch.setitem(sys.modules, 'hermes_cli.config', None)
    assert harness[0].mobile.read_plugin_version(ROOT / 'plugin.yaml') == VERSION


def test_no_yaml_reader_leaves_the_version_blank_and_voice_memory_off(harness, no_pyyaml, monkeypatch, tmp_path):
    monkeypatch.setitem(sys.modules, 'hermes_cli.config', None)
    api = harness[0]
    assert api.mobile.read_plugin_version(ROOT / 'plugin.yaml') == ''
    assert api.voice_context.config(tmp_path) == {'memory': {'memory_enabled': False, 'user_profile_enabled': False}}
