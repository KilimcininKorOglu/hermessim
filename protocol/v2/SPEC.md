# HermesSIM wire protocol, version 2

Copyright (C) 2026 Kerem Gök. Dual-licensed, see `LICENSE`.

This document and `wire.proto` define how a HermesSIM host talks to a phone. `vectors/` holds inputs and the bytes they must give; every implementation reads those files in its tests.

Status: stages 1 (the control channel), 2 (the internet carrier) and 3 (call audio). The internet carrier and the audio packets are specified in `../README.md`. A field number is never reused: the numbers and names of the removed Mac peer fields (`ROLE_MAC`, `FEATURE_MAC_PEERS`, `TEXT_ORIGIN_MAC`, `max_mac_peers`, `open_peer_window`, `set_peer`, `State.peers`) are reserved in `wire.proto`.

## Terms

- **Host:** the Android phone that holds the SIM.
- **Peer:** a phone that talks to the host.
- **Link:** one connection that carries frames in order and without loss: a Bluetooth LE connection from the peer's subscription to `down` until it ends, a TCP connection on the local network (`../README.md` "Local network"), or the time the host and the peer are both in an internet room. When either side leaves the room and comes back, a new link starts. The peer sends `Hello` at the start of every link. Each kind of link has a session of its own.
- **Session:** the state both sides keep across links: the message counters and the request ids.
- **Message:** one `Packet` of `wire.proto`.

## Bluetooth LE service

The host is the GATT server.

| UUID                                   | Name                 | Properties                                                                |
|----------------------------------------|----------------------|---------------------------------------------------------------------------|
| `7d5f0001-3c1a-4b6e-9e42-5a1c0de51a00` | service              |                                                                           |
| `7d5f0002-3c1a-4b6e-9e42-5a1c0de51a00` | `down`, host to peer | notify, encrypted                                                         |
| `7d5f0003-3c1a-4b6e-9e42-5a1c0de51a00` | `up`, peer to host   | write without response, encrypted                                         |
| `7d5f00f0-3c1a-4b6e-9e42-5a1c0de51a00` | pairing              | advertised only while the host shows a pairing code, in the scan response |

While the host shows a pairing code, its advertising packet carries manufacturer data with company `0xFFFF` and the marker `48 53` ("HS"), and the host's name when it is at most 20 UTF-8 bytes; the pairing UUID moves to the scan response. An iPhone's Add host sheet reads only the advertising packet, so it finds the host by the marker and shows that name. Otherwise the packet carries the service UUID and the scan response the name.

The peer asks for the largest MTU. A sender puts as many whole frames into one notification or write as fit, and splits a frame across several when it does not fit. A receiver reads the values of one direction as one byte stream.

## Frames

```
frame  = header length body
header = 1 byte: TT M SS 000
length = unsigned LEB128, at most 1024
```

| Bits       | Field    | Values                                                                          |
|------------|----------|---------------------------------------------------------------------------------|
| `TT` (7-6) | type     | 0 DATA, 1 CREDIT, 2 RESET; 3 is not used                                        |
| `M` (5)    | more     | DATA only: 1 when the message goes on in the next DATA frame of the same stream |
| `SS` (4-3) | stream   | DATA only: 0 urgent, 1 normal, 2 bulk; 3 is not used                            |
| 2-0        | reserved | 0; a receiver that sees another value sends RESET                               |

**DATA.** The body is the next piece of a serialized `Packet`. A message of up to 1024 bytes is one frame with `M` = 0. A longer one is cut into frames of 1024 body bytes, all but the last with `M` = 1. A message is at most 262 144 bytes. Frames of different streams may alternate; frames of one stream never do, so each stream has at most one message in progress.

**Which stream.** Urgent: `Hello`, `Welcome`, `Refuse`, the pairing messages, `Request` and `Reply` for calls, and every `Event` that carries a `CallState`. Bulk: a `Reply` that carries a `LogPart`, and any message above 4096 bytes. Normal: all other messages. A sender with frames waiting on several streams sends urgent first, then normal, then bulk, and never holds an urgent frame behind more than one frame of another stream.

**Message numbers.** Each direction counts its messages from 1 in the order in which their last frames are sent. The receiver counts the same way. In a new session the `Hello` that opened it is the peer's message 1 and its `Welcome` is the host's message 1; in a resumed session both take the next numbers.

**CREDIT.** The body is two unsigned LEB128 numbers:

