#!/usr/bin/env python3
"""A fake Kindle that speaks the PageTurner UDP protocol.

The app normally talks to KOReader's `pageturn.koplugin` over plain-text UDP on
port 9099. That plugin needs a jailbroken Kindle and a book open, which makes
the read-along screens impossible to exercise in an emulator. This responder
answers the same commands from a script, so the app can be driven with no
hardware.

It is deliberately stdlib-only: the emulator container has Python 3 and no
package manager, and a test helper is not worth a dependency.

Script format
-------------

Tab-separated pages, one per step, in this order::

    # page<TAB>pages<TAB>text
    1       10      The first page on screen.
    2       10      The second page on screen.

Blank lines and ``#`` comments are ignored. The page number is what ``status``
reports; the text is what ``text`` reports. They are separate on purpose: drift
is a page whose text belongs to another page, including consecutive steps with
the *same* page number and different text. The second case is how the periodic
re-anchor is tested, because the app's page poll sees no page turn at all.

Commands
--------

``ping``, ``next``, ``prev``, ``ok``, ``status``, ``text``, ``ls [path]``,
``listen <port>``, ``diag``, ``help``. ``ls`` answers with the files given by
``--document`` (repeatable) as the plugin's ``{name,file}`` array. ``next`` and
``prev`` move through the script;
``--auto-advance-ms`` also moves it on a timer, which simulates a reader turning
pages on the device. The script
does not wrap: at the end the last page stays up.

``status`` carries the heartbeat fields too: ``title``, ``charging``, ``screen``
and ``version``. ``screen`` is ``"awake"`` or ``"sleeping"``. This mock keeps
answering while it reports sleeping, because it models the window between the
screensaver appearing and the Kindle actually suspending; a truly suspended
Kindle is silent and is modelled with ``drop status`` instead.

``goto <step>``, ``drop <command>|none``, ``sleep``, ``wake`` and
``battery <n>`` are test controls, not part of the device protocol. ``goto``
jumps to a script step, which lets a host inject a text drift while the reported
page number stays the same; that is how the periodic re-anchor is exercised
without waiting for a page turn. ``drop`` stops answering one command while the
others keep working, which is how a sleeping Kindle looks to a single request.
``sleep``/``wake`` flip the reported screen state, and ``battery <n>`` changes
the reported percentage, so the heartbeat can be driven without hardware.

Auth
----

``--key HEX`` pairs the mock with a 32-byte key. It then verifies the same
``pt1 <counter> <mac> <command>`` envelope as the plugin, rejects a wrong MAC
with ``error: auth failed`` and a reused counter with ``error: auth replay``.
``--strict`` also refuses unsigned commands; without it they are logged and
honoured, matching the plugin's rollout mode. Pairing itself is accepted while
the mock has no key:

    python3 ops/app-dev/mock_kindle.py --demo-drift --key 000102...1f

``--send COMMAND`` sends one datagram and prints the reply. With ``--key`` it is
signed, and ``--counter`` is the value to sign, so the same command can be sent
twice to demonstrate replay rejection:

    python3 ops/app-dev/mock_kindle.py --send next --counter 1 --key 000102...1f
    python3 ops/app-dev/mock_kindle.py --send next --counter 1 --key 000102...1f

Examples
--------

Run the built-in drift fixture and write the files the app needs::

    python3 ops/app-dev/mock_kindle.py --write-fixtures /tmp/reanchor
    python3 ops/app-dev/mock_kindle.py --demo-drift --port 9099

Answer a scripted file::

    python3 ops/app-dev/mock_kindle.py --script /tmp/reanchor/script.tsv \\
        --book /mnt/us/documents/Calibre/readalong-drift.epub \\
        --auto-advance-ms 8000 --transcript /tmp/mock-kindle.log

Features 6 (heartbeat) and 9 (UDP auth) are expected to reuse the responder:
heartbeat needs ``ping``/``status`` while the device is idle, and auth needs to
inspect or reject a datagram before it is handled. Both fit the command table
below, so extend it rather than forking this file.
"""

