# AKUB-MESH-v1

The canonical codec is [akub_mesh.rs](../src-tauri/src/protocol/akub_mesh.rs). The Android 2.5 implementation uses MeshBridge.kt and MeshReceive.kt. See [Field sync](FIELD-SYNC.md).

## Transport

Use one complete UTF-8 payload in a Meshtastic decoded Data packet per event. There is no BOM, NUL terminator, CR/LF, fragmentation, escaping or JSON wrapping. The upper limit of **120 bytes includes the checksum and separators**. Check Kotlin `toByteArray(Charsets.UTF_8).size` before enqueueing. Use port 256 (PRIVATE_APP) for structured packets or port 1 (TEXT_MESSAGE_APP) for text compatibility. Desktop sends SEC on 256 and MSG/SOS on 1. Ordinary non-prefixed port 1 text appears as a channel message from the originating node. Discard malformed A1 packets.

Android uses its paired radio's [Meshtastic client API](https://meshtastic.org/docs/development/device/client-api/) to send a serialized ToRadio with packet.decoded.payload, selected channel and broadcast destination 0xffffffff. Drain FromRadio through BLE characteristic reads. The USB-only prefix is **not** part of BLE or the application payload. USB framing is 94 C3 followed by a big-endian 16-bit body length (1–512) and a protobuf message. The [proto subset](../src-tauri/proto/mesh.proto) follows the [Meshtastic definitions](https://github.com/meshtastic/protobufs/tree/master/meshtastic). Raw Meshtastic positions use E7. A1 positions use E6.

## Grammar

~~~text
A1|TYPE|roomPrefix|senderShortId|tsSec|BODY|CRC
LOC BODY = callsign|role|latE6|lonE6|altM|battery|mode|status
SEC BODY = worksiteCode|asrLevel|triage|latE6|lonE6|status
MSG BODY = text
SOS BODY = callsign|role|latE6|lonE6|text|sosId[|quality]
SACK BODY = sosId|phase
~~~

* The literal A1 is the short version marker. TYPE is uppercase. All fields are mandatory. Use ASCII pipes, no embedded pipes, blank fields or control characters. Encode human text as UTF-8 without case conversion. Reuse exactly the same text across both transports.
* roomPrefix is the first 12 lowercase hexadecimal digits of SHA-256 of the trimmed uppercase ASCII invitation matching `AKUB-[A-Z0-9]{4,24}`. Never send the invitation itself. The receiving operator selects the full room locally.
* senderShortId is the first eight lowercase hex digits of SHA-256 of the UTF-8 anonymous Firebase UID for Android. Persist it for offline use. A desktop uses its persistent installation UUID string instead. Raw nodes appear as ! followed by eight lowercase hexadecimal digits of MeshPacket.from. Manual pairing links the two identifiers for one room.
* tsSec is original UTC Unix seconds (1 through 4294967295). Retain it on retry. Firestore time is milliseconds. Do not use server upload time as event time. Synchronize clocks before deployment. The database rejects events over five minutes ahead.
* Integer fields use base 10 without grouping or leading plus. Multiply WGS84 latitude and longitude by 1,000,000, round nearest with ties away from zero. Limits are ±90000000 and ±180000000. Integer altitude in metres is −12000 to 60000, battery is 0 to 100. Use a single hyphen for either unknown value. LOC mode is D or R and must agree with the selected room. Callsign, role, status and text must fit the total byte budget.
* SEC identifies a worksite in its named parent sector. Code pattern is `[A-Z]{1,3}-[1-9][0-9]{0,4}[a-z]?`. ASR is 1 through 4. Triage is A, B, C or D. Status is ACTIVE, PENDING or CLEARED. Full polygon geometry, hazard flags and victim counts travel via the database and cloud only. A compact SEC can appear before its parent polygon arrives.
* CRC-16/CCITT-FALSE covers the exact bytes starting at A1 and ending at the last body byte **excluding the final pipe and CRC**. Polynomial 0x1021, initial value 0xFFFF, no reflection, no final XOR. Append a pipe and four uppercase hex digits. Check value for ASCII 123456789 is 29B1.

## Conformance vectors

