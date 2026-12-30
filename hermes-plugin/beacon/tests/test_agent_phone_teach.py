import asyncio
import json
import logging
import os
import re
import sys
import threading
import time
from contextlib import contextmanager
from pathlib import Path
from types import SimpleNamespace

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from test_agent_phone_api import SUB, phone_api, read_until, ticket  # noqa: F401  (fixture)
from test_agent_phone_tools import PKG, fixture, load, node, screen_xml
from test_mobile import harness  # noqa: F401  (fixture)

PREFIX = '/api/plugins/beacon'


def redaction():
    return load('agent_phone_redact', 'test_beacon_teach_redact')


def teach_module():
    return load('agent_phone_teach', 'test_beacon_teach')


def label_key(label, role='button', cls='android.widget.Button', words=(), keep=True):
    """One control's step text, as the recording path keeps it: its own words, a value, or the honest gap. `keep` is the
    reader's own answer for that control (a plain word outside the home app is False)."""
    return teach_module()._label_key({'label': label, 'role': role, 'class': cls, 'keep': keep}, redaction(), set(words))


def stub_save(monkeypatch, result=(True, None)):
    """The module the view records through, and where each finished errand went: a stand-in for Hermes' own manager."""
    mod = teach_module()
    writes = []
    monkeypatch.setattr(mod, 'save_skill', lambda *args: writes.append(args) or result)
    return mod, writes


# -- the label a step keeps ---------------------------------------------------------------------------------------------------

def test_a_controls_own_words_are_kept_with_runs_of_digits_replaced():
    assert label_key('Pay now') == 'Pay now'
    assert label_key('Bob', cls='android.widget.TextView') == 'Bob'
    assert label_key('Balance: $12,345.67') == 'Balance: $[number],[number].[number]'
    assert label_key('Your PIN is 4821') == 'Your PIN is [number]'
    assert label_key('Pay 12.40', cls='android.widget.TextView') == 'Pay [number].[number]'
    assert label_key('Pay\u202enow\u200b') == 'Pay now'  # a hidden character names nothing the screen shows


def test_a_mask_a_password_a_code_a_card_and_an_address_are_never_kept():
    for label in ('\u2022\u2022\u2022\u2022', 'Password for bank', 'Password hint', 'Verification code 482 913',
                  'Copy code 48-29-13', '(482 913)', 'One-time code 123456', 'Code 482913', 'Card 4111 1111 1111 1111',
                  '4111 1111 1111 1111', 'Use sample@example.com', 'CVC HintValue'):
        assert label_key(label) == '[not saved]', label


def test_a_field_a_radio_option_a_plain_word_and_a_long_line_are_not_a_label():
    """5: a field and a radio or dropdown option are values; a word the reader would not keep, an unnamed control and a long
    line are the honest gap."""
    assert label_key('typed-phrase', role='edit', cls='android.widget.EditText') == '[value]'
    assert label_key('Choose one', role='radio', cls='android.widget.RadioButton') == '[value]'
    assert label_key('Saved address', role='dropdown', cls='android.widget.Spinner') == '[value]'
    for label, keep in (('Alice', False), ('At a glance', False), ('workspace', False), ('', True)):
        assert label_key(label, cls='android.widget.LinearLayout', keep=keep) == '[not saved]', label
    assert label_key('Order #4471 is ready for collection at the counter') == '[not saved]'
    assert label_key('Groceries in basket', words={'groceries'}) == '[not saved]'  # the owner's own words


# -- the reader's own list, which is Teach's and nobody else's ----------------------------------------------------------------

def reader(xml, package=PKG):
    tools = load('agent_phone_tools', 'test_beacon_teach_controls')
    return tools.Screen(xml, package=package)


def test_teach_reads_every_control_with_bounds_disabled_unnamed_and_past_the_sixtieth():
    """A+2: a disabled control, one with no name and one past the sixtieth are all in Teach's list; what the app and TalkBack
    receive is the list it always had."""
    many = [node('android.widget.Button', text='Item %d' % index, bounds=(40, 300 + index * 20, 600, 316 + index * 20))
            for index in range(70)]
    screen = reader(screen_xml(*many))
    items = screen.control_elements()['items']
    assert [item['label'] for item in items] == ['Item %d' % index for index in range(70)]
    assert len(screen.accessibility_elements()['items']) == 60  # the app's own list stops at sixty, as it always did

    disabled = node('android.widget.Button', text='Add note', bounds=(40, 300, 600, 420)).replace('enabled="true"', 'enabled="false"')
    unnamed = node('android.widget.ImageButton', desc='', bounds=(40, 440, 120, 520))
    found = reader(screen_xml(disabled, unnamed)).control_elements()
    assert [(item['label'], item['keep']) for item in found['items']] == [('Add note', True), ('', False)]
    assert all(item['bounds'] for item in found['items'])  # the smallest control under the finger needs its own box


def test_a_controls_own_words_are_kept_childrens_words_only_for_a_button_and_a_plain_word_only_at_home():
    """3+16: a control's own label is saved; its children's words only when it is a Button; a plain word — a chat row, a message
    bubble, a list caption — only in the phone's home app, so a launcher icon still is."""
    row = ('<node index="0" text="" class="android.widget.LinearLayout" clickable="true" enabled="true" bounds="[40,700][1000,820]"'
           ' package="%s">' % PKG + node('android.widget.TextView', text='Alice Contact', clickable=False, bounds=(80, 720, 960, 800)) + '</node>')
    button = ('<node index="0" text="" class="android.widget.Button" clickable="true" enabled="true" bounds="[40,860][1000,980]"'
              ' package="%s">' % PKG + node('android.widget.TextView', text='View delivery', clickable=False, bounds=(80, 880, 960, 960)) + '</node>')
    icon = node('android.widget.TextView', text='Settings', bounds=(46, 1979, 293, 2307))
    widget = node('android.widget.TextView', text='Dentist with Dr Haddad', bounds=(300, 1979, 700, 2307),
                  package='com.google.android.calendar')
    screen = reader(screen_xml(node('android.widget.Button', text='Pay now', bounds=(40, 300, 600, 420)), row, button,
                               node('android.widget.TextView', text='Your order is on its way', clickable=True, bounds=(40, 1000, 1000, 1100)),
                               icon, widget))
    found = {(item['label'], item['keep']) for item in screen.control_elements()['items']}
    assert ('Pay now', True) in found
    assert ('View delivery', True) in found  # a Button keeps what its children say it is
    assert ('Your order is on its way', False) in found and ('Settings', False) in found  # a bare word, not at home
    assert ('Alice Contact', False) not in found and not any(label == 'Alice Contact' for label, _ in found)  # a row takes no
    assert ('Settings', True) not in found  # outside the home app even an icon's word is a gap

    home = {(item['label'], item['keep']) for item in screen.control_elements(home=PKG)['items']}
    assert ('Settings', True) in home and screen.control_elements(home=PKG)['home'] is True
    assert ('Dentist with Dr Haddad', False) in home  # another app's widget is not an icon, even on the home screen


def test_only_a_button_a_tab_a_switch_and_a_toggle_keep_their_words():
    """The owner's rule: each class with its words in the text or in the description, tickable or not."""
    kept = {'android.widget.Button', 'android.widget.ImageButton', 'android.widget.Switch', 'android.widget.ToggleButton',
            'androidx.appcompat.app.ActionBar$Tab'}
    never = {'android.view.View', 'android.view.ViewGroup', 'android.widget.TextView', 'android.widget.ImageView',
             'android.widget.CheckBox', 'android.widget.CheckedTextView'}
    for cls in kept | never:
        for words in ({'text': 'Anna Berg'}, {'desc': 'Anna Berg'}):
            for tickable in ('false', 'true'):
                xml = screen_xml(node(cls, bounds=(40, 300, 600, 420), **words).replace('checkable="false"', f'checkable="{tickable}"'))
                [item] = reader(xml).control_elements()['items']
                assert item['keep'] is (cls in kept), (cls, words, tickable)


def test_the_name_of_an_empty_field_is_not_what_the_owner_typed(monkeypatch):
    """A search page has the field "Search" and the button "Search": the button keeps its name, a word standing in the field does not."""
    mod, _ = stub_save(monkeypatch)

    def tapped(field, button):
        screen = reader(screen_xml(field, node('android.widget.Button', text=button, bounds=(40, 600, 600, 720))))
        record = mod.TeachRecording('default', redaction())
        record.record(record.snapshot({'app': 'Shop', 'controls': screen.control_elements()}))
        record.tap(300, 660)
        return record.screens[-1][1]

    empty = dict(cls='android.widget.EditText', bounds=(40, 300, 600, 420))
    assert tapped(node(hint='Search', **empty), 'Search') == [('Tap', 'Search')]
    assert tapped(node(text='Search', hint='Search', **empty), 'Search') == [('Tap', 'Search')]  # Android repeats the hint as text
    assert tapped(node(text='Sara Haddad', hint='To', **empty), 'Message Sara Haddad') == [('Tap', '[not saved]')]





# -- the recording ------------------------------------------------------------------------------------------------------------

DEVICE = (1080, 2400)  # the fixture phone's screen: to_device() turns the view's 0-1 tap into these pixels


def teach_screen(label, app='Synthetic Shop', home=False):
    """A screen as the reader hands it over: the app's own list, and Teach's own list of every control with where it was and
    whether its words may be kept. A button the owner named may be kept; a field, a dropdown, a list row, a picture, a tick box
    and a secret may not. Each control has its own band of the phone's screen."""
    rows = [(label, 'button', 'android.widget.Button', True), ('typed-phrase', 'edit', 'android.widget.EditText', False),
            ('Saved address', 'dropdown', 'android.widget.Spinner', False), ('Alice Contact', 'checkbox', 'android.widget.LinearLayout', False),
            ('Notify me', 'checkbox', 'android.widget.CheckBox', False), ('Private \u2022\u2022\u2022\u2022', 'button', 'android.widget.Button', True),
            ('Password hint', 'button', 'android.widget.Button', True), ('Code 482913', 'button', 'android.widget.Button', True),
            ('Copy code SAMPLECODE', 'button', 'android.widget.Button', True), ('Use sample@example.com', 'button', 'android.widget.Button', True),
            ('CVC HintValue', 'button', 'android.widget.Button', True), ('4111 1111 1111 1111', 'button', 'android.widget.Button', True)]
    return {'app': app, 'package': 'dev.beacon.fixture.shop', 'pixels': 'pixel-marker', 'controls': {'home': home, 'items': [
        {'label': text, 'role': role, 'class': cls, 'keep': keep, 'bounds': [0, index * 200, 1080, index * 200 + 199]}
        for index, (text, role, cls, keep) in enumerate(rows)]}}


