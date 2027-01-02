import { DeleteButton } from "./Master";
import type { SavedRoom } from "./model";
const labels = { DRILL: "Tatbikat", REAL: "Gerçek Operasyon" };
type Props = {
  localOnly: boolean;
  rooms: SavedRoom[];
  code: string;
  select: (code: string, mode: string) => void;
  onDeleted: (hash: string) => void;
};
export function SavedRooms({ rooms, code, select, onDeleted, localOnly }: Props) {
  const saved = rooms.find((row) => row[0] === code);
  return (
    <div className="saved-rooms">
      <label htmlFor="saved-room">Kayıtlı odalar ({rooms.length})</label>
      <div className="saved-row">
        <select
          id="saved-room"
          aria-label="Kayıtlı odalar"
          disabled={!rooms.length}
          value={saved?.[2] ?? ""}
          onChange={(e) => {
            const room = rooms.find((r) => r[2] === e.target.value);
            select(room?.[0] ?? "", room?.[1] ?? "");
          }}
        >
          <option value="">
            {rooms.length ? "Oda seçin" : "Kayıtlı oda yok"}
          </option>
          {rooms.map(([c, m, h]) => (
            <option key={h} value={h}>
              {c} • {labels[m]}
            </option>
          ))}
        </select>
        <span className="delete-control">
          <DeleteButton
            disabled={!saved || (localOnly && saved[1] === "REAL")}
            record={{
              localOnly,
              type: "room",
              hash: saved?.[2] ?? "",
              id: saved?.[2] ?? "",
              label: saved?.[0] ?? "",
              mode: saved?.[1] ?? "",
            }}
            done={() => {
              if (saved) {
                select("", "");
                onDeleted(saved[2]);
              }
            }}
          />
        </span>
      </div>
      {localOnly && saved?.[1] === "REAL" && (
        <small>Gerçek operasyon odaları LoRa modunda silinemez.</small>
      )}
    </div>
  );
}
