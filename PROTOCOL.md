# Phoneix protocol (v1)

Phone to PC over the local network. The PC side lives in Dynamic Bar (`phoneix.js`), the phone side in `android/`.

## Pairing
The PC shows a QR code containing `phoneix://pair?d=<base64url JSON>`:

```json
{ "v": 1, "n": "PC name", "h": ["192.168.1.45", "192.168.137.1"], "p": 47810, "k": "<base64 32-byte key>" }
```

The phone asks the user to confirm the PC name, then sends a `hello`. The PC keeps the new key as *pending*
and makes it permanent only after the first valid message, so a scan that never completes does not unpair the old phone.

## Messages
`POST http://<host>:<port>/phoneix/v1`, body = `base64( nonce(12) | ciphertext | tag(16) )`, AES-256-GCM, AAD `phoneix1`.
Plaintext is JSON with `t` (ms timestamp) and `type`:

| type | fields | effect |
|---|---|---|
| `hello` | `name` | pairing confirmation, shows "Telefon eşleşti" |
| `notif` | `app`, `title`, `text` | a notification from an app the user picked on the phone; shown on the bar |
| `test` | `title`, `text` | shows a notification on the bar |

The reply (200) is encrypted with the same key, so the phone also authenticates the PC.
Anything else (wrong key, timestamp older than 60 s, repeated nonce, bad body, other paths) gets a bare 404.

## Limits
Body up to 64 KB, 40 requests per 5 s. The server only listens while a key exists or a pairing is waiting.

## Files
Chunks are 1 MB; request bodies up to 4 MB. All of it goes through the same encrypted `POST`.

| type | direction | fields | reply |
|---|---|---|---|
| `putstat` | phone → PC | `id` (hex), `name`, `size`, `folder?` | `ok`, `have` (1 MiB-aligned bytes already on disk in `.part`), `exists` (`true` if a complete file with the same name and size already exists in the target folder) |
| `put` | phone → PC | `id` (hex), `name`, `size`, `seq`, `last`, `data` (base64), `folder?` | `ok` (or `ok:false, error:"seq", expect:n` on chunk mismatch). Resumable from `seq = have / 1 MiB` via `.part`; moved to final name on `last` (appending ` (2)` on different-size name collision). `folder` allows `[A-Za-z0-9 _.-]` up to 40 chars (`..`/separators ignored), saving into `<saveDir>/<folder>/` |
| `poll` | phone → PC | none | long poll (held up to 25 s): `files: [{id, name, size}]` waiting on the PC |
| `get` | phone → PC | `id`, `seq` | `data` (base64), `last`, `size` |
| `done` | phone → PC | `id` | `ok` |

## Local API (Windows, for Dynamic Bar and scripts)
The desktop app listens on `127.0.0.1:<random port>` and writes `~/.dynbar-ecosystem/phoneix.json`
(`{app, port, token, pid, paired, phone}`). `POST /send {"paths":[...]}` and `GET /job/<id>` need `Authorization: Bearer <token>`.
Dynamic Bar shows a "Telefon" parcel destination while this file points to a live process with a paired phone.

## Reply, calls and commands
The poll reply also carries `cmds` (short-lived, at most 30 s): `{type:"clip",text}`, `{type:"ring"}`, `{type:"stopring"}`, `{type:"reply",id,text}`, `{type:"call",action:"answer|reject|hangup|speaker"}`.

| type | direction | fields |
|---|---|---|
| `clip` | phone → PC | `text` (PC clipboard) |
| `notif` | phone → PC | now also `reply` (id) when the notification has a free-text reply action |
| `replyres` | phone → PC | `id`, `ok`, `error` |
| `call` | phone → PC | `state` (`ringing`, `active`, `ended`), `who`, `speaker` |
| `poll` | phone → PC | also `battery`, `charging` |

## Photos
Off by default: the phone answers `error: "off"` unless "Show photos on PC" is enabled in its settings, and `error: "perm"` without the gallery permission. The PC asks through `cmds`; the phone answers with a message of the same type carrying the same `req`.

| cmd (PC → phone) | fields | phone's answer |
|---|---|---|
| `photolist` | `req`, `offset`, `limit` (≤ 60) | message `photolist`: `req`, `items:[{id, name, t, size, thumb}]` (`thumb` = base64 JPEG ~240 px, newest first), `more` |
| `photofull` | `req`, `id` | message `photofull`: `req`, `data` (base64 JPEG, longest side ≤ 1600 px) |
| `photosave` | `id` | none; the original goes to the PC through the normal `put` file flow |

