r"""The dashboard tests' private-path check against the spelling Windows gives a real folder.

Join8 (10 Dec) failed ``test_proactive_status_reuses_profile_catalogue_source_labels`` inside the harness's
``protect_fixture`` (tests/test_mobile.py): ``Path(path).resolve()`` returned ``\\?\C:\...`` for the folder the plugin
protects and a plain ``C:\...`` for ``tmp_path``, so ``is_relative_to`` reported a folder outside the test's home although
both spellings name one folder. The check compares the real paths in one spelling now; it still refuses a folder that is
not the test's home, which is the one thing it is there to do.
"""
import os
from pathlib import Path

import pytest

from test_mobile import harness

EXTENDED = '\\' * 2 + '?' + '\\'
WINDOWS = pytest.mark.skipif(os.name != 'nt', reason='the extended path prefix is Windows spelling')


@WINDOWS
def test_the_private_path_check_reads_both_spellings_of_one_folder(harness, tmp_path):
    api, _, _, home, _ = harness
    wanted = home / 'plugin-data' / 'beacon'
    spelled = Path(EXTENDED + str(wanted))
    assert str(spelled.resolve()).startswith(EXTENDED), 'the spelling that failed the old check'
    api.mobile.protect(spelled)  # the fixture protects the folder this names...
    assert wanted.is_dir()
    api.mobile.protect(wanted)  # ...and the plain spelling of the same folder
    with pytest.raises(AssertionError):
        api.mobile.protect(tmp_path.parent / 'outside-the-test-home')  # a folder outside the test's home is still refused