def saved_document(writes):
    """(name, description, body) of the one skill a run wrote."""
    [(profile, name, content)] = writes[-1:]
    assert profile == 'default'
    head, _, body = content.partition('\n---\n')
    return name, json.loads(re.search(r'^description: (.*)$', head, re.M).group(1)), body


def test_the_smallest_control_under_the_finger_is_the_step(monkeypatch):
    """2: every control keeps its own bounds, and the smallest one under the finger is the step the owner took."""
    mod, writes = stub_save(monkeypatch)
    record = mod.TeachRecording('default', redaction())
    record.record(record.snapshot({'app': 'Shop', 'controls': {'items': [
        {'label': 'Card', 'role': 'button', 'class': 'android.widget.Button', 'keep': True, 'bounds': [0, 0, 1080, 2000]},
        {'label': 'Pay now', 'role': 'button', 'class': 'android.widget.Button', 'keep': True, 'bounds': [400, 900, 700, 1100]}]}}))
    record.tap(540, 1000)  # inside both: the small control is the one the owner pressed
    record.tap(100, 100)  # the card alone reaches here
    assert record.finish() == (True, None)

    _, _, body = saved_document(writes)
    assert body.count('- Tap: "Pay now"') == 1 and body.count('- Tap: "Card"') == 1


def test_typing_is_one_step_a_paste_counts_and_a_backspace_after_it_adds_nothing():
    """4: contiguous typing is one step, what was pasted belongs to it, and the key that fixes it adds nothing."""
    mod = teach_module()
    record = mod.TeachRecording('default', redaction())
    record.record(record.snapshot(teach_screen('Search')))
    record.typed('Groc')
    record.typed('eries')  # a paste into the same field
    assert record.steps == 1 and record.screens[-1][1] == [('Type', '[value]')]
    record.press('backspace')
    assert record.steps == 1 and record.typing == 'Grocerie'  # fixing a letter is not a step of its own
    record.press('enter')
    assert record.steps == 2
    record.typed('shop')
    assert record.steps == 3  # typing after a key is a new step
    record.press('backspace')
    assert record.typing == 'sho' and record.steps == 3




@pytest.mark.parametrize(('app', 'name', 'description'), [
    ('Shop', '', 'Use in Shop.'),
    ('Chrome', 'Groceries', 'Use in Chrome for "Groceries".'),
    ('Microsoft Outlook', 'Train times', 'Use in Microsoft Outloo for "Train times".'),
    ('Kanto Foods Delivery App For Orders Worldwide', 'Weekly shop', 'Use in Kanto Foods Deli for "Weekly shop".'),
    ('Chrome', 'Order 12', 'Use in Chrome for "Order [number]".'),
    ('QR Code Reader', '', 'Use in QR Code Reader.'),  # an app whose name holds "code" keeps its own name
])
def test_the_description_is_the_owners_name_for_the_errand_and_the_app(monkeypatch, app, name, description):
    """7-8: the one line Hermes shows is the owner's own name and the app, cleaned and quoted, under 60 characters."""
    mod, writes = stub_save(monkeypatch)
    record = mod.TeachRecording('default', redaction())
    record.record(record.snapshot(teach_screen('Open basket', app)))
    record.tap(540, 100)
    assert record.finish(name) == (True, None)

    skill, written, body = saved_document(writes)
    assert written == description and len(written) <= 60
    assert skill.startswith('phone-screen-') and len(skill) <= 64
    assert body.split('App: ')[1].split('\n')[0] == json.dumps(app, ensure_ascii=False)




def test_recordings_stop_at_a_hundred_screens_and_two_hundred_steps_and_say_so(monkeypatch):
    """7: a hundred screens and two hundred steps; the skill ends where the recording stopped, and a full recording takes
    nothing more."""
    mod, redact = teach_module(), redaction()
    record = mod.TeachRecording('default', redact)
    for index in range(mod.MAX_SCREENS + 1):
        record.record(record.snapshot(teach_screen('Continue %d' % index)))
        record.tap(540, 100)  # one step on each screen, so the next screen is added rather than replacing it
    assert len(record.screens) == mod.MAX_SCREENS and record.steps == mod.MAX_SCREENS - 1  # the last tap has no screen
    assert record.full and record.reason == 'full'

    record = mod.TeachRecording('default', redact)
    record.record(record.snapshot(teach_screen('Continue')))
    for _ in range(mod.MAX_STEPS + 1):
        record.tap(540, 100)
    assert record.steps == mod.MAX_STEPS and record.full and record.reason == 'full'
    writes = []
    monkeypatch.setattr(mod, 'save_skill', lambda *args: writes.append(args) or (True, None))
    assert record.finish() == (True, None)
    assert writes[0][2].endswith('\nRecording stopped here.\n')  # the skill says where the cut is
    assert len(writes[0][2].encode('utf-8')) < 16_384

    record = mod.TeachRecording('default', redact)
    record.record(record.snapshot({**teach_screen('Continue'), 'app': 'A' * (mod.APP_MAX + 1)}))
    assert all(len(app) <= mod.APP_MAX for app, *_ in record.screens)


def test_a_screen_with_no_step_yet_is_replaced_not_added():
    """7: a slow page, a scroll or a price that changes must not fill the recording before the owner does anything on it."""
    mod = teach_module()
    record = mod.TeachRecording('default', redaction())
    record.record(record.snapshot(teach_screen('Loading')))
    record.record(record.snapshot(teach_screen('Cart')))
    assert len(record.screens) == 1 and record.screens[0][2][0] == 'Cart'
    record.tap(540, 100)
    record.record(record.snapshot(teach_screen('Delivery')))
    assert [screen[2][0] for screen in record.screens] == ['Cart', 'Delivery']


def test_the_errand_is_named_by_the_app_with_the_most_steps_never_the_launcher(monkeypatch):
    """9: the description names the app where most of the errand happened; the home screen only when nothing else did."""
    mod, writes = stub_save(monkeypatch)
    record = mod.TeachRecording('default', redaction())
    record.record(record.snapshot(teach_screen('Settings', 'Launcher', home=True)))
    for _ in range(3):
        record.tap(540, 100)  # three steps at home, more than anywhere else
    record.record(record.snapshot(teach_screen('Open basket', 'Kanto Foods')))
    record.tap(540, 100)
    assert record.finish('Weekly shop') == (True, None)
    assert saved_document(writes)[1] == 'Use in Kanto Foods for "Weekly shop".'  # never the launcher, even with the most steps


def test_the_name_has_one_limit_with_the_field_and_a_private_one_falls_back_to_the_app(monkeypatch):
    """10: 27 characters in the field and in the skill, cut before the digits are replaced; a password, a code or an address
    is dropped, and the errand still saves under the app's name."""
    mod, writes = stub_save(monkeypatch)
    stream = load('agent_phone_stream', 'test_beacon_teach_name_limit')
    assert mod.NAME_MAX == stream.TEACH_NAME_MAX == 27  # one number for the field, the wire and the skill
    for name, description in (
            ('Shop the whole week in one go', 'Use in Synthetic Shop for "Shop the whole week in one".'),
            ('Order 12', 'Use in Synthetic Shop for "Order [number]".'),
            ('Password for bank', 'Use in Synthetic Shop.'),
            ('Code 482913', 'Use in Synthetic Shop.'),
            ('mail me at sample@example.com', 'Use in Synthetic Shop.')):
        record = mod.TeachRecording('default', redaction())
        record.record(record.snapshot(teach_screen('Open basket')))
        record.tap(540, 100)
        assert record.finish(name) == (True, None)
        assert saved_document(writes)[1] == description, name
        assert len(saved_document(writes)[1]) <= 60


def test_the_owners_typed_words_hide_a_label_kept_before_they_were_typed(monkeypatch):
    """B+4: every kept label is checked once more at Finish, so a label read before the owner typed the same words is a gap —
    a gap is better than their words, also when a "Send" button becomes one. The app sends one letter at a time."""
    mod, writes = stub_save(monkeypatch)
    stream = load('agent_phone_stream', 'test_beacon_teach_typed_words')

    async def main():
        view = TeachView(stream, mod, [teach_screen('Groceries in basket')])
        await view.send({'t': 'teach', 'action': 'start'})
        await view.tap([0, 0, 1080, 199])  # kept: nothing has been typed yet
        for letter in 'Groceries':
            await view.send({'t': 'text', 'text': letter})
        await view.finish('Weekly shop')
        assert (await view.wait('saved'))['steps'] == 2  # the tap and one run of typing

    asyncio.run(main())
    _, _, body = saved_document(writes)
    assert '- Tap: [not saved]' in body and 'groceries' not in body.casefold()


def test_words_already_in_a_field_before_teach_hide_a_button_that_says_them(monkeypatch):
    """Should 10: the search field already holds a name when Teach is pressed, and a button that says it is a gap, not the name."""
    mod, writes = stub_save(monkeypatch)
    stream = load('agent_phone_stream', 'test_beacon_teach_field_words')
    screen = {'app': 'Shop', 'controls': {'items': [
        {'label': 'Sara Haddad', 'role': 'edit', 'class': 'android.widget.EditText', 'keep': False, 'bounds': [0, 0, 1080, 199]},
        {'label': 'Message Sara Haddad', 'role': 'button', 'class': 'android.widget.Button', 'keep': True,
         'bounds': [0, 200, 1080, 399]},
        {'label': 'Send', 'role': 'button', 'class': 'android.widget.Button', 'keep': True, 'bounds': [0, 400, 1080, 599]}]}}

    async def main():
        view = TeachView(stream, mod, [screen])
        await view.send({'t': 'teach', 'action': 'start'})  # the read remembers what is already in the field
        await view.tap([0, 200, 1080, 399])
        view.probes.flush()  # the read after that tap lands, as a phone answers in a second or two
        await view.settle()
        await view.tap([0, 400, 1080, 599])
        await view.finish('Search')
        assert (await view.wait('saved'))['steps'] == 2

    asyncio.run(main())
    _, _, body = saved_document(writes)
    assert '- Tap: [not saved]\n- Tap: "Send"\n' in body and 'Sara' not in body


