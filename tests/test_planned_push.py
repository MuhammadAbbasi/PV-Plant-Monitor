"""One push per planned work, shortly before it starts: python tests/test_planned_push.py (sends nothing)"""
import json
import sys
import tempfile
from datetime import datetime, timedelta
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import push


def test_planned():
    with tempfile.TemporaryDirectory() as tmp:
        tmp = Path(tmp)
        push.ROOT, push.STATE_DB = tmp, tmp / "s.db"
        (tmp / "db").mkdir()
        sent, up = [], [False]
        push._deliver = lambda data: bool(up[0] and sent.append(data) is None)
        at = lambda minutes: (datetime.now() + timedelta(minutes=minutes)).strftime("%Y-%m-%dT%H:%M")
        work = lambda id, start, **more: {"id": id, "title": "Sfalcio", "detail": "Manual target 90", "plant": "plant1",
                                          "start": start, "end": None, "trackers": [32, 69], "done_at": None, **more}
        (tmp / "db" / "planned_actions.json").write_text(json.dumps(
            [work("soon", at(10)), work("tomorrow", at(24 * 60)), work("done", at(10), done_at="x"), work("loose", None)]))
        push.announce_planned()                             # FCM down: not recorded
        up[0] = True
        push.announce_planned()
        push.announce_planned()                             # already told
        assert [d["alert_id"] for d in sent] == ["planned-soon"], sent
        assert "Plant 1" in sent[0]["title"] and sent[0]["body"] == "Sfalcio. Trackers 32–69. Manual target 90"


if __name__ == "__main__":
    test_planned()
    print("OK")