1. `received`: the number of the last message that arrived whole.
2. `limit`: the total of DATA body bytes the sender of this frame accepts on this link. The other side must not send a DATA frame that takes its total above `limit`. Both byte totals start again at 0 on every new link, also when the session is resumed, because the bytes of a lost link may have been counted by one side only.

Before the first CREDIT of a link the limit is 4096. A receiver sends CREDIT when half of its last grant is used, when a message arrived and it sent none for 200 ms, and at least once in 60 s while the link is idle. A side that hears no frame for 150 s treats the link as dead: the peer ends the link, the host sends RESET with reason 5. There is no other keep-alive. A side also sends the CREDIT that is due when a frame arrives, so a peer that only runs when the host's frame wakes it still answers once a minute.

**RESET.** The body is one unsigned LEB128 reason (1 bad header, 2 bad length, 3 bad packet, 4 limit passed, 5 no session). Only the host sends it. A host sends reason 5 on a link that is up while it holds no session for it, for example after the host app started again. Both sides drop the messages in progress and start their byte totals again at 0, with the limit 4096. The peer then sends `Hello` with `resume`, as the first bytes of a new write (or relay message). The host reads nothing between its RESET and a write that starts with a `Hello`, because those bytes may start in the middle of a frame.

A peer that finds a fault, or that cannot read the host's bytes, ends the link (it disconnects, or leaves the room) and starts a new one.

## Session

1. The peer sends `Hello` with the range of versions it speaks, its feature bits, its role and its `install_id`. The only role is `ROLE_PHONE`: the host refuses a `Hello` with any other role, a removed one included, with `CODE_NOT_ALLOWED`, and does not start a pairing for it.
2. The host answers `Welcome` with the version to use (the highest in both ranges) and its own feature bits, or `Refuse` with a `Code`. After `CODE_NOT_PAIRED` the link stays up for pairing.
3. The host sends what the peer lacks (see "State" and "Events") and ends with `ReplayEnd`.

A feature is in use only when both sides set its bit. A side never sends a request or a field of a feature that is not in use.

### Resume

When a link comes back, the peer puts the `session_id` and the number of the host's last whole message into `Hello.resume`. If the host still holds the session it answers `resumed` = true with its own `received`, and both sides go on counting. Each side then sends again the requests and replies above the other side's `received`:

- The peer keeps a request until its message number is acknowledged by a CREDIT or a `Welcome`.
- The host keeps the last 64 replies by request id. A request whose id it has answered gets the same reply again and is not run again.

`Welcome.received` counts the `Hello` it answers. A peer sends one `Hello` on a link before the `Welcome`, so the host has `received` − 1 of the messages the peer sent on earlier links. The peer sends the requests above that number again and gives its next message the number `received` + 1. A peer that paired on the link sends its next `Hello` without `resume`: the host's count then also holds the pairing messages, and the peer could not tell them from lost requests.

If the host does not hold the session it answers `resumed` = false with a new `session_id`. Counters and request ids start again; the peer reports each request that was not acknowledged as not delivered.

### Requests

Every `Request` gets exactly one `Reply` with the same id, except `GetLog`, whose replies end with `LogPart.last`. `Reply.code` is `CODE_OK` or the reason; a peer shows its own text for each code and never shows text from the host. A request changes one thing, so the reply says what happened to it.

`Request.age_ms` is the time since the user asked. The host answers `CODE_TOO_OLD` when it is above 10 000 for `Dial`, `CallControl` and `SendTones`, and above 30 000 for any other request that changes something. `SendText` has no limit; its `client_ref` keeps a resent text from being sent twice.

Requests that carry or return a secret or a network name (`SetHotspotSetup.passphrase`, `GetHotspotSecret`, `ScanWifi`, `SaveWifi`, `ForgetWifi`, `SetRemote` with `on`, `SetPushKey` with a key, `GetLanKey`) are answered `CODE_BLUETOOTH_ONLY` on a local network or internet link. `SetMobileData` with `on` = false is answered `CODE_CARRIES_LINK` over the internet.

`HostAction` with `HOST_VERB_REGISTER_AGAIN` or `HOST_VERB_RESTART` is answered `CODE_IN_CALL` while a call is up. `HOST_VERB_HOTSPOT_NO_INTERNET` is answered `CODE_OK` at any time; a step it causes waits for the end of the call (see "The hotspot check"). `ScanWifi` is answered `CODE_IN_CALL` while a call is up, because the host leaves its Wi-Fi alone during a call; `ScanWifi` and `SaveWifi` are answered `CODE_HOTSPOT_ON` while the hotspot is on. A `SaveWifi` answered `CODE_OK` turns `HostWifi.use_when_away` on: a network added from the phone is one to use.