import argparse
import hashlib
import hmac
import json
import os
import socket
import sys
import threading
import time
import wave

DEFAULT_PORT = 9099
DEFAULT_BOOK = "/mnt/us/documents/Calibre/readalong-drift.epub"
DEFAULT_DOCUMENTS = "/mnt/us/documents/Calibre"
DEMO_SENTENCES_PER_PAGE = 3
DEMO_PAGES = 10
DEMO_UNIT_SECONDS = 2.0
DEMO_SAMPLE_RATE = 8000

AUTH_PREFIX = "pt1"
AUTH_WINDOW = 64


class Step:
    """One scripted page: what status reports and what text returns."""

    __slots__ = ("page", "pages", "text")

    def __init__(self, page, pages, text):
        self.page = page
        self.pages = pages
        self.text = text


def auth_envelope(key, counter, payload):
    """The exact datagram the app sends for one authenticated request."""
    body = f"{AUTH_PREFIX}\n{counter}\n{payload}".encode("utf-8")
    mac = hmac.new(key, body, hashlib.sha256).hexdigest()
    return f"{AUTH_PREFIX} {counter} {mac} {payload}"


def parse_envelope(raw):
    """Returns (envelope, None), (None, 'malformed') or (None, None).

    The plugin takes the same three-way decision: a packet that claims to be
    pt1 but does not parse never falls back to being a plain command.
    """
    if not raw.startswith(AUTH_PREFIX):
        return None, None
    if not raw.startswith(AUTH_PREFIX + " "):
        return None, "malformed"
    parts = raw.split(" ", 3)
    if len(parts) != 4 or not parts[1].isdigit() or len(parts[2]) != 64:
        return None, "malformed"
    try:
        bytes.fromhex(parts[2])
    except ValueError:
        return None, "malformed"
    counter = int(parts[1])
    if counter < 1 or counter >= 2 ** 53:
        return None, "malformed"
    return {"counter": counter, "mac": parts[2].lower(), "payload": parts[3]}, None


def parse_script(path):
    steps = []
    with open(path, "r", encoding="utf-8") as handle:
        for number, raw in enumerate(handle, 1):
            line = raw.rstrip("\n")
            if not line.strip() or line.lstrip().startswith("#"):
                continue
            parts = line.split("\t", 2)
            if len(parts) < 3:
                raise ValueError(f"{path}:{number}: expected page<TAB>pages<TAB>text")
            try:
                page = int(parts[0])
                pages = int(parts[1])
            except ValueError as exc:
                raise ValueError(f"{path}:{number}: {exc}") from exc
            steps.append(Step(page, pages, parts[2]))
    if not steps:
        raise ValueError(f"{path}: no pages")
    return steps


def demo_sentence(page, index):
    """A unique, human-readable sentence for the built-in fixture."""
    return (f"Page {page} sentence {index} belongs to this page and to no other "
            f"page in the demonstration book.")


def demo_steps():
    """
    A ten-page book with three kinds of page.

    Steps 3 and 6 keep the same page number as their predecessor while serving
    another page's text. That is a mismatch the page-number poll cannot see, so
    only the windowed re-anchor can correct it.
    """
    # page -> served text page, or a driver tuple (page, source page).
    script = [
        (1, 1), (2, 2), (3, 3),
        (3, 5),                  # same page number, text two pages ahead
        (4, 4), (5, 5), (6, 6),
        (6, 3),                  # same page number, text three pages behind
        (7, 7), (8, 8), (9, 9), (10, 10),
    ]
    steps = []
    for page, source in script:
        text = " ".join(demo_sentence(source, i) for i in range(DEMO_SENTENCES_PER_PAGE))
        steps.append(Step(page, DEMO_PAGES, text))
    return steps


