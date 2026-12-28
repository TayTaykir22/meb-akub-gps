# Acceptance checklist · DRILL only

Use non-personal data and an isolated private channel. Keep the gateway and phone time synchronized. Record the app build, firmware, radio configuration, test area, operator, measured latency and any missing reports. Use an independent voice or visual check for every SOS test.

## Before installation

- Verify the checksums from a trusted copy. Confirm WebView2 or the Apple system webview works offline. Standard installer bootstrappers can require internet when a runtime is missing. Obtain signed installers for operational distribution.
- Use the same application data directory and OS key store across restarts. Confirm sufficient disk space for the mission. Prepare encrypted backups, a UPS, a spare gateway and a fallback radio procedure.
- Create a long random DRILL invitation. Check an invalid creation passcode is rejected. Join on a second client without the creation passcode. Confirm that a deliberately mismatched mode fails cloud join without uploading pending events.

## Hardware and continuity

1. Disable internet, select a provisioned channel, then attach the gateway. Confirm configuration completion, node discovery, GPS, reported battery and available environmental fields. Compare a known control point against DD, DMS, UTM and MGRS. Compare signal age with GPS age after a stationary interval.
2. Manually pair one T1000-E with its verified Android identity. Power off the phone. Walk the tracker through at least three known points. Confirm mesh fixes advance and a late cached position does not displace a newer fix.
3. Enable Firebase using an authorized test room. Compare Android chat, sector, worksite and live data. Confirm hybrid status. Disconnect the USB cable and check cloud-only status. Reattach and confirm the selected port automatically reconnects. A changed port name requires reselection.
4. Disconnect both transports. Verify map state persists, issue two test messages, restart the console, then reconnect each link separately. Confirm the same events remain in chronological order. Distinguish radio queue acceptance from actual reception by observing another radio. Test queue rejection, signal loss, battery exhaustion and long outages.
5. With the bridge disabled inspect the test room for absence of radio uploads. Enable the bridge with consent and verify only newly authorized events are queued. Check documents have the commander's authenticated owner UID. Disable again and confirm pending bridge writes pause.
6. Reproduce [wire vectors](PROTOCOL.md) with current timestamps and room prefix using a test sender. Check corrupted and oversized packets, repeated relay IDs and duplicate cloud content. Messages should not double. Complete the Android BLE implementation and hardware tests before claiming automatic phone failover.
7. Test audible alerts after a user gesture, at minimum window size and while the map is full-screen. Verify acknowledgements survive a restart. Ensure the workstation does not suspend, mute or suppress alerts during a shift.

## Data and audit

- Compare an offline TMS archive against the same XYZ tiles. Spot-check zoom coverage away from the command post. Load trusted GPX and KML files. Test a sector with a crossing boundary, a site on its boundary and one outside.
- With isolated data, verify mobile delete denial, command confirmation and passcode rejection, pre-delete backup, restart while offline, delayed authorization and replay protection. Verify child cleanup and audit retention in the emulator. Never use live incident records for these checks.
- Compare GPX/KML in independent GIS software, inspect CSV and save an HTML report to PDF. Verify timestamps and actor IDs. Test backup recovery on a separate machine.
- Measure long-running memory and disk usage at the intended team size. The dashboard keeps active-room history in memory and displays up to 500 trailing positions per responder. The REST initial pull reads all matching documents. Check quotas and data retention before expanding the deployment.
- Validate macOS USB permissions, Keychain access, universal binaries, DMG installation and notarization on actual Intel and Apple Silicon devices.

Do not use this application as the only means of emergency notification. Document any gap and obtain operational sign-off before real deployment.