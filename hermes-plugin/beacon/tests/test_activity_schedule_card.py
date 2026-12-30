"""A schedule card's own words: its kind names it, and "always" says what it grants.

Hermes registers a schedule card with ``approval_kind`` 'schedule'/'schedule_edit' (gateway/session_pending_controls.py::register). On a
new-job card "always" is the grant for new jobs that only message the person (approval/schedule_card.py, tools/cronjob_consent.py
CREATE_KEY); on an edit card the same button is once_only (:744), so it keeps the plain words.
"""
import importlib.util
import sys
from pathlib import Path

PLUGIN = Path(__file__).resolve().parents[1]


def _load(name):
    key = 'beacon_' + name
    if key not in sys.modules:
        spec = importlib.util.spec_from_file_location(key, PLUGIN / f'{name}.py')
        module = importlib.util.module_from_spec(spec)
        sys.modules[key] = module
        spec.loader.exec_module(module)
    return sys.modules[key]


activity = _load('activity')


def approval(**params):
    return {'id': 'srq-1', 'method': 'approval',
            'params': {'session_id': 'runtime', 'request_id': 'a' * 32, 'choices': ['once', 'deny', 'session', 'always'], **params}}


def labels(frame):
    return {action['value']: action['label'] for action in activity.request_actions(frame)}


def test_a_new_job_cards_always_says_it_covers_new_jobs():
    card = approval(approval_kind='schedule', description='Schedule "Nightly"\nWhy: keep the build green', command='cronjob_manage (schedule "Nightly")')
    assert labels(card)['always'] == 'Always allow new jobs'


def test_an_edited_schedule_keeps_the_plain_words():
    card = approval(kind='schedule_edit', description='Change "Nightly"', command='cronjob_manage (edit "Nightly")')
    assert labels(card)['always'] == 'Always allow'


def test_a_command_cards_always_keeps_its_own_words():
    assert labels(approval(command='npm test'))['always'] == 'Always allow'
    assert labels(approval(kind='access', path='/tmp/x', command='ls /tmp/x'))['always'] == 'Always allow'


def test_the_notice_titles_a_schedule_by_its_kind():
    assert activity.request_preview(approval(approval_kind='schedule', description='Schedule "Nightly"', command='cronjob_manage (schedule "Nightly")'))['title'] == 'Schedule this job?'
    assert activity.request_preview(approval(kind='schedule_edit', description='Change "Nightly"', command='cronjob_manage (edit "Nightly")'))['title'] == 'Change this job?'


def test_a_command_card_keeps_the_plain_notice_title():
    assert activity.request_preview(approval(command='npm test'))['title'] == 'Beacon needs approval'


def test_several_jobs_keep_their_buttons_only_when_the_whole_list_is_there():
    jobs = [{'index': 1, 'name': 'Nightly build', 'summary': 'keep the build green'},
            {'index': 2, 'name': 'Weekly report', 'summary': 'write the report'}]
    listed = ('Schedule these 2 jobs:\n1. "Nightly build" (nightly): keep the build green\n'
              '2. "Weekly report" (weekly): write the report\nWhy: the owner asked for both\nAnswer by 18:00')
    whole = activity.request_preview(approval(approval_kind='schedule', description=listed,
                                              command='cronjob_manage (schedule "Nightly build", "Weekly report")', jobs=jobs))
    assert whole['complete'] is True
    assert 'Open Beacon to review the full request.' not in whole['body']
    assert 'Nightly build' in whole['body'] and 'Weekly report' in whole['body']
    cut = activity.request_preview(approval(approval_kind='schedule', description=listed + '\n' + 'x' * 700,
                                            command='cronjob_manage (schedule "Nightly build", "Weekly report")', jobs=jobs))
    assert cut['complete'] is False
    assert cut['body'].endswith('Open Beacon to review the full request.')
