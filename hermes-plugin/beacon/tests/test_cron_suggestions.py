"""Row 236: Hermes' own suggested automations, listed, added and dismissed through Hermes' own store."""
from concurrent.futures import ThreadPoolExecutor
import contextlib
import threading

from test_mobile import harness

PATH = "/api/plugins/beacon/mobile/cron/suggestions"


def _offer(title):
    from cron import suggestions
    return suggestions.add_suggestion(
        title=title, description=f"{title} description", source="catalog", dedup_key=f"test:{title}",
        job_spec={"prompt": "Synthetic instruction", "schedule": "0 8 * * *", "name": title, "deliver": "origin"},
    )


def test_hermes_suggestions_are_listed_added_and_dismissed(harness):
    api, client, cfg, home, _ = harness
    first, second = _offer("First"), _offer("Second")

    listed = client.get(PATH).json()
    assert [row["id"] for row in listed["suggestions"]] == [first["id"], second["id"]]
    assert listed["suggestions"][0] == {"id": first["id"], "title": "First", "description": "First description"}

    dismissed = client.post(PATH, json={"id": second["id"], "decision": "dismiss"}).json()
    assert [row["id"] for row in dismissed["suggestions"]] == [first["id"]]

    added = client.post(PATH, json={"id": first["id"], "decision": "accept"}).json()
    assert added["ok"] is True and added["suggestions"] == []
    from cron import jobs
    assert [(job["name"], job["origin"]) for job in jobs.list_jobs(include_disabled=True)] == [
        ("First", {"platform": "phone", "chat_id": "phone"})]

    assert client.post(PATH, json={"id": first["id"], "decision": "accept"}).status_code == 404
    assert client.post(PATH, json={"id": "First", "decision": "delete"}).status_code == 400


def test_two_adds_at_the_same_moment_make_one_schedule(harness, monkeypatch):
    api, client, cfg, home, _ = harness
    offered = _offer("Once")
    from cron import jobs, scheduler
    create = scheduler.create_job_with_scheduler_registration
    both = threading.Barrier(2, timeout=2)

    def held(**spec):
        # Without the lock both Adds are past the "still waiting" check and meet here.
        with contextlib.suppress(threading.BrokenBarrierError):
            both.wait()
        return create(**spec)

    monkeypatch.setattr(scheduler, "create_job_with_scheduler_registration", held)
    add = lambda _: client.post(PATH, json={"id": offered["id"], "decision": "accept"}).status_code
    with ThreadPoolExecutor(2) as pool:
        assert sorted(pool.map(add, range(2))) == [200, 404]
    assert [job["name"] for job in jobs.list_jobs(include_disabled=True)] == ["Once"]
