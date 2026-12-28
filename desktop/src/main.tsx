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
          <MasterBar s={s} />
        </div>
        <form
          onSubmit={(e) => {
            e.preventDefault();
            run("enter", { create, mode, code, pass });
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
    [bridge, ask] = useState(false);
  useEffect(() => {
    const timer = setInterval(() => tick(Date.now()), 1000);
    return () => clearInterval(timer);
  }, []);
  const { events, people, alarms, items } = useMemo(() => {
    const del = new Set(
      s.audit.filter((a) => a.action === "DELETE").map((a) => a.event),
    );
    const seen = new Set(s.audit.map((a) => a.event));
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
  const sos = alarms.at(-1);
  useEffect(() => {
    if (sos) {
      alarm();
      const t = setInterval(alarm, 6000);
      return () => clearInterval(t);
    }
  }, [sos?.id]);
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
            {states[s.state]}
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
          <span role="status"><Cloud className={s.cloud ? "green" : ""} /> Firebase • {s.cloud ? "Bağlı" : s.cloudError || r.expires <= now ? "Bağlantı yok" : "Bağlanıyor…"}</span>
          <label className="check">
            <input
              type="checkbox"
              checked={r.bridge}
              onChange={(e) =>
                e.target.checked ? ask(true) : config("bridge", false)
              }
            />
            Bulut Köprüsü
          </label>
          <button title="Alarm sesini dene" onClick={alarm}>
            <Volume2 />
          </button>
          <span className="counter">
            <ShieldCheck />
            {s.queued} bekliyor
          </span>
          <MasterBar s={s} />
        </nav>
        {(r.expires <= now || s.meshError || s.cloudError || s.grantWarning) && (
          <div className="warning">
            {r.expires <= now
              ? "Oda süresi doldu • Kayıtlar salt okunur"
              : [s.meshError, s.cloudError, s.grantWarning].filter(Boolean).join(" • ")}
            {(s.cloudError || s.grantWarning) && r.expires > now && (
              <button onClick={() => void run("retry_firebase")}>Bağlantıyı Yeniden Dene</button>
            )}
          </div>
        )}
        {sos && (
          <div className="alarm">
            <Siren />
            SOS ({alarms.length}) • {String(sos.data.name || sos.sender)} •{" "}
            {time(sos.ts)} <strong>{String(sos.data.text)}</strong>
            <button onClick={() => jump(sos.data as Point)}>
              Haritada Gör
            </button>
            <button
              onClick={() =>
                run("audit", {
                  id: sos.id,
                  action: "ACK",
                  reason: "Komuta alarmı aldı",
                })
              }
            >
              Alarmı Onayla
            </button>
          </div>
        )}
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
      {bridge && (
        <div className="veil">
          <article className="dialog">
            <h2>
              <Radio />
              Bulut Köprüsü
            </h2>
            <p>
              Bu odada bundan sonra alınan telsiz konumları, sensörler ve
              mesajlar Firebase kuyruğuna girer. Eşitleme açıldığında ekip
              üyeleri bunları görebilir. Daha önce beklemeye alınan yayınlar da
              devam eder.
            </p>
            <div className="row">
              <button onClick={() => ask(false)}>Vazgeç</button>
              <button
                className="primary"
                onClick={() => {
                  config("bridge", true);
                  ask(false);
                }}
              >
                Köprüyü Aç
              </button>
            </div>
          </article>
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
          s.events = inc.length ? prev.events.concat(inc) : prev.events;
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
