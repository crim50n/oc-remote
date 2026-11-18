#!/usr/bin/env python3
"""Synthetic V2-shaped read-only peer. Standard library only; loopback only.

It is NOT an OpenCode server and has no provider, filesystem, account, proxy or
model access. Run on the host; the operator supplies adb reverse separately.
"""

import argparse
import base64
import hashlib
import json
import struct
import threading
import time
import zlib
from collections import Counter
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit

FIXTURE_ID = "oc-remote-scroll-fixture-v1"
BASE_TIME = 1_763_000_000_000
DIRECTORY = "/synthetic-scroll-benchmark"
SESSION_ID = "ses_scroll_0000"
TAIL = "Benchmark tail ready"
SCENARIOS = {
    "sessions_short": (20, 12, False),
    "sessions_long": (1000, 12, False),
    "chat_short_text": (1, 12, False),
    "chat_long_text": (1, 200, False),
    "chat_short_mixed": (1, 12, True),
    "chat_long_mixed": (1, 200, True),
}


def encoded(value):
    return json.dumps(value, separators=(",", ":"), ensure_ascii=False).encode("utf-8")


def image_uri():
    """Deterministic 640x360 RGB PNG; no network image/cache variability."""
    def chunk(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(
            ">I", zlib.crc32(kind + data) & 0xFFFFFFFF)
    pixels = b"".join(
        b"\0" + bytes(v for x in range(640) for v in
                       ((x * 3 + y) % 256, (y * 2) % 256, (x + y) % 256))
        for y in range(360)
    )
    png = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 640, 360, 8, 2, 0, 0, 0))
    png += chunk(b"IDAT", zlib.compress(pixels, 9)) + chunk(b"IEND", b"")
    return "data:image/png;base64," + base64.b64encode(png).decode("ascii")


IMAGE_URI = image_uri()
MODEL = {"providerID": "fixture", "id": "controlled"}
PROJECT = {"id": "project_scroll", "canonical": DIRECTORY, "name": "Synthetic scroll"}


def dataset(scenario):
    session_count, message_count, mixed = SCENARIOS[scenario]
    sessions = [{
        "id": f"ses_scroll_{i:04d}", "title": f"Bench session {i:04d}",
        "projectID": PROJECT["id"], "location": {"directory": DIRECTORY},
        "agent": "build", "model": MODEL,
        "time": {"created": BASE_TIME - i * 1000, "updated": BASE_TIME - i * 1000},
    } for i in range(session_count)]
    messages = []
    for i in range(message_count):
        turn = i // 2
        text = f"Turn {turn:04d}. Synthetic reproducible scrolling content.\n\n"
        text += "A fixed paragraph with **bold**, `inline code`, and no external links. " * 3
        item = {"id": f"msg_scroll_{i:04d}", "type": "user" if i % 2 == 0 else "assistant",
                "agent": "build", "model": MODEL,
                "time": {"created": BASE_TIME + i * 1000, "completed": BASE_TIME + i * 1000 + 1}}
        if i % 2 == 0:
            item["text"] = text
            # User files use the production data-URI image-cache/Coil path.
            if mixed and turn % 5 == 0:
                item["files"] = [{"mime": "image/png", "name": f"fixture-{turn:04d}.png", "uri": IMAGE_URI}]
        else:
            if mixed:
                code = "\n".join(f'val value{n} = "turn-{turn:04d}-{n}"' for n in range(12))
                text += f"\n\n```kotlin\n{code}\n```\n\n- Fixed item one\n- Fixed item two"
            if i == message_count - 1:
                text += f"\n\n{TAIL}"
            item.update({"finish": "stop", "content": [{"type": "text", "text": text}]})
        messages.append(item)
    digest = hashlib.sha256(encoded({"sessions": sessions, "messages": messages})).hexdigest()
    return sessions, messages, digest


