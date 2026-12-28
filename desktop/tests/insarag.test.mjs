import test from "node:test";
import assert from "node:assert/strict";
import { existsSync, readFileSync } from "node:fs";
import {
  worksiteMark,
  sectorMark,
  outline,
  count,
  riskText,
  metrics,
  triage,
  palette,
  sectors,
  statuses,
  hazards,
  assessments,
} from "../src/insaragTheme.ts";

const app = new URL("../../app/src/main/java/tr/akub/field/", import.meta.url);
const source = (file) => readFileSync(new URL(file + ".kt", app), "utf8");
test("Android source parity", { skip: !existsSync(app) }, () => {
  const coordination = source("Coordination");
  const activity = source("MainActivity");
  for (const [key, value] of Object.entries(triage))
    assert.ok(
      coordination
        .split("\n")
        .some(
          (l) =>
            l.trim().startsWith(key + '("') &&
            l.includes("0xff" + value.slice(1)),
        ),
      key,
    );
  for (const [key, { label, color }] of Object.entries(sectors))
    assert.ok(
      source("Store").includes(
        key + '("' + label + '", 0xff' + color.slice(1) + ")",
      ),
    );
  for (const [key, value] of Object.entries(statuses))
    assert.ok(coordination.includes(key + '("' + value + '")'));
  for (const text of [...hazards, ...assessments])
    assert.ok(coordination.includes('"' + text + '"'));
  for (const key of ["ink", "panel", "amber", "dim", "red"])
    assert.ok(
      activity.includes(
        "val " +
          key[0].toUpperCase() +
          key.slice(1) +
          " = Color(0xff" +
          palette[key].slice(1) +
          ")",
      ),
    );
  const stamp = source("Worksites");
  for (const token of [
    "Label(site.state.label, tint)",
    "HorizontalDivider(color = tint)",
    "border(" + metrics.frameWidth + ".dp, tint)",
    metrics.stampStrike + ".dp.toPx()",
    metrics.codeSize + ".sp",
    metrics.categorySize + ".sp",
  ])
    assert.ok(stamp.includes(token), token);
});
test("all 12 worksite stamp and label states", () => {
  for (const [k, color] of Object.entries({
    A: "#ff5264",
    B: "#ff9236",
    C: "#ffd74f",
    D: "#aab4c0",
  })) {
    for (const [state, label] of Object.entries({
      PENDING: "Beklemede",
      ACTIVE: "Devam Ediyor",
      CLEARED: "Tamamlandı",
    })) {
      const expected = {
        color,
        category: k,
        marker: "B-4a  •  " + k,
        cleared: state === "CLEARED",
        label,
        valid: true,
      };
      for (const key of ["status", "state"])
        assert.deepEqual(
          worksiteMark({ triage: k, code: "B-4a", [key]: state }),
          expected,
        );
    }
  }
  assert.equal(worksiteMark({ triage: "constructor" }).valid, false);
  assert.equal(worksiteMark({}).category, "?");
});
test("sector outlines use Android ARGB alpha", () => {
  for (const [stage, color] of Object.entries({
    PENDING: "#ffca59",
    ACTIVE: "#64bcff",
    DONE: "#58e2ac",
  }))
    assert.deepEqual(outline(sectorMark(stage).color), {
      color,
      fillColor: color,
      weight: 6,
      opacity: 1,
      fillOpacity: 68 / 255,
    });
});
test("unknown, zero and risk mask are distinct", () => {
  for (const v of [null, undefined, -1, "?", "", 10000, 1.5])
    assert.equal(count(v), "?");
  assert.equal(count(0), "0");
  assert.equal(count(9999), "9999");
  assert.equal(riskText(12), "Çökme Riski • KBRN");
  assert.equal(riskText(0), "Tehlike kaydı yok");
  assert.equal(riskText(null), "Risk bilgisi yok");
});
