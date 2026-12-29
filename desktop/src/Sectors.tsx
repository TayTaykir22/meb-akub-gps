import { PointIcon } from "./PointIcon";
import { pointLabel } from "./model";
import { useState, useRef, useEffect, type ReactNode } from "react";
import { ArrowLeft, Crosshair, MapPin, ScanLine } from "lucide-react";
import { Entry, Person, Point, grids, point } from "./model";
import { measure } from "./Map";

import {
  worksiteMark,
  sectorMark,
  tint,
  riskText,
  count,
  assessments,
} from "./insaragTheme";
export function WorksiteRow({
  entry,
  onOpen,
}: {
  entry: Entry;
  onOpen: () => void;
}) {
  const m = worksiteMark(entry.data);
  return (
    <button
      className="site-row"
      data-code={entry.data.code}
      style={tint(m.color)}
      onClick={onOpen}
    >
      <strong>{String(entry.data.code)}</strong>
      <span>{m.label}</span>
    </button>
  );
}
const order = new Intl.Collator("tr", { numeric: true });
const parent = (e: Entry) => String(e.data.code).split("-")[0];
// A compact LoRa worksite may arrive before the polygon does.
export function sectorNames(items: Entry[]) {
  const names = new Set<string>();
  for (const item of items) {
    if (item.kind === "POLY") names.add(String(item.data.name));
    if (item.kind === "SEC") names.add(parent(item));
  }
  return Array.from(names).sort(order.compare);
}
type Actions = {
  focus: (p: Point) => void;
  remove: (entry: Entry) => ReactNode;
};
type BrowserProps = Actions & {
  opened: string;
  open: (code: string) => void;
  children: ReactNode;
  items: Entry[];
  people: Person[];
  names: string[];
  selected: string;
  choose: (name: string) => void;
};

function stamp(ts: number) {
  const date = new Date(ts);
  const pairs = [
    date.getDate(),
    date.getMonth() + 1,
    date.getHours(),
    date.getMinutes(),
  ].map((n) => String(n).padStart(2, "0"));
  return pairs[0] + "/" + pairs[1] + " " + pairs[2] + ":" + pairs[3];
}
function coordinates(p: Point) {
  return (
    Math.abs(p.lat).toFixed(6) +
    "° " +
    (p.lat < 0 ? "S" : "N") +
    ", " +
    Math.abs(p.lon).toFixed(6) +
    "° " +
    (p.lon < 0 ? "W" : "E")
  );
}
export function WorksiteCard({
  entry,
  people,
  focus,
  remove,
  close,
}: Actions & { entry: Entry; people: Person[]; close: () => void }) {
  const [grid, change] = useState<"DD" | "UTM" | "MGRS">("DD");
  const panel = useRef<HTMLElement>(null);
  useEffect(() => {
    panel.current?.focus({ preventScroll: true });
    panel.current?.scrollIntoView({ block: "nearest" });
  }, []);
  const d = entry.data;
  const team =
    d.team ||
    d.callsign ||
    people.find((p) => p.id === entry.sender || p.node === entry.sender)
      ?.name ||
    (entry.source === "LOCAL" ? "Komuta" : entry.sender);
  const mark = worksiteMark(d);
  const pos = point(d) ? d : null;
  const counters = [
    ["L", "Canlı", d.living],
    ["D", "Vefat", d.deceased],
    ["Beklenen", "Beklenen", d.trapped],
  ];
  return (
    <article
      className="inspection"
      style={tint(mark.color)}
      aria-label={d.code + " çalışma alanı"}
      tabIndex={-1}
      ref={panel}
      onKeyDown={(e) => {
        if (e.key === "Escape") close();
      }}
    >
      <div className="line">
        <button className="return" onClick={close}>
          <ArrowLeft />
          Çalışma Alanları
        </button>
        {remove(entry)}
      </div>
      <div className="android-stamp">
        <div className="risks">{riskText(d.hazardsMask)}</div>
        <div className={"stamp " + (mark.cleared ? "complete" : "")}>
          <strong>{String(d.code)}</strong>
          <div title={assessments[d.asr - 1]}>
            {String(team)} • ASR-{String(d.asr)} •{" "}
            {stamp(Number.isFinite(d.modified) ? d.modified : entry.ts)}
          </div>
        </div>
        <div className="classification">
          <b aria-label={"Triyaj " + mark.category}>{mark.category}</b>
          <strong>{mark.label}</strong>
        </div>
        <div className="counts">
          {counters.map(([tag, title, num]) => (
            <div key={tag} title={title}>
              <small>{tag}</small>
              <b>{count(num)}</b>
            </div>
          ))}
        </div>
      </div>{" "}
      <small>Kaynak • {({LOCAL:"Komuta",MESH:"LoRa",CLOUD:"Firebase",LAN:"Merkez"} as Record<string,string>)[entry.source] || "Bilinmiyor"} · {
        d.conflictState==="CONFLICT"?"Çakışma":entry.source==="MESH"?"Kısmi":d.conflictState==="SYNCED" || d.updatedAtServer || entry.source==="CLOUD"?"Eşitlendi":"Onay bekliyor"
      }{entry.patchSource && entry.source!=="MESH" ? " · Kısmi LoRa güncellemesi":""}{d.revision ? " · r"+d.revision : ""}</small>
      {pos && (
        <>
          <div className="coord-switch">
            {(["DD", "UTM", "MGRS"] as const).map((key) => (
              <button
                key={key}
                aria-pressed={grid === key}
                onClick={() => change(key)}
              >
                {key}
              </button>
            ))}
          </div>
          <code>
            <MapPin />
            {grid === "DD" ? coordinates(pos) : grids(pos)[grid]}
          </code>
          <button className="primary" onClick={() => focus(pos)}>
            <Crosshair />
            Haritada Odakla
          </button>
        </>
      )}
    </article>
  );
}

