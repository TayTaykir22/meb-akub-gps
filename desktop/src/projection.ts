import type { Body, Entry, Person, Point } from "./model";
export function point(d: Body): d is Point {
  return (
    Number.isFinite(d.lat) &&
    Number.isFinite(d.lon) &&
    Math.abs(d.lat) <= 90 &&
    Math.abs(d.lon) <= 180
  );
}
export function staleFix(p: Pick<Person, "posTime">, now: number) {
  return !(p.posTime > 0) || p.posTime > now || now - p.posTime > 180000;
}

export function fuse(events: Entry[], links: Record<string, string>) {
  const members = new Map<string, Person>();
  const radioFix = new Map<string, {pos: Point; time: number}>();
  for (const e of events) {
    if (!["RADIO", "LOC", "PROFILE", "OFF"].includes(e.kind)) continue;
    const radio = e.kind === "RADIO", id = links[e.sender] || e.sender;
    const p: Person = members.get(id) ?? {
      id, hw: {}, app: {}, last: 0, posTime: 0, trail: [], type: "", name: "",
    };
    members.set(id, p);
    p.last = Math.max(p.last, e.ts);
    if (radio) p.node = e.sender;
    if (e.kind === "OFF") {
      p.off = true;
      const hardware = radioFix.get(id);
      p.pos = hardware?.pos;
      p.posTime = hardware?.time ?? 0;
      p.trail = hardware ? [hardware.pos] : [];
      for (const key of ["lat","lon","alt","positionTime"]) delete p.app[key];
    } else {
      const dest = radio ? p.hw : p.app;
      if (radio && e.data.temp === null) delete dest.temp;
      for (const [k,v] of Object.entries(e.data))
        if (v != null && typeof v !== "object" && !["__proto__","constructor","prototype"].includes(k))
          dest[k] = v;
      const time = e.data.positionTime ?? e.ts;
      if ((radio || e.kind === "LOC") && point(e.data) && Number.isFinite(time) && time > 0) {
        if (!radio) p.off = false;
        if (radio && time >= (radioFix.get(id)?.time ?? 0)) radioFix.set(id,{pos:e.data,time});
        if (time >= p.posTime) {
          p.pos = e.data;
          p.posTime = time;
          p.trail.push(p.pos);
        }
      }
    }
    p.type = p.node ? (id === p.node || p.off ? "radio" : "hybrid") : "app";
    p.name = String(p.app.name || p.hw.name || p.id);
  }
  return Array.from(members.values()).sort((a,b) => b.last - a.last);
}

export function partialSite(e: Entry) {
  return e.kind === "SEC" && (e.source === "MESH" || e.data._field?.kind === "chat" ||
    !["hazardsMask","living","deceased"].every(k => Number.isInteger(e.data[k])));
}

// A radio frame has no assessment counters, hazards, author or document identity.
function combineSite(previous: Entry | undefined, patch: Entry): Entry {
  if (!partialSite(patch)) return patch;
  const data: Body = previous ? {...previous.data} : {code: patch.data.code};
  for (const key of ["lat","lon","asr","triage","status"])
    if (patch.data[key] != null) data[key] = patch.data[key];
  return {...(previous ?? patch), patchSource:patch.source, ts:patch.ts, data};
}
// Use the document key rather than the device-local numeric Pin.id.
export function pointId(e: Entry): string {
  if (e.source === "CLOUD") {
    return /^fs-(.+)-\d{4}-\d{2}-\d{2}T/.exec(e.packet)?.[1] ?? "";
  }
  return e.source === "LAN" ? String(e.data._field?.key ?? "") : e.packet;
}
export function pointLabel(e: Entry) {
  const labels: Record<string,string> = { BASE:"Toplanma / Üs", CLUE:"Kazazede / Bulgu", HAZARD:"Tehlike / Engel", OTHER:"Diğer Nokta", INCIDENT:"Enkaz / Müdahale" };
  return [labels[String(e.data.kind)] || "Nokta", String(e.data.name || "")].filter(Boolean).join(" • ");
}
export function latest(events: Entry[]) {
  const map = new Map<string, Entry>();
  for (const e of events) {
    const d = e.data;
    if (["POLY", "SEC", "PIN", "LAYER"].includes(e.kind)) {
      const key = e.kind +
          ":" +
          (e.kind === "POLY"
            ? d.name
            : e.kind === "SEC"
              ? d.code
              : e.kind === "PIN" ? pointId(e) : e.author + ":" + (d.id ?? e.packet));
      map.set(key, combineSite(map.get(key), e));
    }
  }
  return [...map.values()];
}