def test_a_short_word_typed_hides_a_label_that_says_it_and_a_letter_inside_another_word_hides_nothing():
    """B+4: a typed word of three letters or more is hidden wherever it appears; a shorter one only when the label says it
    whole."""
    assert label_key('Coffee', words={'e'}) == 'Coffee'
    assert label_key('Size e', words={'e'}) == '[not saved]'
    assert label_key('OK Bank', words={'ok'}) == '[not saved]'
    assert label_key('Pay now', words={'pay'}) == '[not saved]'


def test_a_run_of_backspaces_remembers_the_word_once_at_its_first_backspace():
    """B+4: the first backspace remembers the word before it takes the letter, so a label cannot repeat what the owner deleted, and
    the words half deleted after it are never words of their own."""
    mod = teach_module()
    record = mod.TeachRecording('default', redaction())
    record.typed('Groceries')
    record.press('backspace')
    record.press('backspace')
    assert record.typing == 'Groceri' and record.words == {'groceries'}
    assert label_key('Groceries in basket', words=record.words) == '[not saved]'


def test_a_word_of_five_capitals_or_digits_hides_the_label_that_shows_it():
    """11: with a code word, a label holding a word of five capitals or digits is never kept."""
    assert label_key('Your code ABXKQZ is here') == '[not saved]'
    assert label_key('Order 4471 is ready') == 'Order [number] is ready'  # a number the screen shows, not a code word


def test_a_recording_of_gaps_alone_says_no_steps_recorded_and_saves_nothing(monkeypatch):
    """13: only gaps recorded is no errand: the app says "No steps recorded" and Hermes writes nothing."""
    mod, writes = stub_save(monkeypatch)
    record = mod.TeachRecording('default', redaction())
    record.record(record.snapshot({'app': 'Shop', 'controls': {'items': [
        {'label': 'Your order is on its way', 'role': 'text', 'class': 'android.widget.TextView', 'bounds': [0, 0, 1080, 199],
         'keep': False},
        {'label': '', 'role': 'button', 'class': 'android.widget.ImageButton', 'bounds': [0, 200, 1080, 399]}]}}))
    record.tap(540, 100)
    record.tap(540, 300)
    assert record.finish('Groceries') == (False, 'empty')
    assert writes == []


def test_an_unnamed_control_under_the_finger_is_the_gap_never_the_button_around_it(monkeypatch):
    """A+2: a control with no name of its own is the honest gap, even when a named button holds it."""
    mod, writes = stub_save(monkeypatch)
    record = mod.TeachRecording('default', redaction())
    record.record(record.snapshot({'app': 'Shop', 'controls': {'items': [
        {'label': 'Add to basket', 'role': 'button', 'class': 'android.widget.Button', 'keep': True, 'bounds': [0, 0, 1080, 600]},
        {'label': '', 'role': 'button', 'class': 'android.widget.ImageButton', 'bounds': [400, 200, 500, 300]}]}}))
    record.tap(450, 250)
    record.tap(540, 500)
    assert record.finish('Groceries') == (True, None)
    _, _, body = saved_document(writes)
    assert '- Tap: [not saved]\n- Tap: "Add to basket"\n' in body


# -- Hermes' own skill manager ------------------------------------------------------------------------------------------------

def test_older_hermes_without_skill_creation_says_it_could_not_save(monkeypatch):
    """15: an older Hermes with no skill writer says "Couldn't save", never "Updating…" — nothing is being updated."""
    mod = teach_module()
    monkeypatch.setitem(sys.modules, 'tools.skill_manager_tool', SimpleNamespace())
    assert mod.save_skill('default', 'phone-screen-test', '---\nname: phone-screen-test\ndescription: x.\n---\n- Pay\n') == (False, 'failed')


def fake_skills(monkeypatch):
    written = []

    @contextmanager
    def scope(_profile):
        yield

    class Skills:
        @staticmethod
        def _create_skill(name, content):
            written.append((name, content))
            return {'success': True}

    monkeypatch.setitem(sys.modules, 'hermes_cli.web_server_profiles', SimpleNamespace(_profile_scope=scope))
    monkeypatch.setitem(sys.modules, 'hermes_constants', SimpleNamespace())
    monkeypatch.setitem(sys.modules, 'tools.skill_manager_tool', Skills)
    monkeypatch.setitem(sys.modules, 'hermes_cli.web_routers.skills', SimpleNamespace(_clear_skills_prompt_cache=lambda: None))
    return written




def test_a_refused_skill_write_is_one_fixed_log_line_with_no_screen_words_in_it(monkeypatch, caplog):
    """10: a refusal Hermes gives is logged as one line of its own, with no label, name or path in it."""
    mod = teach_module()
    fake_skills(monkeypatch)
    monkeypatch.setitem(sys.modules, 'tools.skill_manager_tool',
                        SimpleNamespace(_create_skill=lambda name, content: {'success': False, 'error': 'no'}))
    with caplog.at_level(logging.INFO, logger='beacon.agent_phone.teach'):
        assert mod.save_skill('default', 'phone-screen-shop', '---\nname: phone-screen-shop\ndescription: x.\n---\n') == (False, 'failed')

    assert [record.getMessage() for record in caplog.records] == ['agent phone teach: skill refused']


@pytest.fixture
def hermes_skills(tmp_path, monkeypatch):
    """The installed Hermes' own skill manager on a home inside the test's folder: its real checks, not a mock."""
    source = Path(os.environ.get('HERMES_AGENT_SOURCE') or '')
    if not (source / 'tools' / 'skill_manager_tool.py').is_file():
        pytest.skip('the installed Hermes source is required')
    monkeypatch.syspath_prepend(str(source))
    monkeypatch.setenv('HERMES_HOME', str(tmp_path))
    (tmp_path / 'skills').mkdir()
    (tmp_path / 'config.yaml').write_text('skills:\n  disabled: [mail]\n', encoding='utf-8')
    from tools import skills_tool, skill_manager_tool
    for module in (skills_tool, skill_manager_tool):
        if hasattr(module, 'HERMES_HOME'):
            monkeypatch.setattr(module, 'HERMES_HOME', tmp_path)
        if hasattr(module, 'SKILLS_DIR'):
            monkeypatch.setattr(module, 'SKILLS_DIR', tmp_path / 'skills')
    return tmp_path


@pytest.mark.parametrize('app', ['Microsoft Outlook', 'com.android.chrome'])
def test_hermes_itself_refuses_the_old_description_and_creates_the_taught_skill(hermes_skills, app):
    """28: the installed Hermes' 60-char skill index refuses the base's line and creates the taught skill."""
    from tools import skill_manager_tool
    mod, redact = teach_module(), redaction()
    old = f"Use when operating {app} on the assistant's phone."
    assert len(old) > 60
    refused = skill_manager_tool._create_skill(
        'phone-screen-old-app', f'---\nname: phone-screen-old-app\ndescription: {json.dumps(old)}\n---\n\nApp: {app}\n')
    assert refused.get('success') is not True and '60' in str(refused.get('error'))

    recording = mod.TeachRecording('default', redact)
    recording.record(recording.snapshot(teach_screen('Open basket', app)))
    recording.tap(540, 100)
    assert recording.finish('Groceries') == (True, None)  # save_skill -> the installed Hermes _create_skill
    created = [path.parent.name for path in hermes_skills.rglob('SKILL.md')]
    assert len(created) == 1 and created[0].startswith(mod.skill_name(app) + '-')


# -- the view's own messages --------------------------------------------------------------------------------------------------

class GoSocket:
    def __init__(self): self.texts = []
    async def send_text(self, text): self.texts.append(json.loads(text))


class SignedClock:
    """The view's clock, which the test moves: a long press is one finger held down for 500 ms."""

    def __init__(self): self.now = 100.0
    def __call__(self): return self.now


class StubProbes:
    """The view's read guard. A read asked for now answers from the test's list at once (the last answer repeats); a read asked
    for after a delay waits for the test's `flush()`, as the phone would, so a slow page is the test's to land."""

    def __init__(self, answers):
        self.answers, self.keyboard, self.pending = list(answers), 0, []

    def elements_once(self, deliver, delay=0):
        if deliver is None:
            self.pending = []  # the one read on its way is dropped, as the real guard drops its one ask
            return
        if delay:
            self.pending = [deliver]
            return
        deliver(self.next())

    def next(self):
        return self.answers[0] if len(self.answers) == 1 else self.answers.pop(0)

    def flush(self):
        """Every read the phone had not answered yet answers now: the slow page drew itself."""
        waiting, self.pending = self.pending, []
        for deliver in waiting:
            deliver(self.next())

    def input_seen(self): pass

    def keyboard_wanted(self): self.keyboard += 1


def point(x, y, phase, size=DEVICE):
    """One finger at a pixel of the picture the owner sees, as the app sends it: 0-1 of the frame it shows."""
    return {'t': 'touch', 'points': [{'id': 0, 'x': x / size[0], 'y': y / size[1], 'phase': phase}]}