`id` is the MediaStore image id (digits only); the PC rejects anything else.

## Phone modes (monitor, deck) and wireless debugging ports
| type | direction | fields | reply |
|---|---|---|---|
| `stats` | phone → PC | none (sent about once per second while the monitor mode is open) | `stats: {cpu, cores[], cpuName, ram{used,total}, gpu{name,util,temp,vramUsed,vramTotal,power,clock}, net{down,up}}`; sampling stops ~8 s after the last request |
| `deck` | phone → PC | none | `deck: {pages:[{id,name,buttons:[{id,label,icon,color}]}]}` (no action details leave the PC) |
| `press` | phone → PC | `id` | `ok` or `ok:false, error` — the action is looked up in the PC's own deck config; the phone cannot send commands or paths |
| `adbport` | phone → PC | `ports[]` | sent right after the PC asks the phone to enable wireless debugging; the `poll` message also carries `adbports` |

New `cmds`: `{type:"mode",mode:"monitor|deck"}` (opens the mode on the phone; Android may block background launches, so a tappable notification is posted too), `{type:"adbwifi",on}`, `{type:"keepalive",on}`.
Local API: `POST /mode {mode}`, `GET /status` also returns `adbports`.

## App bridge
Other apps can use this channel through the App Bridge (`app` / `appperm` messages and `/bridge/*` local API). See [BRIDGE.md](BRIDGE.md).

## Remote access (Tailscale, 0.6)
Off by default on the PC ("Remote access" card in the desktop settings). The server still listens on all interfaces, but every request is checked
by its source address before anything is read: loopback and private networks (10/8, 172.16/12, 192.168/16, so also a phone hotspot) always, the
Tailscale range 100.64.0.0/10 only while remote access is on, anything else gets a bare `404`. A request from a Tailscale address must also come from a
device of the same Tailscale user as the PC (`tailscale whois`); the first phone that authenticates is pinned by its stable node id, and a different device is refused
until the pin is reset (re-pairing or "Reset pinned phone").

New optional fields (protocol stays `v:1`; older apps ignore them):

| where | field | meaning |
|---|---|---|
| pairing QR, every reply | `ts` | the PC's Tailscale addresses (only while remote access is on and Tailscale runs) |
| pairing QR, every reply | `dns` | the PC's MagicDNS name |
| reply `h` | | also contains the Tailscale addresses while remote access is on (older phones learn them from here) |
| phone `poll` | `via` | `lan` or `tailscale`: the path of the phone's last successful request |
| phone `poll` | `rtt` | TCP connect time in ms to that address |
| phone `poll` | `metered` | the phone's network is metered (mobile data) and the path was Tailscale |

The phone orders the addresses by its network: Wi-Fi or its own hotspot -> local first; mobile data -> Tailscale first. If the first address fails the
rest are probed in parallel. Settings -> Connection can force local-only or remote-only. When the PC is on the phone's hotspot, the phone also scans the hotspot subnet to find it.

### Mobile data policy, held files, remote debugging (0.7)
| where | field | meaning |
|---|---|---|
| phone `poll` | `data` | `{mode, usedMb, capMb, roaming}`: the phone's mobile data policy (0 smart, 1 unlimited, 2 Wi-Fi only) and today's use over the metered path |
| phone `poll` | `hold` | ids of waiting PC files the phone does not want yet (asking its owner on mobile data); the PC leaves them out of the `files` list |
| phone `poll` | `bv` | bridge version (`3` in 0.8, `2` in 0.7); `bridge:1` stays for older PCs |
| `adbwifi` cmd | `remote` | set by the PC when the phone is reached over Tailscale. The phone also treats any `adbwifi` that arrives over Tailscale as remote |
| phone `adbport` | `remote` | sent after the owner approved: wireless debugging is on for 2 hours |

Only the metered path (mobile data over Tailscale) counts: local networks and the phone's own hotspot never do. Small things (notifications, calls, clipboard, deck, bridge messages)
always go; big transfers (a file over 5 MB, anything past the daily limit) ask the owner with a notification on the phone ("Allow" / "Cancel"). Wi-Fi only never sends them, roaming blocks them in smart mode.
Remote screen mirroring and APK updates use wireless debugging: the PC asks (`adbwifi remote`), the phone shows a notification, and only after "Allow" it opens wireless debugging for 2 hours
(closing it again afterwards if it was off before) and reports the port. The PC needs to have been paired for wireless debugging once on the local network; remote mirroring uses 1280 px / 3 Mbit/s / 30 fps. No automatic APK update over a remote path.
