import { pointId, pointLabel } from "./model";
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
  const [expanded, expand] = useState<string>();
  const [filter, search] = useState("");
  return (
    <aside>
      <h2>
        <Radio />
        Saha Ekibi <b>{people.length}</b>
        <MemberEditor run={run} />
      </h2>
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
          .map((p) => {
            const open = expanded === p.id;
            const stale = now - p.last > 180000;
            return (
              <article key={p.id} className="responder">
                <button
                  className="person-toggle"
                  aria-expanded={open}
                  aria-controls={"info-" + p.id}
                  onClick={() => expand(open ? undefined : p.id)}
                >
                  <i className={stale ? "red" : "green"} />
                  <strong>{p.name}</strong>
                  <ChevronDown />
                </button>
                <div id={"info-" + p.id} hidden={!open}>
                  {open && (
                    <div className="person-details">
                      <div className="line">
                        <strong>{p.app.status || "Durum bilinmiyor"}</strong>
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
                        <span className={stale ? "red" : "green"}>
                          Son sinyal{stale ? " • Eski" : ""} •{" "}
                          {age(p.last, now)}
                        </span>
                        {p.pos && (
                          <span
                            className={now - p.posTime > 180000 ? "red" : ""}
                          >
                            GPS {age(p.posTime, now)}
                          </span>
                        )}
                      </div>
                      {p.node && (
                        <div className="sensors">
                          <Radio /> %{p.hw.battery ?? "–"} · {p.hw.temp ?? "–"}{" "}
                          °C · {p.hw.snr ?? "–"} dB · {p.hw.rssi ?? "–"} dBm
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
  const [site, edit] = useState(blankSite);
  const ready =
    points.length > 0 &&
    site.team.trim().length > 0 &&
    !!site.triage &&
    validCount(site.living) &&
    validCount(site.deceased) &&
    (!site.trapped || validCount(site.trapped));
  const [limit, more] = useState(100);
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
          hazardsMask: d.hazardsMask ?? 0,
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
        <button className="edit-record" onClick={update}>
          Düzenle
        </button>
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
      await run("create", { kind, data });
    } catch {
      return;
    }
    select("");
    if (kind === "MSG" || kind === "SOS") {
      write("");
      to("");
    }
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
          "||FFFF",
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
              items,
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
                  onClick={() => select("poly")}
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
                    select("site");
                  }}
                >
                  Enkaz ekle
                </button>
              </div>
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
            <div className="row">
              {["gpx", "kml", "csv", "html"].map((f) => (
                <button key={f} onClick={() => run("export", { format: f })}>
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
                {a.action === "ACK" ? "Alarm alındı" : "Kaldırıldı"}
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
