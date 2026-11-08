--[[--
    HMAC-SHA256 and the authenticated datagram envelope.

    KOReader ships no HMAC: it has no sha2 module in frontend/ (checked against
    upstream), and the device has no OpenSSL binding a plugin may use. That
    leaves a pure-Lua implementation, which is why the vectors in
    test/turn_spec.lua are RFC 4231's, not a convenience set: an HMAC that is
    only self-consistent is worse than no HMAC at all, because both ends would
    agree on the wrong bytes.

    SHA-256 is implemented with arithmetic on doubles rather than a C binding.
    Lua 5.1 has no bitwise operators and the Kindle build is LuaJIT, whose `bit`
    library exists but is one more thing to be missing on an odd build. 32-bit
    words are exact in a double, and nibble lookup tables keep bxor/band to
    eight table reads instead of thirty-two bit tests. No overflow can occur:
    every multiplication is reduced before it is performed (see rrotate), so no
    intermediate exceeds 2^34.

    Wire format, client -> plugin only:

      pt1 <counter> <mac-hex> <payload>

    MAC input is "pt1\n<counter>\n<payload>" as UTF-8, so the version, the
    counter and the command are all covered. The payload is the pre-auth
    command text, unchanged; replies stay plain text because they carry no
    authority: a forged reply can mislead the phone but cannot turn a page.

    Counters are decimal and monotonic per source host. Replays are rejected by
    a sliding window (64 by default), which accepts a late datagram that
    overtook a newer one without accepting one that was already seen.
]]

local Udauth = {}

local floor = math.floor
local TWO32 = 4294967296
local MAX_COUNTER = 2 ^ 53

-- 4-bit lookup tables. Small enough to build at load, cheap enough that a
-- SHA-256 block is a few thousand table reads on the device.
local XOR_NIB, AND_NIB = {}, {}

local function small_xor(a, b)
    local result, place = 0, 1
    for _ = 1, 4 do
        local x, y = a % 2, b % 2
        if x ~= y then
            result = result + place
        end
        a, b, place = (a - x) / 2, (b - y) / 2, place * 2
    end
    return result
end

local function small_and(a, b)
    local result, place = 0, 1
    for _ = 1, 4 do
        local x, y = a % 2, b % 2
        if x == 1 and y == 1 then
            result = result + place
        end
        a, b, place = (a - x) / 2, (b - y) / 2, place * 2
    end
    return result
end

for a = 0, 15 do
    XOR_NIB[a], AND_NIB[a] = {}, {}
    for b = 0, 15 do
        XOR_NIB[a][b] = small_xor(a, b)
        AND_NIB[a][b] = small_and(a, b)
    end
end

local function band(a, b)
    local result, place = 0, 1
    for _ = 1, 8 do
        local x, y = a % 16, b % 16
        result = result + AND_NIB[x][y] * place
        a, b, place = (a - x) / 16, (b - y) / 16, place * 16
    end
    return result
end

local function bxor(a, b)
    local result, place = 0, 1
    for _ = 1, 8 do
        local x, y = a % 16, b % 16
        result = result + XOR_NIB[x][y] * place
        a, b, place = (a - x) / 16, (b - y) / 16, place * 16
    end
    return result
end

local function bnot(a)
    return 4294967295 - a
end

local function rshift(a, n)
    return floor(a / 2 ^ n)
end

local function rrotate(a, n)
    -- Reduce the low part before shifting it up: a direct a * 2^(32-n) can
    -- exceed 2^53 for small n and lose precision in a double.
    return floor(a / 2 ^ n) + (a % 2 ^ n) * 2 ^ (32 - n)
end

local K = {
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5,
    0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3,
    0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc,
    0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7,
    0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13,
    0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3,
    0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5,
    0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208,
    0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
}

local H0 = {
    0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
    0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
}

