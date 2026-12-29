import { PointIcon } from "./PointIcon";
import { symbols } from "./mapPolicy";
import { pointId, pointLabel, staleFix, partialSite } from "./model";
import { DeleteButton, MemberEditor } from "./Master";
import { useState, useEffect, useRef } from "react";
import {
  Crosshair,
  ChevronDown,
  Radio,
  Smartphone,
  Link2,
  Send,
  Siren,
  MessagesSquare,
  ScanLine,
  ClipboardList,
} from "lucide-react";
import {
  Person,
  Snapshot,
  Entry,
  Point,
  grids,
  vector,
  age,
  Call,
  src,
  time,
  point,
  dd,
} from "./model";
import { measure } from "./Map";
import { SectorBrowser, sectorNames } from "./Sectors";
import {
  triage,
  statuses,
  hazards,
  sectors,
  assessments,
} from "./insaragTheme";
const blankSite = {
  code: "",
  team: "Komuta",
  asr: 1,
  triage: "",
  status: "PENDING",
  living: "",
  deceased: "",
  trapped: "",
  hazardsMask: 0,
};
function validCount(value: string) {
  return /^\d{1,4}$/.test(value);
}
type Props = { s: Snapshot; run: Call; focus: (p: Point) => void };
export function Team({
  s,
  run,
  focus,
  people,
  now,
  message,
}: { people: Person[]; now: number; message: (name: string) => void } & Props) {
  const closed=new Set(s.audit.filter(a=>a.action==="CLOSED").map(a=>a.event));
  const urgent=new Set(s.events.filter(e=>e.kind==="SOS" && !closed.has(e.id)).map(e=>s.links[e.sender]||e.sender));
  function badges(p:Person) {
    const low=[p.hw.battery,p.app.battery].some(v=>Number.isFinite(v) && v>=0 && v<=20);
    const emergency=urgent.has(p.id), old=staleFix(p,now);
    return {low,emergency,old,rank:Number(emergency)*4+Number(low)*2+Number(old)};
  }
  const [expanded, expand] = useState<string>();
  const [filter, search] = useState("");
  return (
    <aside>
      <h2>
        <Radio />
        Saha Ekibi <b>{people.length}</b>
        <MemberEditor run={run} />
      </h2>
      <details className="pad">
        <summary>LoRa cihaz izni • {s.radioId}</summary>
        <form onSubmit={ev=>{
          ev.preventDefault();
          const data = new FormData(ev.currentTarget);
          run("link",{node:data.get("node"),sender:data.get("sender")});
        }}>
          <input required name="node" pattern="![a-f0-9]{8}" placeholder="Cihaz !1234abcd" />
          <input required name="sender" pattern="[a-f0-9]{8}" placeholder="Gönderen 1234abcd" />
          <button>Odaya eşleştir</button>
        </form>
        {Object.entries(s.links).map(([node,id])=><button key={node} onClick={()=>run("link",{node,sender:""})}>{node} • {id} iznini kaldır</button>)}
      </details>
      <div className="pad">
        <input
          placeholder="Çağrı adı veya kimlik ara"
          value={filter}
          onChange={(e) => search(e.target.value)}
        />
      </div>
      <div className="scroll">
        {!people.length && (
          <div className="empty">
            <Radio />
            Saha sinyali bekleniyor
            <small>
              Solar Node bağlantısını veya Firebase eşitlemesini açın.
            </small>
          </div>
        )}
        {people
          .filter((p) =>
            (p.name + p.id + p.node)
              .toLocaleLowerCase("tr")
              .includes(filter.toLocaleLowerCase("tr")),
          )
          .sort((a,b)=>badges(b).rank-badges(a).rank)
          .map((p) => {
            const {emergency,low,old}=badges(p);
            const open = expanded === p.id;
            const stale = staleFix(p, now);
            return (
              <article key={p.id} className="responder">
                <button
                  className="person-toggle" aria-label={p.name} aria-description={[emergency?"SOS":"",low?"Düşük pil":"",old?"GPS eski veya yok":""].join(" ")}
                  aria-expanded={open}
                  aria-controls={"info-" + p.id}
                  onClick={() => expand(open ? undefined : p.id)}
                >
                  <i className={stale ? "red" : "green"} />
                  <strong>{p.name}
                    {emergency && <small className="red"> SOS</small>}
                    {low && <small className="yellow"> Pil ≤%20</small>}
                    {old && <small className="yellow"> GPS eski/yok</small>}
                  </strong>
                  <ChevronDown />
                </button>
                <div id={"info-" + p.id} hidden={!open}>
                  {open && (
                    <div className="person-details">
                      <div className="line">
                        <strong>{p.off ? "Konum paylaşımı kapalı" : p.app.status || "Durum bilinmiyor"}</strong>
                        <span
                          className={
                            p.type === "hybrid"
                              ? "green"
                              : p.node
                                ? "cyan"
                                : "yellow"
                          }
                        >
                          {p.type === "hybrid"
                            ? "Hibrit"
                            : p.node
                              ? "T1000-E"
                              : "Uygulama"}
                        </span>
                      </div>
                      <div className="muted">
                        {p.app.role} • {p.id}
                        {p.type === "hybrid" ? " / " + p.node : ""}
                      </div>
                      <div className="line">
                        <span className={now - p.last > 180000 ? "red" : "green"}>
                          Son sinyal{now - p.last > 180000 ? " • Eski" : ""} •{" "}
                          {age(p.last, now)}
                        </span>
                        {p.pos && (
                          <span
                            className={stale ? "red" : ""}
                          >
                            GPS {stale ? "• Eski • " : ""}{age(p.posTime, now)}
                          </span>
                        )}
                      </div>
                      {p.node && (
                        <div className="sensors">
                          <Radio /> %{p.hw.battery ?? "–"} · {!Number.isFinite(p.hw.temp) ? "—" : p.hw.temp + " °C"} · {p.hw.snr ?? "–"} dB · {p.hw.rssi ?? "–"} dBm
                        </div>
                      )}
                      {p.app.battery >= 0 && (
                        <div className="sensors">
                          <Smartphone /> %{p.app.battery}
                        </div>
                      )}
                      {p.pos ? (
                        <>
                          <div className="coords">
                            {Object.entries(grids(p.pos)).map(
                              ([key, value]) => (
                                <div key={key}>
                                  <label>{key}</label>
                                  {value}
                                </div>
                              ),
                            )}
                          </div>
                          <div className="line">
                            <span>Rakım {p.pos.alt ?? "–"} m</span>
                            {s.room.base && (
                              <span>{vector(s.room.base, p.pos)}</span>
                            )}
                          </div>
                          <button onClick={() => focus(p.pos!)}>
                            <Crosshair />
                            Haritada Odakla
                          </button>
                        </>
                      ) : (
                        <small>Konum alınmadı</small>
                      )}
                      <button
                        title="Çağrı adıyla tüm kanala mesaj yaz"
                        onClick={() => message(p.name)}
                      >
                        <Send />
                        Mesaj Gönder
                      </button>
                      <div className="row">
                        <MemberEditor person={p} run={run} />
                        <DeleteButton
                          record={{
                            type: "member",
                            id: p.id,
                            label: p.name + " • " + p.id,
                            hash: s.room.hash,
                            mode: s.room.mode,
                          }}
                          done={() => {
                            expand(undefined);
                            void run("snapshot");
                          }}
                        />
                      </div>
                      {p.node && (
                        <label className="row">
                          <Link2 />
                          <select
                            aria-label="Telsiz eşleştirme"
                            value={s.links[p.node] || ""}
                            onChange={(e) =>
                              run("link", {
                                node: p.node,
                                sender: e.target.value,
                              })
                            }
                          >
                            <option value="">Uygulama ile eşleştir</option>
                            {people
                              .filter(
                                (a) =>
                                  a.type === "app" ||
                                  (a === p && p.type === "hybrid"),
                              )
                              .map((a) => (
                                <option value={a.id} key={a.id}>
                                  {a.name} • {a.id}
                                </option>
                              ))}
                          </select>
                        </label>
                      )}
                    </div>
                  )}
                </div>
              </article>
            );
          })}
      </div>
    </aside>
  );
}
export function Desk({
  setPoints,
  selection,
  address,
  people,
  s,
  run,
  focus,
  points,
  tool,
  select,
  events,
  items,
}: {
  setPoints: (points: Point[]) => void;
  address?: { name: string };
  selection?: { sector: string; code: string };
  people: Person[];
  events: Entry[];
  items: Entry[];
  points: Point[];
  tool: string;
  select: (t: string) => void;
} & Props) {
  const [tab, page] = useState(0),
    [msg, write] = useState(""),
    [name, sector] = useState("A"),
    [stage, phase] = useState("PENDING");
  const editing = useRef<Entry | null>(null);
  const [reportMode, setReportMode] = useState("current");
  const [site, edit] = useState(blankSite);
  const ready =
    points.length > 0 &&
    site.team.trim().length > 0 &&
    !!site.triage &&
    validCount(site.living) &&
    validCount(site.deceased) &&
    (validCount(site.trapped) || (!site.trapped && editing.current?.data.trapped == null));
  const [limit, more] = useState(100);
  const [category,categorySet]=useState("BASE");
  const [pinName,rename]=useState("");
  const [chosen, choose] = useState("");
  const [opened, open] = useState("");
  useEffect(() => {
    if (selection) {
      page(1);
      choose(selection.sector);
      open(selection.code);
    }
  }, [selection]);
  const names = sectorNames(items);
  const selected = names.includes(chosen) ? chosen : names[0] || "";
  const polygon=items.find(e=>e.kind==="POLY" && e.data.name===selected && e.data.points?.length>=3);
  const [recipient, to] = useState("");
  const composer = useRef<HTMLInputElement>(null);
  useEffect(() => {
    if (address) {
      page(0);
      to(address.name.replace(/[|\x00-\x1f]/g, " ").trim());
      const timer = requestAnimationFrame(() => composer.current?.focus());
      return () => cancelAnimationFrame(timer);
    }
  }, [address]);
  const log = useRef<HTMLDivElement>(null);
  const messages = events.filter((e) => e.kind === "MSG" || e.kind === "SOS");
  useEffect(() => {
    if (log.current) log.current.scrollTop = log.current.scrollHeight;
  }, [messages.length, tab]);
  const remove = (e: Entry) => {
    if (e.kind === "PIN") return <DeleteButton record={{
      type:"point", id:pointId(e), label:pointLabel(e), hash:s.room.hash, mode:s.room.mode
    }} done={() => void run("snapshot")} />;
    if (e.kind !== "SEC" && e.kind !== "POLY") return null;
    const site = e.kind === "SEC";
    const id = String(site ? e.data.code : e.data.name);
    function update() {
      editing.current = e;
      open("");
      select(site ? "site" : "poly");
      const d = e.data;
      if (site) {
        edit({
          code: id,
          team: d.team || "Komuta",
          asr: d.asr,
          triage: d.triage,
          status: d.status,
          living: String(d.living ?? ""),
          deceased: String(d.deceased ?? ""),
          trapped: String(d.trapped ?? ""),
          hazardsMask: d.hazardsMask,
        });
        setPoints([{ lat: d.lat, lon: d.lon }]);
      } else {
        sector(id);
        phase(d.stage);
        setPoints(d.points);
      }
      requestAnimationFrame(() =>
        document.querySelector(".right .scroll")?.scrollTo(0, 0),
      );
    }
    return (
      <>
        {partialSite(e) ? <small>Kısmi LoRa kaydı • Tam değerlendirme bekleniyor</small> : (
          <button className="edit-record" onClick={update}>Düzenle</button>
        )}
        <DeleteButton
          record={{
            type: site ? "worksite" : "sector",
            id,
            label: id,
            hash: s.room.hash,
            mode: s.room.mode,
          }}
          done={() => {
            open("");
            select("");
            void run("snapshot");
          }}
        />
      </>
    );
  };
  const add = async (kind: string, data: object) => {
    try {
      if (kind === "SEC" || kind === "POLY") {
        const original = editing.current;
        data = { ...data, expectedSeq: original?.id ?? 0, baseRevision: original?.data.revision ?? 0 };
      }
      await run("create", { kind, data });
    } catch {
      return;
    }
    select("");
    if (kind === "MSG" || kind === "SOS") {
      write("");
      to("");
    }
    if (kind === "PIN") rename("");
    if (kind === "POLY") choose(name);
    if (kind === "SEC") choose(site.code.split("-")[0]);
  };
  const emergency = tool === "sos";
  const text =
    (!emergency && recipient ? "@" + recipient + " " : "") + msg.trim();
  const bytes = new TextEncoder().encode(text).length;
  const sosBody = {
    ...points[0],
    name: "Komuta",
    role: "Lider",
    text: msg.trim() || "Acil destek",
  };
  const max = emergency
    ? 120 -
      new TextEncoder().encode(
        "A1|SOS|0123456789ab|12345678|1700000000|Komuta|Lider|" +
          Math.round((points[0]?.lat ?? 0) * 1e6) +
          "|" +
          Math.round((points[0]?.lon ?? 0) * 1e6) +
          "||0123456789abcdef|FFFF",
      ).length
    : 75;
  return (
    <aside className="right">
      <div className="tabs">
        {["Telsiz", "Sektör", "Kayıt"].map((n, i) => (
          <button
            className={tab === i ? "on" : ""}
            key={i}
            onClick={() => {
              page(i);
              select("");
            }}
          >
            {i === 0 ? (
              <MessagesSquare />
            ) : i === 1 ? (
              <ScanLine />
            ) : (
              <ClipboardList />
            )}
            {n}
          </button>
        ))}
      </div>
      {tab === 0 ? (
        <>
          <h2>
            Taktik Haberleşme<b>{messages.length}</b>
          </h2>
          <div className="scroll" ref={log}>
            {!messages.length && (
              <div className="empty">
                <MessagesSquare />
                Henüz mesaj yok
                <small>
                  LoRa ve Firebase mesajları burada bir araya gelir.
                </small>
              </div>
            )}
            {messages.length > limit && (
              <button onClick={() => more(limit + 100)}>Önceki mesajlar</button>
            )}
            {messages.slice(-limit).map((e) => (
              <article className={"chat " + e.source} key={e.id}>
                <div className="line">
                  <strong>{String(e.data.name || e.sender)}</strong>
                  <small>
                    {src[e.source]} · {time(e.ts)}
                  </small>
                </div>
                <div>
                  {e.kind === "SOS" && <b className="red">SOS </b>}
                  {String(e.data.text ?? "")}
                  {e.kind==="SOS" && (()=>{
                    const has=(action:string)=>s.audit.some(a=>a.event===e.id && a.action===action);
                    const ack=has("ACKED_BY_CMD")||has("ACK")||has("IN_PROGRESS");
                    const next=has("IN_PROGRESS")?"CLOSED":"IN_PROGRESS";
                    return <div>
                      <small>#{String(e.data.sosId ?? e.id)} • {has("CLOSED")?"Kapandı":has("IN_PROGRESS")?"Müdahalede":ack?"Komuta aldı":"Onay bekliyor"}</small>
                      <small>Mesh {has("RADIO_SENT")?"✓":"—"} · Firebase {has("FIREBASE_SENT")?"✓":"—"}</small>
                      {ack && !has("CLOSED") && <button onClick={()=>run("audit",{id:e.id,action:next,reason:"Komuta SOS"})}>{next==="CLOSED"?"Çağrıyı kapat":"Müdahaleye başla"}</button>}
                    </div>
                  })()}
                </div>
                {point(e.data) && (
                  <button onClick={() => focus(e.data as Point)}>
                    {dd(e.data)}
                  </button>
                )}
              </article>
            ))}
          </div>
          <form
            className="compose"
            onSubmit={(e) => {
              e.preventDefault();
              if (emergency && points[0]) add("SOS", sosBody);
              else if (!emergency && msg.trim()) add("MSG", { text });
            }}
          >
            <div className="line">
              <strong>
                {emergency ? "SOS • Acil çağrı" : "Komuta yayını"}
              </strong>
              <small>
                {bytes}/{max} bayt
              </small>
            </div>
            {recipient && !emergency && (
              <div className="recipient">
                <span>@{recipient} • Tüm kanala açık</span>
                <button
                  type="button"
                  aria-label="Çağrı adını kaldır"
                  onClick={() => to("")}
                >
                  ×
                </button>
              </div>
            )}
            <input
              ref={composer}
              value={msg}
              placeholder={emergency ? "Acil destek" : "Tüm ekibe mesaj…"}
              onChange={(e) => write(e.target.value)}
            />
            <div className="row">
              <button
                type="button"
                className="danger"
                onClick={() => select(emergency ? "" : "sos")}
              >
                <Siren />
                {emergency ? "Vazgeç" : "SOS"}
              </button>
              <button
                className="primary"
                disabled={
                  bytes > max || (emergency ? !points.length : !msg.trim())
                }
              >
                <Send />
                {emergency ? "SOS Gönder" : "Yayınla"}
              </button>
            </div>
            <small>Tüm kanal • Bekleyen işlem {s.queued}</small>
          </form>
        </>
      ) : tab === 1 ? (
        <div className="scroll">
          <SectorBrowser
            {...{
              items: items.map(e=>e.source==="LOCAL" && e.kind==="SEC" && s.pendingSites
                ? {...e,data:{...e.data,conflictState:s.pendingSites[e.id] ?? "SYNCED"}} : e),
              selected,
              choose,
              people,
              focus,
              remove,
              names,
              opened,
              open,
            }}
          >
            <h2>INSARAG</h2>
            <article>
              <div className="row">
                <button
                  className={tool === "poly" ? "on" : ""}
                  onClick={() => { editing.current = null; select("poly"); }}
                >
                  Sektör çiz
                </button>
                <button
                  className={tool === "site" ? "on" : ""}
                  onClick={() => {
                    if (tool === "site") {
                      select("");
                      return;
                    }
                    if (selected) {
                      let n = 1;
                      while (
                        items.some(
                          (e) =>
                            e.kind === "SEC" &&
                            e.data.code === selected + "-" + n,
                        )
                      )
                        n++;
                      edit({
                        ...blankSite,
                        team: site.team,
                        code: selected + "-" + n,
                      });
                    }
                    editing.current = null;
                    select("site");
                  }}
                >
                  Enkaz ekle
                </button>
              </div>
              <button className={tool==="pin"?"on":""} disabled={!polygon && tool!=="pin"}
                onClick={()=>select(tool==="pin"?"":"pin")}>Nokta ekle</button>
              {!polygon && <p role="status" className="yellow">Nokta eklemek için geçerli bir sektör çizin veya seçin.</p>}
              {tool==="pin" && polygon && (
                <div>
                  <label><PointIcon kind={category}/> Sektör {selected}
                    <select aria-label="Nokta türü" value={category} onChange={e=>categorySet(e.target.value)}>
                      {Object.entries(symbols).map(([key,[name]])=><option key={key} value={key}>{name}</option>)}
                    </select>
                  </label>
                  <input aria-label="Nokta adı" placeholder="Nokta adı (isteğe bağlı)" value={pinName} maxLength={100} onChange={e=>rename(e.target.value)}/>
                  <button disabled={!points.length} onClick={()=>add("PIN",{...points[0],kind:category,name:pinName.trim()||symbols[category][0],
                    sector:selected,sectorId:polygon.data.uid||polygon.packet})}>Noktayı kaydet</button>
                </div>)}
              {tool === "poly" && (
                <>
                  <label>
                    Sektör kodu
                    <input
                      value={name}
                      onChange={(e) => sector(e.target.value.toUpperCase())}
                      maxLength={3}
                    />
                  </label>
                  <select
                    style={{
                      color: sectors[stage as keyof typeof sectors].color,
                    }}
                    value={stage}
                    onChange={(e) => phase(e.target.value)}
                  >
                    {Object.entries(sectors).map(([k, v]) => (
                      <option key={k} value={k}>
                        {v.label}
                      </option>
                    ))}
                  </select>
                  <p>{measure(points)}</p>
                  <button
                    className="primary"
                    disabled={points.length < 3}
                    onClick={() => add("POLY", { points, name, stage })}
                  >
                    Sektörü Kaydet
                  </button>
                </>
              )}
              {tool === "site" && (
                <>
                  <label>
                    Çalışma alanı kodu
                    <input
                      value={site.code}
                      onChange={(e) => edit({ ...site, code: e.target.value })}
                    />
                  </label>
                  <label>
                    Ekip kodu
                    <input
                      maxLength={24}
                      value={site.team}
                      onChange={(e) => edit({ ...site, team: e.target.value })}
                    />
                  </label>
                  <div className="row">
                    <select
                      aria-label="ASR seviyesi"
                      title={assessments[site.asr - 1]}
                      value={site.asr}
                      onChange={(e) => edit({ ...site, asr: +e.target.value })}
                    >
                      {assessments
                        .map((_, i) => i + 1)
                        .map((n) => (
                          <option key={n} value={n}>
                            ASR-{n}
                          </option>
                        ))}
                    </select>
                    <select
                      aria-label="Triyaj"
                      style={{
                        color: triage[site.triage as keyof typeof triage],
                      }}
                      value={site.triage}
                      onChange={(e) =>
                        edit({ ...site, triage: e.target.value })
                      }
                    >
                      <option value="" disabled>
                        Triyaj seçin
                      </option>
                      {Object.keys(triage).map((t) => (
                        <option value={t} key={t}>
                          Triyaj {t}
                        </option>
                      ))}
                    </select>
                  </div>
                  <select
                    aria-label="Operasyon durumu"
                    style={{
                      color: triage[site.triage as keyof typeof triage],
                    }}
                    value={site.status}
                    onChange={(e) => edit({ ...site, status: e.target.value })}
                  >
                    {Object.entries(statuses).map(([t, label]) => (
                      <option value={t} key={t}>
                        {label}
                      </option>
                    ))}
                  </select>
                  <div className="row">
                    {(["living", "deceased", "trapped"] as const).map(
                      (k, i) => (
                        <label key={k}>
                          {["Canlı", "Vefat", "Beklenen"][i]}
                          <input
                            type="number"
                            min={0}
                            max={9999}
                            required={k !== "trapped"}
                            placeholder={k === "trapped" ? "?" : "Zorunlu"}
                            value={site[k]}
                            onChange={(e) =>
                              edit({ ...site, [k]: e.target.value })
                            }
                          />
                        </label>
                      ),
                    )}
                  </div>
                  {hazards.map((v, i) => (
                    <label className="check" key={i}>
                      <input
                        type="checkbox"
                        checked={!!(site.hazardsMask & (1 << i))}
                        onChange={() =>
                          edit({
                            ...site,
                            hazardsMask: site.hazardsMask ^ (1 << i),
                          })
                        }
                      />
                      {v}
                    </label>
                  ))}
                  <button
                    className="primary"
                    disabled={!ready}
                    onClick={() =>
                      add("SEC", {
                        ...site,
                        ...points[0],
                        team: site.team.trim(),
                        living: Number(site.living),
                        deceased: Number(site.deceased),
                        trapped:
                          site.trapped === "" ? null : Number(site.trapped),
                      })
                    }
                  >
                    Çalışma Alanını Kaydet
                  </button>
                </>
              )}
            </article>
          </SectorBrowser>
        </div>
      ) : (
        <div className="scroll">
          <h2>Operasyon Raporu</h2>
          <article>
            <strong>{s.room.code}</strong>
            <select aria-label="Rapor kapsamı" value={reportMode} onChange={e => setReportMode(e.target.value)}>
              <option value="current">Güncel görünüm</option>
              <option value="history">Tüm denetim geçmişi</option>
            </select>
            <div className="row">
              {["gpx", "kml", "csv", "html"].map((f) => (
                <button key={f} onClick={() => run("export", { format: f, mode: reportMode })}>
                  {f === "html" ? "Yazdır" : f.toUpperCase()}
                </button>
              ))}
            </div>
            <small>PDF için HTML raporunu açıp yazdırın.</small>
          </article>
          <h2>Denetim günlüğü</h2>
          {s.audit
            .slice()
            .reverse()
            .map((a) => (
              <article key={a.event + a.action}>
                #{a.event} •{" "}
                {a.action === "DELETE" ? "Kaldırıldı" : ({ACK:"Alarm alındı",ACKED_BY_CMD:"Komuta aldı",IN_PROGRESS:"Müdahalede",CLOSED:"Kapandı",RADIO_SENT:"Telsize iletildi",FIREBASE_SENT:"Firebase onayı",CREATED:"Oluşturuldu",QUEUED:"Kuyrukta"} as Record<string,string>)[a.action]}
                <small>
                  {new Date(a.ts).toLocaleString("tr-TR")} • {a.actor}
                </small>
                {a.reason}
              </article>
            ))}
          <h2>Yerel kayıtlar</h2>
          {events
            .filter((e) => e.source === "LOCAL")
            .reverse()
            .slice(0, limit)
            .map((e) => (
              <article key={e.id}>
                <div className="line">
                  #{e.id} • {e.kind} • {time(e.ts)}
                </div>
                {String(e.data.code || e.data.text || e.data.name || "")}
              </article>
            ))}
          <button onClick={() => more(limit + 100)}>Daha fazla</button>
        </div>
      )}
    </aside>
  );
}