def demo_alignment():
    """The alignment.json the app needs, built from the same sentences."""
    units = []
    index = 0
    start = 0.0
    for page in range(1, DEMO_PAGES + 1):
        for sentence in range(DEMO_SENTENCES_PER_PAGE):
            units.append({
                "index": index,
                # The production alignment carries both coordinates; the
                # fixture mirrors them so a paragraph snap can be exercised.
                "chapter": 0,
                "paragraph": page - 1,
                "text": demo_sentence(page, sentence),
                "start": round(start, 3),
                "end": round(start + DEMO_UNIT_SECONDS, 3),
            })
            index += 1
            start += DEMO_UNIT_SECONDS
    return {
        "schema": 1,
        "book": {"title": "Read-along drift test", "language": "en"},
        "audio": {"file": "audio.wav"},
        "units": units,
    }


def write_demo_audio(path, alignment):
    """A silent WAV long enough for every unit. The app only needs a player."""
    total = alignment["units"][-1]["end"] if alignment["units"] else 1.0
    frames = int(total * DEMO_SAMPLE_RATE)
    with wave.open(path, "wb") as audio:
        audio.setnchannels(1)
        audio.setsampwidth(2)
        audio.setframerate(DEMO_SAMPLE_RATE)
        audio.writeframes(b"\x00\x00" * frames)


def write_fixtures(directory):
    os.makedirs(directory, exist_ok=True)
    script = os.path.join(directory, "script.tsv")
    alignment_path = os.path.join(directory, "alignment.json")
    audio_path = os.path.join(directory, "audio.wav")

    with open(script, "w", encoding="utf-8") as handle:
        handle.write("# page\tpages\ttext\n")
        for step in demo_steps():
            handle.write(f"{step.page}\t{step.pages}\t{step.text}\n")

    alignment = demo_alignment()
    with open(alignment_path, "w", encoding="utf-8") as handle:
        json.dump(alignment, handle, ensure_ascii=False, indent=2)
        handle.write("\n")
    write_demo_audio(audio_path, alignment)

    print(f"script:    {script}")
    print(f"alignment: {alignment_path}")
    print(f"audio:     {audio_path}")
    print(f"book:      {DEFAULT_BOOK}")