class TeachView:
    """A live controlling view driven by the app's own messages: the real message path, a stand-in screen reader."""

    def __init__(self, stream, mod, answers, *, rotation=0, size=DEVICE, open_app=None):
        self.socket, self.clock = GoSocket(), SignedClock()
        self.session = stream.ViewSession(
            self.socket, SimpleNamespace(note_input=lambda viewer, epoch: (True, None), went_away=lambda viewer, epoch: None),
            'viewer', epoch=7,
            open_frames=lambda cb: None, open_control=lambda: None, open_app=open_app, clock=self.clock, size=size,
            elements=lambda teach=False: True, teach_factory=lambda: mod.TeachRecording('default', redaction()))
        self.session._loop = asyncio.get_running_loop()
        self.session._state = {'rotation': rotation}
        self.session.worker = SimpleNamespace(put=lambda op: True)
        self.probes = self.session.probes = StubProbes(answers)

    async def send(self, *messages):
        """Handle the app's messages in order, letting each finished screen read land before the next one is sent."""
        for message in messages:
            await self.session._handle(message)
            for _ in range(3):
                await asyncio.sleep(0)

    async def wait(self, state):
        """The receipt for `state`, once the save has had its turn (it runs off the loop, like Hermes' own write)."""
        for _ in range(600):
            found = [message for message in self.receipts() if message.get('state') == state]
            if found:
                return found[-1]
            await asyncio.sleep(0.01)
        raise AssertionError(f'no {state} receipt: {self.receipts()}')

    def receipts(self):
        return [message for message in self.socket.texts if message.get('t') == 'teach']

    async def tap(self, bounds, *, size=DEVICE):
        """A finger down and up in the middle of a rectangle of the picture."""
        x, y = (bounds[0] + bounds[2]) / 2, (bounds[1] + bounds[3]) / 2
        await self.send(point(x, y, 'down', size), point(x, y, 'up', size))

    async def settle(self):
        """Let every read the phone answered reach the recording and its receipt."""
        for _ in range(3):
            await asyncio.sleep(0)

    async def finish(self, name=''):
        """Finish, then the screen the phone was already reading: the save waits for that last read, never for a new one."""
        await self.send({'t': 'teach', 'action': 'finish'} if not name else {'t': 'teach', 'action': 'finish', 'name': name})
        self.probes.flush()


def test_the_recording_reads_the_screen_again_after_every_gap_and_stops_at_finish(monkeypatch):
    """8: a page that draws itself slowly is read again while the recording is open, and Finish stops the reads."""
    mod, _ = stub_save(monkeypatch)
    stream = load('agent_phone_stream', 'test_beacon_teach_gap_read')

    async def main():
        view = TeachView(stream, mod, [teach_screen('Loading'), teach_screen('Cart')])
        await view.send({'t': 'teach', 'action': 'start'})
        assert len(view.probes.pending) == 1  # the read asked for every ELEMENTS_GAP
        await view.tap([0, 0, 1080, 199])
        view.probes.flush()
        await view.settle()
        await view.finish('Groceries')
        assert (await view.wait('saved'))['steps'] == 1
        assert view.probes.pending == []  # nothing is read after Finish

    asyncio.run(main())


def test_a_tap_with_no_fresh_read_is_the_honest_gap(monkeypatch):
    """1: every finished input ends the read it was placed by, so a tap before the next screen is read is not placed against
    the screen before it."""
    mod, writes = stub_save(monkeypatch)
    stream = load('agent_phone_stream', 'test_beacon_teach_gap')

    async def main():
        view = TeachView(stream, mod, [teach_screen('Open basket'), None])
        await view.send({'t': 'teach', 'action': 'start'})
        await view.tap([0, 0, 1080, 199])  # the read at Start placed this control
        await view.tap([0, 0, 1080, 199])  # the read after that tap has not landed: nothing is placed here
        view.probes.flush()  # the phone answers, with a screen it cannot read
        await view.settle()
        assert view.receipts()[-1]['reason'] == 'unreadable'
        await view.finish('Groceries')
        assert (await view.wait('saved'))['steps'] == 2

    asyncio.run(main())
    _, description, body = saved_document(writes)
    assert '- Tap: "Open basket"\n- Tap: [not saved]\n' in body
    assert description == 'Use in Synthetic Shop for "Groceries".'


def test_a_full_recording_stops_adding_steps_and_tells_the_owner(monkeypatch):
    """7: once the two hundred steps are recorded, the owner is told `full` and the recording takes nothing more."""
    mod, _ = stub_save(monkeypatch)
    stream = load('agent_phone_stream', 'test_beacon_teach_full')

    async def main():
        view = TeachView(stream, mod, [teach_screen('Continue')])
        await view.send({'t': 'teach', 'action': 'start'})
        for _ in range(mod.MAX_STEPS):
            await view.tap([0, 0, 1080, 199])
        view.probes.flush()
        await view.settle()
        assert view.receipts()[-1]['reason'] == 'full'
        steps = view.receipts()[-1]['steps']
        assert steps == mod.MAX_STEPS
        await view.tap([0, 0, 1080, 199])
        view.probes.flush()
        await view.settle()
        assert view.receipts()[-1]['steps'] == steps

    asyncio.run(main())


def launcher(name, app='Launcher'):
    """A real capture from the agent phone, read through the plugin's own masking of its tree."""
    tools = load('agent_phone_tools', 'test_beacon_teach_launcher')
    screen = tools.Screen(fixture(name), package='com.google.android.apps.nexuslauncher',
                          masks=tools._masks_for('teach-launcher'), redact=redaction())
    # Teach's own list, with the words each control may keep: the home app is Android's own answer
    return {**screen.accessibility_elements(), 'app': app, 'controls': screen.control_elements('com.google.android.apps.nexuslauncher')}


def test_the_launcher_icons_save_the_app_label_and_a_container_does_not(monkeypatch):
    """2: on the real launcher captures an app icon saves the app's own label, and the workspace it sits in is a gap."""
    mod, writes = stub_save(monkeypatch)
    stream = load('agent_phone_stream', 'test_beacon_teach_launcher')
    home, drawer = launcher('launcher_home.xml'), launcher('launcher_drawer.xml')

    async def main():
        view = TeachView(stream, mod, [home, drawer])
        await view.send({'t': 'teach', 'action': 'start'})
        await view.tap([540, 1200, 540, 1200])  # the home screen's own workspace, no control under the finger
        view.probes.flush()  # the drawer drew itself
        await view.tap([46, 1979, 293, 2307])  # the Settings icon in the drawer
        view.probes.flush()
        await view.finish('Settings')
        assert (await view.wait('saved'))['steps'] == 2

    asyncio.run(main())
    _, _, body = saved_document(writes)
    assert '- Tap: [not saved]\n' in body and '- Tap: "Settings"\n' in body
    assert 'workspace' not in body and body.count('\n## Screen ') == 2


def test_a_finger_that_shifts_a_pixel_or_two_is_still_a_tap(monkeypatch):
    """3: the touch a person makes never lands still; within about 2% of the screen's width it is a tap."""
    mod, writes = stub_save(monkeypatch)
    stream = load('agent_phone_stream', 'test_beacon_teach_slope')

    async def main():
        view = TeachView(stream, mod, [teach_screen('Open basket')])
        await view.send({'t': 'teach', 'action': 'start'})
        await view.send(point(540, 100, 'down'), point(560, 100, 'up'))  # 20 px of drift: a tap
        await view.send(point(540, 100, 'down'), point(640, 100, 'up'))  # 100 px: the owner swiped
        await view.finish('Groceries')
        assert (await view.wait('saved'))['steps'] == 2

    asyncio.run(main())
    _, _, body = saved_document(writes)
    assert '- Tap: "Open basket"\n- Swipe: "right"\n' in body


def test_what_the_owner_typed_never_comes_back_as_a_label(monkeypatch):
    """5: the words typed or pasted are kept in memory for one recording, only to keep them out of the skill."""
    mod, writes = stub_save(monkeypatch)
    stream = load('agent_phone_stream', 'test_beacon_teach_words')

    async def main():
        view = TeachView(stream, mod, [teach_screen('Search'), teach_screen('Groceries in basket')])
        await view.send({'t': 'teach', 'action': 'start'})
        await view.send({'t': 'text', 'text': 'Grocer'}, {'t': 'paste', 'text': 'ies'})
        await view.send({'t': 'key', 'key': 'enter'})  # the screen now shows what the owner typed
        await view.tap([0, 0, 1080, 199])
        await view.finish('Weekly shop')
        assert (await view.wait('saved'))['steps'] == 3

    asyncio.run(main())
    _, _, body = saved_document(writes)
    assert body.count('- Type: [value]') == 1 and '- Tap: [not saved]' in body
    assert 'grocer' not in body.casefold()
    assert not any('groceries' in repr(write).casefold() for write in writes)  # not in the name or the document




def test_a_turned_phone_places_the_tap_where_the_owner_saw_it(monkeypatch):
    """9: in landscape the picture is wider than the phone's own screen, and the tap still lands on its control."""
    mod, writes = stub_save(monkeypatch)
    stream = load('agent_phone_stream', 'test_beacon_teach_landscape')
    screen = {'app': 'Shop', 'controls': {'items': [
        {'label': 'Discard', 'role': 'button', 'class': 'android.widget.Button', 'keep': True, 'bounds': [100, 300, 700, 800]},
        {'label': 'Send', 'role': 'button', 'class': 'android.widget.Button', 'keep': True, 'bounds': [1400, 300, 2200, 800]}]}}
    wide = (DEVICE[1], DEVICE[0])  # the frame as shown: 2400 x 1080

    async def main():
        view = TeachView(stream, mod, [screen], rotation=1)
        await view.send({'t': 'teach', 'action': 'start'})
        await view.send(point(1800, 550, 'down', wide), point(1800, 550, 'up', wide))
        await view.finish('Groceries')
        assert (await view.wait('saved'))['steps'] == 1

    asyncio.run(main())
    _, _, body = saved_document(writes)
    assert '- Tap: "Send"\n' in body and 'Discard' not in body


def test_a_long_press_a_swipe_its_way_and_an_opened_app_are_steps(monkeypatch):
    """13: holding a control, swiping the way the finger went, and opening an app are the owner's own steps."""
    mod, writes = stub_save(monkeypatch)
    stream = load('agent_phone_stream', 'test_beacon_teach_gestures')
    screen = {'app': 'Shop', 'controls': {'items': [
        {'label': 'Photos', 'role': 'button', 'class': 'android.widget.TextView', 'keep': False, 'bounds': [0, 0, 1080, 480]}]}}
    opened = []

    async def main():
        view = TeachView(stream, mod, [screen], open_app=lambda package: opened.append(package) or {'success': True})
        await view.send({'t': 'teach', 'action': 'start'})
        await view.send(point(540, 200, 'down'))
        view.clock.now += stream.LONG_PRESS_SECONDS
        await view.send(point(540, 200, 'up'))
        await view.send(point(540, 1800, 'down'), point(540, 1200, 'move'), point(540, 600, 'up'))
        await view.send({'t': 'open_app', 'package': 'com.android.vending'})
        await view.finish('Photos')
        assert (await view.wait('saved'))['steps'] == 3

    asyncio.run(main())
    assert opened == ['com.android.vending']
    _, _, body = saved_document(writes)
    assert '- Long press: [not saved]\n' in body and '- Swipe: "up"\n' in body
    assert '- Open: "com.android.vending"\n' in body