def page(items, query):
    """Bounded newest-first page, matching the client's opaque next-cursor usage."""
    limit = int(query.get("limit", ["100"])[0])
    offset = int(query.get("cursor", ["0"])[0])
    if not 1 <= limit <= 200 or not 0 <= offset <= len(items):
        raise ValueError("Invalid fixture pagination")
    result = {"data": items[offset:offset + limit]}
    if offset + limit < len(items):
        result["cursor"] = {"next": str(offset + limit)}
    return result


class Fixture:
    def __init__(self):
        self.condition = threading.Condition()
        self.generation = 0
        self.reset("sessions_short")

    def reset(self, scenario):
        sessions, messages, digest = dataset(scenario)
        with self.condition:
            self.generation += 1
            self.scenario = scenario
            self.sessions, self.messages, self.digest = sessions, messages, digest
            self.requests = Counter()
            self.session_ids_served = set()
            self.message_ids_served = set()
            self.subscribers = 0
            self.events = []
            self.streaming = False
            self.delta_count = 0
            self.unknown = Counter()
            self.condition.notify_all()

    def status(self):
        with self.condition:
            return {"fixture": FIXTURE_ID, "scenario": self.scenario, "sha256": self.digest,
                    "sessions": len(self.sessions), "messages": len(self.messages),
                    "sessionsDelivered": len(self.session_ids_served),
                    "historyDelivered": len(self.message_ids_served), "subscribers": self.subscribers,
                    "deltaCount": self.delta_count, "streaming": self.streaming, "unknown": dict(self.unknown),
                    "requests": dict(self.requests)}

    def read(self, path, query):
        with self.condition:
            self.requests[path] += 1
            if path == "/api/info":
                return {"version": "2.2.5", "capabilities": {"persistentPty": False}}
            if path == "/api/project":
                return [PROJECT]
            if path == "/api/location":
                return {"directory": DIRECTORY, "home": DIRECTORY, "project": PROJECT}
            if path == "/api/session":
                if query.get("parentID", ["null"])[0] != "null":
                    return {"data": []}
                result = page(self.sessions, query)
                self.session_ids_served.update(item["id"] for item in result["data"])
                return result
            if path == "/api/session/active":
                return {"data": {SESSION_ID: {"type": "running"}} if self.streaming else {}}
            if path == f"/api/session/{SESSION_ID}":
                return {"data": self.sessions[0]}
            if path == f"/api/session/{SESSION_ID}/message":
                # V2 serves descending pages; production adapter restores chronological order.
                result = page(list(reversed(self.messages)), query)
                self.message_ids_served.update(item["id"] for item in result["data"])
                return result
            if path == "/api/provider":
                return {"data": [{"id": "fixture", "name": "Synthetic only", "activation": "enabled"}]}
            if path == "/api/model":
                return {"data": [{"id": "controlled", "providerID": "fixture", "name": "No model calls",
                                  "enabled": True, "type": "chat",
                                  "limit": {"context": 8192, "output": 1024}}]}
            if path == "/api/model/default":
                return {"data": MODEL}
            if path == "/api/agent":
                return {"data": [{"id": "build", "mode": "primary"}]}
            if path == "/api/config":
                return []
            if path in ("/api/command", "/api/form", "/api/permission/request",
                        f"/api/session/{SESSION_ID}/inbox"):
                return {"data": []}
            self.unknown[path] += 1
            return None

    def event(self, kind, data):
        self.events.append(encoded({
            "id": f"evt_scroll_{len(self.events):04d}", "type": kind,
            "created": BASE_TIME + 300_000 + len(self.events),
            "location": {"directory": DIRECTORY}, "data": data,
        }))
        self.condition.notify_all()

    def start_stream(self):
        with self.condition:
            if self.streaming or self.subscribers != 1:
                raise ValueError("Expected one ready SSE connection, no running stream")
            self.streaming = True
            generation = self.generation
            data = {"sessionID": SESSION_ID, "assistantMessageID": "msg_scroll_stream", "ordinal": 0}
            self.event("session.execution.started", {"sessionID": SESSION_ID})
            self.event("session.step.started", {**data, "agent": "build", "model": MODEL})
            self.event("session.text.started", data)

        def emit():
            # Bounded 12-second, 10 Hz replay. No provider/token randomness.
            start = time.monotonic()
            for index in range(120):
                deadline = start + index * 0.1
                with self.condition:
                    while generation == self.generation and self.streaming and time.monotonic() < deadline:
                        self.condition.wait(deadline - time.monotonic())
                    if generation != self.generation or not self.streaming:
                        return
                    self.event("session.text.delta", {**data, "delta": f" stream-{index:03d}"})
                    self.delta_count += 1
            self.stop_stream(generation)

        threading.Thread(target=emit, name="bounded-scroll-stream", daemon=True).start()

    def stop_stream(self, generation=None):
        with self.condition:
            if generation is not None and generation != self.generation:
                return
            if self.streaming:
                data = {"sessionID": SESSION_ID, "assistantMessageID": "msg_scroll_stream", "ordinal": 0}
                text = "".join(f" stream-{i:03d}" for i in range(self.delta_count))
                self.event("session.text.ended", {**data, "text": text})
                self.event("session.step.ended", {**data, "finish": "stop", "cost": 0, "tokens": {}})
                self.event("session.execution.succeeded", {"sessionID": SESSION_ID})
                self.streaming = False
                self.condition.notify_all()


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def json_response(self, status, value):
        body = encoded(value)
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(body)
        self.close_connection = True

    def do_GET(self):
        uri = urlsplit(self.path)
        fixture = self.server.fixture
        if uri.path == "/__benchmark/status":
            self.json_response(200, fixture.status())
        elif uri.path == "/api/event":
            self.sse(fixture)
        else:
            try:
                value = fixture.read(uri.path, parse_qs(uri.query))
                self.json_response(404 if value is None else 200,
                                   {"error": "Unsupported synthetic route"} if value is None else value)
            except (ValueError, KeyError):
                self.json_response(400, {"error": "Invalid synthetic request"})

    def do_POST(self):
        # Controls belong only to this synthetic peer, not to production app code.
        uri = urlsplit(self.path)
        query = parse_qs(uri.query)
        fixture = self.server.fixture
        try:
            if uri.path == "/__benchmark/reset":
                fixture.reset(query["scenario"][0])
            elif uri.path == "/__benchmark/start":
                fixture.start_stream()
            elif uri.path == "/__benchmark/stop":
                fixture.stop_stream()
            else:
                self.deny_mutation()
                return
            self.json_response(200, fixture.status())
        except (ValueError, KeyError):
            self.json_response(400, {"error": "Invalid fixture control/state"})

    def deny_mutation(self):
        with self.server.fixture.condition:
            self.server.fixture.unknown[f"{self.command} {urlsplit(self.path).path}"] += 1
        self.json_response(405, {"error": "Production mutations are forbidden"})

    do_PUT = deny_mutation
    do_PATCH = deny_mutation
    do_DELETE = deny_mutation

    def sse(self, fixture):
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Connection", "close")
        self.end_headers()
        self.close_connection = True
        with fixture.condition:
            generation = fixture.generation
            fixture.subscribers += 1
            cursor = len(fixture.events)
        try:
            self.wfile.write(b": synthetic-ready\n\n")
            self.wfile.flush()
            while True:
                with fixture.condition:
                    fixture.condition.wait_for(
                        lambda: fixture.generation != generation or cursor < len(fixture.events), timeout=1)
                    if generation != fixture.generation:
                        return
                    pending = fixture.events[cursor:]
                    cursor = len(fixture.events)
                for event in pending:
                    self.wfile.write(b"data: " + event + b"\n\n")
                if not pending:
                    self.wfile.write(b": keepalive\n\n")
                self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError):
            pass
        finally:
            with fixture.condition:
                if generation == fixture.generation:
                    fixture.subscribers -= 1

    def log_message(self, *args):
        pass  # Retained bounded counters, not per-request log/timing noise.


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=18765)
    args = parser.parse_args()
    server = ThreadingHTTPServer(("127.0.0.1", args.port), Handler)
    server.daemon_threads = True
    server.fixture = Fixture()
    print(f"{FIXTURE_ID}: http://127.0.0.1:{args.port}; synthetic data only", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
