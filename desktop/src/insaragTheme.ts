import type { CSSProperties } from "react";

// Mirrors tr.akub.field MainActivity, Coordination, Store, Worksites.Stamp and FieldMap.
// Android's stamp uses the triage tint for every SiteState, including CLEARED.
export const palette = {
  ink: "#090e13",
  panel: "#141e28",
  variant: "#22303d",
  amber: "#ffb34c",
  dim: "#b1becb",
  red: "#ff7884",
  white: "#ffffff",
} as const;
export const triage = {
  A: "#ff5264",
  B: "#ff9236",
  C: "#ffd74f",
  D: "#aab4c0",
} as const;
export const statuses = {
  PENDING: "Beklemede",
  ACTIVE: "Devam Ediyor",
  CLEARED: "Tamamlandı",
} as const;
export const sectors = {
  PENDING: { label: "Taranacak", color: "#ffca59" },
  ACTIVE: { label: "Taranıyor", color: "#64bcff" },
  DONE: { label: "Tamamlandı", color: "#58e2ac" },
} as const;
export const hazards = ["Doğalgaz", "Elektrik", "Çökme Riski", "KBRN"] as const;
export const assessments = [
  "Geniş alan değerlendirmesi",
  "Sektör değerlendirmesi",
  "Hızlı arama kurtarma",
  "Tam kapsamlı teknik arama kurtarma",
] as const;
export const metrics = {
  stampPadding: 12,
  hazardGap: 6,
  framePadding: 10,
  frameWidth: 2,
  divider: 1,
  stampStrike: 4,
  codeSize: 29,
  categorySize: 28,
  labelSize: 13,
  markerSize: 15,
  markerStrike: 2.4,
  outline: 6,
  fillOpacity: 0x44 / 255,
} as const;

type Variables = CSSProperties & Record<`--sar-${string}`, string>;
export const themeVars: Variables = {
  ...Object.fromEntries(
    Object.entries(palette).map(([k, v]) => ["--sar-" + k, v]),
  ),
  ...Object.fromEntries(
    Object.entries(metrics)
      .filter(([k]) => k !== "fillOpacity" && k !== "outline")
      .map(([k, v]) => ["--sar-" + k, v + "px"]),
  ),
};
export const tint = (color: string): Variables => ({ "--sar-tint": color });
export function riskText(mask: unknown) {
  if (
    typeof mask !== "number" ||
    !Number.isInteger(mask) ||
    mask < 0 ||
    mask > 15
  )
    return "Risk bilgisi yok";
  return (
    hazards.filter((_, i) => mask & (1 << i)).join(" • ") || "Tehlike kaydı yok"
  );
}
export function count(value: unknown) {
  return typeof value === "number" &&
    Number.isInteger(value) &&
    value >= 0 &&
    value <= 9999
    ? String(value)
    : "?";
}
function lookup<T extends object>(options: T, key: unknown) {
  return typeof key === "string" && Object.hasOwn(options, key)
    ? options[key as keyof T]
    : undefined;
}
export function worksiteMark(data: Record<string, unknown>) {
  const color = lookup(triage, data.triage);
  const status = data.status ?? data.state;
  const label = lookup(statuses, status);
  const category = color ? String(data.triage) : "?";
  const valid = !!(color && label);
  return {
    category,
    label: label ?? "Durum bilinmiyor",
    color: color ?? palette.red,
    valid,
    cleared: status === "CLEARED",
    marker: String(data.code) + "  •  " + category,
  };
}
export function sectorMark(stage: unknown) {
  return (
    lookup(sectors, stage) ?? {
      color: palette.red,
      label: "Sektör durumu bilinmiyor",
    }
  );
}
export function outline(color: string) {
  return {
    weight: metrics.outline,
    color,
    opacity: 1,
    fillColor: color,
    fillOpacity: metrics.fillOpacity,
  };
}