function Udauth.sha256(message)
    local bytes = { message:byte(1, #message) }
    local bitlen = #message * 8
    bytes[#bytes + 1] = 0x80
    while #bytes % 64 ~= 56 do
        bytes[#bytes + 1] = 0
    end
    -- 64-bit big-endian length. Our datagrams are tiny, but a truncated
    -- length is the classic SHA-256 port bug and costs four bytes to avoid.
    local high = floor(bitlen / TWO32)
    local low = bitlen % TWO32
    for shift = 24, 0, -8 do
        bytes[#bytes + 1] = floor(high / 2 ^ shift) % 256
    end
    for shift = 24, 0, -8 do
        bytes[#bytes + 1] = floor(low / 2 ^ shift) % 256
    end

    local h = {}
    for i = 1, 8 do
        h[i] = H0[i]
    end

    local w = {}
    for block = 1, #bytes, 64 do
        for i = 1, 16 do
            local j = block + (i - 1) * 4
            w[i] = bytes[j] * 16777216 + bytes[j + 1] * 65536
                + bytes[j + 2] * 256 + bytes[j + 3]
        end
        for i = 17, 64 do
            local x, y = w[i - 15], w[i - 2]
            local s0 = bxor(bxor(rrotate(x, 7), rrotate(x, 18)), rshift(x, 3))
            local s1 = bxor(bxor(rrotate(y, 17), rrotate(y, 19)), rshift(y, 10))
            w[i] = (w[i - 16] + s0 + w[i - 7] + s1) % TWO32
        end

        local a, b, c, d = h[1], h[2], h[3], h[4]
        local e, f, g, hh = h[5], h[6], h[7], h[8]
        for i = 1, 64 do
            local s1 = bxor(bxor(rrotate(e, 6), rrotate(e, 11)), rrotate(e, 25))
            local ch = bxor(band(e, f), band(bnot(e), g))
            local t1 = (hh + s1 + ch + K[i] + w[i]) % TWO32
            local s0 = bxor(bxor(rrotate(a, 2), rrotate(a, 13)), rrotate(a, 22))
            local maj = bxor(bxor(band(a, b), band(a, c)), band(b, c))
            local t2 = (s0 + maj) % TWO32
            hh, g, f = g, f, e
            e = (d + t1) % TWO32
            d, c, b = c, b, a
            a = (t1 + t2) % TWO32
        end

        h[1] = (h[1] + a) % TWO32
        h[2] = (h[2] + b) % TWO32
        h[3] = (h[3] + c) % TWO32
        h[4] = (h[4] + d) % TWO32
        h[5] = (h[5] + e) % TWO32
        h[6] = (h[6] + f) % TWO32
        h[7] = (h[7] + g) % TWO32
        h[8] = (h[8] + hh) % TWO32
    end

    local out = {}
    for i = 1, 8 do
        for shift = 24, 0, -8 do
            out[#out + 1] = string.char(floor(h[i] / 2 ^ shift) % 256)
        end
    end
    return table.concat(out)
end

function Udauth.bytes_to_hex(bytes)
    return (bytes:gsub(".", function(char)
        return string.format("%02x", char:byte())
    end))
end

function Udauth.hex_to_bytes(hex)
    if type(hex) ~= "string" or #hex % 2 ~= 0 or hex:find("[^%x]") then
        return nil
    end
    return (hex:gsub("..", function(pair)
        return string.char(tonumber(pair, 16))
    end))
end

function Udauth.sha256_hex(message)
    return Udauth.bytes_to_hex(Udauth.sha256(message))
end

function Udauth.hmac_sha256(key, message)
    if #key > 64 then
        key = Udauth.sha256(key)
    end
    key = key .. string.rep("\0", 64 - #key)
    local ipad, opad = {}, {}
    for i = 1, 64 do
        local byte = key:byte(i)
        ipad[i] = string.char(bxor(byte, 0x36))
        opad[i] = string.char(bxor(byte, 0x5c))
    end
    local inner = Udauth.sha256(table.concat(opad) .. Udauth.sha256(table.concat(ipad) .. message))
    return inner
end

function Udauth.hmac_hex(key, message)
    return Udauth.bytes_to_hex(Udauth.hmac_sha256(key, message))
end

-- The version prefix is part of the MAC so a future format cannot be replayed
-- as this one, and the counter is inside it so the MAC also binds the number
-- the replay window checks.
function Udauth.mac_input(counter, payload)
    return "pt1\n" .. string.format("%.0f", counter) .. "\n" .. payload
end

function Udauth.mac_hex(key, counter, payload)
    return Udauth.hmac_hex(key, Udauth.mac_input(counter, payload))
end

function Udauth.format(key, counter, payload)
    return "pt1 " .. string.format("%.0f", counter) .. " "
        .. Udauth.mac_hex(key, counter, payload) .. " " .. payload
end

-- Returns envelope, nil on a well-formed or unrelated datagram; nil, "malformed"
-- when it claims to be pt1 but is not. A malformed signed packet must never
-- fall back to being treated as a plain command.
function Udauth.parse_envelope(text)
    if text:sub(1, 3) ~= "pt1" then
        return nil, nil
    end
    if text:sub(1, 4) ~= "pt1 " then
        return nil, "malformed"
    end
    local counter_text, mac, payload = text:match("^pt1%s+(%d+)%s+(%x+)%s+(.*)$")
    if not counter_text or #mac ~= 64 then
        return nil, "malformed"
    end
    local counter = tonumber(counter_text)
    if not counter or counter < 1 or counter ~= floor(counter)
        or counter >= MAX_COUNTER then
        return nil, "malformed"
    end
    return {
        counter = counter,
        mac = mac:lower(),
        payload = payload,
    }
end

-- Length-independent, no early return: an attacker on the LAN gets no timing
-- signal about how many leading MAC bytes happened to match.
function Udauth.secure_equal(left, right)
    if type(left) ~= "string" or type(right) ~= "string" or #left ~= #right then
        return false
    end
    local diff = 0
    for i = 1, #left do
        diff = diff + XOR_NIB[left:byte(i) % 16][right:byte(i) % 16]
            + XOR_NIB[floor(left:byte(i) / 16)][floor(right:byte(i) / 16)]
    end
    return diff == 0
end

-- Sliding replay window, one per source host. Out-of-order datagrams inside the
-- window are accepted once; a counter at or below the window edge is replay.
function Udauth.new_counter_window(size)
    return {
        size = size or 64,
        hosts = {},
    }
end

function Udauth.accept_counter(state, host, counter, baseline)
    local entry = state.hosts[host]
    if not entry then
        entry = {
            highest = tonumber(baseline) or 0,
            seen = {},
        }
        state.hosts[host] = entry
    end
    if counter > entry.highest then
        entry.highest = counter
        entry.seen[counter] = true
        local cutoff = counter - state.size
        for value in pairs(entry.seen) do
            if value <= cutoff then
                entry.seen[value] = nil
            end
        end
        return true, entry.highest
    end
    if counter <= entry.highest - state.size then
        return false, entry.highest
    end
    if entry.seen[counter] then
        return false, entry.highest
    end
    entry.seen[counter] = true
    return true, entry.highest
end

return Udauth
