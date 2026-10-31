#!/usr/bin/env python3
"""
PageTurn web remote for KOReader on Kindle.

The lab sits between the phone's browser and the Kindle:
  phone --HTTP--> lab --UDP--> Kindle (pageturn.koplugin :9099)

Endpoints:
  GET  /                 control page
  GET  /scan             UDP sweep of the subnet, returns JSON list of responders
  GET  /cmd?ip=&cmd=     forwards next/prev, returns the Kindle's ack
  GET  /health           liveness
"""

import json
import os
import socket
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

PORT = int(os.environ.get("PAGETURN_WEB_PORT", "8090"))
TURN_PORT = int(os.environ.get("PAGETURN_TURN_PORT", "9099"))
SUBNET = os.environ.get("PAGETURN_SUBNET", "192.168.1.")
# Lets /next and /prev work without repeating the Kindle IP in the URL, which
# matters when the URL has to be typed into a watch companion app.
DEFAULT_IP = os.environ.get("PAGETURN_DEFAULT_IP", "")

PAGE = """<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<meta name="theme-color" content="#111">
<title>PageTurn</title>
<style>
  :root { color-scheme: dark; }
  * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
  body { margin:0; background:#111; color:#eee;
         font:16px/1.4 system-ui,-apple-system,sans-serif;
         display:flex; flex-direction:column; height:100dvh; }
  header { padding:14px 16px 6px; display:flex; align-items:baseline; gap:10px; }
  header h1 { font-size:17px; margin:0; font-weight:600; letter-spacing:.02em; }
  #dev { font-size:13px; color:#888; margin-left:auto; }
  .scan { padding:0 16px 10px; }
  button { font:inherit; border:0; border-radius:12px; color:#eee;
           background:#2a2a2e; padding:14px; cursor:pointer; }
  button:active { background:#3a3a40; }
  #scanBtn { width:100%; font-size:15px; }
  #list { padding:0 16px; }
  .item { display:flex; justify-content:space-between; align-items:center;
          background:#1c1c20; border-radius:12px; padding:12px 14px; margin-bottom:8px; }
  .item.sel { outline:2px solid #4a9eff; }
  .item span { font-variant-numeric:tabular-nums; }
  .item small { color:#777; }
  main { flex:1; display:grid; grid-template-rows:1fr 1fr; gap:12px; padding:12px 16px 24px; }
  .turn { font-size:28px; font-weight:600; display:flex;
          align-items:center; justify-content:center; border-radius:18px; }
  #prev { background:#232326; }
  #next { background:#2d4a6b; }
  #prev:active { background:#33333a; }
  #next:active { background:#3a5f88; }
  .turn:disabled { opacity:.35; }
  #status { text-align:center; font-size:13px; color:#777; padding-bottom:10px; min-height:20px; }
</style>
</head>
<body>
<header><h1>PageTurn</h1><span id="dev">no device</span></header>
<div class="scan"><button id="scanBtn">Scan for Kindle</button></div>
<div id="list"></div>
<main>
  <button class="turn" id="prev" disabled>&uarr; Prev</button>
  <button class="turn" id="next" disabled>Next &darr;</button>
</main>
<div id="status"></div>
<script>
const $ = s => document.querySelector(s);
let target = localStorage.getItem('pageturn_ip') || null;

function status(t){ $('#status').textContent = t || ''; }
function paint(){
  $('#dev').textContent = target ? target : 'no device';
  $('#prev').disabled = !target;
  $('#next').disabled = !target;
  document.querySelectorAll('.item').forEach(el =>
    el.classList.toggle('sel', el.dataset.ip === target));
}

async function scan(){
  status('scanning...');
  $('#scanBtn').disabled = true;
  try {
    const r = await fetch('scan', {cache:'no-store'});
    const ips = await r.json();
    const list = $('#list'); list.innerHTML = '';
    if (!ips.length) { status('no Kindle answered'); }
    else {
      status(ips.length + ' found');
      for (const ip of ips) {
        const d = document.createElement('div');
        d.className = 'item'; d.dataset.ip = ip;
        d.innerHTML = '<span>' + ip + '</span><small>tap to use</small>';
        d.onclick = () => { target = ip; localStorage.setItem('pageturn_ip', ip); paint(); status('selected ' + ip); };
        list.appendChild(d);
      }
      if (!target) { target = ips[0]; localStorage.setItem('pageturn_ip', target); }
    }
    paint();
  } catch(e) { status('scan failed: ' + e); }
  $('#scanBtn').disabled = false;
}

async function turn(cmd){
  if (!target) return;
  try {
    const r = await fetch('cmd?ip=' + encodeURIComponent(target) + '&cmd=' + cmd, {cache:'no-store'});
    const t = await r.text();
    status(cmd + ' -> ' + t);
  } catch(e) { status(cmd + ' failed: ' + e); }
}

$('#scanBtn').onclick = scan;
$('#next').onclick = () => turn('next');
$('#prev').onclick = () => turn('prev');
paint();
if (!target) scan();
</script>
</body>
</html>
"""


