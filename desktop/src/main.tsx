import { openIncidents } from "./incidents";
import { compactHistory } from "./history";
import { MasterBar } from "./Master";
import { themeVars } from "./insaragTheme";
import { SavedRooms } from "./SavedRooms";
import { createRoot } from "react-dom/client";
import { useState, useRef, useEffect, useMemo } from "react";
import { invoke } from "@tauri-apps/api/core";
import {
  Cloud,
  Radio,
  LogOut,
  Clock3,
  ShieldCheck,
  ArrowRight,
  Siren,
  Usb,
  Volume2,
} from "lucide-react";
import TacticalMap from "./Map";
import { Team, Desk } from "./Desk";
import { Snapshot, Call, Point, time, latest, fuse, point } from "./model";
import "./style.css";
import "./panels.css";
const states: Record<string, string> = {
  LOCAL_ONLY: "Yerel kayıt",
  HYBRID_LIVE: "Hibrit Canlı",
  MESH_CONTINUOUS: "Tam Çevrimdışı LoRa Mesh",
  CLOUD_ONLY_FALLBACK: "Yalnızca Bulut",
};
const brand = (
  <div className="brand">
    <img src="/akub.jpg" />
    <div>
      MEB AKUB<small>KOMUTA MERKEZİ</small>
    </div>
  </div>
);
let audio: AudioContext | undefined;
function enable() {
  try {
    audio ??= new AudioContext();
    void audio.resume();
  } catch {}
}
window.addEventListener("pointerdown", enable);
window.addEventListener("keydown", enable);
function alarm() {
  if (!audio) return;
  for (let i = 0; i < 3; i++) {
    const o = audio.createOscillator(),
      g = audio.createGain();
    o.connect(g);
    g.connect(audio.destination);
    o.frequency.value = 970;
    g.gain.value = 0.14;
    o.start(audio.currentTime + i * 0.34);
    o.stop(audio.currentTime + i * 0.34 + 0.21);
  }
}
function TransportLock({s}:{s:Snapshot}) {
  const radio=s.transport==="LORA_MESH_ONLY";
  const [open,ask]=useState(false);
  const [failure,fail]=useState("");
  const mode=radio?"FIREBASE_ONLY":"LORA_MESH_ONLY";
  return <>
    <button onClick={()=>ask(true)} title="Bağlantıyı değiştir">
      <Radio/> Kilitli • {radio?"LoRa Mesh":"Firebase"}
    </button>
    {open && <div className="veil"><article role="dialog" aria-modal="true" className="dialog">
      <h2>Yalnız {radio?"Firebase":"LoRa Mesh"} kullanılsın mı?</h2>
      <p>Komuta merkezi yeniden başlatılacak. Önceki kanalın bekleyen iletileri duraklar. Açık SOS çağrılarını ve diğer cihazların kanalını kontrol edin.</p>
      {!radio && <p>Çevrimdışı komuta için önceden yetki alın. Yetki olmadan SOS alınır, onay gönderilemez.</p>}
      {failure && <p role="alert">{failure}</p>}
      <button onClick={()=>ask(false)}>Vazgeç</button>
      <button onClick={()=>invoke("lock_transport",{mode,confirmed:true}).catch(e=>fail(String(e)))}>Onayla ve yeniden başlat</button>
    </article></div>}
  </>
}