`ScheduleText` (`FEATURE_SCHEDULED_TEXTS`) is answered `CODE_BAD_VALUE` with args[0] = 2 when `send_at_ms` is in the past or more than 366 days ahead, with args[0] = 1 when the text has no recipient or body, `CODE_LINE_OFF` when the named line is off, and `CODE_LIMIT_REACHED` (args[0] = 50) when the host already keeps 50 scheduled texts. The text is in the `scheduled` group from the reply on. At `send_at_ms` the host sends it as a `SendText` with the same `client_ref`, and the text leaves the group; its statuses follow as `Event{text_status}`. A text whose time passed while the host app was not running goes out when the app starts, unless it is more than 24 hours late: then it gets `TEXT_PHASE_FAILED` and is not sent. `CancelScheduled` removes the text from the group, or sends it at once with `send_now`.
`Dial` is answered as soon as the host started to dial; the call itself comes as `CallState` events that repeat `Dial.client_ref`. Until the call test has passed (`Voice.relays_audio`), `Dial` without `test` and `CallControl` with `CALL_VERB_ANSWER` are answered `CODE_CALL_TEST_NEEDED`. To end a call it dialled before any `CallState` reached it, the phone sends `CallControl` with `call` 0, `verb` `CALL_VERB_END` and the 16-byte `client_ref`: the host ends the call where it stands, or the moment it appears (the ref is remembered for 60 s). A ref that is not 16 bytes, a `call` 0 with another verb, and an unknown ref are each answered `CODE_NO_SUCH_CALL` with nothing changed; a host from before this field answers the same, and the phone then ends the call at its first `CallState`.

### The call test

The phone dials with `Dial.test`, asks `CallTestCheck` during the call and gets a `CallTestReading`, then sends the user's answers in `CallTestVerdict`. The host answers `CODE_OK` when its last reading and the answers agree that audio went both ways and the host stayed silent; from then on `Voice.relays_audio` is true for this firmware and profile. Otherwise it answers `CODE_CALL_TEST_FAILED` with a `CallTestFault`.

### The hotspot check

`Hotspot.watch` holds the check's settings; a host offers it with `HotspotLimits.watch`. `SetHotspotSetup.watch` replaces them whole; a value out of range (`every_s` 60..3600, `misses` 1..10, `address` an IPv4 address or a host name of 1..253 characters) is answered `CODE_BAD_VALUE` with field 11. The defaults are on, 300 s, `1.1.1.1`, 3.

- The host pings over its mobile data while its hotspot is on and has a device on it, every `every_s`, and 60 s after a failed ping (or `every_s` when shorter).
- A peer on the host's hotspot (its Wi-Fi gateway is `Hotspot.gateway`) pings through the hotspot's Wi-Fi only, never over another network. After `misses` failures in a row it sends `HostAction{HOST_VERB_HOTSPOT_NO_INTERNET}` and counts again from zero; it sends the next one no sooner than `misses × every_s` later.
- While the SIM that carries the host's mobile data is not registered for data, the host takes no step: neither a hotspot restart nor a mobile data toggle brings service back.
- With service, after `misses` failures in a row of its own the host turns mobile data off and on and counts again from zero.
- On a peer's report the host pings at once. When its own ping answers, the hotspot is stuck and the host restarts it; when it does not, the host turns mobile data off and on.
- A step within 2 minutes of the last is dropped, and so is the result of a ping that started before the last step. While a call is up the step waits for its end; then a fresh ping decides it again.

### Call audio

Over Bluetooth, call audio runs on the L2CAP channel of `Welcome.audio_psm`. Over the internet it runs on a path the phone opens with `OpenAudioPath`; the phone may open it while Bluetooth still carries the audio, so the path is ready when Bluetooth goes. Packets, keys, candidates and probes are in `../README.md` ("Call audio").

- `OpenAudioPath{audio_id, key, candidates}`: `audio_id` is 16 random bytes and `key` a fresh X25519 public key, both new for each path. The host answers `CODE_OK` with `AudioPath{key, candidates}`, or `CODE_FAILED`. A new `OpenAudioPath` replaces the path before it. `CloseAudioPath` ends it; when the host ends it by itself it sends `Event{audio_path_closed}`.
- At most one side of a path has a relay candidate. The host takes a TURN allocation only when the phone's candidates have none. The standby below is the one exception: it may carry a relay of its own.
- `Event{audio_path_standby}` (`FEATURE_AUDIO_STANDBY`): the host's standby on its mobile data, sent only to a phone whose Hello has the bit, while the path is open. `audio_id` names the path; a phone drops a standby whose `audio_id` is not its open path's, or with no candidate, more than 2, a kind other than `DIRECT` or `RELAY`, an address that is not 4 or 16 bytes, or port 0. When the host moves the audio to the standby, the phone follows it for the rest of the path (`../README.md` "Standby").
- `AudioReport`: every 5 s while a call has audio, the phone sends its numbers for the last 5 s and the host answers with its own in `Reply.audio_report`. Each side sets the expected loss of its encoder from the other side's numbers: `lost × 100 / (received + lost)`, at least 5 and at most 30.