class MockKindle:
    def __init__(self, steps, book, battery, light, title, version,
                 charging=False, screen="awake", transcript=None,
                 key=None, strict=False, documents=None):
        self.steps = steps
        self.book = book
        self.documents = list(documents or [])
        self.battery = battery
        self.light = light
        self.title = title
        self.version = version
        self.charging = charging
        self.screen = screen
        self.index = 0
        self.lock = threading.Lock()
        self.transcript = transcript
        self.ended = False
        self.dropped = set()
        self.key = bytes.fromhex(key) if key else None
        self.strict = strict
        # host -> {"highest": int, "seen": set()}
        self.counters = {}
        # Selection jump direction: the app's listener and the counter this
        # mock signs its pushes with.
        self.seek_target = None
        self.seek_text = None
        self.push_counter = 0
        self.push_sender = None
        self.last_host = "client"

    def describe(self, request):
        envelope, _ = parse_envelope(request)
        if envelope:
            return f"pt1 {envelope['counter']} {envelope['payload']}"
        return request

    def accept_counter(self, host, counter):
        state = self.counters.setdefault(host, {"highest": 0, "seen": set()})
        if counter > state["highest"]:
            state["highest"] = counter
            state["seen"].add(counter)
            cutoff = counter - AUTH_WINDOW
            state["seen"] = {value for value in state["seen"] if value > cutoff}
            return True
        if counter <= state["highest"] - AUTH_WINDOW:
            return False
        if counter in state["seen"]:
            return False
        state["seen"].add(counter)
        return True

    def authenticate(self, command, host):
        """Returns (payload, None), (None, reply), and whether it was signed."""
        envelope, malformed = parse_envelope(command)
        if envelope:
            if self.key is None:
                return None, "error: not paired", True
            body = f"{AUTH_PREFIX}\n{envelope['counter']}\n{envelope['payload']}"
            expected = hmac.new(self.key, body.encode("utf-8"),
                                hashlib.sha256).hexdigest()
            if not hmac.compare_digest(expected, envelope["mac"]):
                return None, "error: auth failed", True
            if not self.accept_counter(host, envelope["counter"]):
                return None, "error: auth replay", True
            return envelope["payload"], None, True
        if malformed:
            return None, "error: auth malformed", True
        if self.key is not None:
            if self.strict:
                return None, "error: auth required", False
            print(f"unsigned command honoured (strict off) from {host}",
                  flush=True)
        return command, None, False

    def current(self):
        return self.steps[self.index]

    def advance(self, delta):
        with self.lock:
            moved = self.index
            self.index = max(0, min(len(self.steps) - 1, self.index + delta))
            if self.index == len(self.steps) - 1 and moved != self.index:
                self.ended = True
            return self.current()

    def status_json(self):
        with self.lock:
            step = self.current()
            percent = int(round(100.0 * step.page / step.pages)) if step.pages else 0
            return json.dumps({
                "in_book": True,
                "book": self.book,
                "title": self.title,
                "page": step.page,
                "pages": step.pages,
                "percent": percent,
                "battery": self.battery,
                "charging": self.charging,
                "light": self.light,
                "screen": self.screen,
                "version": self.version,
            }, separators=(",", ":"))

    def text_json(self):
        with self.lock:
            step = self.current()
            # The plugin replaces control characters with spaces so the reply
            # stays single-line JSON; mirror that here.
            text = "".join(" " if ord(char) < 32 else char for char in step.text)
            return json.dumps({
                "page": step.page,
                "pages": step.pages,
                "chars": len(text),
                "pos0": "/body/DocFragment[1]/body/p[1]/text().0",
                "pos1": "/body/DocFragment[1]/body/p[1]/text().1",
                "text": text,
            }, ensure_ascii=False, separators=(",", ":"))

    def documents_json(self, root):
        """The plugin's `ls` reply: JSON, basename plus full path.

        Entries are filtered to the requested root so a test can distinguish
        files in Calibre/ from anything else. The real plugin walks the
        filesystem and caps the list; a short list here is enough.
        """
        prefix = root.rstrip("/") + "/"
        books = [
            {"name": path.rsplit("/", 1)[-1], "file": path}
            for path in self.documents
            if path == root or path.startswith(prefix)
        ]
        return json.dumps(books, ensure_ascii=False, separators=(",", ":"))

    def command(self, raw, host="client"):
        self.last_host = host
        command = raw.strip()
        if not command:
            return "error: empty command"
        if command.split(None, 1)[0] == "pair":
            pieces = command.split()
            key = None
            if len(pieces) == 3 and pieces[1] == AUTH_PREFIX and len(pieces[2]) == 64:
                try:
                    key = bytes.fromhex(pieces[2])
                except ValueError:
                    key = None
            if key is None:
                return "error: pairing needs 64 hex characters"
            if self.key is not None:
                print(f"pairing refused: already paired (from {host})", flush=True)
                return "error: already paired"
            self.key = key
            self.counters.clear()
            print(f"paired with {host} key {pieces[2][:8]}...", flush=True)
            return "ok: paired"

        payload, reply, signed = self.authenticate(command, host)
        if payload is None:
            print(f"auth rejected from {host}: {reply}", flush=True)
            return reply
        return self.dispatch(payload)

    def dispatch(self, raw):
        command = raw.strip()
        if not command:
            return "error: empty command"
        name = command.split(None, 1)[0]

        if name in self.dropped:
            # A test can make one command hang while the rest still answers,
            # which is how a sleeping Kindle looks to a single request.
            return None

        if name == "ping":
            return "pong"
        if name == "next":
            self.advance(1)
            return "ok"
        if name == "prev":
            self.advance(-1)
            return "ok"
        if name == "ok":
            return "ok"
        if name == "status":
            return self.status_json()
        if name == "text":
            return self.text_json()
        if name == "listen":
            # The app advertises its selection listener. The IP is the sender's,
            # exactly as the plugin records it; only the port comes from here.
            parts = command.split(None, 1)
            if len(parts) < 2 or not parts[1].strip().isdigit():
                return "error: listen needs a port"
            port = int(parts[1].strip())
            if not 1 <= port <= 65535:
                return "error: listen needs a port"
            self.seek_target = (self.last_host, port)
            print(f"selection listener registered at {self.last_host}:{port}",
                  flush=True)
            return "ok: listening"
        if name == "pushseek":
            # Test control: the push the device sends when the reader taps
            # "Start audiobook here". Also fired on a timer by --push-seek-after.
            parts = command.split(None, 1)
            text = parts[1].strip() if len(parts) > 1 else None
            return self.push_seek(text)
        if name == "sleep":
            # Test control: report the screensaver state without going silent.
            # A real Kindle answers like this for the few seconds before it
            # suspends; after that the listener is suspended too.
            with self.lock:
                self.screen = "sleeping"
            return "ok: sleeping"
        if name == "wake":
            # Test control: the screensaver is gone, so page turns can resume.
            with self.lock:
                self.screen = "awake"
            return "ok: awake"
        if name == "battery":
            # Test control: set the reported percentage, e.g. for a low-battery
            # scenario. It does not affect playback in this responder.
            parts = command.split(None, 1)
            if len(parts) < 2:
                return "error: battery needs a percentage"
            try:
                level = int(parts[1])
            except ValueError:
                return "error: battery needs a number"
            if not 0 <= level <= 100:
                return "error: battery must be 0..100"
            with self.lock:
                self.battery = level
            return f"ok: battery {level}"
        if name == "goto":
            # Test control, not part of the device protocol: jump to a script
            # step so a host can inject a drift while the page number stays
            # the same. The app never sends this.
            parts = command.split(None, 1)
            if len(parts) < 2:
                return "error: goto needs a step index"
            try:
                target = int(parts[1])
            except ValueError:
                return "error: goto needs a number"
            with self.lock:
                self.index = max(0, min(len(self.steps) - 1, target))
                return f"ok: step {self.index} page {self.current().page}"
        if name == "drop":
            # Test control: drop a command (simulate a hung kindle), or clear.
            parts = command.split(None, 1)
            if len(parts) < 2:
                return "error: drop needs a command or none"
            target = parts[1].strip()
            with self.lock:
                if target == "none":
                    self.dropped.clear()
                else:
                    self.dropped.add(target)
                return "ok: dropping " + (",".join(sorted(self.dropped)) or "none")
        if name == "ls":
            parts = command.split(None, 1)
            root = parts[1].strip() if len(parts) > 1 and parts[1].strip() else DEFAULT_DOCUMENTS
            if root != "/mnt/us" and not root.startswith("/mnt/us/"):
                return "error: path outside /mnt/us"
            return self.documents_json(root)
        if name == "diag":
            # The heartbeat feature will ask for this shape; returning the
            # same keys now means one mock serves both features.
            return json.dumps({
                "input_hook": True,
                "charging": False,
                "can_suspend": True,
                "suspend_timeout": 900,
                "pause_auto_suspend": False,
                "keepalive": 0,
                "input_subscribers": 1,
            }, separators=(",", ":"))
        if name == "help":
            return "ping next prev ok status text ls [path] listen <port> diag help"
        return f"error: unknown command {name}"

    def push_seek(self, text=None):
        """One selection jump to the registered listener, signed when paired."""
        target = self.seek_target
        if not target:
            return "error: no listener; send listen <port> first"
        if self.push_sender is None:
            return "error: no socket to push with"
        page = json.loads(self.text_json())
        payload = json.dumps({
            "page": page["page"],
            "pos0": page["pos0"],
            "pos1": page["pos1"],
            "text": text or self.seek_text or demo_sentence(7, 1),
        }, ensure_ascii=False, separators=(",", ":"))
        wire = f"seek {payload}"
        if self.key is not None:
            self.push_counter += 1
            wire = auth_envelope(self.key, self.push_counter, wire)
        self.push_sender(target[0], target[1], wire)
        print(f"seek push -> {target[0]}:{target[1]} "
              f"({'signed' if self.key else 'plain'}) {payload[:100]}", flush=True)
        return f"ok: pushed to {target[0]}:{target[1]}"

    def append_transcript(self, request, reply):
        if not self.transcript:
            return
        stamp = time.strftime("%Y-%m-%dT%H:%M:%S", time.localtime())
        with open(self.transcript, "a", encoding="utf-8") as handle:
            handle.write(f"{stamp}\t{request}\t{reply}\n")