export function SectorBrowser({
  opened,
  open,
  children,
  items,
  people,
  names,
  selected,
  choose,
  focus,
  remove,
}: BrowserProps) {
  const polygon = items.find(
    (e) => e.kind === "POLY" && e.data.name === selected,
  );
  const sites = items
    .filter((e) => e.kind === "SEC" && parent(e) === selected)
    .sort((a, b) => order.compare(a.data.code, b.data.code));
  const current = sites.find((e) => e.data.code === opened);
  const rows = useRef<HTMLDivElement>(null);
  const other = items.filter((e) => e.kind === "PIN" || e.kind === "LAYER");
  return (
    <>
      {!current && children}
      <h2>
        <ScanLine />
        Sektörler<b>{names.length}</b>
      </h2>
      {!names.length ? (
        <p className="hint">Henüz sektör yok. Haritada bir sektör çizin.</p>
      ) : (
        <>
          <div className="sectors" role="group" aria-label="Sektör seçimi">
            {names.map((name) => (
              <button
                key={name}
                aria-pressed={name === selected}
                onClick={() => {
                  choose(name);
                  open("");
                }}
              >
                Sektör {name}
              </button>
            ))}
          </div>
          {current ? (
            <WorksiteCard
              key={opened}
              entry={current}
              {...{ focus, remove, people }}
              close={() => {
                open("");
                requestAnimationFrame(() =>
                  Array.from(rows.current?.querySelectorAll("button") ?? [])
                    .find((row) => row.dataset.code === opened)
                    ?.focus(),
                );
              }}
            />
          ) : (
            <>
              {polygon ? (
                <div
                  className="zone-info"
                  style={tint(sectorMark(polygon.data.stage).color)}
                >
                  <div>
                    <strong>{sectorMark(polygon.data.stage).label}</strong>
                    <small>{measure(polygon.data.points)}</small>
                  </div>
                  <button
                    title="Sektöre odakla"
                    onClick={() => focus(polygon.data.points[0])}
                  >
                    <Crosshair />
                  </button>
                  {remove(polygon)}
                </div>
              ) : (
                <p className="hint">Sektör sınırı henüz alınmadı.</p>
              )}
              <h2>
                Çalışma Alanları<b>{sites.length}</b>
              </h2>
              {!sites.length && (
                <p className="hint">Bu sektörde kayıtlı çalışma alanı yok.</p>
              )}
              <div className="sites" ref={rows}>
                {sites.map((e) => (
                  <WorksiteRow
                    key={e.data.code}
                    entry={e}
                    onOpen={() => open(e.data.code)}
                  />
                ))}
              </div>
            </>
          )}
        </>
      )}
      {other.length > 0 && <h2>İşaretler ve Katmanlar</h2>}
      {other.map((e) => (
        <article key={e.id}>
          <div className="line">
            <strong>
              {e.kind==="PIN" && <PointIcon kind={e.data.kind}/>} {String(
                e.kind === "PIN" ? pointLabel(e) : e.data.name ||
                  (e.kind === "LAYER" ? "Harita katmanı" : "İşaret"),
              )}
            </strong>
            {remove(e)}
          </div>
          {e.kind === "PIN" && point(e.data) && (
            <button onClick={() => focus(e.data as Point)}>
              Haritada Odakla
            </button>
          )}
        </article>
      ))}
    </>
  );
}