def test_two_fingers_down_together_are_one_gap_not_two_taps(monkeypatch):
    """12: a pinch or a two-finger scroll is the honest gap, one step: never two taps and never two swipes."""
    mod, writes = stub_save(monkeypatch)
    stream = load('agent_phone_stream', 'test_beacon_teach_two_fingers')

    async def main():
        view = TeachView(stream, mod, [teach_screen('Open basket')])
        await view.send({'t': 'teach', 'action': 'start'})
        await view.tap([0, 0, 1080, 199])
        view.probes.flush()  # the read that follows the tap lands
        await view.settle()
        first = {'id': 0, 'x': 300 / DEVICE[0], 'y': 800 / DEVICE[1]}
        second = {'id': 1, 'x': 700 / DEVICE[0], 'y': 800 / DEVICE[1]}
        await view.send({'t': 'touch', 'points': [{**first, 'phase': 'down'}, {**second, 'phase': 'down'}]},
                        {'t': 'touch', 'points': [{**first, 'phase': 'up'}, {**second, 'phase': 'up'}]})
        assert view.receipts()[-1]['steps'] == 1  # the tap
        await view.finish('Groceries')
        assert (await view.wait('saved'))['steps'] == 2  # the two fingers are one step, never two taps

    asyncio.run(main())
    _, _, body = saved_document(writes)
    assert '- Tap: "Open basket"\n- Tap: [not saved]\n' in body and 'Swipe' not in body




def test_every_control_a_secret_sits_on_is_tapped_and_never_saved(monkeypatch):
    """The secret list is tapped, not only listed: every control of the made-up screen is tapped through the view, and no mask, password
    hint, code, card, address or chat row reaches the skill; a button the owner named is saved, a tick box never is."""
    mod, writes = stub_save(monkeypatch)
    stream = load('agent_phone_stream', 'test_beacon_teach_secrets')
    screen = teach_screen('Open basket')
    expected = ['"Open basket"', '[value]', '[value]'] + ['[not saved]'] * 9

    async def main():
        view = TeachView(stream, mod, [screen])
        await view.send({'t': 'teach', 'action': 'start'})
        for index in range(len(screen['controls']['items'])):
            await view.tap([0, index * 200, 1080, index * 200 + 199])
            view.probes.flush()  # the read that follows each tap lands before the next
            await view.settle()
        await view.finish('Groceries')
        assert (await view.wait('saved'))['steps'] == len(screen['controls']['items'])

    asyncio.run(main())
    _, _, body = saved_document(writes)
    assert [line.split('- Tap: ', 1)[1] for line in body.splitlines() if line.startswith('- Tap: ')] == expected
    for secret in ('Private', 'Password', '482913', 'SAMPLECODE', 'sample@example.com', 'HintValue', '4111',
                   'Saved address', 'Alice Contact', 'typed-phrase', 'bounds', 'pixel-marker'):
        assert secret not in body, secret


def test_a_finish_hermes_refuses_keeps_the_errand_for_the_retry(monkeypatch):
    """10: a write Hermes refuses keeps every step, and Retry saves the same errand without redoing it."""
    mod, writes = stub_save(monkeypatch, (False, 'failed'))
    stream = load('agent_phone_stream', 'test_beacon_teach_retry')

    async def main():
        view = TeachView(stream, mod, [teach_screen('Open basket')])
        await view.send({'t': 'teach', 'action': 'start'})
        await view.tap([0, 0, 1080, 199])
        await view.finish('Groceries')
        assert (await view.wait('failed'))['reason'] == 'failed'
        assert len(writes) == 1

        monkeypatch.setattr(mod, 'save_skill', lambda *args: writes.append(args) or (True, None))
        await view.finish('Groceries')
        assert (await view.wait('saved'))['steps'] == 1

    asyncio.run(main())
    assert len(writes) == 2
    _, description, body = saved_document(writes[1:])
    assert '- Tap: "Open basket"' in body and description == 'Use in Synthetic Shop for "Groceries".'


def test_no_tap_lands_while_the_save_is_waiting(monkeypatch):
    """14: the moment Finish is sent the errand is fixed, and a finger on the phone changes nothing."""
    mod = teach_module()
    stream = load('agent_phone_stream', 'test_beacon_teach_after_finish')
    started, release, writes = threading.Event(), threading.Event(), []

    def slow(*args):
        started.set()
        if not release.wait(8):
            return False, 'failed'
        writes.append(args)
        return True, None

    monkeypatch.setattr(mod, 'save_skill', slow)

    async def main():
        view = TeachView(stream, mod, [teach_screen('Open basket')])
        await view.send({'t': 'teach', 'action': 'start'})
        await view.tap([0, 0, 1080, 199])
        await view.finish('Groceries')
        assert await asyncio.to_thread(started.wait, 5)
        await view.tap([0, 200, 1080, 399])  # the field: a step if the errand were still open
        await view.send({'t': 'key', 'key': 'enter'})
        release.set()
        assert (await view.wait('saved'))['steps'] == 1

    asyncio.run(main())
    _, _, body = saved_document(writes)
    steps = [line for line in body.splitlines() if line.startswith('- ')]
    assert '- Tap: "Open basket"' in steps and not any('[value]' in step or 'Press' in step for step in steps)




def test_teach_after_a_refused_save_starts_a_fresh_recording(monkeypatch):
    """6: Retry is Finish again with the same name; the Teach button after a refusal always begins a new, empty recording."""
    mod, _ = stub_save(monkeypatch, (False, 'failed'))
    stream = load('agent_phone_stream', 'test_beacon_teach_restart')

    async def main():
        view = TeachView(stream, mod, [teach_screen('Open basket')])
        await view.send({'t': 'teach', 'action': 'start'})
        await view.tap([0, 0, 1080, 199])
        await view.finish('Groceries')
        assert (await view.wait('failed'))['steps'] == 1
        await view.send({'t': 'teach', 'action': 'start'})
        assert view.receipts()[-1]['steps'] == 0  # a new recording, never the refused one

    asyncio.run(main())


def test_a_finish_message_carries_only_the_owners_short_text_as_a_name():
    """7: the app sends the owner's own name with Finish, as a short text and nothing else."""
    stream = load('agent_phone_stream', 'test_beacon_teach_name_text')
    named = {'t': 'teach', 'action': 'finish', 'name': 'Groceries'}
    assert stream.parse_client(json.dumps(named)) == named
    assert stream.parse_client(json.dumps({'t': 'teach', 'action': 'finish'})) == {'t': 'teach', 'action': 'finish'}
    for bad in ({**named, 'name': 'x' * (stream.TEACH_NAME_MAX + 1)}, {**named, 'name': ''}, {**named, 'name': 7},
                {'t': 'teach', 'action': 'finish', 'errand': 'Groceries'}):
        with pytest.raises(stream.ProtocolError):
            stream.parse_client(json.dumps(bad))


# -- the view over the app's websocket ----------------------------------------------------------------------------------------

def tap(ws, bounds):
    """A finger down and up in the middle of a screen rectangle, as the control view sends it: 0-1 of the picture."""
    point = {'id': 0, 'x': (bounds[0] + bounds[2]) / 2 / DEVICE[0], 'y': (bounds[1] + bounds[3]) / 2 / DEVICE[1]}
    ws.send_json({'t': 'touch', 'points': [{**point, 'phase': 'down'}]})
    ws.send_json({'t': 'touch', 'points': [{**point, 'phase': 'up'}]})


def teach_receipt(ws):
    return read_until(ws, lambda m: isinstance(m, dict) and m.get('t') == 'teach')[-1]


def taught(ws, state):
    """The receipt of one state, once it arrives: a recording's periodic reads send receipts of their own meanwhile."""
    return read_until(ws, lambda m: isinstance(m, dict) and m.get('t') == 'teach' and m.get('state') == state)[-1]


def finish_view(ws):
    ws.send_json({'t': 'done'})
    assert read_until(ws, lambda m: isinstance(m, dict) and m.get('t') == 'bye')[-1]['reason'] == 'done'


def test_teach_view_records_what_the_owner_did_under_each_screen(phone_api, monkeypatch):
    writes = []
    teach = phone_api.apimod.need('agent_phone_teach')
    monkeypatch.setattr(teach, 'save_skill', lambda *args: writes.append(args) or (True, None))
    current = {'screen': teach_screen('Open basket')}
    monkeypatch.setattr(phone_api.apimod, 'screen_elements', lambda *_: current['screen'])
    issued = ticket(phone_api)
    with phone_api.client.websocket_connect(issued['path'], subprotocols=[SUB, 'beacon-ticket.' + issued['ticket']]) as ws:
        assert ws.receive_json()['teach'] is True
        ws.send_json({'t': 'teach', 'action': 'start'})
        assert teach_receipt(ws) == {'t': 'teach', 'state': 'recording', 'steps': 0}
        assert teach_receipt(ws) == {'t': 'teach', 'state': 'recording', 'steps': 0}  # the screen read, nothing done on it yet
        tap(ws, [0, 0, 1080, 199])  # Open basket
        assert teach_receipt(ws)['steps'] == 1
        ws.send_json({'t': 'key', 'key': 'back'})
        assert teach_receipt(ws)['steps'] == 2
        ws.send_json({'t': 'text', 'text': 'raw-input-marker'})
        assert teach_receipt(ws)['steps'] == 3  # typed into the screen's field: the value itself is never kept
        current['screen'] = teach_screen('View delivery', 'Synthetic Delivery')
        ws.send_json({'t': 'key', 'key': 'enter'})
        assert teach_receipt(ws)['steps'] == 4  # the press belongs to the screen it was pressed on
        tap(ws, [0, 0, 1080, 199])  # View delivery, the errand's goal
        assert teach_receipt(ws)['steps'] == 5
        ws.send_json({'t': 'teach', 'action': 'finish', 'name': 'Groceries'})
        assert taught(ws, 'saved') == {'t': 'teach', 'state': 'saved', 'steps': 5}
        ws.send_json({'t': 'teach', 'action': 'finish'})
        assert teach_receipt(ws)['reason'] == 'inactive'
        finish_view(ws)

    name, description, body = saved_document(writes)
    assert name.startswith('phone-screen-synthetic-shop-') and len(name) <= 64
    assert description == 'Use in Synthetic Shop for "Groceries".'
    assert 'App: "Synthetic Shop"' in body
    screens = body.split('\n## Screen ')[1:]
    assert [screen.split('\n')[0] for screen in screens] == ['1 \u00b7 "Synthetic Shop"', '2 \u00b7 "Synthetic Delivery"']
    assert '- Tap: "Open basket"' in screens[0] and '- Press: "back"' in screens[0] and '- Press: "enter"' in screens[0]
    assert '- Type: [value]' in screens[0] and '- Tap: "View delivery"' not in screens[0]
    assert '- Tap: "View delivery"' in screens[1] and '- Press: "enter"' not in screens[1]
    assert 'On this screen' not in body  # the label list is gone: the steps are what the owner did
    for secret in ('[0, 0, 1080, 480]', 'bounds', '482913', '4111', 'typed-phrase', 'raw-input-marker', 'pixel-marker',
                   'Private', 'Password', '\u2022\u2022\u2022\u2022', 'SAMPLECODE', 'sample@example.com', 'HintValue',
                   'Saved address', 'Alice Contact', 'the app'):
        assert secret not in body