def push_after_registration(kindle, delay_ms):
    """Waits for the app's listen, then pushes one selection jump."""
    deadline = time.time() + 120
    while kindle.seek_target is None and time.time() < deadline:
        time.sleep(0.05)
    if kindle.seek_target is None:
        print("seek push: no listener registered; giving up", flush=True)
        return
    time.sleep(delay_ms / 1000.0)
    kindle.push_seek()


def auto_advance(kindle, interval_ms):
    interval = interval_ms / 1000.0
    while True:
        time.sleep(interval)
        before = kindle.index
        kindle.advance(1)
        if kindle.index != before:
            step = kindle.current()
            print(f"auto-advance: step {kindle.index} page {step.page} "
                  f"({len(step.text)} chars)", flush=True)
        elif kindle.ended:
            # Nothing left to show; leaving the last page up is closer to a
            # reader who stopped turning than wrapping to page one.
            return


def serve(args):
    if args.demo_drift:
        steps = demo_steps()
    else:
        if not args.script:
            raise SystemExit("either --script or --demo-drift is required")
        steps = parse_script(args.script)

    kindle = MockKindle(steps, book=args.book, battery=args.battery,
                        light=args.light, title=args.title,
                        version=args.version, charging=args.charging,
                        screen=args.screen, transcript=args.transcript,
                        key=args.key, strict=args.strict,
                        documents=[
                            value if value.startswith("/")
                            else f"{DEFAULT_DOCUMENTS}/{value}"
                            for value in (args.document or [])
                        ])

    if args.auto_advance_ms > 0:
        thread = threading.Thread(target=auto_advance,
                                  args=(kindle, args.auto_advance_ms),
                                  daemon=True)
        thread.start()

    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.bind((args.bind, args.port))
    print(f"mock kindle listening on {args.bind}:{args.port} "
          f"({len(steps)} scripted pages)", flush=True)

    kindle.push_sender = lambda host, port, wire: sock.sendto(
        wire.encode("utf-8"), (host, port))
    kindle.seek_text = args.push_seek_text
    if args.push_seek_after_ms > 0:
        thread = threading.Thread(target=push_after_registration,
                                  args=(kindle, args.push_seek_after_ms),
                                  daemon=True)
        thread.start()

    try:
        while True:
            data, address = sock.recvfrom(65535)
            request = data.decode("utf-8", "replace")
            reply = kindle.command(request, address[0])
            if reply is None:
                if not args.quiet:
                    print(f"{address[0]}:{address[1]}  "
                          f"{kindle.describe(request.strip())!r} -> (dropped)",
                          flush=True)
                kindle.append_transcript(request.strip(), "<dropped>")
                continue
            if not args.quiet:
                print(f"{address[0]}:{address[1]}  "
                      f"{kindle.describe(request.strip())!r} -> {reply[:120]!r}",
                      flush=True)
            kindle.append_transcript(request.strip(), reply)
            sock.sendto(reply.encode("utf-8"), address)
    except KeyboardInterrupt:
        print("\nstopped", flush=True)
    finally:
        sock.close()


