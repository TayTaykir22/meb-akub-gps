import { invoke } from "@tauri-apps/api/core";
import { useEffect, useState } from "react";
import type { Snapshot } from "./model";
type Report = {
  counts: Record<string, number>;
  last_error?: string;
  rows: [string, string, string, number, number][];
};
type Verified = {
  missing_in_cloud_ok: number;
  still_present_requeued: number;
  marker_requeued: number;
  pending_count: number;
};
const states: Record<string, string> = {
  pending: "Bekliyor",
  retrying: "Yeniden deneniyor",
  failed_auth: "Yetki hatası",
  synced: "Eşitlendi",
  already_absent: "Zaten yok",
};
const kinds: Record<string, string> = {
  room: "Oda",
  point: "Harita noktası",
  worksite: "Çalışma alanı",
  sector: "Sektör",
  member: "Personel",
};
export function DeletionAudit({ s }: { s: Snapshot }) {
  const hashes = [
    ...new Set([...(s.room ? [s.room.hash] : []), ...(s.master?.rooms ?? [])]),
  ];
  const [selected, select] = useState("");
  const hash = hashes.includes(selected) ? selected : hashes[0];
  if (!hash) return <p>Henüz silme kaydı yok.</p>;
  return (
    <section className="audit">
      <label>
        Denetlenecek oda
        <select value={hash} onChange={(e) => select(e.target.value)}>
          {hashes.map((h) => (
            <option key={h} value={h}>
              {s.room?.hash === h
                ? s.room.code
                : (s.rooms.find((r) => r[2] === h)?.[0] ?? "Kayıt")}{" "}
              • {h.slice(0, 12)}
            </option>
          ))}
        </select>
      </label>
      <code>{hash}</code>
      <History key={hash} roomHash={hash} />
    </section>
  );
}
function History({ roomHash }: { roomHash: string }) {
  const [data, set] = useState<Report>(),
    [busy, wait] = useState(false),
    [message, report] = useState(""),
    [error, fail] = useState("");
  useEffect(() => {
    let alive = true;
    async function read() {
      try {
        const d = await invoke<Report>("deletion_audit", {
          action: "read",
          roomHash,
        });
        if (alive) set(d);
      } catch (e) {
        if (alive) fail(String(e));
      }
    }
    if (!busy) void read();
    const timer = setInterval(() => {
      if (!busy) void read();
    }, 3000);
    return () => {
      alive = false;
      clearInterval(timer);
    };
  }, [roomHash, busy]);
  async function run(action: string) {
    wait(true);
    report("");
    fail("");
    try {
      if (action === "verify") {
        const v = await invoke<Verified>("verify_deletion_sync", { roomHash });
        report(
          `Bulutta yok ${v.missing_in_cloud_ok} • Yeniden sıraya alındı ${v.still_present_requeued} • Eksik işaret ${v.marker_requeued} • Bekleyen ${v.pending_count}`,
        );
      } else {
        const d = await invoke<Report | null>("deletion_audit", {
          action,
          roomHash,
        });
        if (d) {
          set(d);
          report(
            action === "retry"
              ? "Bekleyen kayıtlar yeniden sıraya alındı."
              : "Denetim günlüğü kaydedildi.",
          );
        }
      }
    } catch (e) {
      fail(String(e));
    } finally {
      wait(false);
    }
  }
  return (
    <>
      <div className="audit-counts">
        {Object.entries(states).map(([k, name]) => (
          <span key={k}>
            {name} <b>{data?.counts[k] ?? 0}</b>
          </span>
        ))}
      </div>
      {!!data?.counts.failed_auth && <p role="alert" className="red">Firebase silme yetkisini kontrol edin. PERMISSION_DENIED (403) için masaüstü UID ve odaya ait etkin izin gerekir.</p>}
      {data?.last_error && <p className="red">Son hata • {data.last_error}</p>}
      <div className="row">
        {Object.entries({
          verify: "Şimdi Doğrula",
          retry: "Bekleyenleri Tekrar Dene",
          json: "JSON",
          csv: "CSV",
        }).map(([key, name]) => (
          <button
            key={key}
            type="button"
            disabled={busy}
            onClick={() => void run(key)}
          >
            {name}
          </button>
        ))}
      </div>
      <p aria-live="polite">{busy ? "İşlem sürüyor…" : message}</p>
      {error && (
        <p role="alert" className="red">
          {error}
        </p>
      )}
      <div className="audit-log">
        {data?.rows.map(([kind, id, state, t, n], i) => (
          <div key={i}>
            <small>
              {new Date(t).toLocaleString("tr-TR")} • {kinds[kind]}{" "}
              {kind === "room" ? id.slice(0, 8) : id}
            </small>
            <strong>
              {states[state]}
              {n > 0 ? ` · ${n}` : ""}
            </strong>
          </div>
        ))}
      </div>
    </>
  );
}
