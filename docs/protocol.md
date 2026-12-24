# Nearbox protocol v1

This is the byte-level contract between the two Nearbox engines:

- `windows/engine` (Rust, used by the Windows app and the `nearbox-cli` test tool)
- `android/core` (pure Kotlin, used by the Android app and the `nearbox-jvm` test tool)

Both engines must pass every case in `protocol/test-vectors/`, and
`tools/interop/run.sh` sends real files between them over TLS in both directions.

## 1. Ports and addresses

| What | Value |
|---|---|
| Transfer (TCP, TLS 1.3) | `53870` (a receiver that can't bind it uses any free port and announces that one) |
| Discovery (UDP) | `53871` |
| Multicast group | `239.255.53.87` |

## 2. Identity

- Each install creates one ECDSA P-256 key pair and a self-signed X.509 v3
  certificate (signature `ecdsa-with-SHA256`). Nothing else in the certificate
  matters; it is never checked against any authority.
- **Device ID** = lowercase hex of SHA-256 over the DER `SubjectPublicKeyInfo`
  of that certificate (64 hex characters). Display form: first 8 hex
  characters split `abcd-1234`.
- Names are display text only and are never trusted.

## 3. Discovery (UDP, JSON)

While an app window is open (or the receiver is switched on), each device sends
an **announce** packet every 2 seconds to `239.255.53.87:53871`,
`255.255.255.255:53871` and each interface's directed broadcast address:

```json
{"nb":1,"t":"announce","id":"<device id>","name":"Vipin's PC","dev":"pc","port":53870,"q":false}
```

- `dev` is `pc` or `android`.
- `port` is the TCP port the receiver is listening on, or `0` if this device is
  not accepting files right now (it is still shown, as "not receiving").
- When a device starts it sends one announce with `"q":true`. Any device that
  hears a `q:true` announce replies at once, unicast to the sender's address and
  port `53871`, with its own announce (`q:false`). This makes discovery near
  instant instead of waiting up to 2 seconds.
- A device may also send its announce unicast to an address it learned from a QR
  code or typed address, so that networks that drop multicast still work.
- A peer is removed if no announce has been heard for 7 seconds.
- Packets larger than 2048 bytes, with `nb` other than `1`, or with the
  receiver's own `id` are ignored. The source IP of the packet (not anything in
  the JSON) is the address used to connect.
- Announcements are hints only. Who a device really is gets proven by the TLS
  handshake (section 4).

## 4. Connection and handshake

The **sender** is the TLS client, the **receiver** is the TLS server.

1. TCP connect (10 s timeout), then TLS 1.3 only. Both sides present their
   certificate (mutual TLS). Neither side checks any chain; each side reads the
   peer's certificate and computes its device ID.
2. If the sender expects a specific device ID (from discovery, a QR code or a
   trusted-device list) and the receiver's ID differs, the sender aborts.

After the handshake all messages are **frames**:

```
+--------+-----------------+-----------------+
| type 1 | length (u32 BE) | payload         |
+--------+-----------------+-----------------+
type 1 = JSON control message (UTF-8), length <= 16 MiB
type 2 = file data, length 1..=1 MiB
```

Any other type, a longer frame, or invalid JSON closes the connection.

### Pairing messages

```
sender   -> {"t":"hello","v":1,"name":"...","dev":"pc","commit":"<hex sha256(nA)>","token":"<optional>"}
receiver -> {"t":"hello","v":1,"name":"...","dev":"android","nonce":"<hex nB>"}
sender   -> {"t":"reveal","nonce":"<hex nA>"}
```

- `nA` and `nB` are 32 random bytes each, hex encoded.
- The receiver checks `sha256(nA) == commit`, otherwise it closes.
- `token` is the 16-byte hex token from the receiver's QR code, if the sender
  connected by scanning it. A matching token means the receiver knows the
  sender scanned its screen; the receiver still asks for approval but needs no
  code.

**Pairing code (SAS).** Both sides compute

```
h    = SHA-256( "NEARBOX-SAS-1" || idS || idR || nA || nB )
code = (first 4 bytes of h as u32 big-endian) mod 1000000, zero-padded to 6 digits
```

`idS` and `idR` are the raw 32-byte device IDs of sender and receiver. The
sender committed to `nA` before it saw `nB`, so an attacker in the middle can't
choose its nonces to make both codes match; the codes on the two screens differ
unless both sides are talking to each other. The code is shown for devices that
aren't trusted yet.

### Offer and answer

