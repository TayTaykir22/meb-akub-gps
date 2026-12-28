# MEB AKUB Komuta Merkezi · 1.3.0

Turkish Windows/macOS command console for the MEB AKUB Android project. The desktop is an independent Tauri v2 application. It requires no Android SDK, Google Services JSON, internet service or radio to start. For release qualification see [Field checks](docs/FIELD-CHECKS.md). For Android pairing see [Field sync](docs/FIELD-SYNC.md) and [AKUB-MESH-v1](docs/PROTOCOL.md).

## Deletion verification

From the checkout root on Windows, install the prerequisites listed below, Node.js 24, JDK 21, and Microsoft Edge. Run the following checks with a local Firebase CLI emulator. The script uses temporary SQLite databases, loopback HTTP, a mock Tauri UI and the demo-akub Firestore emulator. It does not deploy or access operational rooms.

```powershell
npm.cmd ci --prefix desktop
npm.cmd ci --prefix rules-tests
.\desktop\verify-deletions.ps1
```

The deletion worker has its own thread. Its verification IPC checks known document IDs, logical keys, memberships, nested room documents and immutable barriers. The audit panel includes completed rooms. A successful local operation does not imply cloud completion. See [operator instructions](docs/MASTER.md).

## Quick field setup

### Panel controls

- Read [Desktop authority and recovery](docs/MASTER.md) before upgrading. Archive the data directory with the application closed. SQLite upgrades to version 4. Install the updated mobile client and rules together.
- From **Odaya katıl**, select a saved room and choose **Odayı Sil**. Both modes require confirmation and the command passcode. The desktop snapshots all local data before removal and queues permanent Firestore cleanup, including child documents.

- Select a worksite on the map or in the compact sector list to inspect the same record. During drawing, clicks on labels pass through to the map. Select a triage category explicitly. Enter confirmed live and deceased counts, including zero where confirmed. Leave **Beklenen** empty for an unknown count. Missing radio counters render as **?**.
- The digital stamp follows the Android MEB AKUB app's conventions. The hazard line is amber. The frame, divider, triage and status use the category tint. A completed site gets a horizontal stroke through the frame and its map label. Sector stages have a separate palette. These screen colors are MEB AKUB conventions. See [INSARAG Guidelines, Volume II, Manual B, section 6.2](https://insarag.org/wp-content/uploads/2021/06/INSARAG20Guidelines20Vol20II2C20Man20B.pdf#page=45) for physical marking guidance.

- **Saha Ekibi** starts with callsigns only. Select a name to expand its sensors, signal age, grids, pairing and focus controls. **Mesaj Gönder** addresses the public channel with an @callsign prefix. Everyone on the channel can read it.
- **Sektör** groups current worksite reports by sector code, including radio reports received before a polygon. Select a sector to filter the compact list. **Enkaz ekle** suggests a free number in that sector. Select a point on the map, complete the form and save.
- Select a worksite row for its inspection card. Times use the workstation's local clock. A question mark means the count was not supplied. A completed site has a line through the worksite badge. **Haritada Odakla** centers the map. Return with **Çalışma Alanları** or Escape while focus is in the card.
- Use the expanded responder or sector/worksite details for edits and controlled deletion. Remove linked worksites before deleting a sector. **Silme Kuyruğu** displays outstanding removals even when normal Firebase sharing is off.

### Deployment and use

