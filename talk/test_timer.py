import unittest

if __package__:
    from .timer import MAX_SECONDS, TOOL, Timer
else:
    from timer import MAX_SECONDS, TOOL, Timer


def call(action, seconds=0, call_id="1"):
    return {
        "type": "tool_call",
        "tool_call_id": call_id,
        "tool_name": "timer",
        "parameters": {"action": action, "seconds": seconds},
    }


class TimerTests(unittest.TestCase):
    def setUp(self):
        self.now = 12.0
        self.timer = Timer(lambda: self.now)

    def test_wire_format_and_deadline(self):
        self.assertEqual(TOOL["type"], "custom_websocket")
        self.assertEqual(TOOL["tool_schema"]["function"]["name"], "timer")
        self.assertIsNone(self.timer.remaining())
        self.assertEqual(self.timer.handle(call("start", 10)), {
            "type": "tool_call_output", "tool_call_id": "1",
            "output": {"ok": True, "remaining_seconds": 10},
        })
        self.now += 3.75
        self.assertEqual(self.timer.handle(call("read", 0, "2"))["output"]["remaining_seconds"], 7)
        self.timer.handle(call("extend", 60, "3"))
        self.assertEqual(self.timer.remaining(), 67)
        self.now += 66.25
        self.assertIsNone(self.timer.remaining())
        self.assertFalse(self.timer.handle(call("extend", 30, "4"))["output"]["ok"])
        self.assertTrue(self.timer.handle(call("start", 1, "5"))["output"]["ok"])

    def test_retries_and_session_isolation(self):
        self.timer.handle(call("start", 30))
        event = call("extend", 15, "2")
        result = self.timer.handle(event)
        self.now += 5
        self.assertEqual(self.timer.handle(event), result)
        self.assertEqual(self.timer.remaining(), 40)
        self.assertIsNone(Timer().remaining())
        self.timer.handle(call("cancel", 0, "3"))
        self.timer.handle(call("start", 30))
        self.assertIsNone(self.timer.remaining())

    def test_reject_invalid_events_without_consuming_final_call(self):
        event = call("start", 10)
        for override in ({"type": "transcript"}, {"tool_name": "other"}, {"tool_call_id": []},
                         {"tool_call_id": ""}, {"final": False}, {"is_final": False}):
            with self.subTest(override=override):
                self.assertFalse(self.timer.handle(event | override)["output"]["ok"])
                self.assertIsNone(self.timer.remaining())
        self.assertTrue(self.timer.handle(event)["output"]["ok"])

    def test_invalid_args_do_not_change_timer(self):
        self.timer.handle(call("start", MAX_SECONDS))
        invalid = [None, [], {}, {"action": "cancel", "seconds": 0, "extra": 0}]
        invalid += [{"action": a, "seconds": s} for a, s in (
            ("other", 0), ("extend", True), ("extend", 1.5), ("extend", "5"),
            ("extend", -1), ("extend", 0), ("extend", 1), ("start", 10),
            ("cancel", 1), ("read", -1),
        )]
        for i, params in enumerate(invalid):
            with self.subTest(params=params):
                event = call("read", 0, f"invalid-{i}") | {"parameters": params}
                self.assertFalse(self.timer.handle(event)["output"]["ok"])
                self.assertEqual(self.timer.remaining(), MAX_SECONDS)

    def test_start_bounds(self):
        for i, seconds in enumerate((True, 1.2, 0, -1, MAX_SECONDS + 1)):
            self.assertFalse(self.timer.handle(call("start", seconds, str(i)))["output"]["ok"])
            self.assertIsNone(self.timer.remaining())
