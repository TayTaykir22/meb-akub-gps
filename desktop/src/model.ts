import {metricGrid} from "./mapPolicy";
import { latLng } from "leaflet";
export type Point = { lat: number; lon: number; alt?: number };
export type Body = Record<string, any>;
export type Entry = {
  id: number;
  sender: string;
  author: string;
  patchSource?: string;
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
  transport?: "FIREBASE_ONLY"|"LORA_MESH_ONLY";
  commandUntil?: number;
  channelWarning?: string;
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
  invalidWarning?: string;
  ports: string[];
  pendingSites?: Record<string,string>;
  confirmed?: number;
  radioId?: string;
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
export {point,fuse,pointId,pointLabel,latest,staleFix,partialSite} from "./projection";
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
    return {DD:dd(p),DMS:dms,...metricGrid(p.lat,p.lon)};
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
  off?: boolean;
  radioPosition?: boolean;
  trail: Point[];
  type: string;
  name: string;
};
export const age = (ts: number, now: number) => {
  const s = Math.max(0, Math.floor((now - ts) / 1000));
  return s < 60
    ? s + " sn"
    : s < 3600
      ? Math.floor(s / 60) + " dk"
      : Math.floor(s / 3600) + " sa " + Math.floor((s % 3600) / 60) + " dk";
};
export const time = (ts: number) => new Date(ts).toLocaleTimeString("tr-TR");