@pytest.mark.parametrize('last', [None, {'items': []}, {'items': [{'label': 'Order placed', 'role': 'text', 'class': 'TextView'}]}])
def test_a_finished_errand_survives_an_empty_or_unreadable_last_screen(phone_api, monkeypatch, last):
    writes = []
    teach = phone_api.apimod.need('agent_phone_teach')
    monkeypatch.setattr(teach, 'save_skill', lambda *args: writes.append(args) or (True, None))
    current = {'screen': teach_screen('Open basket')}
    monkeypatch.setattr(phone_api.apimod, 'screen_elements', lambda *_: current['screen'])
    issued = ticket(phone_api)
    with phone_api.client.websocket_connect(issued['path'], subprotocols=[SUB, 'beacon-ticket.' + issued['ticket']]) as ws:
        assert ws.receive_json()['teach'] is True
        ws.send_json({'t': 'teach', 'action': 'start'})
        assert teach_receipt(ws)['state'] == 'recording'
        assert teach_receipt(ws)['steps'] == 0  # the first screen read, before the owner does anything
        tap(ws, [0, 0, 1080, 199])
        assert teach_receipt(ws)['steps'] == 1
        current['screen'] = last  # a text-only page, a screen with no control, or a read that failed
        ws.send_json({'t': 'key', 'key': 'home'})
        assert teach_receipt(ws)['reason'] in ('empty', 'unreadable')
        ws.send_json({'t': 'teach', 'action': 'finish', 'name': 'Groceries'})
        assert taught(ws, 'saved') == {'t': 'teach', 'state': 'saved', 'steps': 2}
        finish_view(ws)

    name, description, body = saved_document(writes)
    assert '- Tap: "Open basket"' in body and '- Press: "home"' in body
    assert description == 'Use in Synthetic Shop for "Groceries".'


@pytest.mark.parametrize(('found', 'reason'), [({'app': 'Shop', 'items': [], 'controls': {'items': []}}, 'empty'),
                                               ({'app': 'Shop', 'items': []}, 'unreadable'), (None, 'unreadable')])
def test_a_finish_with_no_step_or_no_screen_reports_why_and_writes_nothing(phone_api, monkeypatch, found, reason):
    """2: Finish with nothing to save says why, and Hermes is never asked to write."""
    unexpected = lambda *_: pytest.fail('a finish with no steps or no screen must not save')
    monkeypatch.setattr(phone_api.apimod.need('agent_phone_teach'), 'save_skill', unexpected)
    monkeypatch.setattr(phone_api.apimod, 'screen_elements', lambda *_: found)
    issued = ticket(phone_api)
    with phone_api.client.websocket_connect(issued['path'], subprotocols=[SUB, 'beacon-ticket.' + issued['ticket']]) as ws:
        assert ws.receive_json()['teach'] is True
        ws.send_json({'t': 'teach', 'action': 'start'})
        assert teach_receipt(ws)['state'] == 'recording'
        assert teach_receipt(ws)['steps'] == 0  # screens alone are not steps the owner took
        ws.send_json({'t': 'teach', 'action': 'finish'})
        assert taught(ws, 'failed') == {'t': 'teach', 'state': 'failed', 'steps': 0, 'reason': reason}
        finish_view(ws)


def test_teach_view_cancel_and_replacement_cannot_save_prior_steps(phone_api, monkeypatch):
    writes = []
    teach = phone_api.apimod.need('agent_phone_teach')
    monkeypatch.setattr(teach, 'save_skill', lambda *args: writes.append(args))
    monkeypatch.setattr(phone_api.apimod, 'screen_elements', lambda *_: teach_screen('Continue'))

    def view(issued):
        return phone_api.client.websocket_connect(issued['path'], subprotocols=[SUB, 'beacon-ticket.' + issued['ticket']])

    with view(ticket(phone_api)) as ws:
        assert ws.receive_json()['teach'] is True
        ws.send_json({'t': 'teach', 'action': 'start'})
        assert teach_receipt(ws)['state'] == 'recording'
        assert teach_receipt(ws)['steps'] == 0
        tap(ws, [0, 0, 1080, 199])
        assert teach_receipt(ws)['steps'] == 1
        ws.send_json({'t': 'teach', 'action': 'cancel'})
        assert teach_receipt(ws)['state'] == 'cancelled'
        ws.send_json({'t': 'teach', 'action': 'finish'})
        assert teach_receipt(ws)['reason'] == 'inactive'
        ws.send_json({'t': 'teach', 'action': 'start'})
        teach_receipt(ws)
        assert teach_receipt(ws)['steps'] == 0  # a new recording starts empty
        assert phone_api.client.post(f'{PREFIX}/mobile/agent-phone/view-ticket?beacon_profile=other', json={}).status_code == 403
        phone_api.lease.acquire(phone_api.lease_mod.viewer_id('owner', 'basic', phone_api.other_device))
        assert read_until(ws, lambda m: isinstance(m, dict) and m.get('t') == 'bye')[-1]['reason'] == 'replaced'
        phone_api.client.headers['x-beacon-device-id'] = phone_api.other_device
        with view(ticket(phone_api)) as other:
            assert other.receive_json()['teach'] is True
            other.send_json({'t': 'teach', 'action': 'finish'})
            assert teach_receipt(other)['reason'] == 'inactive'
            finish_view(other)
    assert writes == []


def test_teach_rejects_watch_and_off_without_read_or_save(phone_api, monkeypatch):
    teach = phone_api.apimod.need('agent_phone_teach')
    unexpected = lambda *_: pytest.fail('teach must not read or save')
    monkeypatch.setattr(teach, 'save_skill', unexpected)
    monkeypatch.setattr(phone_api.apimod, 'screen_elements', unexpected)
    issued = ticket(phone_api)
    phone_api.host.is_running = False
    with phone_api.client.websocket_connect(issued['path'], subprotocols=[SUB, 'beacon-ticket.' + issued['ticket']]) as ws:
        assert ws.receive_json() == {'t': 'bye', 'reason': 'off'}
        assert ws.receive()['type'] == 'websocket.close'

    phone_api.host.is_running = True
    issued = ticket(phone_api, watch=True)
    with phone_api.client.websocket_connect(issued['path'], subprotocols=[SUB, 'beacon-ticket.' + issued['ticket']]) as ws:
        assert 'teach' not in ws.receive_json()
        ws.send_json({'t': 'teach', 'action': 'start'})
        assert teach_receipt(ws)['reason'] == 'unavailable'
        finish_view(ws)


def test_background_discards_a_teach_finish_while_the_screen_read_is_pending(phone_api, monkeypatch):
    read_started, release_read = threading.Event(), threading.Event()
    writes = []

    def read(*_):
        read_started.set()
        return teach_screen('Open basket') if release_read.wait(8) else None

    teach = phone_api.apimod.need('agent_phone_teach')
    monkeypatch.setattr(teach, 'save_skill', lambda *args: writes.append(args) or (True, None))
    monkeypatch.setattr(phone_api.apimod, 'screen_elements', read)
    issued = ticket(phone_api)
    with phone_api.client.websocket_connect(issued['path'], subprotocols=[SUB, 'beacon-ticket.' + issued['ticket']]) as ws:
        try:
            assert ws.receive_json()['teach'] is True
            ws.send_json({'t': 'teach', 'action': 'start'})
            assert teach_receipt(ws)['state'] == 'recording'
            assert read_started.wait(5)
            ws.send_json({'t': 'teach', 'action': 'finish'})
            ws.send_json({'t': 'background'})
            assert teach_receipt(ws)['state'] == 'cancelled'
        finally:
            release_read.set()
        finish_view(ws)
    assert writes == []


# -- the setup view's Go, the lease and the activity note ---------------------------------------------------------------------

def test_setup_open_app_message_is_package_validated_and_uses_the_control_lane():
    stream = load('agent_phone_stream', 'test_beacon_go_stream')
    good = {'t': 'open_app', 'package': 'com.android.vending'}
    assert stream.parse_client(json.dumps(good)) == good
    assert stream.CLASS['open_app'] == 'control'
    for raw in (json.dumps({'t': 'open_app', 'package': 'not a package'}),
                json.dumps({'t': 'open_app', 'package': '../com.android.vending'}),
                json.dumps({'t': 'open_app', 'package': 'com.android.vending', 'extra': True}),
                json.dumps({'t': 'open_app', 'package': 7})):
        with pytest.raises(stream.ProtocolError):
            stream.parse_client(raw)


