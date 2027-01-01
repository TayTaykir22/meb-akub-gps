import { invoke } from "@tauri-apps/api/core";
import { PointIcon } from "./PointIcon";
import { symbol, symbols, fallbackLayer } from "./mapPolicy";
import { pointId, pointLabel, staleFix } from "./model";
import { DeleteButton } from "./Master";
import L from "leaflet";
import "leaflet/dist/leaflet.css";
import { useEffect, useState, useRef } from "react";
import { area } from "@turf/area";
import { gpx, kml } from "@tmcw/togeojson";
import {
  MapPinned,
  FolderOpen,
  Ruler,
  Undo2,
  LocateFixed,
  Layers,
  Maximize,
  Minimize,
} from "lucide-react";
import {
  Point,
  Person,
  Snapshot,
  Entry,
  ll,
  dd,
  distance,
  Call,
  point,
} from "./model";
import { sectorMark, worksiteMark, outline, palette } from "./insaragTheme";
type Props = {
  inspect: (selection: { sector: string; code: string }) => void;
  s: Snapshot;
  people: Person[];
  items: Entry[];
  alarms: Entry[];
  focus?: Point;
  tool: string;
  points: Point[];
  setPoints: (p: Point[]) => void;
  select: (tool: string) => void;
  run: Call;
  error: (t: string) => void;
  now: number;
};
export function measure(pts: Point[]) {
  const path = pts.map(ll);
  let length = 0;
  for (let i = 1; i < path.length; i++)
    length += path[i].distanceTo(path[i - 1]);
  if (path.length < 3) return distance(length);
  const m = area({
    type: "Polygon",
    coordinates: [[...pts, pts[0]].map((p) => [p.lon, p.lat])],
  });
  return (
    "Hat " +
    distance(length) +
    " • Çevre " +
    distance(length + path[0].distanceTo(path.at(-1)!)) +
    " • " +
    (m < 1e6 ? Math.round(m) + " m²" : (m / 1e6).toFixed(3) + " km²")
  );
}
const labels: Record<string, string> = {
  base: "Komuta noktasını seçin",
  poly: "Sektör köşelerini işaretleyin",
  pin: "Seçilen sektör içinde nokta işaretleyin",
  site: "Enkaz konumunu seçin",
  measure: "Ölçüm noktalarını seçin",
  sos: "Acil konumu seçin",
};
const local =
  (navigator.userAgent.includes("Windows")
    ? "http://akubtile.localhost"
    : "akubtile://localhost") + "/{z}/{x}/{y}";
function tag(t: string) {
  const el = document.createElement("span");
  el.textContent = t;
  return el;
}
function offline(p: Person, now: number) {
  return staleFix(p, now) || (!!p.off && !p.radioPosition);
}

function Trail({map, hash, person, color, revision, onFailure}: {
  map: L.Map; hash: string; person: Person; color: string; revision: number;
  onFailure: (id: string, failed: boolean) => void;
}) {
  const line = useRef<L.Polyline | null>(null);
  useEffect(() => {
    const layer = L.polyline([], {color, weight: 4, opacity: .9, interactive: false}).addTo(map);
    line.current = layer;
    return () => { layer.remove(); line.current = null; };
  }, [map, color]);
  useEffect(() => {
    let active = true;
    invoke<[number,number][]>("dispatch", {op:"map_trail", body:{hash, person:person.id}})
      .then(points => {
        if (!active) return;
        line.current?.setLatLngs(points).bringToBack();
        onFailure(person.id, false);
      })
      .catch(() => {
        if (!active) return;
        line.current?.setLatLngs(person.trail.map(ll));
        onFailure(person.id, true);
      });
    return () => { active = false; };
  }, [map, color, hash, person.id, person.posTime, person.node, revision]);
  return null;
}

