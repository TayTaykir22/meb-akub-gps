import { chromium } from "playwright-core";
import { preview } from "vite";
import assert from "node:assert/strict";
const server = await preview({
  preview: { host: "127.0.0.1", port: 4281, strictPort: true },
});
let browser;
try {
  browser = await chromium.launch({
    channel: process.env.BROWSER_CHANNEL || "msedge",
    headless: true,
  });
  const page = await browser.newPage({
    viewport: { width: 1370, height: 810 },
  });
  const errors = [];
  page.on("pageerror", (e) => errors.push(String(e)));
  await page.addInitScript(() => {
    const t = Date.now();
    const room = {
      hash: "a".repeat(64),
      mode: "DRILL",
      code: "AKUB-2204",
      cloud: true,
      bridge: false,
      port: "COM3",
      channel: 0,
      base: { lat: 41, lon: 29 },
      expires: t + 999999,
    };
    let active = false;
    const events = [
      {
        sender: "!11111111",
        kind: "RADIO",
        data: { lat: 41, lon: 29, battery: 70, temp: 20, snr: 4, rssi: -90 },
      },
      {
        sender: "12345678",
        kind: "LOC",
        data: {
          name: "Ada",
          role: "Arama",
          status: "Hazır",
          lat: 41.001,
          lon: 29.001,
        },
      },
      {
        sender: "12345678",
        kind: "SOS",
        data: { lat: 41.002, lon: 29.001, text: "Yardım" },
      },
    ].map((e, i) => ({ ...e, id: i + 1, ts: t + i, source: "MESH" }));
    function append(kind, data, local = false) {
      events.push({
        kind,
        data,
        id: events.length + 1,
        ts: t - 500,
        source: local ? "LOCAL" : "MESH",
        author: local ? "self" : "remote",
        sender: "12345678",
      });
    }
    append("LOC", {name:"Ece",lat:41.002,lon:29.002});
    Object.assign(events.at(-1), {sender:"offline",ts:t-250000});
    for (const name of ["A", "B"])
      append("POLY", {
        name,
        stage: "ACTIVE",
        points: [
          { lat: 41, lon: 29 },
          { lat: 41.01, lon: 29.01 },
          { lat: 41, lon: 29.02 },
        ],
      });
    const site = {
      asr: 3,
      lat: 41.0012,
      lon: 29.006,
      triage: "B",
      status: "ACTIVE",
    };
    append("SEC", { ...site, code: "A-1", status: "CLEARED" });
    append(
      "SEC",
      {
        ...site,
        code: "B-1",
        team: "AKUB 22",
        living: 3,
        deceased: 0,
        hazardsMask: 12,
      },
      true,
    );
    for (let i = 2; i <= 19; i++) {
      append("SEC", {
        ...site,
        code: "B-" + i,
        status: "PENDING",
        lon: 30 + i / 100,
      });
      append("PROFILE", { name: "Ekip " + i });
      events.at(-1).sender = "unit" + i;
    }
    const audit = [];
    const saved = [
      ["AKUB-A7F005C2BB884EBE9B", "DRILL", "d".repeat(64)],
      ["AKUB-9876", "REAL", "b".repeat(64)],
    ];
    window.deletions = [];
    window.pointDeletes = [];
    for (const [i, kind] of ["BASE","CLUE","HAZARD","OTHER"].entries()) {
      append("PIN",{ id:7, name:"Test-"+kind, kind, lat:41.005, lon:29.006 + i*0.002 });
      Object.assign(events.at(-1),{source:"CLOUD",author:"field"+i, packet:"fs-field"+i+"_pin_7-2026-12-28T12:45:00Z"});
    }
    const master = { revision: 0, pending: 0, failed: 0, rooms: [] };
    window.rejectDelete = true;
    window.room = room;
    window.live = true;
    window.__TAURI_INTERNALS__ = {
      invoke: async (
        command,
        {
          op,
          mode,
          action,
          body,
          roomHash,
          localOnly,
          confirmed,
          passcode,
          entityType,
          entityId,
        } = {},
      ) => {
        if (command==="lock_transport") {
          window.modeRequest={mode,confirmed};
          return;
        }
        if (command === "deletion_audit") {
          window.lastAction = action;
          return {
            counts: { pending: 1 },
            rows: [["worksite", "B-20", "pending", Date.now(), 0]],
            last_error: "Firebase HTTP 503",
          };
        }
        if (command === "verify_deletion_sync")
          return {
            missing_in_cloud_ok: 1,
            still_present_requeued: 2,
            marker_requeued: 0,
            pending_count: 2,
          };
        if (command === "backup_and_sync") return "backups/example.sqlite";
        if (
          command.startsWith("delete_") &&
          (!confirmed || passcode !== "2494")
        )
          throw "Hatalı şifre";
        if (command === "delete_entity_and_queue_sync" && entityType === "point") {
          const index = events.findIndex(e => e.kind==="PIN" && e.packet.startsWith("fs-"+entityId+"-"));
          if(index<0 || roomHash!==room.hash) throw "Beklenmeyen nokta";
          window.pointDeletes.push(entityId);
          events.splice(index,1);
          master.revision++;
          return;
        }
        if (command === "delete_entity_and_queue_sync") {
          if (
            entityType !== "worksite" ||
            entityId !== "B-20" ||
            roomHash !== room.hash
          )
            throw "Beklenmeyen hedef";
          master.pending++;
          master.revision++;
          events.splice(
            events.findIndex((e) => e.data.code === entityId),
            1,
          );
          return;
        }
        if (command === "delete_saved_room") {
          window.localDelete = localOnly;
          window.deletions.push(roomHash);
          if (window.rejectDelete) throw "Yerel oda silinemedi.";
          const index = saved.findIndex((r) => r[2] === roomHash);
          if (index < 0) throw "Oda korunuyor";
          saved.splice(index, 1);
          return;
        }
        if (op === "enter") active = true;
        if (op === "retry_firebase") {
          if (body.hash !== room.hash) throw "Oda değişti";
          window.live = true;
          window.retryRequested = true;
        }
        if (op === "audit") audit.push({ event: body.id, action: body.action });
        if (op === "create")
          events.push({
            ...body,
            source: "LOCAL",
            sender: "Komuta",
            id: (events.at(-1)?.id ?? 0) + 1,
            ts: Date.now(),
          });
        if (op === "map_trail")
          return [[41,29],[41.002,body.person==="offline" ? 29.002 : 29.001]];
        if (op === "snapshot")
          return active
            ? structuredClone({
                room,
                master,
                self: "self",
                rooms: [],
                transport: "FIREBASE_ONLY", mesh: false,
                cloud: window.live,
                cloudError: window.live ? "" : "Odaya bağlantı • 403 Yetki reddi (PERMISSION_DENIED)",
                ports: ["COM3"],
                state: window.live ? "CLOUD_ONLY_FALLBACK" : "LOCAL_ONLY",
                events: events.filter(
                  (e) => master.revision !== body.revision || e.id > body.after,
                ),
                links: { "!11111111": "12345678" },
                queued: 0,
                audit,
              })
            : { rooms: structuredClone(saved), transport: location.search === "?mesh" ? "LORA_MESH_ONLY" : "FIREBASE_ONLY" };
      },
    };
  });
  await page.goto("http://127.0.0.1:4281/");
  page.setDefaultTimeout(15000);
  const saved = page.getByLabel("Kayıtlı odalar", { exact: true });
  const mode = page.getByLabel("Operasyon türü");
  const trash = page.locator(".delete-control button");
  const dialog = page.getByRole("dialog");
  await page.goto("http://127.0.0.1:4281/?mesh");
  await saved.selectOption("b".repeat(64));
  assert.ok(await trash.isDisabled());
  await saved.selectOption("d".repeat(64));
  await trash.click();
  await dialog.getByText(/Firebase’e silme isteği gönderilmez/).waitFor();
  assert.equal(await dialog.getByText(/Yerel ve bulut/).count(),0);
  await dialog.locator("input[type=password]").fill("2494");
  await dialog.getByRole("checkbox").check();
  await page.evaluate(() => { window.rejectDelete = false; });
  await dialog.locator(".danger").click();
  await page.getByText("Kayıtlı odalar (1)").waitFor();
  assert.equal(await page.evaluate(() => window.localDelete),true);
  await page.goto("http://127.0.0.1:4281/");
  await page.getByText("Kayıtlı odalar (2)").waitFor();
  assert.equal(await page.getByText("Saha hazırlık kontrolü").count(),1);
  assert.ok(await trash.isDisabled());
  await saved.selectOption("b".repeat(64));
  await mode.selectOption("DRILL");
  await trash.click();
  await dialog.getByText("Gerçek Operasyon",{exact:true}).waitFor();
  await dialog.getByText(/Gerçek saha kaydı/).waitFor();
  assert.ok(await dialog.locator(".danger").isDisabled());
  await dialog.getByText("Vazgeç").click();
  await saved.selectOption("d".repeat(64));
  if (process.env.SCREEN) await page.screenshot({ path: "../build/lobby.png" });
  await trash.click();
  await dialog.getByText("AKUB-A7F005C2BB884EBE9B").waitFor();
  await dialog.getByText("Tatbikat").waitFor();
  if (process.env.SCREEN)
    await page.screenshot({ path: "../build/room-confirm.png" });
  await dialog.getByText("Vazgeç").click();
  assert.deepEqual(await page.evaluate(() => window.deletions), []);
  await trash.click();
  const pass = dialog.locator("input[type=password]");
  await pass.fill("1111");
  await dialog.getByRole("checkbox").check();
  await dialog.locator(".danger").click();
  await dialog.getByText("Hatalı şifre").waitFor();
  await pass.fill("2494");
  await dialog.getByText("Odayı Sil", { exact: true }).last().click();
  await dialog.getByText("Yerel oda silinemedi.").waitFor();
  assert.equal(await page.evaluate(() => window.localDelete),false);
  await pass.fill("2494");
  assert.equal(await saved.inputValue(), "d".repeat(64));
  await page.evaluate(() => {
    window.rejectDelete = false;
  });
  await dialog.getByRole("button", { name: "Odayı Sil" }).click();
  await page.getByText("Kayıtlı odalar (1)").waitFor();
  assert.deepEqual(await page.evaluate(() => window.deletions), [
    "d".repeat(64),
    "d".repeat(64),
  ]);
  assert.equal(await saved.inputValue(), "");
  assert.equal(await mode.inputValue(), "");
  assert.equal(await page.getByPlaceholder("AKUB-2204").inputValue(), "");
  assert.ok(await trash.isDisabled());
  await page.getByPlaceholder("AKUB-2204").fill("AKUB-2204");
  await mode.selectOption("DRILL");
  await page.locator("form .primary").click();
  await page.getByText("Kilitli • Firebase").waitFor();
  assert.equal(await page.getByLabel("LoRa kanalı").count(),0);
  await page.getByText("Kilitli • Firebase").click();
  await page.getByText("Yalnız LoRa Mesh kullanılsın mı?").waitFor();
  await page.getByText("Onayla ve yeniden başlat").click();
  assert.deepEqual(await page.evaluate(()=>window.modeRequest),{mode:"LORA_MESH_ONLY",confirmed:true});
  await page.getByRole("dialog").getByText("Vazgeç").click();
  assert.match(await page.locator(".person-toggle").first().innerText(),/SOS/);
  assert.match(await page.locator(".confirmed").innerText(),/Son Firebase onayı/);
  await page.getByRole("button", {name:"İz", exact:true}).click();
  const menu = page.locator(".trail-menu");
  assert.equal(await menu.locator("input:checked").count(),0);
  await menu.getByText("Ece", {exact:true}).click();
  await menu.getByText("Ada", {exact:true}).click();
  assert.equal(await menu.locator("input:checked").count(),2);
  await page.locator(".leaflet-tooltip").filter({hasText:"Ece • Çevrimdışı • Son Konum"}).first().waitFor({state:"attached"});
  const colors = await menu.locator("strong[style]").evaluateAll(nodes => nodes.map(n=>n.style.color));
  assert.equal(new Set(colors).size,2);
  await menu.getByText("Temizle").click();
  assert.equal(await menu.locator("input:checked").count(),0);
  await page.keyboard.press("Escape");
  const ada = page.getByRole("button", { name: "Ada", exact: true });
  assert.equal(await page.locator(".person-details").count(), 0);
  await ada.click();
  await page.getByText("MGRS").waitFor();
  await page.evaluate(() => {
    window.live = false;
  });
  await page.getByText(/Yerel kayıt/).first().waitFor();
  await page.getByText(/403 Yetki reddi/).waitFor();
  await page.getByRole("button",{name:"Bağlantıyı Yeniden Dene"}).click();
  await page.getByText("Firebase • Bağlı").waitFor();
  assert.equal(await page.evaluate(()=>window.retryRequested),true);
  assert.equal(await page.getByText(/403 Yetki reddi/).count(),0);
  console.log("Firebase error and retry IPC passed");
  assert.equal(await page.locator(".mapdot.hybrid").count(), 1);
  assert.equal(await page.locator(".mapdot.sos").count(), 1);
  if (process.env.SCREEN) await page.screenshot({ path: "../build/desk.png" });
  await page.getByLabel("Harita kaynağı").selectOption("osm");
  await page.evaluate(()=>window.dispatchEvent(new Event("offline")));
  await page.waitForFunction(()=>document.querySelector('[aria-label="Harita kaynağı"]').value==="local");
  assert.equal(await page.locator(".point-key svg").count(),4);
  await page.getByText("Sesi sustur").click();
  await page.getByText("Sesi aç").waitFor();
  await page.getByText("Alarmı Onayla").click();
  await page.locator(".sos-queue").getByText("Müdahaleye başla").waitFor();
  await page.locator(".sos-queue").getByText("Müdahaleye başla").click();
  page.once("dialog", dialog=>dialog.accept());
  await page.locator(".sos-queue").getByText("Çağrıyı kapat").click();
  await page.locator(".sos-queue").waitFor({state:"hidden"});
  await page.locator(".compose input").fill("Kontrol");
  await page.getByText("Yayınla").click();
  await page.getByText("Kontrol", { exact: true }).waitFor();
  const button = (name) => page.getByRole("button", { name, exact: true });
  await button("Mesaj Gönder").click();
  await page.getByText("@Ada • Tüm kanala açık").waitFor();
  await page.locator(".compose input").fill("Rapor");
  await page.locator(".compose").getByText("10/75 bayt").waitFor();
  assert.ok(await button("Yayınla").isEnabled());
  await button("Yayınla").click();
  await page.getByText("@Ada Rapor").waitFor();
  await ada.click();
  await button("Sektör").click();
  await button("Nokta ekle").click();
  assert.ok(await button("Noktayı kaydet").isDisabled());
  assert.equal(await page.getByLabel("Nokta türü").locator("option").count(),4);
  await button("Nokta ekle").click();
  for (const [i, kind] of ["BASE","CLUE","HAZARD","OTHER"].entries()) {
    const row = page.locator(".right article").filter({hasText:"Test-"+kind});
    await row.getByText("Haritada Odakla").click();
    const pin = page.locator('.leaflet-marker-icon[title*="Test-'+kind+'"]');
    assert.equal(await pin.locator('[data-category="'+kind+'"] svg').count(),1);
    assert.equal(await row.locator("svg.point-symbol").count(),1);
    await pin.click();
    const popup = page.locator(".point-popup");
    await popup.getByText(/Test-/).waitFor();
    await popup.locator(".point-delete").click();
    await dialog.getByText("Vazgeç").click();
    await (i%2===0 ? row : popup).locator(".point-delete").click();
    await pass.fill("2494");
    await dialog.getByRole("checkbox").check();
    await dialog.locator(".danger").click();
    await row.waitFor({state:"detached"});
    await pin.waitFor({state:"detached"});
    assert.equal(await page.locator(".right .point-delete").count(),3-i);
  }
  assert.deepEqual(await page.evaluate(()=>window.pointDeletes),[0,1,2,3].map(i=>"field"+i+"_pin_7"));
  console.log("Point popup, cancellation, sidebar and IPC identifiers passed");
  await page.locator(".site-row").filter({ hasText: "A-1" }).click();
  await page.locator(".stamp.complete").waitFor();
  await page.locator(".inspection").getByText(/Kaynak •/).waitFor();
  const style = (node, key, pseudo = null) =>
    node.evaluate((el, [k, p]) => getComputedStyle(el, p)[k], [key, pseudo]);
  assert.equal(await style(page.locator(".stamp"), "height", "::after"), "4px");
  assert.equal(
    await style(
      page.locator(".sar-label.complete"),
      "backgroundColor",
      "::after",
    ),
    "rgb(9, 14, 19)",
  );
  assert.equal(
    await style(page.locator(".sector .sar-label").first(), "backgroundColor"),
    "rgb(100, 188, 255)",
  );
  assert.equal(
    await page.locator(".inspection .counts b").first().innerText(),
    "?",
  );
  assert.equal(await page.locator(".inspection .icon").count(), 1);
  assert.equal(await page.locator(".inspection .edit-record").count(), 0);
  await button("Sektör B").click();
  assert.equal(await page.locator(".site-row").count(), 19);
  await page.locator(".site-row").first().click();
  await page.getByText("Çökme Riski • KBRN").waitFor();
  assert.deepEqual(await page.locator(".counts b").allInnerTexts(), [
    "3",
    "0",
    "?",
  ]);
  await page.locator(".inspection .icon").click();
  await dialog.getByText("Vazgeç").click();
  await button("MGRS").click();
  await button("DD").click();
  await button("Haritada Odakla").click();
  await page.waitForFunction(
    () =>
      document
        .querySelector(".canvas")
        .classList.contains("leaflet-zoom-anim") === false &&
      document.querySelector(".leaflet-control-scale-line").textContent ===
        "100 m",
  );
  if (process.env.SCREEN)
    await page.screenshot({ path: "../build/sectors.png" });
  await page.evaluate(() => {
    window.room.mode = "REAL";
  });
  await page.getByText("GERÇEK OPERASYON").waitFor();
  assert.equal(await page.locator(".inspection .icon").count(), 1);
  await page.setViewportSize({ width: 960, height: 640 });
  await button("Çalışma Alanları").click();
  await button("Enkaz ekle").click();
  await page.getByText("Enkaz konumunu seçin").waitFor();
  assert.equal(await page.locator(".right input").first().inputValue(), "B-20");
  const contained = await page.evaluate(() => {
    const rect = (selector) =>
      document.querySelector(selector).getBoundingClientRect();
    const m = rect(".mapping");
    return (
      m.left === 280 &&
      m.right === 620 &&
      m.top >= rect(".command-bar").bottom &&
      (rect(".point-key").left >= rect(".leaflet-control-zoom").right ||
       rect(".point-key").top >= rect(".leaflet-control-zoom").bottom) &&
      [
        ".drawing",
        ".mapbuttons",
        ".point-key",
        ".tools",
        ".leaflet-control-zoom",
        ".canvas",
      ].every((s) => {
        const r = rect(s);
        return (
          r.left >= m.left &&
          r.right <= m.right &&
          r.top >= m.top &&
          r.bottom <= m.bottom
        );
      }) &&
      [...document.querySelectorAll("aside .scroll")].every(
        (el) =>
          el.scrollWidth === el.clientWidth &&
          el.scrollHeight > el.clientHeight,
      )
    );
  });
  assert.equal(contained, true);
  if (process.env.SCREEN)
    await page.screenshot({ path: "../build/compact.png" });
  await page.getByTitle("Tam ekran").click();
  assert.equal((await page.locator(".mapping").boundingBox()).width, 960);
  await page.keyboard.press("Escape");
  assert.equal((await page.locator(".mapping").boundingBox()).width, 340);
  await page.locator(".canvas").click({ position: { x: 100, y: 120 } });
  assert.ok(await button("Çalışma Alanını Kaydet").isDisabled());
  await page.getByLabel("Ekip kodu").fill("AKUB 14");
  await page.getByLabel("Triyaj", { exact: true }).selectOption("C");
  await page.getByLabel("ASR seviyesi").selectOption("4");
  await page.getByLabel("Canlı", { exact: true }).fill("0");
  await page.getByLabel("Vefat", { exact: true }).fill("2");
  await page.getByLabel("Elektrik").check();
  await button("Çalışma Alanını Kaydet").click();
  const row = page.locator('.site-row[data-code="B-20"]');
  await row.waitFor();
  assert.deepEqual(await row.locator(":scope > *").allTextContents(), [
    "B-20",
    "Beklemede",
  ]);
  const yellow = "rgb(255, 215, 79)";
  assert.equal(await style(row.locator("span"), "color"), yellow);
  const label = page
    .locator(".worksite .sar-label")
    .filter({ hasText: "B-20 • C" });
  assert.equal(await style(label, "backgroundColor"), yellow);
  await row.click();
  await page.locator(".stamp strong").filter({ hasText: "B-20" }).waitFor();
  const snapshot = await page.locator(".android-stamp").evaluate((el) => {
    const css = (s) => getComputedStyle(el.querySelector(s));
    return [
      getComputedStyle(el).backgroundColor,
      css(".risks").color,
      css(".stamp").borderTopColor,
      css(".stamp div").borderTopColor,
      css(".stamp strong").fontSize,
      css(".classification b").color,
      css(".classification strong").color,
      el.querySelector(".risks").textContent,
      ...Array.from(el.querySelectorAll(".counts b"), (b) => b.textContent),
    ];
  });
  assert.deepEqual(snapshot, [
    "rgb(9, 14, 19)",
    "rgb(255, 179, 76)",
    yellow,
    yellow,
    "29px",
    yellow,
    yellow,
    "Elektrik",
    "0",
    "2",
    "?",
  ]);
  assert.match(
    await page.locator(".stamp div").innerText(),
    /AKUB 14\s+•\s+ASR-4/,
  );
  await page.keyboard.press("Escape");
  await page.waitForFunction(
    () => document.activeElement.dataset.code === "B-20",
  );
  const rightTop = await page
    .locator(".right .scroll")
    .evaluate((el) => el.scrollTop);
  assert.ok(rightTop > 0);
  await page.locator("aside:first-of-type .scroll").evaluate((el) => {
    el.scrollTop = el.scrollHeight;
  });
  assert.equal(
    await page.locator(".right .scroll").evaluate((el) => el.scrollTop),
    rightTop,
  );
  assert.equal(await page.evaluate(() => document.body.scrollWidth), 960);
  await button("Telsiz").click();
  await label.click();
  await page.locator(".stamp strong").filter({ hasText: "B-20" }).waitFor();
  assert.equal(await style(page.locator(".stamp"), "borderTopColor"), yellow);
  if (process.env.SCREEN)
    await page.screenshot({ path: "../build/insarag-new.png" });
  await page.locator(".inspection .delete-action").click();
  await pass.fill("2494");
  await dialog.getByRole("checkbox").check();
  await dialog.locator(".danger").click();
  await button("Silme Kuyruğu (1 bekliyor)").waitFor();
  assert.equal(await page.locator('[data-code="B-20"]').count(), 0);
  await button("Yedek Al & Senkronla").click();
  await dialog.getByText(/example.sqlite/).waitFor();
  await dialog.getByText("Silme Denetimi").waitFor();
  await dialog.getByText(/Firebase HTTP 503/).waitFor();
  await button("Şimdi Doğrula").click();
  await dialog.getByText(/Yeniden sıraya alındı 2/).waitFor();
  await button("Bekleyenleri Tekrar Dene").click();
  await dialog.getByText(/Bekleyen kayıtlar yeniden/).waitFor();
  for (const format of ["JSON", "CSV"]) {
    await dialog.getByRole("button", { name: format, exact: true }).click();
    await dialog.getByText(/günlüğü kaydedildi/).waitFor();
  }
  if (process.env.SCREEN) await page.screenshot({ path: "../build/audit.png" });
  assert.deepEqual(errors, []);
  console.log("Dashboard smoke passed");
} finally {
  await browser?.close();
  await server.close();
}