### The end of a pairing

- The phone forgets the host: `ForgetHost`. The host answers `CODE_OK`, then forgets the phone's `install_id`, the keys of internet mode and push, and the Bluetooth bond.
- The host stops being a host: it sends `Bye{BYE_REASON_RETIRED}` and does the same. The peer forgets the host.
- The host forgets the phone on its own screen: it sends `Bye{BYE_REASON_UNPAIRED}`, does the same and opens pairing. The peer forgets the host. A phone that was out of reach learns it at its next Hello, which the host refuses with `CODE_NOT_PAIRED`.
- A peer ignores a `Bye` reason it does not know and keeps the host.

## State

The host's state is cut into the groups of `State` (fields 2 and up). After each change the host sends one `State` with only the groups that changed and the next `seq`. A group that is present replaces the peer's copy; in `Power` an absent field stays as it is.

`Welcome.epoch` changes each time the host app starts. In `Hello.state_mark` the peer names the last `State` it applied. The host then sends:

- every group, when the mark is absent or its epoch is not the current one;
- the groups that changed after `mark.seq`, in one `State`, otherwise.

This first `State` after a `Welcome` carries the host's current `seq`, not a new one, and is the peer's new base. The same holds for the answer to `GetState`: the host sends the named groups whole in a `State` with its current `seq`, before the `Reply`.

After its base, a peer that receives a `State` whose `seq` is not one above the last asks for every group with `GetState`.

A group is sent whole. `Power` is the exception: the host sends only its fields that changed, and all of its fields in a `State` that is a base.

`Line.in_service` says whether a switched-on line is registered with a mobile network for calls or for data; emergency calls only is `false`. A line that is `false` has 0 bars in `Signal` and an empty `carrier`, because the host system then puts a text of its own in place of the carrier's name, and the peer shows its own "No service" text. The field is absent for a line that is off, and a host that never sends it has no such report: the peer then shows `carrier` and the bars as they are.

`Signal` changes often. The host sends it at once when a line loses its signal or gets it back, and otherwise at most once in 30 s and only while the peer said it is in the foreground (the last `GetState` that named the group was at most 5 minutes ago).

`HostName` is the host's name: its Bluetooth name, which the host also gives its hotspot. Peers show the host under this name and replace a name they stored at pairing with it. `SetHotspotSetup.name` renames both; a name that is empty after trimming or longer than 29 UTF-8 bytes (what fits in the scan response) is answered `CODE_BAD_VALUE` with field 1. When the Bluetooth name changes on the host itself, or differs from the hotspot's name when the host app starts, the host gives the hotspot the Bluetooth name; a running hotspot starts again, and not while a call is up.

`HotspotUsage` and the byte counts in `HotspotClients` change about once a minute while the hotspot is in use; they have groups of their own so that `Hotspot` is not sent again with them. The hotspot's passphrase is in no group: the phone asks for it with `GetHotspotSecret`.

## Events

Texts and calls have sequence numbers that the host keeps on disk; each kind counts apart, from 1.

- **Texts.** `Event{seq, text_in}` is a text that came in. `Event{seq, text_by_host}` is a text the host sent by itself. A text the peer sends gets its seq in `TextQueued`. `Event{text_status}` carries the seq of the text it is about in `TextStatus.text` and has no seq of its own. The peer answers with `EventAck{texts_up_to}` once it stored the texts; the host then forgets them up to that seq. In `Hello.text_cursor` the peer names the highest seq it stored, and the host sends only the texts above it.
- **Calls.** `Event{seq, call}` replaces the peer's copy of that call. After `Welcome` the host sends the `CallState` of every live call.
- **Replay end.** `ReplayEnd` closes the replay. A call the peer holds that is not in `live_calls` has ended. A peer whose stored text seq is below `text_cursor` after the replay sends `Hello` again. `ReplayEnd` travels on the slowest stream that carried a message of its replay, so it arrives after all of them.
- **A replay without a Hello.** While a Bluetooth link serves the peer, the host sends state and events only there. When that link ends and the internet link of the same peer serves, the host sends that link a replay by itself: a `State` with the groups that changed since the last one it sent there, the live calls, the texts above the last one it sent there, and `ReplayEnd`.