export default function TacticalMap({
  inspect,
  s,
  people,
  items,
  alarms,
  focus,
  tool,
  points,
  setPoints,
  select,
  run,
  error,
  now,
}: Props) {
  const div = useRef<HTMLDivElement>(null),
    map = useRef<L.Map | null>(null);
  const [layer, setLayer] = useState("local"),
    [xy, setXY] = useState(""),
    [full, expand] = useState(false),
    [rev, refresh] = useState(0),
    [missing, miss] = useState(false);
  const [fallback, dropped] = useState(false);
  const centered = useRef("");
  useEffect(() => {
    const offline = () => {
      if (layer !== "local") { dropped(true); setLayer("local"); }
    };
    if (!navigator.onLine) offline();
    window.addEventListener("offline", offline);
    return () => window.removeEventListener("offline", offline);
  }, [layer]);
  const [pinKey, pickPin] = useState("");
  const selectedPin = items.find(e => e.kind === "PIN" && pointId(e) === pinKey);
  useEffect(() => { pickPin(""); }, [s.room.hash, tool]);
  const [trailMenu, show] = useState(false);
  const [trails, selectTrails] = useState(new Map<string, string>());
  const [unavailable, setUnavailable] = useState(new Set<string>());
  const trailBox = useRef<HTMLDivElement>(null);
  function reportTrail(id: string, failed: boolean) {
    setUnavailable(old => {
      if (old.has(id) === failed) return old;
      const next = new Set(old);
      if (failed) next.add(id); else next.delete(id);
      return next;
    });
  }
  useEffect(() => {
    if (!trailMenu) return;
    function outside(e: PointerEvent) {
      if (!trailBox.current?.contains(e.target as Node)) show(false);
    }
    function escape(e: KeyboardEvent) { if (e.key === "Escape") show(false); }
    document.addEventListener("pointerdown", outside);
    document.addEventListener("keydown", escape);
    return () => {
      document.removeEventListener("pointerdown", outside);
      document.removeEventListener("keydown", escape);
    };
  }, [trailMenu]);
  function toggleTrail(id: string) {
    selectTrails(old => {
      const next = new Map(old);
      if (!next.delete(id)) {
        const used = new Set(next.values());
        let i = 0;
        while (used.has(`hsl(${(i * 137.508) % 360} 95% 65%)`)) i++;
        next.set(id, `hsl(${(i * 137.508) % 360} 95% 65%)`);
      }
      return next;
    });
  }
  useEffect(() => {
    const m = L.map(div.current!, {
      attributionControl: false,
      preferCanvas: true,
      maxZoom: 24,
      minZoom: 0,
    }).setView(s.room.base ? ll(s.room.base) : [39, 35], s.room.base ? 13 : 6);
    map.current = m;
    L.control.attribution({ prefix: false }).addTo(m);
    L.control.scale({ imperial: false }).addTo(m);
    m.on("mousemove", (e) =>
      setXY(dd({ lat: e.latlng.lat, lon: e.latlng.lng })),
    );
    const observer = new ResizeObserver(() => m.invalidateSize());
    observer.observe(div.current!);
    const esc = (e: KeyboardEvent) => {
      if (e.key === "Escape") expand(false);
    };
    window.addEventListener("keydown", esc);
    return () => {
      observer.disconnect();
      m.remove();
      map.current = null;
      window.removeEventListener("keydown", esc);
    };
  }, []);
  useEffect(() => {
    const m = map.current!;
    const click = (e: L.LeafletMouseEvent) => {
      const p = { lat: e.latlng.lat, lon: e.latlng.lng };
      if (tool === "base") {
        run("config", { key: "base", value: p }).then(
          () => select(""),
          () => {},
        );
        return;
      }
      if (tool)
        setPoints(["site", "pin", "sos"].includes(tool) ? [p] : [...points, p]);
    };
    m.on("click", click);
    return () => {
      m.off("click", click);
    };
  }, [tool, points, run]);
  useEffect(() => {
    // A moving marker can leave the pointer between press and release.
    if (focus && point(focus)) map.current!.setView(ll(focus), 16, { animate: false });
  }, [focus]);
  useEffect(() => {
    miss(false);
    if (s.transport==="LORA_MESH_ONLY" && layer!=="local") {setLayer("local"); return;}
    if (layer === "local" && !s.tile) return;
    const m = map.current!;
    if (layer === "local" && !fallback && s.tileCenter && centered.current !== s.tile + rev && (rev || !s.room.base)) {
      centered.current=s.tile + rev;
      const [a, b, z] = s.tileCenter;
      m.setView([a, b], z);
    }
    const tiles = L.tileLayer(
      layer === "osm"
        ? "https://tile.openstreetmap.org/{z}/{x}/{y}.png"
        : layer === "sat"
          ? "https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/{z}/{y}/{x}"
          : local + "?v=" + rev,
      {
        maxZoom: 24,
        maxNativeZoom: layer === "local" ? 24 : 19,
        attribution:
          layer === "osm"
            ? "© OpenStreetMap contributors"
            : layer === "sat"
              ? "Esri • Maxar • Earthstar Geographics"
              : "Yerel arşiv",
      },
    );
    let count = 0, failed = 0;
    tiles
      .on("loading", () => {
        count = failed = 0;
      })
      .on("tileload", () => count++)
      .on("tileerror", () => failed++)
      .on("load", () => {
        miss(failed>0 || count===0);
        if (layer!==fallbackLayer(layer,navigator.onLine,failed,count)) {
          dropped(true);
          setLayer("local");
        }
      })
      .addTo(m);
    return () => {
      tiles.off("load");
      tiles.remove();
    };
  }, [layer, s.tile, rev, s.transport]);
  const freshness = people.map((p) => Number(offline(p, now))).join("");
  useEffect(() => {
    const m = map.current!,
      g = L.layerGroup().addTo(m);
    function marker(
      p: Point,
      t: string,
      cls: string,
      char: string,
      stale = false,
    ) {
      const el = tag(char);
      el.className = "mapdot " + cls;
      const icon = L.divIcon({
        className: "pin",
        html: el,
        iconSize: [28, 28],
      });
      const mk = L.marker(ll(p), {
        icon,
        opacity: stale ? 0.55 : 1,
        title: t,
      }).addTo(g);
      mk.bindTooltip(tag(t), {
        permanent: true,
        direction: "bottom",
        offset: [0, 9],
      });
      return mk;
    }
    function labelMarker(
      pos: Point,
      text: string,
      color: string,
      kind: "sector" | "worksite",
      code: string,
      cleared = false,
    ) {
      const el = tag(text);
      el.className = "sar-label" + (cleared ? " complete" : "");
      el.style.setProperty("--sar-tint", color);
      const icon = L.divIcon({
        className: "sar-marker " + kind,
        html: el,
        iconSize: [0, 0],
      });
      const label = L.marker(ll(pos), {
        icon,
        title: text,
        interactive: !tool,
        keyboard: !tool,
      }).addTo(g);
      if (!tool)
        label.on("click", () => {
          expand(false);
          inspect({
            sector: code.split("-")[0],
            code: kind === "sector" ? "" : code,
          });
        });
    }
    for (const e of items) {
      const d = e.data;
      if (e.kind === "POLY") {
        const stage = sectorMark(d.stage);
        L.polygon(d.points.map(ll), {
          ...outline(stage.color),
          interactive: false,
        }).addTo(g);
        labelMarker(d.points[0], String(d.name), stage.color, "sector", d.name);
      } else if (e.kind === "LAYER") {
        try {
          L.geoJSON(d as any, {
            pointToLayer: (_, x) => L.circleMarker(x, { radius: 5 }),
            style: { color: "#be96ff" },
          }).addTo(g);
        } catch {
          error("Katman geometrisi okunamadı");
        }
      } else if (point(d)) {
        if (e.kind === "SEC") {
          const mark = worksiteMark(e.data);
          labelMarker(
            d,
            mark.marker,
            mark.color,
            "worksite",
            e.data.code,
            mark.cleared,
          );
        } else if (e.kind === "PIN") {
          const spec=symbol(e.data.kind);
          const mk = marker(d,pointLabel(e),"site",spec ? "" : "◆");
          const el=mk.getElement()?.querySelector<HTMLElement>(".mapdot");
          if (spec && el) {
            el.style.background=spec[1];
            el.dataset.category=e.data.kind;
            el.innerHTML='<svg width="21" height="21" viewBox="0 0 24 24"><path d="'+spec[2]+'" fill="none" stroke="#08131e" stroke-width="2.3" stroke-linecap="round" stroke-linejoin="round"/></svg>';
          }
          if (!tool) mk.on("click", () => pickPin(pointId(e)));
        }
      }
    }
    if (s.room.base) marker(s.room.base, "Komuta", "base", "★");
    for (const p of people)
      if (p.pos) {
        marker(
          p.pos,
          p.name + (offline(p, now) ? " • Çevrimdışı • Son Konum" : "") + (p.off ? " • Telefon konum paylaşımı kapalı" : ""),
          offline(p, now) ? "stale" : p.type,
          p.type === "radio" ? "◉" : p.type === "app" ? "▯" : "✣",
          offline(p, now),
        );
      }
    for (const a of alarms)
      if (point(a.data)) marker(a.data, "SOS • " + a.sender, "sos", "!");
    if (points.length) {
      const coords = points.map(ll);
      if (coords.length > 2) L.polygon(coords, outline(palette.amber)).addTo(g);
      else L.polyline(coords, { color: palette.amber }).addTo(g);
      coords.forEach((x) =>
        L.circleMarker(x, {
          radius: 5,
          color: palette.amber,
          fillOpacity: 1,
        }).addTo(g),
      );
    }
    return () => {
      g.remove();
    };
  }, [
    people,
    items,
    alarms,
    points,
    s.room.base?.lat,
    s.room.base?.lon,
    freshness,
    tool,
    inspect,
  ]);
  async function load() {
    try {
      const text = await run("load");
      if (!text) return;
      if (/<!DOCTYPE|<!ENTITY/i.test(text)) throw Error();
      const doc = new DOMParser().parseFromString(text, "application/xml");
      const root = doc.documentElement.localName.toLowerCase();
      if (!["gpx", "kml"].includes(root) || doc.querySelector("parsererror"))
        throw Error();
      const data = root === "gpx" ? gpx(doc) : kml(doc),
        bounds = L.geoJSON(data as any).getBounds();
      if (!bounds.isValid()) throw Error();
      await run("create", { kind: "LAYER", data });
      map.current!.fitBounds(bounds, { maxZoom: 16 });
    } catch {
      error("GPX / KML katmanı açılamadı");
    }
  }
  const choose = async (folder: boolean) => {
    if (await run("tiles", { folder }).catch(() => false)) {
      setLayer("local");
      dropped(false);
      refresh((v) => v + 1);
    }
  };
  return (
    <section className={"mapping " + (full ? "full" : "")}>
      <div className="tools">
        <select
          aria-label="Harita kaynağı"
          disabled={s.transport==="LORA_MESH_ONLY"}
          value={layer}
          onChange={(e) => {dropped(false); setLayer(e.target.value)}}
        >
          <option value="local">Yerel harita</option>
          <option value="osm">OSM • Çevrimiçi</option>
          <option value="sat">Uydu • Çevrimiçi</option>
        </select>
        <button title="MBTiles aç" onClick={() => choose(false)}>
          <FolderOpen />
          MBTiles
        </button>
        <button onClick={() => choose(true)}>XYZ</button>
        <button onClick={load}>
          <Layers />
          GPX / KML
        </button>
        <button
          title={full ? "Tam ekrandan çık" : "Tam ekran"}
          onClick={() => expand(!full)}
        >
          {full ? <Minimize /> : <Maximize />}
        </button>
      </div>
      <div className="map-viewport">
        <div className={"canvas " + (tool ? "cross" : "")} ref={div} />
        {map.current && people.filter(p => trails.has(p.id)).map(p =>
          <Trail key={p.id} map={map.current!} hash={s.room.hash} person={p}
            color={trails.get(p.id)!} revision={s.master?.revision ?? 0} onFailure={reportTrail} />)}
        {selectedPin && <article className="point-popup" aria-label="Nokta ayrıntıları">
          <div className="line"><strong><PointIcon kind={selectedPin.data.kind}/> {pointLabel(selectedPin)}</strong>
            <button aria-label="Kapat" onClick={() => pickPin("")}>×</button></div>
          {selectedPin.data.note && <p>{String(selectedPin.data.note)}</p>}
          <div className="line"><code>{Number(selectedPin.data.lat).toFixed(6)}, {Number(selectedPin.data.lon).toFixed(6)}</code>
            <DeleteButton record={{type:"point",id:pointId(selectedPin),label:pointLabel(selectedPin),hash:s.room.hash,mode:s.room.mode}}
              done={() => {pickPin(""); void run("snapshot");}}/>
          </div>
        </article>}
        <details className="point-key">
          <summary>Nokta simgeleri</summary>
          {Object.keys(symbols).map(k=><div key={k}><PointIcon kind={k}/> {symbols[k][0]}</div>)}
        </details>
        <div className="mapbuttons">
          <button
            title="Komuta noktası belirle"
            className={tool === "base" ? "on" : ""}
            onClick={() => select("base")}
          >
            <MapPinned />
          </button>
          <button
            title="Komutaya odakla"
            disabled={!s.room.base}
            onClick={() => map.current!.setView(ll(s.room.base!), 15)}
          >
            <LocateFixed />
          </button>
          <button
            title="Mesafe ve alan ölç"
            className={tool === "measure" ? "on" : ""}
            onClick={() => select("measure")}
          >
            <Ruler />
          </button>
          <div className="trail-control" ref={trailBox}>
            <button aria-expanded={trailMenu} className={trails.size || trailMenu ? "on" : ""}
              onClick={() => show(!trailMenu)}>İz</button>
            {trailMenu && <section className="trail-menu" aria-label="Personel izleri">
              <div className="line"><strong>Personel izleri ({trails.size})</strong>
                <button disabled={!trails.size} onClick={() => selectTrails(new Map())}>Temizle</button>
              </div>
              {!people.length && <p>Henüz personel yok</p>}
              {people.map(p => <label key={p.id}>
                <input type="checkbox" checked={trails.has(p.id)} onChange={() => toggleTrail(p.id)}
                  style={{accentColor:trails.get(p.id)}} />
                <span><strong style={{color:trails.get(p.id)}}>{p.name}</strong>
                  <small>{offline(p, now) ? "Çevrimdışı" : "Çevrimiçi"} • Son sinyal {p.last ? new Date(p.last).toLocaleString("tr-TR") : "—"}</small>
                  {!p.pos && <small>Konum yok</small>}
                  {trails.has(p.id) && unavailable.has(p.id) && <small>Geçmiş okunamadı • İz sınırlı</small>}
                </span>
              </label>)}
            </section>}
          </div>
        </div>
        {(fallback || (layer === "local" && !s.tile) || missing) && (
          <div className="mapnote" style={tool ? {bottom:112}:undefined}>
            {fallback && "Ağ veya karo servisi yok • "}
            {layer==="local" && !s.tile ? "MBTiles / XYZ arşivi seçilmedi" :
              missing ? "Bu görünümde karo kapsamı eksik" : "Yerel harita etkin"}
          </div>
        )}
        {tool && (
          <div className="drawing">
            <div>
              {labels[tool]}
              <br />
              {points.length > 0 &&
                (points.length === 1 ? dd(points[0]) : measure(points))}
            </div>
            <button
              title="Geri al"
              onClick={() => setPoints(points.slice(0, -1))}
            >
              <Undo2 />
            </button>
            <button onClick={() => select("")}>Kapat</button>
          </div>
        )}
      </div>
      <footer>
        <span className="cyan">◉ T1000-E</span>
        <span className="yellow">▯ Uygulama</span>
        <span className="green">✣ Hibrit</span>
        <code>{xy}</code>
      </footer>
    </section>
  );
}
