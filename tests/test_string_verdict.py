"""Single string currents behind the MPPT alert: python tests/test_string_verdict.py"""
import os
import sys

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
from mppt_dc_analyzer import string_verdict


def test_string_verdict():
    assert string_verdict([[4.29, 4.33], [3.89, 4.09], [3.77, 4.0]]) == "both_on"   # TX2-08 MPPT 10, 29 Dec: shaded, not lost
    assert string_verdict([[0.0, 6.9], [0.05, 6.5]]) == "lost"
    assert string_verdict([[0.0, 6.9], [3.1, 6.5]]) is None                       # came back: no clear answer
    assert string_verdict([[0.0, 0.1]]) is None                                   # both at zero is not a string loss
    assert string_verdict([]) is None and string_verdict([[None, 5.0]]) is None   # no data: the MPPT rule decides


def test_map_label():
    from db.surveyed_map_helpers import _mppt_dc_status
    assert _mppt_dc_status(7.9, 13.5, 2)[0] == "red"                   # no string data: the MPPT ratio decides
    assert _mppt_dc_status(7.9, 13.5, 2, "both_on")[0] == "yellow"     # both strings produce: not a lost string
    assert _mppt_dc_status(8.6, 13.5, 2, "lost")[0] == "red"           # a dead string outside the 40-60% band


if __name__ == "__main__":
    test_string_verdict()
    test_map_label()
    print("ok")
