"""Row 454: the agent phone screenshot result names the exact MEDIA line only in the owner's Beacon chat."""
import base64
import json
from pathlib import Path

import pytest

from test_agent_phone_tools import phone, run  # noqa: F401 (fixtures/helpers)
from test_mobile import harness  # noqa: F401 (fixture)


def link_phone(api, version='1.2.1'):
    device = api.mobile.link_device('owner', 'basic', 'Synthetic phone')['device_id']
    api.mobile.touch_device('owner', 'basic', 'default', device, app_version=version)
    return device


def capture(phone):
    tools, _approvals, _world, _api = phone
    result = run(tools, action='capture')
    assert result.get('_multimodal') is True, result
    return result, json.loads(result['text_summary'])


def test_screenshot_result_carries_exact_media_line_for_owner_beacon_chat_with_file_cards(phone):
    tools, _approvals, _world, api = phone
    link_phone(api)

    result, summary = capture(phone)
    line = summary.get('media', '')
    assert line.startswith('MEDIA:') and ('/' in line or '\\' in line), summary
    path = Path(line[len('MEDIA:'):])
    assert path.is_absolute() and path.suffix.lower() == '.jpg'
    assert line == 'MEDIA:' + path.as_posix()
    assert path.is_file()
    data = path.read_bytes()
    assert data[:2] == b'\xff\xd8'
    inline = base64.b64decode(result['content'][1]['image_url']['url'].split(',', 1)[1])
    assert data == inline
    assert line in result['content'][0]['text']
    path.unlink()


def test_screenshot_result_has_no_media_line_for_a_chat_that_is_not_the_owners(phone, monkeypatch):
    tools, _approvals, _world, api = phone
    link_phone(api)

    def verify(owner, provider, profile, stored, *args, **kwargs):
        if stored == 'chat':
            raise LookupError('Not the owner\'s Beacon chat')
        return {'messages': []}

    monkeypatch.setattr(api.native, 'verify', verify)
    result, summary = capture(phone)
    assert 'media' not in summary
    assert 'MEDIA:' not in result['content'][0]['text']


@pytest.mark.parametrize('version', [None, ''])
def test_screenshot_result_has_no_media_line_for_a_phone_without_file_cards(phone, version):
    tools, _approvals, _world, api = phone
    if version is not None:
        link_phone(api, version)
        with api.mobile.connect() as conn:
            conn.execute('UPDATE beacon_devices SET app_version=? WHERE owner=?', (version, 'owner'))
    result, summary = capture(phone)
    assert 'media' not in summary
    assert 'MEDIA:' not in result['content'][0]['text']