def go_session(stream, *, callback=None, watching=False, paused=False, prompt=None, holds=True):
    socket = GoSocket()
    lease = SimpleNamespace(note_input=lambda viewer, epoch: (holds, None))
    session = stream.ViewSession(socket, lease, 'viewer', epoch=7, watching=watching, open_frames=lambda cb: None,
                                 open_control=lambda: None, open_app=callback, clock=lambda: 100.0)
    session._paused = paused
    session._prompt = prompt
    return session, socket


def test_open_app_control_runs_the_callback_only_for_a_live_owning_view():
    stream = load('agent_phone_stream', 'test_beacon_go_stream')
    called = []
    session, socket = go_session(stream, callback=lambda package: called.append(package) or {'success': True})
    reason = asyncio.run(session._handle({'t': 'open_app', 'package': 'com.android.vending'}))
    assert reason is None and called == ['com.android.vending'] and socket.texts == []

    failed, failed_socket = go_session(stream, callback=lambda package: {'success': False, 'message': "That app is not on your phone."})
    assert asyncio.run(failed._handle({'t': 'open_app', 'package': 'com.android.vending'})) is None
    assert failed_socket.texts == [{'t': 'notice', 'kind': 'failed', 'line': "That app is not on your phone.", 'reason': None}]

    dropped = []
    for options in ({'watching': True}, {'paused': True}, {'prompt': 'usb_debugging'}, {'holds': False}):
        blocked, blocked_socket = go_session(stream, callback=lambda package: dropped.append(package) or {'success': True}, **options)
        reason = asyncio.run(blocked._handle({'t': 'open_app', 'package': 'com.android.vending'}))
        assert dropped == []
        if options.get('watching'):
            assert blocked_socket.texts[-1] == {'t': 'refused', 'what': 'open_app', 'reason': 'read_only'}
        elif options.get('holds') is False:
            assert reason == 'replaced'
        else:
            assert reason is None


def test_open_app_capability_is_advertised_only_by_a_controlling_view():
    stream = load('agent_phone_stream', 'test_beacon_go_stream')
    setup, setup_socket = go_session(stream, callback=lambda package: {'success': True})
    asyncio.run(setup._send_state())
    assert setup_socket.texts[-1]['open_app'] is True

    older, older_socket = go_session(stream, callback=None)
    asyncio.run(older._send_state())
    assert 'open_app' not in older_socket.texts[-1]

    watch, watch_socket = go_session(stream, callback=lambda package: {'success': True}, watching=True)
    asyncio.run(watch._send_state())
    assert 'open_app' not in watch_socket.texts[-1]


def test_setup_view_go_runs_the_existing_open_app_tool_under_its_lease_epoch(phone_api, monkeypatch):  # noqa: F811
    tools = phone_api.apimod.need('agent_phone_tools')
    calls = []

    class CaptureCall:
        def __init__(self, args, owner, profile, owning_profile, folder, session, task):
            self.args, self.owner, self.profile = args, owner, profile
            self.owning_profile, self.folder, self.session, self.task = owning_profile, folder, session, task
            self.epoch = self.view_epoch = None
            calls.append(self)

        def run(self):
            return {'success': True, 'opened': self.args['package']}

    monkeypatch.setattr(tools, 'Call', CaptureCall)
    issued = ticket(phone_api)
    with phone_api.client.websocket_connect(issued['path'], subprotocols=[SUB, 'beacon-ticket.' + issued['ticket']]) as ws:
        state = ws.receive_json()
        assert state['t'] == 'state' and state['open_app'] is True
        ws.send_json({'t': 'open_app', 'package': 'com.android.vending'})
        deadline = time.monotonic() + 5
        while not calls and time.monotonic() < deadline: time.sleep(0.01)
        assert len(calls) == 1
        call = calls[0]
        assert call.args == {'action': 'open_app', 'package': 'com.android.vending'}
        assert (call.owner, call.profile, call.owning_profile, call.epoch) == ('owner', 'default', 'default', state['epoch'])
        assert call.view_epoch == state['epoch']
        ws.send_json({'t': 'done'})
        assert read_until(ws, lambda m: isinstance(m, dict) and m.get('t') == 'bye')[-1]['reason'] == 'done'


def test_setup_view_lease_accepts_only_the_human_epoch_of_its_view(monkeypatch):
    tools = load('agent_phone_tools', 'test_beacon_go_lease')
    call = object.__new__(tools.Call)
    call.folder, call.epoch, call.view_epoch, call.visual = 'phone', 7, 7, None
    call.args = {'action': 'open_app', 'package': 'com.android.vending'}

    monkeypatch.setattr(tools, 'lease', lambda folder: {'holder': 'human', 'epoch': 7})
    call._lease_ok()
    assert call.epoch == 7

    for holder, epoch in (('human', 8), ('agent', 7), ('agent', 8)):
        monkeypatch.setattr(tools, 'lease', lambda folder, holder=holder, epoch=epoch: {'holder': holder, 'epoch': epoch})
        with pytest.raises(tools.Refusal) as caught:
            call._lease_ok()
        assert (caught.value.code, caught.value.message) == ('busy', 'Control of the phone changed.')


def test_setup_open_app_returns_only_a_fixed_owner_line_on_refusal(phone_api, monkeypatch):  # noqa: F811
    apimod = phone_api.apimod
    tools = apimod.need('agent_phone_tools')
    seen = []

    class RefusingCall:
        def __init__(self, args, owner, profile, owning_profile, folder, session, task):
            self.args, self.owner, self.profile = args, owner, profile
            self.epoch = self.view_epoch = None
            seen.append(self)

        def run(self):
            assert self.epoch == self.view_epoch == 9
            raise tools.Refusal('invalid', 'That app is not on your phone. Use action=list_apps.')

    monkeypatch.setattr(tools, 'Call', RefusingCall)
    result = apimod._setup_open_app(tools, 'com.android.vending', 'owner', 'default', 'phone', 9)

    assert result == {'success': False, 'message': "The app didn't open.", 'reason': None}
    assert len(seen) == 1 and seen[0].args == {'action': 'open_app', 'package': 'com.android.vending'}
    assert (seen[0].owner, seen[0].profile) == ('owner', 'default')

    bad = apimod._setup_open_app(tools, '../not-a-package', 'owner', 'default', 'phone', 9)
    assert bad == {'success': False, 'message': "The app didn't open."}


def test_setup_go_does_not_log_agent_activity_or_mark_agent_use():
    tools = load('agent_phone_tools', 'test_beacon_go_activity')
    activity = []
    host_activity = []
    call = object.__new__(tools.Call)
    call.owner, call.profile, call.session, call.task, call.view_epoch = 'owner', 'default', 'chat', 'task-1', 7
    call.approvals = SimpleNamespace(add_activity=lambda *args, **kwargs: activity.append((args, kwargs)))
    call.phone = SimpleNamespace(host=SimpleNamespace(note_activity=lambda agent=False: host_activity.append(agent)))

    call._note('Play Store', 'open_app', '', False, 'done')
    call.note_activity()

    assert activity == [] and host_activity == [False]
    call.view_epoch = None
    call._note('Play Store', 'open_app', '', False, 'done')
    call.note_activity()
    assert len(activity) == 1 and activity[0][1] == {'session': 'chat', 'task': 'task-1'} and host_activity == [False, True]


def test_skill_creation_matches_hermes_authenticated_dashboard_write():
    compat = (Path(__file__).resolve().parents[1] / 'compat.py').read_text(encoding='utf-8')
    assert 'hermes_cli/web_routers/skills.py' in compat
    assert 'POST /api/skills' in compat
    assert 'write-approval' in compat


# -- round 4: the seven Musts and the Shoulds of the postaudit -----------------------------------------------------------------

@pytest.mark.parametrize(('typed', 'labels'), [
    ('告诉张伟我晚点到', ['张伟', '发送给张伟']),
    ('张伟', ['发送给张伟']),
    ('田中', ['田中さんに送信']),
    ('민지', ['민지에게 보내기']),
    ('قل لسارة اني متأخر', ['سارة', 'اتصل سارة']),
    ('احمد', ['رسالة إلى أحمد']),
    ('Zoe, Jose, Muller', ['Message Zoë', 'Call José', 'Müller']),
])
def test_a_name_the_owner_typed_is_a_gap_in_every_script_and_without_its_accents(typed, labels):
    """M2: a label that says what the owner typed is not kept, in Chinese, Japanese, Korean and Arabic too, and a letter is the
    same letter with or without its accent."""
    mod = teach_module()
    words = set(mod._words(typed))
    for label in labels:
        assert label_key(label, words=words) == '[not saved]', label


def test_a_finish_during_an_update_leaves_nothing_to_retry(monkeypatch):
    """M3: an update is not a refusal to retry: the steps are gone with the recording, so Finish again says there is nothing to
    save rather than offering a Retry that cannot work."""
    mod, writes = stub_save(monkeypatch)
    stream = load('agent_phone_stream', 'test_beacon_teach_update')
    checks = {'run': 0}

    def update_in_progress():
        checks['run'] += 1
        return checks['run'] == 3  # the update starts just after Finish's own check, and is over before the retry

    async def main():
        view = TeachView(stream, mod, [teach_screen('Open basket')])
        view.session.update_in_progress = update_in_progress
        await view.send({'t': 'teach', 'action': 'start'})
        await view.tap([0, 0, 1080, 199])
        await view.finish('Groceries')
        assert (await view.wait('failed'))['reason'] == 'update'
        before = len(view.receipts())
        await view.finish('Groceries')
        for _ in range(600):
            if len(view.receipts()) > before:
                break
            await asyncio.sleep(0.01)
        assert view.receipts()[-1] == {'t': 'teach', 'state': 'failed', 'steps': 0, 'reason': 'inactive'}

    asyncio.run(main())
    assert writes == []


def test_a_label_that_only_grew_when_its_numbers_were_masked_is_still_a_step(monkeypatch):
    """M4: the last check compares the owner's typed words alone, so a label that was short enough at the tap is not thrown away
    for growing past forty letters once its numbers became [number]."""
    mod, writes = stub_save(monkeypatch)
    stream = load('agent_phone_stream', 'test_beacon_teach_numbers')
    screen = {'app': 'Shop', 'controls': {'items': [
        {'label': 'Add 6 eggs for 2.49 to basket', 'role': 'button', 'class': 'android.widget.Button', 'keep': True,
         'bounds': [0, 0, 1080, 199]}]}}

    async def main():
        view = TeachView(stream, mod, [screen])
        await view.send({'t': 'teach', 'action': 'start'})
        await view.tap([0, 0, 1080, 199])
        await view.finish('Groceries')
        assert (await view.wait('saved'))['steps'] == 1

    asyncio.run(main())
    _, _, body = saved_document(writes)
    assert '- Tap: "Add [number] eggs for [number].[number] to basket"' in body