1. Open **Oda oluştur** and choose the mode explicitly. Creation requires 2494. To join, choose **Odaya katıl** and enter the same invitation and mode. Opening a local room is independent of cloud membership. Check the operation badge before entering data. A local room cannot be converted to another mode. The desktop uses the Android 72-hour room lifetime and adopts the server expiry after joining. Keep clocks accurate.
2. Use **MBTiles** to open a raster PNG, JPEG or WebP archive with metadata and TMS rows, or **XYZ** to select a folder containing z/x/y.png, .jpg, .jpeg or .webp. The archive remains in place. MBTiles center metadata, if present, positions the map on import. Otherwise zoom to its coverage. No basemap is bundled. Use licensed offline tiles for each deployment. Online OSM and Esri imagery are explicit selections and disclose the requested map area to their providers. They do not download a region for offline use.
3. Choose the map pin control and click the command post. Use the ruler to measure a path and polygon. **GPX / KML** loads a local overlay up to 8 MB. Use **Sektör** to draw a simple polygon, then select a worksite such as A-1 inside A. Enter ASR, triage, counts, hazards and state. Subsequent reports for the same code are displayed by event time. The journal retains previous reports.
4. Configure matching region, modem preset, channel keys and telemetry intervals on the radios outside this application. Verify the permitted regional plan with your radio administrator. Use a dedicated private channel for each operation. Connect the [Solar Node P1-Pro](https://wiki.seeedstudio.com/get_started_with_meshtastic_solar_node/) using a USB data cable, close other serial clients, select the appropriate channel index **before** selecting the port, then select COM or /dev/cu.*. Check that the link actually becomes live. The USB client uses 115200 baud. Ordinary received radio traffic and cached NodeInfo have no room ID. They are assigned to the selected channel and room.
5. Confirm each [T1000-E](https://wiki.seeedstudio.com/t1000_e_intro/) node ID with the person carrying it. Use the selector on the radio card to pair it with a specific app identity. Unpair by choosing the first entry. Radios and phones can also appear independently. The last observation and GPS fix have separate ages. SNR and RSSI refer to reception at the gateway, potentially from a relay. Unknown temperature, voltage or battery fields may reflect firmware or sensor capabilities. Never infer a responder's wellbeing from a stale fix.
6. **Firebase** enables anonymous authentication, room membership, inbound reads and outbound desktop events. **Bulut Köprüsü** independently authorizes newly received radio events for cloud forwarding. Both switches default off per room and persist. Switching off the bridge pauses pending bridge writes. Re-enabling it resumes those previously authorized writes. A request already in flight may complete. Old unapproved packets are never bulk forwarded.
7. **Telsiz** sends a channel broadcast and queues an Android-compatible cloud chat. **SOS** requires an explicit map point and a second send action. Check the audible alert using the speaker control on every startup. Interact with the window to unlock audio. Acknowledgement is local. **Kayıt** exports GPX, KML, CSV or printable HTML. Open HTML in a browser and choose **Yazdır / PDF olarak kaydet** to produce PDF. CSV and HTML include the journal, HTML includes the audit log, GPX carries geographic features and tracks, KML also includes descriptions. Protect exports as sensitive data.

## Build and package

Use a current stable Rust toolchain via rustup, Node 22.12+ or 24 with npm, Git and the [Tauri platform prerequisites](https://v2.tauri.app/start/prerequisites/). Both lockfiles are committed to the project source. A vendored protoc builds the protobuf subset. First builds download dependencies and bundler tools. Runtime offline use does not require build tools. Run these commands from the repository root containing desktop/ or the extracted source root.

### Windows x64 · PowerShell

Install Visual Studio 2022 Build Tools with Desktop development with C++, MSVC and a Windows SDK. Install WebView2 Runtime before taking the machine offline. Ensure the Windows optional VBScript feature is present for WiX. See [Tauri Windows installers](https://v2.tauri.app/distribute/windows-installer/).

~~~powershell
Set-Location desktop
rustup default stable-msvc
$env:CARGO_BUILD_JOBS = '3'
npm.cmd ci
npm.cmd test
npm.cmd run build
Push-Location src-tauri
cargo test --locked -j 3
Pop-Location
node tests/smoke.mjs
npm.cmd run tauri -- build --bundles nsis,msi
Get-ChildItem .\src-tauri\target\release\bundle -Recurse -File
~~~

Desktop 1.3.3 reads the tr.akub.field client key from ../app/google-services.json during packaging. A standalone checkout can supply AKUB_FIREBASE_API_KEY before building. Release builds fail when neither source is configured. The installed application needs no environment variable. Never supply an admin key. To select a build override from desktop/ use the following commands.

~~~powershell
$config = Get-Content ..\app\google-services.json -Raw | ConvertFrom-Json
$client = $config.client | Where-Object { $_.client_info.android_client_info.package_name -eq 'tr.akub.field' }
$env:AKUB_FIREBASE_API_KEY = $client.api_key[0].current_key
~~~

Artifacts are in src-tauri/target/release/bundle/nsis and bundle/msi. The unpackaged executable is src-tauri/target/release/akub-command.exe. Use `npm.cmd run tauri -- dev` for local development. The smoke test uses installed Microsoft Edge with simulated IPC and does not access a real room.

### macOS · Terminal

Install full Xcode with command line tools, Node and rustup. Use a Mac for packaging. For cloud support export AKUB_FIREBASE_API_KEY in the shell before building. The optional smoke test uses Chrome when BROWSER_CHANNEL=chrome.

~~~bash
cd desktop
xcode-select --install
# After installation finishes
rustup default stable
rustup target add aarch64-apple-darwin x86_64-apple-darwin
export CARGO_BUILD_JOBS=3
npm ci
npm test
npm run build
(cd src-tauri && cargo test --locked -j 3)
BROWSER_CHANNEL=chrome node tests/smoke.mjs
npm run tauri -- build --target universal-apple-darwin --bundles app,dmg
ls -la src-tauri/target/universal-apple-darwin/release/bundle/{macos,dmg}
~~~

For distribution configure Developer ID signing and notarization in the build environment per [Tauri macOS signing](https://v2.tauri.app/distribute/sign/macos/) and [DMG packaging](https://v2.tauri.app/distribute/dmg/). Windows installers should also be signed by the deploying organization. No signing identity is included.

## Architecture and boundaries

The shared contract is in src/insaragTheme.ts. Unit tests snapshot every combination of triage and worksite status and check the Kotlin tokens when the Android source is present. Use Node 22.13+ or 24 for the TypeScript test runner. The Edge smoke test also creates a new simulated worksite and compares computed CSS across the list, card and map.

| Component | Responsibility |
|---|---|
| src-tauri/src/main.rs | Typed Tauri command boundary, native file dialogs, app-data SQLite path and akubtile protocol |
| migrations/001.sql and sync/coordinator.rs under src-tauri | WAL, FULL durability, immutable events, per-room links, audit, outbox and transactional snapshots |
| src-tauri/src/serial/meshtastic.rs | Independent serial reader, port discovery, config handshake, watchdog, queue acceptance and retries |
| src-tauri/src/sync/cloud.rs | Anonymous Auth, OS credential store, Firestore REST polling, Android packet mapping and deterministic document writes |
| src-tauri/src/map and export | Read-only offline tiles and report writers |
| src/model.ts, main.tsx, Map.tsx, Desk.tsx | SQLite snapshot projection, coordinate grids, room selection, Leaflet, personnel, operations and alarms |

Each local event and its destination rows commit together. A failed validation rolls back both. Receiving either link never truncates the journal. The UI polls SQLite every 1.5 seconds in sequence batches. Current projections sort by event time. Only the selected room runs its transports. Outboxes for other rooms resume when reopened before expiry. Mesh sends are paced at ten seconds, SOS first. Check the age of queued commands before reattaching a disconnected transport. The waiting count includes disabled destinations.

Firebase project **meb-akub-gps** uses the existing Android room document, members and entries rules. The client key can be supplied at runtime or compile time. It identifies a Firebase client and is extractable from the executable. Android-restricted API keys may require a separately provisioned desktop-compatible key. Never include a service account. The anonymous refresh token goes to Windows Credential Manager or macOS Keychain. Preserve credentials and the original database together. This console does not deploy rules.

REST polls the updated index at six-second intervals when healthy, with a replay boundary and exponential retry. Failed writes remain queued. Server writes use deterministic IDs, create preconditions and server timestamps. Radio bridge events use a chat envelope with an optional attached point and desktop extension. They cannot claim another user's live document. Standard Android clients receive compatible chat, site and sector bodies. Android 2.4 implements the compact BLE bridge and LAN-first transport. Remote document removals are not streamed by REST queries. Previously observed history remains locally visible. Overwritten phone live locations between polls cannot be reconstructed.

Creation and deletion prompts are local access gates. Keep room invitations, command credentials and backups private. Provision a trusted per-room desktop UID using [the administrator guide](docs/MASTER.md). The desktop retains a local deletion journal for both modes.

A transport-state indicator describes recent client connectivity only. A radio queue acknowledgement cannot prove end-to-end delivery. Radio interference, channel congestion, power loss, firmware, cloud limits, missing Android BLE support and disconnected periods can all cause gaps. Maintain independent voice and incident logging procedures.
