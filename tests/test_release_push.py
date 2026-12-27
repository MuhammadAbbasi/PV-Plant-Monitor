"""One push per new app release: python tests/test_release_push.py (sends nothing)"""
import os
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import push


def test_release():
    with tempfile.TemporaryDirectory() as tmp:
        tmp = Path(tmp)
        push.STATE_DB, push.ROOT = tmp / "s.db", tmp
        folder = tmp / "android-app" / "release"
        folder.mkdir(parents=True)
        sent, ok = [], [True]
        push._deliver = lambda data: sent.append(data) or ok[0]
        push.announce_release()
        assert sent == []                                   # no release yet
        for name in ("PV-Monitor-1.1.6-8.apk", "PV-Monitor-1.1.10-10.apk", "PV-Monitor-1.1.7-9.apk", "notes.apk"):
            (folder / name).write_bytes(b"x")
        assert push.latest_release() == (10, "1.1.10")      # by version code, not by name
        ok[0] = False
        push.announce_release()                             # FCM down: not recorded
        ok[0] = True
        push.announce_release()
        push.announce_release()                             # already announced
        assert len(sent) == 2 and sent[1]["kind"] == "update" and "1.1.10" in sent[1]["body"]
        (folder / "PV-Monitor-1.2.0-11.apk").write_bytes(b"x")
        push.announce_release()
        assert len(sent) == 3 and "1.2.0" in sent[2]["body"]


if __name__ == "__main__":
    test_release()
    print("OK")