def send_once(args):
    """Send one datagram, signed when --key is given, and print the reply."""
    key = bytes.fromhex(args.key) if args.key else None
    wire = auth_envelope(key, args.counter, args.send) if key else args.send
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.settimeout(args.timeout)
    try:
        sock.sendto(wire.encode("utf-8"), (args.host, args.port))
        data, _ = sock.recvfrom(65535)
        print(f"sent: {args.send!r} counter={args.counter} "
              f"key={'set' if key else 'none'}")
        print(f"reply: {data.decode('utf-8', 'replace').strip()}")
    except socket.timeout:
        print(f"sent: {args.send!r} counter={args.counter} "
              f"key={'set' if key else 'none'}")
        print("reply: <timeout>")
    finally:
        sock.close()


def main():
    parser = argparse.ArgumentParser(
        description="Fake Kindle: answer the PageTurner UDP protocol from a script.")
    parser.add_argument("--script", help="TSV file: page<TAB>pages<TAB>text")
    parser.add_argument("--demo-drift", action="store_true",
                        help="use the built-in ten-page drift fixture")
    parser.add_argument("--write-fixtures", metavar="DIR",
                        help="write script.tsv, alignment.json and audio.wav, then exit")
    parser.add_argument("--bind", default="0.0.0.0", help="address to bind (default 0.0.0.0)")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT,
                        help=f"UDP port (default {DEFAULT_PORT})")
    parser.add_argument("--key", metavar="HEX",
                        help="32-byte pairing key as hex; enables HMAC verification")
    parser.add_argument("--strict", action="store_true",
                        help="with --key, refuse unsigned commands instead of honouring them")
    parser.add_argument("--send", metavar="COMMAND",
                        help="send one datagram to --host and print the reply, then exit")
    parser.add_argument("--host", default="127.0.0.1",
                        help="destination for --send (default 127.0.0.1)")
    parser.add_argument("--counter", type=int, default=1,
                        help="counter for --send; replay it to test rejection")
    parser.add_argument("--timeout", type=float, default=2.0,
                        help="reply timeout for --send in seconds")
    parser.add_argument("--book", default=DEFAULT_BOOK,
                        help="book path reported by status and text")
    parser.add_argument("--document", action="append", default=None,
                        metavar="PATH",
                        help="a file reported by ls; repeatable. A bare name is "
                             "placed in /mnt/us/documents/Calibre")
    parser.add_argument("--battery", type=int, default=100,
                        help="battery percentage reported by status")
    parser.add_argument("--light", type=int, default=0,
                        help="frontlight level reported by status")
    parser.add_argument("--title", default="Read-along drift test",
                        help="document title reported by status")
    parser.add_argument("--version", default="mock-2026-11-08-heartbeat1",
                        help="plugin version reported by status")
    parser.add_argument("--charging", action="store_true",
                        help="report the device as charging")
    parser.add_argument("--screen", choices=("awake", "sleeping"), default="awake",
                        help="initial screen state reported by status")
    parser.add_argument("--auto-advance-ms", type=int, default=0,
                        metavar="MS",
                        help="advance the script on a timer; simulates the reader turning pages")
    parser.add_argument("--push-seek-after-ms", type=int, default=0,
                        metavar="MS",
                        help="after the app registers listen, push one selection jump")
    parser.add_argument("--push-seek-text", metavar="TEXT",
                        help="text of the pushed selection (default: a sentence from page 7)")
    parser.add_argument("--transcript", metavar="FILE",
                        help="append every request/reply to FILE")
    parser.add_argument("--quiet", action="store_true", help="do not print each request")
    args = parser.parse_args()

    if args.write_fixtures:
        write_fixtures(args.write_fixtures)
        return
    if args.send:
        send_once(args)
        return
    try:
        serve(args)
    except ValueError as exc:
        parser.error(str(exc))


if __name__ == "__main__":
    sys.exit(main())
