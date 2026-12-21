#!/usr/bin/env python3
"""OpenAI-compatible mock for checking an app without a key and without costs (stdlib only).

    python3 tools/mock_openai_server.py [--port 8089] [--key SECRET] [--delay 0.05] [--log-dir DIR]
    adb reverse tcp:8089 tcp:8089      # phone -> laptop; address in the app: http://127.0.0.1:8089/v1
    adb reverse --remove tcp:8089      # afterwards

GET  /v1/models            model catalog (401 if --key is set and the Bearer key differs)
POST /v1/chat/completions  Markdown answer as an SSE stream or plain JSON.
Words in the question make the mock call the declared tools: "add" the first tool with made-up arguments, "experts"
all experts at once, "remember" the memory, "learn" a new skill, "save" an artifact, "lookup" the reference texts.
Requests of experts, of the background review and of the memory update get a short plain text.
"""
import argparse
import json
import os
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

MODELS = [
    {"id": name, "object": "model", "created": 1700000000, "owned_by": "mock"}
    for name in ("mock-mini", "mock-large", "qwen2.5-7b-instruct")
]

ANSWER = """## Mock answer

This text comes from **mock_openai_server.py**, not from a model.

1. A numbered item with `code`.
2. An item in *italics*.

> A quote to check the Markdown.
"""


def text_of(message):
    content = message.get("content") or ""
    if isinstance(content, list):
        return " ".join(part.get("text", "") for part in content if isinstance(part, dict))
    return content


def sample_value(schema):
    kind = schema.get("type", "string")
    if isinstance(kind, list):
        kind = kind[0]
    if "enum" in schema:
        return schema["enum"][0]
    return {"integer": 412, "number": 1.5, "boolean": True, "array": [], "object": {}}.get(kind, "Dune, Frank Herbert")


COMMANDS = {
    "remember": ("memory", {"target": "user", "operations": [{"action": "add", "content": "Likes science fiction (mock note)"}]}),
    "learn": ("skill_manage", {"action": "create", "name": "mock-skill", "description": "When the mock is tested.", "content": "1. Say hello.\n2. Check."}),
    "save": ("artifact_save", {"title": "Mock plan", "content": "## Plan\n\n- first step\n- second step"}),
    "lookup": ("knowledge_search", None),
}


def reply_for(request):
    """(text, tool calls)"""
    messages = request.get("messages", [])
    system = next((text_of(m) for m in messages if m.get("role") == "system"), "")
    if "long-term memory" in system:
        return "Likes science fiction (mock memory)", []
    if "You look back at a conversation" in system:
        return "done", []
    if "Another assistant asks you" in system:
        return "Mock view of the expert: nothing alarming.", []
    functions = {t["function"]["name"]: t["function"] for t in request.get("tools") or []}
    last = messages[-1] if messages else {}
    if not functions or last.get("role") != "user" or request.get("tool_choice") == "none":
        return ANSWER, []
    question = text_of(last)
    words = question.lower().split()

    def made_up(function):
        properties = function.get("parameters", {}).get("properties", {})
        return {name: sample_value(schema) for name, schema in properties.items()}

    if "experts" in words:
        return "", [(name, {"question": question}) for name in functions if name.startswith("expert_")]
    for word, (name, args) in COMMANDS.items():
        if word in words and name in functions:
            return "", [(name, args or {"query": question})]
    if "add" in words:
        first = next(iter(functions.values()))
        return "", [(first["name"], made_up(first))]
    return ANSWER, []


class Handler(BaseHTTPRequestHandler):
    options = None
    seq = 0

    def _authorized(self):
        return not self.options.key or self.headers.get("Authorization", "") == f"Bearer {self.options.key}"

    def _json(self, status, payload):
        body = json.dumps(payload, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path.rstrip("/") != "/v1/models":
            return self._json(404, {"error": {"message": "not found"}})
        if not self._authorized():
            return self._json(401, {"error": {"message": "Invalid API key (mock)"}})
        self._json(200, {"object": "list", "data": MODELS})

    def do_POST(self):
        request = json.loads(self.rfile.read(int(self.headers.get("Content-Length") or 0)) or b"{}")
        if self.path.rstrip("/") != "/v1/chat/completions":
            return self._json(404, {"error": {"message": "not found"}})
        if not self._authorized():
            return self._json(401, {"error": {"message": "Invalid API key (mock)"}})
        if self.options.log_dir:
            Handler.seq += 1
            with open(os.path.join(self.options.log_dir, f"req_{Handler.seq:03d}.json"), "w", encoding="utf-8") as f:
                json.dump(request, f, ensure_ascii=False, indent=1)
        text, wanted = reply_for(request)
        base = {"id": "mock-1", "created": int(time.time()), "model": request.get("model", "mock-mini"), "system_fingerprint": "fp_mock"}
        calls = [
            {"index": i, "id": f"call_{time.time_ns()}_{i}", "type": "function", "function": {"name": name, "arguments": json.dumps(args)}}
            for i, (name, args) in enumerate(wanted)
        ]
        finish = "tool_calls" if calls else "stop"
        if not request.get("stream"):
            message = {"role": "assistant", "content": text or None, **({"tool_calls": calls} if calls else {})}
            return self._json(200, {**base, "object": "chat.completion", "choices": [{"index": 0, "message": message, "finish_reason": finish}]})
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.end_headers()

        def send(delta, reason=None):
            event = {**base, "object": "chat.completion.chunk", "choices": [{"index": 0, "delta": delta, "finish_reason": reason}]}
            self.wfile.write(f"data: {json.dumps(event, ensure_ascii=False)}\n\n".encode())
            self.wfile.flush()

        if calls:
            send({"role": "assistant", "tool_calls": calls})
        for i in range(0, len(text), 12):
            send({"role": "assistant", "content": text[i:i + 12]})
            time.sleep(self.options.delay)
        send({}, finish)
        self.wfile.write(b"data: [DONE]\n\n")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=8089)
    parser.add_argument("--key", default=None)
    parser.add_argument("--delay", type=float, default=0.05, help="seconds between chunks (raise it to test Stop)")
    parser.add_argument("--log-dir", default=None, help="write every request body as JSON here")
    Handler.options = parser.parse_args()
    if Handler.options.log_dir:
        os.makedirs(Handler.options.log_dir, exist_ok=True)
    print(f"mock server on http://127.0.0.1:{Handler.options.port}/v1", flush=True)
    ThreadingHTTPServer(("127.0.0.1", Handler.options.port), Handler).serve_forever()


if __name__ == "__main__":
    main()