~~~text
A1|LOC|0123456789ab|89abcdef|1700000000|Ada|Sağlık|41100000|26000000|-3|90|D|Hazır|4759
A1|MSG|0123456789ab|89abcdef|1700000000|Dönüş|9BB3
A1|SOS|0123456789ab|89abcdef|1700000000|Ada|A|1000000|-2000000|Yardım|7397
A1|SEC|0123456789ab|89abcdef|1700000000|B-4a|3|C|1000000|-2000000|ACTIVE|FD99
~~~

## Delivery and security

Deduplicate by full room, originating sender and packet ID. For multi-transport replay also match sender, type, original second and the semantic content in Event::logical. MSG uses text, LOC uses rounded position and status, SOS uses the full room and sosId, SEC uses code, ASR, triage and state. Avoid sending two distinct updates with the same semantic key in one second. A compact packet cannot carry all rich cloud metadata. First accepted representation wins for identical logical events. The desktop keeps older history and orders the map by event time.

CRC detects corruption. Radio IDs and room prefixes alone do not prove authority. Use separately provisioned private channels and confirm sender IDs in person. Pair each originating node with its short sender ID for this room. A local Android QR membership can have a provisional sender ID. Recheck the displayed ID after binding a Firebase identity.

### Transport lock and command authorization

* Both clients start in FIREBASE_ONLY unless the operator has confirmed LORA_MESH_ONLY. Restart to apply the lock. Android closes for a manual relaunch. Stop tracking and location sharing first. Desktop reloads automatically. There is no automatic bridge. Desktop jobs for the other transport stay dormant. Android reuses the Room outbox, so switching to Firebase can publish unsent local changes. Avoid switching during an incident.
* Use the same channel index 0–7 on both radios and applications. Default 0. Check the region, radio preset, key and channel names separately. The clients reject a different packet channel and pause sending if firmware reports the chosen channel disabled. Silence cannot identify the remote channel.
* In Firebase mode, select **LoRa yetkisi al** in the active room before going off-grid. A successful device and room grant check authorizes that desktop installation, UID and room for 12 hours. Time is local. Revoke locally or revalidate online. A disconnected radio cannot observe remote grant changes. Incoming allowlisted SOS remains available after expiry. Operator acknowledgement and Mesh SACK dispatch require valid authorization. Offline callers must have an authorized console prepared before departure.
* On Android, verify the radio and displayed sender ID out of band, save the room allowlist using !node:sender:cmd for command nodes only. Reconfirm every 12 hours and after a channel change. Local revocation strips command privileges without dropping SOS reception. The allowlist is an operational trust policy, not a digital signature.
* SACK uses port 256 and the same 16-hex sosId derived from the first 16 SHA-256 hex digits of a random UUID. Keep the original timestamp and incident ID on retries. Generate a new radio packet ID for each retry. Older SOS frames without IDs use the first 16 hash digits of the complete wire bytes including CRC.
* CREATED → QUEUED → SENT_TO_RADIO (legacy RADIO_SENT) indicates local radio handoff. FIREBASE_SENT means Firestore accepted the document. DELIVERED_TO_CMD is a durable command-side receipt. ACKED_BY_CMD → IN_PROGRESS → CLOSED are operator actions. A receipt never stops retries. Apply the highest confirmed phase. Radio retries use 60, 120, 240 then 300 seconds with shared pacing and queue backpressure. Firmware still owns regional duty limits. Firebase retries check the same immutable document instead of appending duplicate alerts.
* The optional final SOS quality token is F plus age in seconds (0–15), S plus age in seconds (>15), or N with both coordinates represented by a single dash each. Firestore uses quality FRESH, STALE or NO_FIX and ageSec when known. Age is measured at creation. Older frames remain readable with unknown age. Upgrade both ends before using extended frames.

SOS / SACK interoperability vectors

~~~
A1|SOS|0123456789ab|89abcdef|1700000000|Ali|Arama|41000000|26000000|Acil|abcdef0123456789|24D9
A1|SACK|0123456789ab|89abcdef|1700000000|abcdef0123456789|ACKED_BY_CMD|22E4
~~~