`CallState.phase_since_ms` is the moment the call entered the phase and does not change in a replay.

## Pairing

The host shows a 6-digit code on its own screen while it accepts a new phone. A phone that is not paired gets `Refuse{CODE_NOT_PAIRED}` and then:

1. Phone: `PairStart{public_key}`, a fresh X25519 key.
2. Host: `PairOffer{public_key, salt, tries_left}`, or `Refuse{CODE_PAIRING_CLOSED}`.
3. Both: `shared` = X25519 of the two keys. `key` = HKDF-SHA-256(ikm = `shared`, salt = `salt`, info = "hermessim pair v2", 32 bytes).
4. Phone: `PairProof{proof}`, where `proof` = HMAC-SHA-256(`key`, phone key ‖ host key ‖ code as 6 ASCII digits ‖ `install_id`).
5. Host: when the proof is right it pins `install_id`, stops showing the code and waits for `Hello`. When it is wrong it answers `Refuse{CODE_PAIRING_WRONG, tries_left}`. After three wrong proofs it makes a new code; `tries_left` then counts for the new code.

The proof covers the `install_id` of the `Hello` that the host refused on the same link, so a phone says `Hello` before it starts to pair.

A host that has a pinned phone takes a `Hello` only with that `install_id`. Pairing a phone again, also from a known Bluetooth address, needs the code again.

Known limit: this stops a device that does not know the code. It does not stop an attacker who relays the Bluetooth pairing itself and can try all codes offline against one proof; that needs a PAKE (CPace or SPAKE2), which stage 1 does not have.

## Limits

| What                                     | Value         |
|------------------------------------------|---------------|
| Frame body                               | 1024 bytes    |
| Message                                  | 262 144 bytes |
| Limit before the first CREDIT            | 4096 bytes    |
| Replies the host keeps for resume        | 64            |
| Blocked numbers, blocked hotspot devices | `HostInfo`    |

## Test vectors

Each `.json` file in `vectors/` is a JSON list of cases; `playout.txt` is a list of lines, so that the host's daemon can read it without a JSON parser. `tools/vectors.py` writes them from this document's and `../README.md`'s rules and `protoc`; run it again after a change and commit the result.

| File              | Case fields                                                                                                                                                                                                                                       | What a test does                                                                                                                              |
|-------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------|
| `frames.json`     | `name`, `frames` (type, more, stream, body hex), `bytes` hex                                                                                                                                                                                      | encodes the frames to `bytes`; decodes `bytes` to the frames                                                                                  |
| `messages.json`   | `name`, `stream`, `packet` hex, `max_body`, `bytes` hex                                                                                                                                                                                           | cuts `packet` into DATA frames and gets `bytes`; reads `bytes` and gets `packet`                                                              |
| `interleave.json` | `name`, `bytes` hex, `messages` (stream, packet hex) in the order they complete                                                                                                                                                                   | reads `bytes` and gets the messages in that order                                                                                             |
| `packets.json`    | `name`, `text` (protobuf text form), `bytes` hex                                                                                                                                                                                                  | builds the packet from its fields and gets `bytes`; parses `bytes` and gets the fields                                                        |
| `pairing.json`    | keys, salt, code, install id, `key` hex, `proof` hex                                                                                                                                                                                              | derives `key` and `proof`                                                                                                                     |
| `audio.json`      | `stream` (L2CAP bytes, packets, skipped bytes, the rest that waits); `keys` (X25519 secrets, `audio_id`, `p2h`, `h2p`, `datagrams`)                                                                                                               | reads each stream and gets its packets, skipped count and rest; derives the path keys; seals each datagram and gets its bytes, and opens them |
| `stun.json`       | `messages` (the RFC 5769 messages and each with one bit of its MESSAGE-INTEGRITY changed: bytes, key, type, transaction id, whether MESSAGE-INTEGRITY holds, the XOR-MAPPED-ADDRESS); `addresses` (an IPv4 and an IPv6 peer with their XOR value) | decodes each message, checks its MESSAGE-INTEGRITY with the key and reads its address; encodes each address and gets its value                |
| `playout.txt`     | `scenario`, `put <tick> <ticks>`, `take <result>`, `count <received> <lost> <late>`                                                                                                                                                               | feeds the puts and takes to the playout rule and gets each take's result and the counters                                                     |