def udp_ping(ip, port=TURN_PORT, timeout=0.35):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.settimeout(timeout)
    try:
        s.sendto(b"ping", (ip, port))
        data, _ = s.recvfrom(64)
        return data == b"pong"
    except (socket.timeout, OSError):
        return False
    finally:
        s.close()


def scan_subnet(subnet=SUBNET, port=TURN_PORT):
    """Sweep the /24 with a single UDP socket; collect every pong."""
    found = set()
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.setblocking(False)
    try:
        for i in range(1, 255):
            try:
                s.sendto(b"ping", (subnet + str(i), port))
            except OSError:
                pass
        deadline = time.time() + 1.6
        while time.time() < deadline:
            try:
                data, addr = s.recvfrom(64)
                if data == b"pong":
                    found.add(addr[0])
            except BlockingIOError:
                time.sleep(0.02)
            except OSError:
                time.sleep(0.02)
    finally:
        s.close()
    return sorted(found)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        sys.stderr.write("%s - %s\n" % (self.address_string(), fmt % args))

    def _send(self, code, body, ctype="text/plain; charset=utf-8"):
        raw = body.encode() if isinstance(body, str) else body
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self):
        u = urlparse(self.path)
        if u.path == "/":
            return self._send(200, PAGE, "text/html; charset=utf-8")
        if u.path == "/health":
            return self._send(200, "ok")
        if u.path == "/scan":
            try:
                ips = scan_subnet()
            except Exception as e:
                return self._send(500, json.dumps({"error": str(e)}), "application/json")
            return self._send(200, json.dumps(ips), "application/json")
        if u.path in ("/next", "/prev"):
            if not DEFAULT_IP:
                return self._send(500, "no default ip configured")
            return self._forward(DEFAULT_IP, u.path[1:])
        if u.path == "/cmd":
            q = parse_qs(u.query)
            ip = (q.get("ip") or [""])[0]
            cmd = (q.get("cmd") or [""])[0]
            if not ip or cmd not in ("next", "prev", "ping", "ok"):
                return self._send(400, "bad request")
            return self._forward(ip, cmd)
        return self._send(404, "not found")

    def _forward(self, ip, cmd):
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.settimeout(2.0)
        try:
            s.sendto(cmd.encode(), (ip, TURN_PORT))
            data, _ = s.recvfrom(64)
            return self._send(200, data.decode(errors="replace"))
        except socket.timeout:
            return self._send(504, "timeout")
        except OSError as e:
            return self._send(502, "error: %s" % e)
        finally:
            s.close()


def main():
    srv = ThreadingHTTPServer(("0.0.0.0", PORT), Handler)
    print(f"PageTurn web on :{PORT} -> UDP {TURN_PORT}, subnet {SUBNET}", flush=True)
    srv.serve_forever()


if __name__ == "__main__":
    main()
