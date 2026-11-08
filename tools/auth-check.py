#!/usr/bin/env python3
"""Reference HMAC-SHA256 for the UDP auth cross-check.

Run it next to tools/core-check/UdpAuthCheck.java and the plugin's
test/turn_spec.lua. The RFC 4231 vectors prove each implementation against the
published answer; the VECTOR lines prove all three agree on the exact bytes the
protocol signs.

    python3 tools/auth-check.py
"""

import hashlib
import hmac
import sys

KEY = bytes.fromhex(
    "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f")

RFC4231 = [
    ("1", b"\x0b" * 20, b"Hi There",
     "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7"),
    ("2", b"Jefe", b"what do ya want for nothing?",
     "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843"),
    ("3", b"\xaa" * 20, b"\xdd" * 50,
     "773ea91e36800e46854db8ebd09181a72959098b3ef8c122d9635514ced565fe"),
    ("4", bytes(range(1, 26)), b"\xcd" * 50,
     "82558a389a443c0ea4cc819899f2083a85f0faa3e578f8077a2e3ff46729665b"),
    ("6", b"\xaa" * 131, b"Test Using Larger Than Block-Size Key - Hash Key First",
     "60e431591ee0b67f0d8a26aacbf5b77f8e0bc6213728c5140546040f0ee37f54"),
    ("7", b"\xaa" * 131,
     b"This is a test using a larger than block-size key and a larger than "
     b"block-size data. The key needs to be hashed before being used by the "
     b"HMAC algorithm.",
     "9b09ffa71b942fcb27635fbcd5b0e944bfdc63644f0713938a7f51535c3a35e2"),
]

VECTORS = [
    (1, "next"),
    (2, "status"),
    (4294967297, "text"),
]


def mac_hex(key, counter, payload):
    body = f"pt1\n{counter}\n{payload}".encode("utf-8")
    return hmac.new(key, body, hashlib.sha256).hexdigest()


def main():
    failed = 0
    for label, key, data, expected in RFC4231:
        actual = hmac.new(key, data, hashlib.sha256).hexdigest()
        ok = actual == expected
        print(f"{'PASS' if ok else 'FAIL'} RFC4231 {label}"
              + ("" if ok else f" expected {expected} got {actual}"))
        failed += 0 if ok else 1
    for counter, payload in VECTORS:
        print(f"VECTOR {counter} {payload} {mac_hex(KEY, counter, payload)}")
    if failed:
        print(f"{failed} check(s) failed")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