function Lobby({
  s,
  rooms,
  run,
  onDeleted,
}: {
  s: Snapshot;
  rooms: Snapshot["rooms"];
  run: Call;
  onDeleted: (hash: string) => void;
}) {
  const [create, change] = useState(false),
    [code, invite] = useState(""),
    [mode, choose] = useState(""),
    [hours, duration] = useState(72),
    [pass, key] = useState("");
  return (
    <main className="lobby">
      <section className="welcome">
        <div className="intro">
          {brand}
          <div>
            <div className="eyebrow">
              <i /> SAHA KOORDİNASYONU
            </div>
            <h1>
              Operasyon
              <br />
              merkezi<span>.</span>
            </h1>
            <p>
              Yerel haritalar, LoRa telsiz ağı ve ekip haberleşmesi tek ekranda.
            </p>
          </div>
          <TransportLock s={s}/>
          <details>
            <summary>Saha hazırlık kontrolü</summary>
            <p>Harita • {s.tile ? "Yerel arşiv seçili" : "Yerel arşiv seçilmedi"}</p>
            {s.transport==="LORA_MESH_ONLY" && <p>USB • {s.ports?.length || 0} bağlantı noktası</p>}
            {["Oda kodu ve mod doğrulandı","Harita kapsamı ve telsiz kanalı kontrol edildi","Güç ve yedek pil hazır"].map(t=><label key={t}><input type="checkbox"/> {t}</label>)}
          </details>
          <MasterBar s={s} />
        </div>
        <form
          onSubmit={(e) => {
            e.preventDefault();
            run("enter", { create, mode, code, pass, hours });
          }}
        >
          <div className="tabs">
            {["Odaya katıl", "Oda oluştur"].map((t, i) => (
              <button
                key={i}
                type="button"
                className={create === !!i ? "on" : ""}
                onClick={() => {
                  change(!!i);
                  invite(
                    i
                      ? "AKUB-" +
                          crypto
                            .randomUUID()
                            .replaceAll("-", "")
                            .slice(0, 18)
                            .toUpperCase()
                      : "",
                  );
                  key("");
                  choose("");
                }}
              >
                {t}
              </button>
            ))}
          </div>
          {!create && (
            <SavedRooms
              localOnly={s.transport === "LORA_MESH_ONLY"}
              rooms={rooms}
              code={code}
              select={(savedCode, savedMode) => {
                invite(savedCode);
                choose(savedMode);
              }}
              onDeleted={onDeleted}
            />
          )}
          <label>
            Operasyon kodu
            <input
              required
              pattern="AKUB-[A-Z0-9]{4,24}"
              placeholder="AKUB-2204"
              value={code}
              onChange={(e) => invite(e.target.value.trim().toUpperCase())}
            />
          </label>
          <label>
            Operasyon türü
            <select
              required
              value={mode}
              onChange={(e) => choose(e.target.value)}
            >
              <option value="">Tür seçin</option>
              <option value="DRILL">Tatbikat</option>
              <option value="REAL">Gerçek Operasyon</option>
            </select>
          </label>
          {create && mode === "DRILL" && (
            <label>Tatbikat süresi (saat)
              <input type="number" min={1} max={72} required value={hours || ""}
                onChange={e => duration(Number(e.target.value))} />
            </label>
          )}
          {create ? (
            <label>
              Oda oluşturma şifresi
              <input
                type="password"
                autoComplete="off"
                required
                value={pass}
                onChange={(e) => key(e.target.value)}
              />
            </label>
          ) : (
            <small>
              Oda yerel olarak açılır. Firebase bağlantısında oda türü
              doğrulanır.
            </small>
          )}
          <button className="primary">
            {create ? "Oda Oluştur" : "Odaya Katıl"}
            <ArrowRight />
          </button>
        </form>
      </section>
    </main>
  );
}
function Dashboard({
  s,
  run,
  error,
}: {
  s: Snapshot;
  run: Call;
  error: (t: string) => void;
}) {
  const [address, message] = useState<{ name: string }>();
  const [selection, inspect] = useState<{ sector: string; code: string }>();
  const [now, tick] = useState(Date.now()),
    [utc, clock] = useState(false),
    [points, setPoints] = useState<Point[]>([]),
    [tool, setTool] = useState(""),
    [focus, go] = useState<Point>(),
    [action, manage] = useState<"close" | "extend">(),
    [sending, busy] = useState(false),
    [muted, mute] = useState("");
  useEffect(() => {
    const timer = setInterval(() => tick(Date.now()), 1000);
    return () => clearInterval(timer);
  }, []);
  const { events, people, alarms, items } = useMemo(() => {
    const del = new Set(
      s.audit.filter((a) => a.action === "DELETE").map((a) => a.event),
    );
    const seen = new Set(s.audit.filter(a=>a.action==="CLOSED").map(a=>a.event));
    const events = s.events
      .filter((e) => !del.has(e.id))
      .sort((a, b) => a.ts - b.ts || a.id - b.id);
    return {
      events,
      people: fuse(events, s.links),
      alarms: events.filter((e) => e.kind === "SOS" && !seen.has(e.id)),
      items: latest(events),
    };
  }, [s.events, s.audit, s.links]);
  const radio=s.transport==="LORA_MESH_ONLY";
  const trusted=(s.commandUntil??0)>now;
  const queue=useMemo(()=>openIncidents(alarms,s.audit),[alarms,s.audit]);
  const ringing=queue.filter(i=>!i.step).map(i=>i.e.id).join(",");
  useEffect(()=>{
    if (!ringing || muted===ringing) return;
    alarm();
    const timer=setInterval(alarm,6000);
    return ()=> clearInterval(timer);
  },[ringing,muted]);
  const config = (key: string, value: any) => run("config", { key, value });
  const select = (t: string) => {
    setPoints([]);
    setTool(t);
  };
  const r = s.room,
    common = { s, run },
    jump = (p: Point) => {
      if (point(p)) go({ ...p });
    };
  return (
    <main className="shell" style={themeVars}>
      <div className="command-bar">
        <header>
          {brand}
          <div className="badge">
            <code>{r.code}</code>
            <small className={r.mode === "DRILL" ? "yellow" : "red"}>
              {r.mode === "DRILL" ? "TATBİKAT MODU" : "GERÇEK OPERASYON"}
            </small>
          </div>
          <div className={"status " + (s.mesh || s.cloud ? "green" : "yellow")}>
            <i />
            <div>{states[s.state]}<small className="confirmed">{radio ?
              (trusted?"Komuta yetkisi • "+time(s.commandUntil!):"Yalnız alım • Komuta yetkisi yok") :
              "Son Firebase onayı • "+(s.confirmed ? new Date(s.confirmed).toLocaleString("tr-TR") : "—")}</small></div>
          </div>
          <button className="clock" onClick={() => clock(!utc)}>
            <Clock3 />
            {utc ? new Date(now).toISOString().slice(11, 19) : time(now)}{" "}
            {utc ? "UTC" : "Yerel"}
          </button>
          <button title="Oda seçimine dön" onClick={() => run("leave")}>
            <LogOut />
          </button>
        </header>
        <nav>
          <TransportLock s={s}/>
          {radio && <>
          <span className={s.mesh ? "green" : ""}>
            <Usb />
            Solar Node P1-Pro
          </span>
          <select
            aria-label="USB bağlantı noktası"
            value={r.port}
            onChange={(e) => config("port", e.target.value)}
          >
            <option value="">USB kapalı</option>
            {[...new Set([...s.ports, r.port].filter(Boolean))].map((p) => (
              <option key={p}>{p}</option>
            ))}
          </select>
          <select
            aria-label="LoRa kanalı"
            value={r.channel}
            onChange={(e) => config("channel", +e.target.value)}
          >
            {Array.from({ length: 8 }, (_, i) => (
              <option key={i} value={i}>
                Kanal {i}
              </option>
            ))}
          </select>
          </>}
          {!radio && <span role="status"><Cloud className={s.cloud ? "green" : ""} /> Firebase • {s.cloud ? "Bağlı" : s.cloudError || r.expires <= now ? "Bağlantı yok" : "Bağlanıyor…"}</span>}
          {(!radio || trusted) && <button onClick={()=>{
            if(window.confirm(trusted?"Bu odanın çevrimdışı komuta yetkisi iptal edilsin mi?":"Firebase cihaz ve oda yetkisi doğrulanarak 12 saatlik çevrimdışı komuta izni alınsın mı?"))
              run("command_trust",{enable:!trusted,confirmed:true})
          }}>{trusted?"Çevrimdışı yetkiyi iptal et":"LoRa yetkisi al"}</button>}
          <button title="Alarm sesini dene" onClick={alarm}>
            <Volume2 />
          </button>
          <span className="counter">
            <ShieldCheck />
            {s.queued} bekliyor
          </span>
          {!radio && r.mode==="DRILL" && r.expires>0 && <button onClick={()=>manage("extend")}>Süreyi uzat</button>}
          {!radio && r.expires>now && <button onClick={()=>manage("close")}>Arşivle</button>}
          <MasterBar s={s} />
        </nav>
        {(r.expires <= now || s.meshError || s.cloudError || s.grantWarning || s.invalidWarning) && (
          <div className="warning">
            {r.expires <= now
              ? r.expires === 0 ? "Arşiv • Kayıtlar salt okunur" : "Tatbikat süresi doldu • Kayıtlar salt okunur"
              : [s.meshError, s.cloudError, s.grantWarning, s.invalidWarning].filter(Boolean).join(" • ")}
            {(s.cloudError || s.grantWarning || s.invalidWarning) && r.expires > now && (
              <button onClick={() => void run("retry_firebase")}>Bağlantıyı Yeniden Dene</button>
            )}
          </div>
        )}
        {radio && <div className="warning">{s.channelWarning || "LoRa • Telefon, merkez ve telsiz aynı kanalda olmalı • Kanal "+r.channel+" • Eşleşme sahada doğrulanmalı"}</div>}
        {queue.length>0 && <section className="sos-queue" aria-label="Açık SOS çağrıları">
          <div className="alarm"><Siren/> SOS ({queue.length})
            {ringing && <button onClick={()=>mute(muted===ringing?"":ringing)}>{muted===ringing?"Sesi aç":"Sesi sustur"}</button>}
          </div>
          {queue.map(({e,step,label})=>{
            const elapsed=Math.max(0,Math.floor((now-e.ts)/1000));
            const age=typeof e.data.ageSec==="number"?elapsed+e.data.ageSec:null;
            const loc=point(e.data);
            return <div key={e.id} className="alarm">
              <strong>{String(e.data.name||e.sender)} • {label} • {Math.floor(elapsed/60)} dk {elapsed%60} sn • {String(e.data.text)}</strong>
              {loc?<button onClick={()=>jump(e.data as Point)}>
                {age===null?"Son konum • yaş bilinmiyor":age>15?"Eski GPS • "+age+" sn":"GPS • "+age+" sn"}
                {" • "+Number(e.data.lat).toFixed(5)+", "+Number(e.data.lon).toFixed(5)}
              </button>:<b>GPS yok • Konumsuz SOS</b>}
              <button disabled={radio&&!trusted} onClick={()=>{
                if(step!==2 || window.confirm("Bu çağrı kapatılsın mı? "+String(e.data.name||e.sender)))
                  run("audit",{id:e.id,action:["ACK","IN_PROGRESS","CLOSED"][step],reason:"Komuta SOS"});
              }}>{["Alarmı Onayla","Müdahaleye başla","Çağrıyı kapat"][step]}</button>
            </div>
          })}
        </section>}
      </div>
      <Team
        {...common}
        focus={jump}
        people={people}
        now={now}
        message={(name) => {
          select("");
          message({ name });
        }}
      />
      <TacticalMap
        inspect={inspect}
        {...common}
        {...{
          people,
          items,
          alarms,
          focus,
          tool,
          points,
          setPoints,
          select,
          error,
          now,
        }}
      />
      <Desk
        setPoints={setPoints}
        selection={selection}
        address={address}
        people={people}
        {...common}
        {...{ events, items, points, tool, select }}
        focus={jump}
      />
      {action && (
        <div className="veil">
          <form className="dialog" role="dialog" aria-modal="true" aria-label="Operasyon yönetimi"
            onSubmit={async e => {
              e.preventDefault();
              if (sending) return;
              const data = new FormData(e.currentTarget);
              busy(true);
              try {
                await run(action, { confirmed: true, pass: data.get("pass"), hours: Number(data.get("hours")) });
                manage(undefined);
              } catch (err) { error(String(err)); }
              finally { busy(false); }
            }}>
            <h2>{r.code} • {action === "close" ? "Operasyonu arşivle" : "Tatbikatı uzat"}</h2>
            {action === "close" ?
              <p>Oda kalıcı olarak salt okunur olacak. Bekleyen saha kayıtları aktarılamaz. Tüm ekiplerin eşitlemesini kontrol edin.</p> :
              <label>Bitiş {new Date(r.expires).toLocaleString("tr-TR")} • Eklenecek saat
                <input name="hours" type="number" min={1} max={72} defaultValue={24} required />
              </label>}
            <label>Komuta şifresi <input name="pass" type="password" autoComplete="off" required /></label>
            <div className="row">
              <button type="button" disabled={sending} onClick={() => manage(undefined)}>Vazgeç</button>
              <button className="primary" disabled={sending}>{action === "close" ? "Kalıcı olarak arşivle" : "Uzat"}</button>
            </div>
          </form>
        </div>
      )}
    </main>
  );
}
function App() {
  const [state, set] = useState<Snapshot>(),
    current = useRef<Snapshot | undefined>(undefined),
    [msg, error] = useState("");
  const refresh = useRef<() => Promise<void>>(async () => {});
  const roomRevision = useRef(0);
  const onDeleted = (hash: string) => {
    roomRevision.current++;
    const prev = current.current;
    if (prev && !prev.room) {
      current.current = {
        ...prev,
        rooms: prev.rooms.filter((room) => room[2] !== hash),
      };
      set(current.current);
    }
    void refresh.current();
  };
  useEffect(() => {
    let busy = false,
      again = false,
      alive = true;
    const poll = async () => {
      if (busy) {
        again = true;
        return;
      }
      busy = true;
      try {
        const prev = current.current;
        const revision = roomRevision.current;
        const s = await invoke<Snapshot>("dispatch", {
          op: "snapshot",
          body: {
            hash: prev?.room?.hash,
            revision: prev?.master?.revision ?? 0,
            after: prev?.events?.at(-1)?.id || 0,
          },
        });
        if (!alive || roomRevision.current !== revision) return;
        if (s.events?.length === 1500) again = true;
        if (
          s.room &&
          s.room.hash === prev?.room?.hash &&
          s.master?.revision === prev.master?.revision
        ) {
          const inc = s.events;
          s.events = inc.length ? compactHistory(prev.events.concat(inc), s.audit, latest, point) : prev.events;
          if (s.audit.length === prev.audit.length) s.audit = prev.audit;
          if (JSON.stringify(s.links) === JSON.stringify(prev.links))
            s.links = prev.links;
          if (inc.length >= 1500) again = true;
        }
        current.current = s;
        set(s);
      } catch {
        error("Yerel veritabanına erişilemiyor");
      } finally {
        busy = false;
        if (again && alive) {
          again = false;
          void poll();
        }
      }
    };
    refresh.current = poll;
    poll();
    const id = setInterval(poll, 1500);
    return () => {
      alive = false;
      clearInterval(id);
    };
  }, []);
  useEffect(() => {
    if (msg) {
      const id = setTimeout(() => error(""), 6000);
      return () => clearTimeout(id);
    }
  }, [msg]);
  const run: Call = (op, b = {}) => {
    const task = invoke("dispatch", {
      op,
      body: { hash: state?.room?.hash, ...b },
    }).then(async (result) => {
      await refresh.current();
      return result;
    });
    task.catch((e) => error(String(e)));
    return task;
  };
  return (
    <>
      {state ? (
        state.room ? (
          <Dashboard key={state.room.hash} s={state} run={run} error={error} />
        ) : (
          <Lobby
            s={state}
            rooms={state.rooms}
            run={run}
            onDeleted={onDeleted}
          />
        )
      ) : (
        <p>Komuta merkezi açılıyor…</p>
      )}
      {msg && (
        <button className="toast" onClick={() => error("")}>
          {msg} ×
        </button>
      )}
    </>
  );
}
createRoot(document.getElementById("root")!).render(<App />);