```
sender -> {"t":"offer","id":"<32 hex transfer id>",
           "files":[{"p":"Trip/beach.jpg","s":4100231,"m":1735000000000}, ...],
           "dirs":["Trip/empty folder"]}
```

- `p` relative path with `/` separators, `s` size in bytes, `m` modified time
  in Unix milliseconds (0 if unknown). `dirs` lists empty folders only.
- Limits: 100 000 files, 10 000 empty folders.
- The receiver sanitises every path (section 6). If any path is rejected the
  whole offer is declined with `invalid`.
- The receiver keeps at most one pending offer per sender device ID.

The receiver shows the offer to its user (who, the pairing code if needed,
file count, total size) and answers within 120 s:

```
receiver -> {"t":"accept","files":[{"o":0},{"o":1048576,"h":"<hex sha256 of first o bytes>"}]}
receiver -> {"t":"decline","reason":"declined|busy|no_space|invalid|timeout"}
```

`files` lines up with the offer. `o` is how many bytes of that file the
receiver already holds from an earlier interrupted attempt; `h` is the SHA-256
of those bytes (absent when `o` is 0).

While waiting, either side may send `{"t":"cancel","reason":"user"}` or close.

### File data

For each file, in offer order:

```
sender -> {"t":"file","i":<index>,"o":<offset actually used>}
sender -> data frames, total exactly s - o bytes
sender -> {"t":"end","i":<index>,"h":"<hex sha256 of the whole file>"}
```

- The sender resumes at `o` only if its own SHA-256 of the first `o` bytes
  equals `h`; otherwise it sends `"o":0` and the receiver starts that file over.
- The receiver checks the full-file hash. If it differs, that file fails with
  `hash_mismatch` and its partial data is deleted; other files continue.
- After the last file: `sender -> {"t":"fin"}`.
- Then: `receiver -> {"t":"done","files":[{"i":0,"ok":true,"name":"Trip (1)/beach.jpg"},{"i":1,"ok":false,"err":"hash_mismatch"}]}`
  and both sides close.

### Cancel and pause

Either side may send `{"t":"cancel","reason":"user"|"pause"}` at any frame
boundary and then close. The receiver reads continuously, and the sender keeps
reading the receiver's direction while it streams, so a cancel from either side
stops the transfer at once.

- `pause` keeps the receiver's partial files. Sending the same offer again
  (same transfer ID) continues where it stopped.
- `user` (cancel) tells the receiver to delete partial files of this transfer.
- If the connection just drops, the receiver keeps partial files, so a later
  resend resumes. Partial files older than 7 days are deleted.

### Timeouts

TLS handshake 15 s, any control message 60 s, approval 120 s, idle data 60 s.

## 5. Where received files go

A receiver writes each incoming file to a staging area (`.nearbox-parts/`
inside the receive folder on Windows; a pending MediaStore entry on Android),
hashes it as it writes, and only moves it to its final name after the hash
matches. Partial data is keyed by
`SHA-256(senderId || 0x00 || path || 0x00 || size || 0x00 || mtime)` so that
resending the same file resumes it.

## 6. Safe names

Every path in an offer goes through `sanitize` before use. Test vectors:
`protocol/test-vectors/paths.json`.

1. Reject if longer than 4096 bytes, or empty.
2. Replace `\` with `/`.
3. Reject if it starts with `/`, or with a drive letter (`[A-Za-z]:`).
4. Split on `/`, drop empty components and `.` components. Reject if a
   component is exactly `..`, if no component is left, or if more than 64
   components remain.
5. In each component replace control characters (U+0000 to U+001F, U+007F)
   and any of `< > : " | ? *` with `_`.
6. Remove trailing `.` and space characters; an emptied component becomes `_`.
7. If the part before the first `.`, compared case-insensitively, is a
   Windows reserved name (`CON PRN AUX NUL COM1`-`COM9` `LPT1`-`LPT9`),
   prefix the component with `_`.
8. If a component is longer than 255 UTF-8 bytes, shorten the part before its
   last `.` (keeping an extension of at most 32 bytes) at a character boundary
   until it fits.
9. Join with `/`.

The receiver additionally checks that the final path is inside the receive
folder and never follows or creates symbolic links.

## 7. No overwrites

Names are made unique against what already exists (test vectors:
`protocol/test-vectors/names.json`): `photo.jpg` becomes `photo (1).jpg`,
then `photo (2).jpg`; `archive.tar.gz` becomes `archive.tar (1).gz`;
`.bashrc` and `README` become `.bashrc (1)` and `README (1)`. For a sent
folder, the top-level folder is renamed once (`Trip` becomes `Trip (1)`) and
everything inside it goes there.
