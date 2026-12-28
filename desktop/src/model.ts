import { forward } from "mgrs";
import { fromLatLon } from "utm";
import { latLng } from "leaflet";
export type Point = { lat: number; lon: number; alt?: number };
export type Body = Record<string, any>;
export type Entry = {
  id: number;
  sender: string;
  author: string;
  packet: string;
  source: string;
  ts: number;
  kind: string;
  data: Body;
};
export type SavedRoom = readonly [
  code: string,
  mode: "DRILL" | "REAL",
  hash: string,
];
export type Snapshot = {
  lan?: string;
  lanReady?: boolean;
  master?: {
    uid: string;
    revision: number;
    rooms: string[];
    pending: number;
    failed: number;
  };
  room: {
    code: string;
    hash: string;
    mode: string;
    cloud: boolean;
    bridge: boolean;
    channel: number;
    port: string;
    base: Point | null;
    expires: number;
  };
  rooms: SavedRoom[];
  state: string;
  mesh: boolean;
  cloud: boolean;
  meshError: string;
  cloudError: string;
  grantWarning?: string;
  ports: string[];
  links: Record<string, string>;
  tile: string;
  tileCenter?: [number, number, number];
  events: Entry[];
  audit: {
    event: number;
    ts: number;
    action: string;
    reason: string;
    actor: string;
  }[];
  queued: number;
  self: string;
};
export type Call = (op: string, body?: Body) => Promise<any>;
export const src: Record<string, string> = {
  LOCAL: "Komuta",
  MESH: "LoRa",
  CLOUD: "Bulut",
  LAN: "Merkez",
};
export function point(d: Body): d is Point {
  return (
    Number.isFinite(d.lat) &&
    Number.isFinite(d.lon) &&
    Math.abs(d.lat) <= 90 &&
    Math.abs(d.lon) <= 180
  );
}
export const ll = (p: Point) => latLng(p.lat, p.lon);
export const dd = (p: Point) => p.lat.toFixed(6) + ", " + p.lon.toFixed(6);
export function grids(p: Point) {
  const deg = (x: number, a: string, b: string) => {
    const t = Math.round(Math.abs(x) * 36000);
    return (
      Math.floor(t / 36000) +
      "°" +
      Math.floor((t % 36000) / 600) +
      "′" +
      ((t % 600) / 10).toFixed(1) +
      "″" +
      (x < 0 ? b : a)
    );
  };
  const dms = deg(p.lat, "N", "S") + " " + deg(p.lon, "E", "W");
  try {
    if (p.lat < -80 || p.lat > 84) throw Error();
    const u = fromLatLon(p.lat, Math.min(p.lon, 179.99999999));
    return {
      DD: dd(p),
      DMS: dms,
      UTM:
        u.zoneNum +
        u.zoneLetter +
        " " +
        Math.round(u.easting) +
        " " +
        Math.round(u.northing),
      MGRS: forward([p.lon, p.lat], 5),
    };
  } catch {
    return { DD: dd(p), DMS: dms, UTM: "Kapsam dışı", MGRS: "Kapsam dışı" };
  }
}
export const distance = (m: number) =>
  m < 1000 ? Math.round(m) + " m" : (m / 1000).toFixed(2) + " km";
export function vector(a: Point, b: Point) {
  const r = Math.PI / 180,
    y = Math.sin((b.lon - a.lon) * r) * Math.cos(b.lat * r),
    x =
      Math.cos(a.lat * r) * Math.sin(b.lat * r) -
      Math.sin(a.lat * r) * Math.cos(b.lat * r) * Math.cos((b.lon - a.lon) * r);
  return (
    distance(ll(a).distanceTo(ll(b))) +
    " • " +
    (Math.round((Math.atan2(y, x) / r + 360) % 360) % 360) +
    "°"
  );
}
export type Person = {
  id: string;
  node?: string;
  hw: Body;
  app: Body;
  last: number;
  pos?: Point;
  posTime: number;
  trail: Point[];
  type: string;
  name: string;
};
export function fuse(events: Entry[], links: Record<string, string>) {
  const members = new Map<string, Person>();
  for (const e of events) {
    if (!["RADIO", "LOC", "PROFILE", "OFF"].includes(e.kind)) continue;
    const radio = e.kind === "RADIO",
      id = links[e.sender] || e.sender;
    const p: Person = members.get(id) ?? {
      id,
      hw: {},
      app: {},
      last: 0,
      posTime: 0,
      trail: [],
      type: "",
      name: "",
    };
    members.set(id, p);
    if (radio) p.node = e.sender;
    const dest = radio ? p.hw : p.app;
    if (e.kind === "OFF") {
      p.app.status = "Paylaşım kapalı";
      continue;
    }
    p.last = Math.max(p.last, e.ts);
    for (const [k, v] of Object.entries(e.data))
      if (
        v != null &&
        typeof v !== "object" &&
        !["__proto__", "constructor", "prototype"].includes(k)
      )
        dest[k] = v;
    const time =
      radio && Number.isFinite(e.data.positionTime)
        ? e.data.positionTime
        : e.ts;
    if (point(e.data) && time >= p.posTime) {
      p.pos = e.data;
      p.posTime = time;
      p.trail.push(p.pos);
    }
    p.type = p.node ? (id === p.node ? "radio" : "hybrid") : "app";
    p.name = String(p.app.name || p.hw.name || p.id);
  }
  return Array.from(members.values())
    .filter((p) => p.last)
    .sort((a, b) => b.last - a.last);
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
    if (["POLY", "SEC", "PIN", "LAYER"].includes(e.kind))
      map.set(
        e.kind +
          ":" +
          (e.kind === "POLY"
            ? d.name
            : e.kind === "SEC"
              ? d.code
              : e.kind === "PIN" ? pointId(e) : e.author + ":" + (d.id ?? e.packet)),
        e,
      );
  }
  return [...map.values()];
}
export const age = (ts: number, now: number) => {
  const s = Math.max(0, Math.floor((now - ts) / 1000));
  return s < 60
    ? s + " sn"
    : s < 3600
      ? Math.floor(s / 60) + " dk"
      : Math.floor(s / 3600) + " sa " + Math.floor((s % 3600) / 60) + " dk";
};
export const time = (ts: number) => new Date(ts).toLocaleTimeString("tr-TR");