def test_teach_reads_every_control_of_the_real_screen_and_asks_the_home_app_once(harness, tmp_path):  # noqa: F811
    """Should 5: one read through the real reader keeps a button's words and refuses a field's, names the app in front, and asks the
    phone which app is its home screen once for the whole recording."""
    api = load('agent_phone_api', 'test_beacon_teach_screen_elements')
    from test_agent_phone_tools import FakeHost, World
    world = World()
    world.shell_answers = [(r'resolve-activity', 'com.google.android.apps.nexuslauncher/.NexusLauncherActivity\n')]
    host, home = FakeHost(world), []

    found = api.screen_elements(host, {}, tmp_path, 'default', teach=True, home=home)
    world.calls.clear()
    again = api.screen_elements(host, {}, tmp_path, 'default', teach=True, home=home)

    assert found['package'] == PKG and found['controls']['home'] is False
    by_label = {item['label']: item for item in found['controls']['items']}
    assert by_label['Pay £12.40']['keep'] is True  # a button the owner named
    assert 'card number' not in by_label  # an empty field's name is not something the owner typed
    assert home == ['com.google.android.apps.nexuslauncher']
    assert again['controls']['home'] is False
    asked = [args for kind, args in world.calls if kind == 'shell' and 'resolve-activity' in ' '.join(args)]
    assert not asked  # the home app was asked once for the whole recording, not on the second read


def test_the_read_teach_asks_for_wants_every_control_the_finger_can_land_on():
    """Should 5: Teach's own read asks the reader for its list of every control; the accessibility read keeps the list it had."""
    stream = load('agent_phone_stream', 'test_beacon_teach_probe_read')
    asked, got = [], []
    probes = stream.Probes(elements=lambda teach=False: asked.append(teach) or {'items': ['Pay now']}).start()
    try:
        probes.elements_once(got.append)
        for _ in range(500):
            if got:
                break
            time.sleep(0.01)
    finally:
        probes.stop()
    assert asked == [True] and got == [{'items': ['Pay now']}]


def test_a_refused_save_records_nothing_more_and_asks_for_no_more_reads(monkeypatch):
    """Should 5: after Hermes refuses the write the errand is settled: a finger or a key changes nothing and the screen is not read
    again, so Retry sends the same steps."""
    mod, writes = stub_save(monkeypatch, (False, 'failed'))
    stream = load('agent_phone_stream', 'test_beacon_teach_after_refusal')

    async def main():
        view = TeachView(stream, mod, [teach_screen('Open basket')])
        await view.send({'t': 'teach', 'action': 'start'})
        await view.tap([0, 0, 1080, 199])
        await view.finish('Groceries')
        assert (await view.wait('failed'))['steps'] == 1
        await view.tap([0, 200, 1080, 399])  # the field: a step if the errand were still open
        await view.send({'t': 'text', 'text': 'eggs'})
        view.probes.flush()
        await view.settle()
        assert view.receipts()[-1] == {'t': 'teach', 'state': 'failed', 'steps': 1, 'reason': 'failed'}
        assert view.probes.pending == []
        monkeypatch.setattr(mod, 'save_skill', lambda *args: writes.append(args) or (True, None))
        await view.finish()  # Retry, without a name: the errand is the one Hermes refused
        assert (await view.wait('saved'))['steps'] == 1

    asyncio.run(main())


def test_a_retry_without_a_name_keeps_the_name_the_owner_gave(monkeypatch):
    """Should 5: the app's Retry sends Finish again without a name, and the errand keeps the name it was given."""
    mod, writes = stub_save(monkeypatch, (False, 'failed'))
    stream = load('agent_phone_stream', 'test_beacon_teach_retry_name')

    async def main():
        view = TeachView(stream, mod, [teach_screen('Open basket')])
        await view.send({'t': 'teach', 'action': 'start'})
        await view.tap([0, 0, 1080, 199])
        await view.finish('Groceries')
        assert (await view.wait('failed'))['reason'] == 'failed'
        monkeypatch.setattr(mod, 'save_skill', lambda *args: writes.append(args) or (True, None))
        await view.finish()  # no name: what the app sends on Retry
        assert (await view.wait('saved'))['steps'] == 1

    asyncio.run(main())
    _, description, _ = saved_document(writes[1:])
    assert description == 'Use in Synthetic Shop for "Groceries".'


def test_a_read_that_lands_with_a_finger_still_down_is_not_where_the_press_lands(monkeypatch):
    """Should 6: holding "Order bread" opens its menu, and a read of that menu while the finger is still down is not the press:
    the phone is asked again instead."""
    mod, writes = stub_save(monkeypatch)
    stream = load('agent_phone_stream', 'test_beacon_teach_hold')
    under = {'app': 'Shop', 'controls': {'items': [
        {'label': 'Order bread', 'role': 'button', 'class': 'android.widget.Button', 'keep': True, 'bounds': [0, 600, 1080, 800]}]}}
    menu = {'app': 'Shop', 'controls': {'items': [
        {'label': 'Delete order', 'role': 'button', 'class': 'android.widget.Button', 'keep': True, 'bounds': [0, 600, 1080, 800]}]}}

    async def main():
        view = TeachView(stream, mod, [under, menu, under])
        await view.send({'t': 'teach', 'action': 'start'})
        await view.send(point(540, 700, 'down'))
        view.probes.flush()  # the gap read lands: the menu, with the finger still down
        await view.settle()
        view.clock.now += stream.LONG_PRESS_SECONDS
        await view.send(point(540, 700, 'up'))
        await view.finish('Bread')
        assert (await view.wait('saved'))['steps'] == 1

    asyncio.run(main())
    _, _, body = saved_document(writes)
    assert '- Long press: "Order bread"' in body and 'Delete order' not in body


def test_a_hold_right_after_a_tap_is_a_gap_when_the_menu_it_opened_is_read_first(monkeypatch):
    """The read after the tap lands late, when the hold has already opened its menu: the press is never named after the menu."""
    mod, writes = stub_save(monkeypatch)
    stream = load('agent_phone_stream', 'test_beacon_teach_tap_then_hold')

    def shows(label):
        return {'app': 'Shop', 'controls': {'items': [
            {'label': label, 'role': 'button', 'class': 'android.widget.Button', 'keep': True, 'bounds': [0, 600, 1080, 800]}]}}

    async def main():
        view = TeachView(stream, mod, [shows('Open'), shows('Delete order'), shows('Order bread')])
        await view.send({'t': 'teach', 'action': 'start'})
        await view.tap([0, 600, 1080, 800])
        await view.send(point(540, 700, 'down'))
        view.clock.now += stream.LONG_PRESS_SECONDS
        view.probes.flush()
        await view.settle()
        await view.send(point(540, 700, 'up'))
        await view.finish('Bread')
        assert (await view.wait('saved'))['steps'] == 2

    asyncio.run(main())
    _, _, body = saved_document(writes)
    assert '- Tap: "Open"' in body and '- Long press: [not saved]' in body and 'Delete order' not in body


def test_finish_does_not_wait_for_the_read_that_is_still_on_its_way(monkeypatch):
    """Should 7: Finish is answered at once: a screen the phone has not read yet changes nothing, and the read is dropped."""
    mod, _ = stub_save(monkeypatch)
    stream = load('agent_phone_stream', 'test_beacon_teach_finish_now')

    async def main():
        view = TeachView(stream, mod, [teach_screen('Open basket')])
        await view.send({'t': 'teach', 'action': 'start'})
        await view.tap([0, 0, 1080, 199])
        assert view.probes.pending  # the read after that tap has not landed
        await view.send({'t': 'teach', 'action': 'finish', 'name': 'Groceries'})  # never flushed
        assert (await view.wait('saved'))['steps'] == 1
        assert view.probes.pending == []

    asyncio.run(main())


@pytest.mark.parametrize('interruption', ['prompt', 'background'])
def test_two_fingers_left_down_by_an_interruption_do_not_swallow_the_next_taps(monkeypatch, interruption):
    """Should 8: a debugging prompt or a trip to the background forgets the fingers that never lifted, so the owner's next four
    taps are four steps instead of the end of a gesture that never happened."""
    mod, _ = stub_save(monkeypatch)
    stream = load('agent_phone_stream', f'test_beacon_teach_{interruption}')
    two = [{'id': 0, 'x': 300 / DEVICE[0], 'y': 800 / DEVICE[1], 'phase': 'down'},
           {'id': 1, 'x': 700 / DEVICE[0], 'y': 800 / DEVICE[1], 'phase': 'down'}]

    async def main():
        view = TeachView(stream, mod, [teach_screen('Open basket')])
        view.session._pause_frames = view.session._resume_frames = lambda: None
        await view.send({'t': 'touch', 'points': two})  # two fingers down, and neither lifts
        if interruption == 'prompt':
            view.session._guard_seen('usb')
            await view.settle()
            view.session._guard_seen(None)
        else:
            await view.send({'t': 'background'}, {'t': 'foreground'})
        await view.send({'t': 'teach', 'action': 'start'})
        for _ in range(4):
            await view.tap([0, 0, 1080, 199])
            view.probes.flush()
            await view.settle()
        await view.finish('Groceries')
        assert (await view.wait('saved'))['steps'] == 4

    asyncio.run(main())


def test_the_skill_says_what_a_gap_and_a_value_mean():
    """Should 9: the assistant is told, in the skill it reads, what a step with no words and a value it must ask for are."""
    mod = teach_module()
    body = mod.skill_document('skill', 'Shop', 'Use in Shop.',
                              [['Shop', [('Tap', '[not saved]'), ('Type', '[value]')], (), False]])
    assert '[not saved] is a step whose words were left out: read the screen, and ask if it is not clear.' in body
    assert '[value] is something the owner entered: ask for it.' in body
