import { DeletionAudit } from "./DeletionAudit";
import { invoke } from "@tauri-apps/api/core";
import { Archive, Trash2, Pencil, X } from "lucide-react";
import { useEffect, useRef, useState } from "react";
import { createPortal } from "react-dom";
import type { Call, Person, Snapshot } from "./model";
import "./savedRooms.css";

type Detail = {
  localOnly?: boolean;
  type: "point" | "worksite" | "sector" | "member" | "room";
  id: string;
  label: string;
  hash: string;
  mode: string;
};
const titles = {
  point: "Noktayı Sil",
  room: "Odayı Sil",
  sector: "Sektörü Sil",
  member: "Personeli Sil",
  worksite: "Çalışma Alanını Sil",
};
export function DeleteButton({
  record,
  done,
  disabled = false,
}: {
  record: Detail;
  done: () => void;
  disabled?: boolean;
}) {
  const [target, set] = useState<Detail>();
  return (
    <>
      <button
        className={record.type === "point" ? "delete-action point-delete" : "icon delete-action"}
        type="button"
        disabled={disabled}
        title={titles[record.type]}
        aria-label={titles[record.type]}
        onClick={() => set(record)}
      >
        <Trash2 />{record.type === "point" && "Sil"}
      </button>
      {target && (
        <Deletion target={target} close={() => set(undefined)} done={done} />
      )}
    </>
  );
}
function Deletion({
  target,
  close,
  done,
}: {
  target: Detail;
  close: () => void;
  done: () => void;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  const [passcode, change] = useState(""),
    [confirmed, check] = useState(false),
    [busy, wait] = useState(false),
    [error, fail] = useState("");
  useEffect(() => {
    dialog.current?.showModal();
  }, []);
  const whole = target.type === "room";
  const localOnly = whole && target.localOnly === true;
  const real = target.mode === "REAL";
  async function remove() {
    if (!confirmed || !passcode || busy) return;
    wait(true);
    fail("");
    try {
      const payload = { roomHash: target.hash, passcode, confirmed };
      if (whole) await invoke("delete_saved_room", { ...payload, localOnly });
      else
        await invoke("delete_entity_and_queue_sync", {
          ...payload,
          entityType: target.type,
          entityId: target.id,
        });
      done();
      close();
    } catch (e) {
      wait(false);
      fail(String(e));
      change("");
    }
  }
  return createPortal(
    <dialog
      ref={dialog}
      className="room-confirm"
      aria-labelledby="room-title"
      onCancel={(e) => {
        e.preventDefault();
        if (!busy) close();
      }}
    >
      <h2 id="room-title">
        <Trash2 />
        {titles[target.type]}
      </h2>
      <div className="room-summary">
        <strong>{target.label}</strong>
        <span className={real ? "real" : ""}>
          {real ? "Gerçek Operasyon" : "Tatbikat"}
        </span>
      </div>
      <p>
        {real && <strong className="red" role="alert">Gerçek saha kaydı • {target.label} · Oda {target.hash.slice(0,12)}. Silme tüm bağlı ekiplerin ekranlarına yansır. Hedefi ve operasyon kaydını doğrulayın. </strong>}
        Önce yerel veritabanı yedeklenecek.{" "}
        {whole
          ? "Bu odanın tüm kayıtları ve bekleyen iletileri"
          : target.type === "member"
            ? "Personel kaydı, eşleşen cihaz ve konum geçmişi"
            : "Bu kaydın tüm sürümleri"}{" "}
        bu bilgisayardan silinecek.
      </p>
      <p className="red">
        {localOnly
          ? "LoRa • Yalnızca bu bilgisayardan silinir. Firebase’e silme isteği gönderilmez. Bu oda kodu burada tekrar kullanılamaz."
          : "Firebase kayıtları da bağlantı ve yetki sağlandığında kalıcı olarak silinecek. Bu işlem geri alınamaz."}
      </p>
      <label>
        Komuta şifresi
        <input
          type="password"
          inputMode="numeric"
          autoComplete="off"
          value={passcode}
          onChange={(e) => change(e.target.value)}
          disabled={busy}
        />
      </label>
      <label className="approval">
        <input
          type="checkbox"
          disabled={busy}
          checked={confirmed}
          onChange={(e) => check(e.target.checked)}
        />{" "}
        {localOnly
          ? "Yalnızca yerel kayıtların silinmesini onaylıyorum."
          : "Yerel ve bulut kayıtlarının silinmesini onaylıyorum."}
      </label>
      {error && (
        <p role="alert" className="red">
          {error}
        </p>
      )}
      <div className="row">
        <button type="button" disabled={busy} onClick={close}>
          Vazgeç
        </button>
        <button
          type="button"
          className="danger"
          disabled={!passcode || !confirmed || busy}
          onClick={remove}
        >
          {busy ? "Yedekleniyor…" : titles[target.type]}
        </button>
      </div>
    </dialog>,
    document.body,
  );
}
export function MasterBar({ s }: { s: Snapshot }) {
  const [busy, wait] = useState(false),
    [status, report] = useState("");
  const dialog = useRef<HTMLDialogElement>(null);
  const m = s.master;
  const [visible, show] = useState(false);
  async function backup() {
    if (busy) return;
    wait(true);
    report("");
    try {
      const path = await invoke<string>("backup_and_sync");
      report("Yedek oluşturuldu. Eşitleme istendi. " + path);
    } catch (e) {
      report("Yedek alınamadı. " + String(e));
    } finally {
      wait(false);
      show(true);
      dialog.current?.showModal();
    }
  }
  return (
    <div className="master-bar">
      <button type="button" disabled={busy} onClick={backup}>
        <Archive />
        {busy ? "Yedekleniyor…" : "Yedek Al & Senkronla"}
      </button>
      <button
        type="button"
        className={m?.failed ? "danger" : ""}
        onClick={() => {
          show(true);
          dialog.current?.showModal();
        }}
      >
        Silme Kuyruğu ({m?.pending ?? 0} bekliyor)
      </button>
      {createPortal(
        <dialog
          ref={dialog}
          onClose={() => show(false)}
          className="room-confirm master-report"
        >
          <div className="line">
            <h2>Silme Denetimi</h2>
            <button
              aria-label="Kapat"
              type="button"
              onClick={() => dialog.current?.close()}
            >
              <X />
            </button>
          </div>
          {status && <p role="status">{status}</p>}
          <p>
            Tüm odalar • Bekleyen {m?.pending ?? 0} • Yeniden denenecek{" "}
            {m?.failed ?? 0}
          </p>
          <p>
            Silme kuyruğu oda kapalıyken de çalışır. Normal veri paylaşımı için
            Firebase ayarını kullanın.
          </p>
          <details>
            <summary>Komuta bilgisayarı Firebase UID</summary>
            <code>{m?.uid || "Henüz oturum açılmadı"}</code>
            <p>Oda yetkisini yöneticinizden doğrulayın.</p>
          </details>
          {visible && <DeletionAudit s={s} />}
        </dialog>,
        document.body,
      )}
    </div>
  );
}
export function MemberEditor({ person, run }: { person?: Person; run: Call }) {
  const dialog = useRef<HTMLDialogElement>(null);
  const [id, setId] = useState(""),
    [name, setName] = useState(""),
    [role, setRole] = useState(""),
    [error, fail] = useState("");
  function show() {
    setId(person?.id ?? crypto.randomUUID().slice(0, 8));
    setName(person?.name ?? "");
    setRole(person?.app.role ?? "Arama");
    fail("");
    dialog.current?.showModal();
  }
  return (
    <>
      <button type="button" onClick={show}>
        <Pencil />
        {person ? "Düzenle" : "Personel Ekle"}
      </button>
      {createPortal(
        <dialog ref={dialog} className="room-confirm">
          <form
            className="member-form"
            onSubmit={async (e) => {
              e.preventDefault();
              try {
                await run("create", {
                  kind: "PROFILE",
                  data: { memberId: id, name: name.trim(), role },
                });
                dialog.current?.close();
              } catch (e) {
                fail(String(e));
              }
            }}
          >
            <h2>Yerel personel kaydı</h2>
            <label>
              Kimlik
              <input
                required
                pattern="!?[0-9a-f]{8}"
                readOnly={!!person}
                value={id}
                onChange={(e) => setId(e.target.value)}
              />
            </label>
            <label>
              Çağrı adı
              <input
                required
                maxLength={24}
                value={name}
                onChange={(e) => setName(e.target.value)}
              />
            </label>
            <label>
              Görev
              <input
                required
                maxLength={30}
                value={role}
                onChange={(e) => setRole(e.target.value)}
              />
            </label>
            {error && <p className="red">{error}</p>}
            <div className="row">
              <button type="button" onClick={() => dialog.current?.close()}>
                Vazgeç
              </button>
              <button className="primary">Kaydet</button>
            </div>
          </form>
        </dialog>,
        document.body,
      )}
    </>
  );
}
