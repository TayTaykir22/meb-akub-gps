import type { Entry, Snapshot } from "./model";

// SQLite retains the complete log. Keep the live map, unresolved alarms and
// each sensor's last non-null field even after its history leaves the window.
export function compactHistory(
  events: Entry[], audit: Snapshot["audit"],
  latest: (events: Entry[]) => Entry[], point: (data: Entry["data"]) => boolean,
) {
  if (events.length <= 2000) return events;
  const seen = new Set(audit.filter(a => a.action === "CLOSED").map(a => a.event));
  const deleted = new Set(audit.filter(a => a.action === "DELETE").map(a => a.event));
  const live = events.filter(e => !deleted.has(e.id)).sort((a,b) => a.ts-b.ts || a.id-b.id);
  const selected = new Set(latest(live).map(e => e.id));
  const keep = new Set([...events.slice(-2000), ...live.filter(e => selected.has(e.id))]);
  const patches = new Map<string, Entry>();
  const fields = new Map<string, Entry>();
  for (const e of live) {
    if (e.kind === "SEC") patches.set(e.data.code,e);
    if (e.kind === "SOS" && !seen.has(e.id)) keep.add(e);
    if (!["RADIO","PROFILE","LOC","OFF"].includes(e.kind)) continue;
    const prefix = e.sender + ":" + e.kind + ":";
    fields.set(prefix, e);
    for (const [key, value] of Object.entries(e.data))
      if ((key === 'temp' && value === null) || (value != null && typeof value !== "object")) fields.set(prefix + "field:" + key, e);
    if (point(e.data)) {
      const time = (v: Entry) => v.kind === "RADIO" && Number.isFinite(v.data.positionTime)
        ? v.data.positionTime : v.ts;
      const prior = fields.get(prefix + "position");
      if (!prior || time(e) >= time(prior)) fields.set(prefix + "position", e);
    }
  }
  for (const e of patches.values()) keep.add(e);
  for (const e of fields.values()) keep.add(e);
  // Preserve arrival order for the incremental SQLite cursor.
  return events.filter(e => keep.has(e));
}
