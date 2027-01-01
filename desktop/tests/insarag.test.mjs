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

import { compactHistory } from "../src/history.ts";
test("history bounds chat but retains map, telemetry, open SOS and cursor", () => {
  const events = Array.from({length: 10000}, (_, id) =>
    ({id,ts:id,sender:"A",kind:"MSG",data:{}}));
  events[1].kind = "PIN";
  events[2].kind = events[3].kind = "SOS";
  Object.assign(events[4], {kind:"RADIO",data:{battery:50}});
  Object.assign(events[5], {kind:"RADIO",data:{lat:41,lon:26}});
  const out = compactHistory(events,[{event:3,action:"ACK"}], rows => rows.filter(e=>e.kind==="PIN"), d=>d.lat!=null);
  assert.equal(out.length,2005);
  assert.deepEqual(out.slice(0,5).map(e=>e.id),[1,2,3,4,5]);
  assert.ok(!compactHistory(events,[{event:3,action:"CLOSED"}],()=>[],()=>false).some(e=>e.id===3));
  assert.equal(out.at(-1).id,9999);
});

import { fuse, staleFix, latest, partialSite } from "../src/projection.ts";
const event = (id, kind, data, source="CLOUD", sender="phone") =>
  ({id,kind,data,source,sender,ts:id*1000,packet:String(id),author:sender});

test("only a position refreshes GPS; OFF preserves the last fix without refreshing its age", () => {
  const loc = event(1,"LOC",{name:"Ali",lat:41,lon:26});
  const battery = event(200,"PROFILE",{battery:90});
  const off = event(201,"OFF",{});
  const [p] = fuse([loc,battery],{});
  assert.equal(p.last,200000);
  assert.equal(p.posTime,1000);
  assert.ok(staleFix(p,200000));
  const [stopped] = fuse([loc,battery,off],{});
  assert.equal(stopped.pos.lat,41);
  assert.equal(stopped.posTime,1000);
  assert.equal(stopped.off,true);
  assert.equal(stopped.trail.length,1);
  const radio = event(199,"RADIO",{lat:39,lon:28,positionTime:500},"MESH","node");
  const [linked] = fuse([loc,radio,battery,off],{node:"phone"});
  assert.equal(linked.pos.lat,41);
  assert.equal(linked.posTime,1000);
  assert.ok(staleFix(linked,201000));
  const [resumed] = fuse([loc,off,event(202,"LOC",{lat:41,lon:27})],{});
  assert.equal(resumed.off,false);
  assert.equal(staleFix(resumed,202000),false);
});

test("SEC patch retains identity, hazards, known zero and unknown counts across compaction", () => {
  const full = event(1,"SEC",{id:"record",code:"A-1",status:"ACTIVE",living:3,deceased:0,trapped:null,hazardsMask:9});
  const patch = event(2,"SEC",{code:"A-1",status:"CLEARED",living:0,hazardsMask:0,trapped:0},"MESH");
  const only = latest([patch])[0];
  assert.ok(partialSite(only));
  assert.equal(only.data.living,undefined);
  const events = [full,patch,...Array.from({length:2100},(_,i)=>event(i+3,"MSG",{}))];
  const [site] = latest(compactHistory(events,[],latest,()=>false));
  assert.equal(site.id,1);
  assert.deepEqual(site.data,{...full.data,status:"CLEARED"});
  assert.equal(latest([full,patch,event(3,"SEC",{...full.data,trapped:0})])[0].data.trapped,0);
});

test("missing temperature clears a previous reading but zero is valid", () => {
  const cold=event(1,"RADIO",{temp:0},"MESH","!12345678");
  assert.equal(fuse([cold],{})[0].hw.temp,0);
  assert.equal(fuse([cold,{...cold,id:2,data:{temp:null}}],{})[0].hw.temp,undefined);
});

import {metricGrid, symbol, fallbackLayer} from "../src/mapPolicy.ts";
test("shared metric grid and tile failover",()=>{
  assert.deepEqual(metricGrid(41.677129,26.555715),{UTM:"35N (T) 463020 E 4614025 N",MGRS:"35T MG 63019 14024"});
  assert.equal(metricGrid(-33,151).UTM,"56S (H) 313153 E 6346936 N");
  assert.equal(fallbackLayer("sat",false,0,0),"local");
  assert.equal(fallbackLayer("osm",true,2,0),"local");
  assert.equal(fallbackLayer("osm",true,1,4),"osm");
  assert.equal(symbol("__proto__"),undefined);
});

import { openIncidents } from "../src/incidents.ts";
test("SOS sırası, teslim, onay ve kapanış birbirinden bağımsız",()=>{
  const rows=[1,2,3,4,5].map(id=>({id,kind:"SOS",ts:id}));
  const audit=["ACKED_BY_CMD","IN_PROGRESS","CLOSED","DELIVERED_TO_CMD","RADIO_SENT"]
      .map((action,i)=>({action,event:i+1}));
  const queue=openIncidents(rows,audit);
  assert.deepEqual(queue.map(x=>x.e.id),[4,5,1,2]);
  assert.deepEqual(queue.map(x=>x.step),[0,0,1,2]);
});
