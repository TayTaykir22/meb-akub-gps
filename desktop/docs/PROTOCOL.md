# AKUB-MESH-v1

The canonical codec is [akub_mesh.rs](../src-tauri/src/protocol/akub_mesh.rs). The Android 2.4 implementation uses MeshBridge.kt and MeshReceive.kt. See [Field sync](FIELD-SYNC.md).

## Transport

Use one complete UTF-8 payload in a Meshtastic decoded Data packet per event. There is no BOM, NUL terminator, CR/LF, fragmentation, escaping or JSON wrapping. The upper limit of **120 bytes includes the checksum and separators**. Check Kotlin `toByteArray(Charsets.UTF_8).size` before enqueueing. Use port 256 (PRIVATE_APP) for structured packets or port 1 (TEXT_MESSAGE_APP) for text compatibility. Desktop sends SEC on 256 and MSG/SOS on 1. Ordinary non-prefixed port 1 text appears as a channel message from the originating node. Discard malformed A1 packets.

Android uses its paired radio's [Meshtastic client API](https://meshtastic.org/docs/development/device/client-api/) to send a serialized ToRadio with packet.decoded.payload, selected channel and broadcast destination 0xffffffff. Drain FromRadio on BLE notifications. The USB-only prefix is **not** part of BLE or the application payload. USB framing is 94 C3 followed by a big-endian 16-bit body length (1–512) and a protobuf message. The [proto subset](../src-tauri/proto/mesh.proto) follows the [Meshtastic definitions](https://github.com/meshtastic/protobufs/tree/master/meshtastic). Raw Meshtastic positions use E7. A1 positions use E6.

## Grammar

~~~text
A1|TYPE|roomPrefix|senderShortId|tsSec|BODY|CRC
LOC BODY = callsign|role|latE6|lonE6|altM|battery|mode|status
SEC BODY = worksiteCode|asrLevel|triage|latE6|lonE6|status
MSG BODY = text
SOS BODY = callsign|role|latE6|lonE6|text|sosId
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

The checksum only detects corruption. Short IDs, prefixes and radio payloads provide no authentication or authority to delete. Use a dedicated private channel per operation with separately provisioned keys. Channel indices are local to the connected radio. Non-A1 radio telemetry has no room identity. Verify physical device assignments before linking. Bind each originating !node to its eight-hex sender in the room. Android accepts SACK only from an explicitly configured !node:sender:cmd pair. SACK uses port 256. SOS IDs are 16 lowercase hex digits generated once per alert (first 16 hex characters of SHA-256 of a random UUID string). For legacy SOS frames without IDs, receivers use the same hash prefix of the complete wire bytes including CRC. Each command transition queues an immutable SACK and a Firebase sos_state entry. Lifecycle is CREATED → QUEUED → RADIO_SENT → ACKED_BY_CMD → IN_PROGRESS → CLOSED. Firebase delivery is independent and allows command acknowledgement without claiming RADIO_SENT. Apply the highest confirmed command phase even when packets arrive out of order. Android RADIO_SENT means a successful BLE characteristic write. A successful queue status means acceptance by the local radio, not delivery to a responder.
SOS / SACK interoperability vectors

~~~
A1|SOS|0123456789ab|89abcdef|1700000000|Ali|Arama|41000000|26000000|Acil|abcdef0123456789|24D9
A1|SACK|0123456789ab|89abcdef|1700000000|abcdef0123456789|ACKED_BY_CMD|22E4
~~~
