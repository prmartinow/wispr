"""One in-memory timer per Phonic conversation."""

from math import ceil
from time import monotonic

MAX_SECONDS = 86_400
ACTIONS = ("start", "extend", "read", "cancel")

# https://docs.phonic.ai/docs/build/tools/websocket_tools
TOOL = {
    "type": "custom_websocket",
    "execution_mode": "sync",
    "can_run_during_user_speech": False,
    "tool_call_output_timeout_ms": 5000,
    "tool_schema": {
        "type": "function",
        "function": {
            "name": "timer",
            "description": "Control the one countdown for this call. Cancel before replacing it.",
            "parameters": {
                "type": "object",
                "properties": {
                    "action": {"type": "string", "enum": list(ACTIONS)},
                    "seconds": {
                        "type": "integer",
                        "description": "Whole seconds to start or add. Use 0 for read and cancel.",
                        "minimum": 0,
                        "maximum": MAX_SECONDS,
                    },
                },
                "required": ["action", "seconds"],
                "additionalProperties": False,
            },
            "strict": True,
        },
    },
}


class Timer:
    def __init__(self, clock=monotonic):
        self._clock = clock
        self._deadline: float | None = None
        self._results: dict[str, dict] = {}

    def remaining(self) -> int | None:
        if self._deadline is not None:
            seconds = ceil(self._deadline - self._clock())
            if seconds > 0:
                return seconds
        return None

    def handle(self, event: dict) -> dict:
        """Execute only complete tool calls. Replay the original result on retry."""
        call_id = event.get("tool_call_id")
        if not isinstance(call_id, str) or not call_id.strip():
            call_id = ""
        valid = (
            bool(call_id)
            and event.get("type") == "tool_call"
            and event.get("tool_name") == "timer"
            and event.get("is_final", True) is True
            and event.get("final", True) is True
        )
        if valid and call_id in self._results:
            return self._results[call_id]

        error = self._apply(event.get("parameters")) if valid else "Expected a final timer call with an ID."
        output = {"ok": error is None, "remaining_seconds": self.remaining()}
        if error:
            output["error"] = error
        response = {"type": "tool_call_output", "tool_call_id": call_id, "output": output}
        if valid:
            self._results[call_id] = response
        return response

    def _apply(self, params: object) -> str | None:
        if not isinstance(params, dict) or set(params) != {"action", "seconds"}:
            return "Provide action and seconds only."
        action, seconds = params["action"], params["seconds"]
        if action not in ACTIONS or type(seconds) is not int:
            return "Expected a supported action and whole seconds."
        if action in ("read", "cancel"):
            if seconds != 0:
                return "Use zero seconds to read or cancel."
            if action == "cancel":
                self._deadline = None
            return None

        if not 1 <= seconds <= MAX_SECONDS:
            return f"Duration must be between 1 and {MAX_SECONDS} seconds."
        now = self._clock()
        if action == "start":
            if self._deadline is not None and self._deadline > now:
                return "A timer is already running."
            self._deadline = now + seconds
        elif self._deadline is None or self._deadline <= now:
            return "There is no running timer to extend."
        elif self._deadline + seconds > now + MAX_SECONDS:
            return "The extended timer would exceed 24 hours."
        else:
            self._deadline += seconds
        return None
