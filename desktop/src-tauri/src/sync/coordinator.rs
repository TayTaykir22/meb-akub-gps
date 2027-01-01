use crate::protocol::akub_mesh::*;
use anyhow::{bail, ensure, Context, Result};
use rusqlite::{params, Connection, OptionalExtension};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value as V};
use sha2::{Digest, Sha256};
use std::{path::PathBuf, time::Duration};
use uuid::Uuid;
pub const FIREBASE: &str = "FIREBASE_ONLY";
pub const LORA: &str = "LORA_MESH_ONLY";
static MODE: std::sync::OnceLock<String> = std::sync::OnceLock::new();
pub fn init_transport(c:&Connection)->Result<()> {
    let mode=get(c,"transport")?;
    ensure!(matches!(mode.as_str(),""|FIREBASE|LORA),"Bağlantı türü geçersiz");
    MODE.set(if mode.is_empty(){ FIREBASE.into() } else { mode }).map_err(|_|anyhow::anyhow!("Bağlantı kilitli"))?;
    for k in ["mesh","cloud","meshError","cloudError","grantWarning","channelWarning"] {put(c,k,"")?;}
    Ok(())
}
pub fn mesh_only()->bool { MODE.get().is_some_and(|v|v==LORA) }
pub fn require_cloud()->Result<()> {
    ensure!(!mesh_only(),"LoRa kilitli • Firebase işlemi kapalı");
    Ok(())
}
pub fn lease_key(c:&Connection,h:&str)->Result<String>{
    Ok(format!("command-{h}-{}-{}",get(c,"cloudUid")?,get(c,"identity")?))
}
pub fn lease_until(c:&Connection,h:&str)->Result<i64>{
    let start=get(c,&lease_key(c,h)?)?.parse::<i64>().unwrap_or(0);
    Ok(if start>0 && (0..43200000).contains(&now().saturating_sub(start)) {start+43200000} else {0})
}
pub fn can_reply(c:&Connection,h:&str)->Result<bool>{
    Ok(!mesh_only() || lease_until(c,h)?>0)
}
fn reply(c:&Connection,r:&Room,key:&str,phase:&str)->Result<()> {
    let actor=get(c,"identity")?;
    let packet=Uuid::new_v4().to_string();
    let e=Event::new(&short(&actor),&packet,"SACK",now(),"LOCAL",json!({"sosId":key,"phase":phase}));
    e.wire(r)?;
    c.execute("INSERT INTO events(room,sender,packet,author,kind,ts,source,data,logical) VALUES(?,?,?,?,'SACK',?,'LOCAL',?,?)",
        params![r.hash,e.sender,packet,actor,e.ts,e.data.to_string(),hash(&packet)])?;
    enqueue(c,c.last_insert_rowid(),if mesh_only() {"mesh"} else {"cloud"},"put")
}
fn delivered(c:&Connection,r:&Room,id:i64,e:&Event)->Result<()> {
    if e.source=="LOCAL" || !r.writable() {return Ok(())}
    let Some(key)=e.data["sosId"].as_str() else {return Ok(())};
    c.execute("INSERT OR IGNORE INTO audit(room,event,actor,action,ts,reason) VALUES(?,?,?,'DELIVERED_TO_CMD',?,?)",
        params![r.hash,id,get(c,"identity")?,now(),e.source])?;
    if can_reply(c,&r.hash)? {
        reply(c,r,key,"DELIVERED_TO_CMD")?;
    }
    Ok(())
}

pub fn now() -> i64 {
    chrono::Utc::now().timestamp_millis()
}
pub fn hash(s: &str) -> String {
    format!("{:x}", Sha256::digest(s.as_bytes()))
}
pub fn short(s: &str) -> String {
    hash(s)[..8].into()
}
#[derive(Clone)]
pub struct Hub(pub PathBuf);
impl Hub {
    pub fn connect(&self) -> Result<Connection> {
        let c = Connection::open(&self.0)?;
        c.busy_timeout(Duration::from_secs(8))?;
        c.pragma_update(None, "foreign_keys", "ON")?;
        Ok(c)
    }
    pub fn init(&self) -> Result<()> {
        let c = self.connect()?;
        let version: i32 = c.query_row("pragma user_version", [], |r| r.get(0))?;
        ensure!(
            (0..=5).contains(&version),
            "Veritabanı sürümü desteklenmiyor"
        );
        if version == 0 {
            c.execute_batch(include_str!("../../migrations/001.sql"))?;
        }
        if version < 2 {
            c.execute_batch(include_str!("../../migrations/002_saved_rooms.sql"))?;
        }
        if version < 3 {
            c.execute_batch(include_str!("../../migrations/003_master.sql"))?;
        }
        if version < 4 {
            c.execute_batch(include_str!("../../migrations/004_audit.sql"))?;
        }
        if version < 5 {
            c.execute_batch(include_str!("../../migrations/005_points.sql"))?;
        }
        // Events are immutable. Keep the server receipt alongside the originating event.
        c.execute_batch("CREATE TABLE IF NOT EXISTS edit_receipts(
            event INTEGER PRIMARY KEY REFERENCES events(seq) ON DELETE CASCADE,
            updated_by TEXT NOT NULL, server_ms INTEGER, state TEXT NOT NULL)")?;
        c.execute(
            "INSERT OR IGNORE INTO settings VALUES ('identity',?)",
            [Uuid::new_v4().to_string()],
        )?;
        for k in ["mesh", "cloud", "meshError", "cloudError", "grantWarning", "ports"] {
            put(&c, k, "")?;
        }
        Ok(())
    }
}
pub fn get(c: &Connection, k: &str) -> Result<String> {
    Ok(
        c.query_row("SELECT v FROM settings WHERE k=?", [k], |r| r.get(0))
            .optional()?
            .unwrap_or_default(),
    )
}
pub fn put(c: &Connection, k: &str, v: &str) -> Result<()> {
    c.execute(
        "INSERT INTO settings VALUES(?,?) ON CONFLICT(k) DO UPDATE SET v=excluded.v",
        params![k, v],
    )?;
    Ok(())
}
#[derive(Debug, Clone, Serialize)]
pub struct Room {
    pub hash: String,
    pub code: String,
    pub mode: String,
    pub creator: bool,
    pub expires: i64,
    pub cloud: bool,
    pub bridge: bool,
    pub port: String,
    pub channel: u32,
    pub base: V,
    pub cursor: String,
}
// SQLite v5 keeps a non-null deadline. Zero means permanently closed.
// Use an exactly representable JSON integer for an unlimited REAL room.
pub const UNLIMITED: i64 = 9_007_199_254_740_991;
pub fn deadline(mode: &str, stored: i64) -> i64 {
    if mode == "REAL" && stored > 0 { UNLIMITED } else { stored }
}
impl Room {
    pub fn writable(&self) -> bool { self.expires > now() }
}
pub fn drill_deadline(start: i64, hours: i64) -> Result<i64> {
    ensure!((1..=72).contains(&hours), "Tatbikat süresi 1–72 saat olmalı");
    start.checked_add(hours * 3_600_000).context("Süre geçersiz")
}
pub fn room(c: &Connection) -> Result<Room> {
    let h = get(c, "room")?;
    Ok(c.query_row("SELECT * FROM rooms WHERE hash=?", [h], |r| {
        Ok(Room {
            hash: r.get(0)?,
            code: r.get(1)?,
            mode: r.get(2)?,
            creator: r.get(3)?,
            expires: deadline(&r.get::<_,String>(2)?, r.get(4)?),
            cloud: r.get(5)?,
            bridge: r.get(6)?,
            port: r.get(7)?,
            channel: r.get(8)?,
            base: serde_json::from_str(&r.get::<_, String>(9)?).unwrap_or_default(),
            cursor: r.get(10)?,
        })
    })?)
}
pub fn enter(
    c: &mut Connection,
    code: &str,
    mode: &str,
    create: bool,
    pass: &str,
) -> Result<String> {
    enter_with_ttl(c, code, mode, create, pass, 72)
}
pub fn enter_with_ttl(c: &mut Connection, code: &str, mode: &str, create: bool, pass: &str, hours: i64) -> Result<String> {
    let code = code.trim().to_ascii_uppercase();
    ensure!(
        regex::Regex::new("^AKUB-[A-Z0-9]{4,24}$")?.is_match(&code),
        "Oda kodu geçersiz"
    );
    ensure!(matches!(mode, "DRILL" | "REAL"), "Oda türü geçersiz");
    ensure!(!create || pass == "2494", "Hatalı oda oluşturma şifresi.");
    let h = hash(&code);
    let tx = c.transaction()?;
    let prev: Option<String> = tx
        .query_row("SELECT mode FROM rooms WHERE hash=?", [&h], |r| r.get(0))
        .optional()?;
    if let Some(m) = prev {
        ensure!(!create && m == mode, "Kayıtlı odanın türünü kontrol edin")
    } else {
        tx.execute(
            "INSERT INTO rooms(hash,code,mode,creator,expires) VALUES(?,?,?,?,?)",
            params![h, code, mode, create, if mode == "REAL" { UNLIMITED } else { drill_deadline(now(), hours)? }],
        )?;
    }
    tx.execute("UPDATE rooms SET cloud=1 WHERE hash=?", [&h])?;
    put(&tx, "room", &h)?;
    for k in ["mesh", "cloud", "meshError", "cloudError", "grantWarning"] {
        put(&tx, k, "")?
    }
    tx.commit()?;
    Ok(h)
}
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Event {
    pub id: i64,
    pub sender: String,
    pub packet: String,
    pub author: String,
    pub kind: String,
    pub ts: i64,
    pub source: String,
    pub data: V,
}
impl Event {
    pub fn new(sender: &str, packet: &str, kind: &str, ts: i64, source: &str, data: V) -> Self {
        Self {
            id: 0,
            sender: sender.into(),
            packet: packet.into(),
            author: sender.into(),
            kind: kind.into(),
            ts,
            source: source.into(),
            data,
        }
    }
    pub fn row(r: &rusqlite::Row) -> rusqlite::Result<Self> {
        Ok(Self {
            id: r.get(0)?,
            sender: r.get(1)?,
            packet: r.get(2)?,
            author: r.get(3)?,
            kind: r.get(4)?,
            ts: r.get(5)?,
            source: r.get(6)?,
            data: serde_json::from_str(&r.get::<_, String>(7)?).unwrap_or_default(),
        })
    }
    pub fn wire(&self, r: &Room) -> Result<Vec<u8>> {
        encode(&Wire {
            room: r.hash[..12].into(),
            sender: self.sender.clone(),
            kind: self.kind.clone(),
            ts: self.ts / 1000,
            data: self.data.clone(),
        })
    }
    fn logical(&self) -> String {
        let k = match self.kind.as_str() {
            "MSG" => self.data["text"].to_string(),
            "SEC" if self.source != "LOCAL" => format!(
                "{}:{}:{}:{}",
                self.data["code"], self.data["asr"], self.data["triage"], self.data["status"]
            ),
            "LOC" | "SOS" => format!(
                "{}:{}:{}",
                (self.data["lat"].as_f64().unwrap_or(0.) * 1e6).round(),
                (self.data["lon"].as_f64().unwrap_or(0.) * 1e6).round(),
                self.data[if self.kind == "SOS" { "text" } else { "status" }]
            ),
            _ => return hash(&format!("{}:{}", self.sender, self.packet)),
        };
        hash(&format!(
            "{}:{}:{}:{}",
            self.sender,
            self.kind,
            self.ts / 1000,
            k
        ))
    }
}
pub const SELECT: &str =
    "SELECT e.seq,e.sender,e.packet,e.author,e.kind,e.ts,e.source,e.data FROM events e";
fn enqueue(c: &Connection, id: i64, dest: &str, op: &str) -> Result<()> {
    c.execute(
        "INSERT OR IGNORE INTO outbox(event,dest,op) VALUES(?,?,?)",
        params![id, dest, op],
    )?;
    Ok(())
}
pub fn ingest(c: &mut Connection, room_hash: &str, e: &Event) -> Result<bool> {
    ensure!(
        e.ts > 0 && (e.ts <= now() + 300000 || (e.source=="CLOUD" && matches!(e.kind.as_str(),"POLY"|"SEC"))) && !e.sender.is_empty(),
        "Zaman veya kimlik hatası"
    );
    let tx = c.transaction()?;
    let r = room(&tx)?;
    ensure!(r.hash == room_hash, "Oda değişti");
    ensure!(e.data.is_object(), "Kayıt geçersiz");
    ensure!(r.writable() || e.source == "CLOUD", "Arşiv salt okunur");
    if e.source == "LOCAL" {
        ensure!(
            e.author == get(&tx, "identity")?,
            "Oda süresi doldu veya kimlik değişti"
        );
    }
    if e.source=="LOCAL" && e.kind=="PIN" && e.data["kind"]!="INCIDENT" {
        ensure!(matches!(e.data["kind"].as_str(),Some("BASE"|"CLUE"|"HAZARD"|"OTHER")), "Nokta türü geçersiz");
        let selected=e.data["sector"].as_str().context("Önce bir sektör seçin")?;
        let poly=tx.query_row(&format!("{SELECT} WHERE e.room=? AND e.kind='POLY'
            AND json_extract(e.data,'$.name')=? AND NOT EXISTS(SELECT 1 FROM audit WHERE event=e.seq AND action='DELETE')
            ORDER BY e.seq DESC LIMIT 1"),params![room_hash,selected],Event::row)
            .optional()?.context("Önce geçerli bir sektör seçin")?;
        ensure!(!super::master::blocked(&tx,room_hash,&poly)? &&
            matches!(poly.data["stage"].as_str(),Some("ACTIVE"|"PENDING"|"DONE")) &&
            poly.data["uid"].as_str().unwrap_or(&poly.packet)==e.data["sectorId"].as_str().unwrap_or(""),
            "Sektör değişti veya silindi. Yeniden seçin");
        let ring=&poly.data["points"];
        valid_sector(ring.as_array().filter(|v|v.len()>=3).context("Sektör sınırı geçersiz")?)?;
        let (lat,lon)=point(&e.data)?;
        ensure!(contains(ring,lat,lon)?, "Nokta seçilen sektörün dışında");
    }
    if super::master::blocked(&tx, room_hash, e)? {
        if e.source == "LOCAL" {
            bail!("Komuta tarafından silinen kayıt yeniden kullanılamaz")
        }
        return Ok(false);
    }
    // Packet IDs identify revisions, not the Firestore document or Android primary key.
    let mut revision;
    let editable = e.source == "LOCAL" && matches!(e.kind.as_str(), "POLY" | "SEC");
    let e = if (editable || e.source == "CLOUD") && matches!(e.kind.as_str(), "POLY" | "SEC") {
        let (field, pk) = if e.kind == "POLY" { ("name","uid") } else { ("code","id") };
        let code = e.data[field].as_str().context("Kod gerekli")?;
        let previous = tx.query_row(
            &format!("{SELECT} WHERE room=? AND kind=? AND json_extract(data,?)=? AND source IN ('LOCAL','CLOUD') ORDER BY seq DESC LIMIT 1"),
            params![r.hash,e.kind,format!("$.{field}"),code], Event::row
        ).optional()?;
        revision = e.clone();
        let base = previous.as_ref().and_then(|p| p.data["revision"].as_i64()).unwrap_or(0);
        let old_id = previous.as_ref().and_then(|p| p.data[pk].as_str()
            .or_else(|| (p.source=="LOCAL").then_some(p.packet.as_str())));
        if editable {
            ensure!(e.data["expectedSeq"].as_i64().is_none_or(|id| id==previous.as_ref().map_or(0,|p|p.id)), "Kod veya sürüm çakışması • Kaydı yeniden açın");
            ensure!(e.data[pk].as_str().is_none_or(|id| Some(id)==old_id), "Kod çakışması");
            ensure!(e.data["baseRevision"].as_i64().is_none_or(|n| n==base), "Sürüm çakışması");
            revision.data[pk] = json!(old_id.unwrap_or(&e.packet));
            revision.data["baseRevision"] = json!(base);
            revision.data["revision"] = json!(base+1);
            revision.data["deviceTime"] = json!(e.ts);
            revision.data["updatedBy"] = json!(get(&tx,"cloudUid")?);
            revision.data["conflictState"] = json!("PENDING");
            if let Some(old) = &previous {
                revision.data["legacyBaseTime"] = json!(old.data["deviceTime"].as_i64().unwrap_or(old.ts));
            }
        } else if let Some(old) = &previous {
            let rev = e.data["revision"].as_i64().unwrap_or(0);
            let other = old_id != e.data[pk].as_str() ||
                (old.source=="CLOUD" && old.data["_field"]["key"] != e.data["_field"]["key"]);
            if old.packet == e.packet { return Ok(false); }
            let pending: bool = tx.query_row("SELECT EXISTS(SELECT 1 FROM outbox WHERE event=? AND dest='cloud' AND done=0)",[old.id],|row|row.get(0))?;
            if other || (pending && rev >= base) || (rev == base && rev > 0 && old.source=="CLOUD") {
                put(&tx,&format!("conflict-{}",r.hash),&format!("Çakışma • {code} • Kimlik veya sürüm farklı"))?;
                tx.commit()?;
                return Ok(false);
            }
            if rev < base || (rev == base && rev > 0) { return Ok(false); }
        }
        // ts orders the desktop projection only. Device clocks never decide CAS.
        if let Some(old) = previous { revision.ts = revision.ts.max(old.ts+1); }
        revision.data["updated_at_ms"] = json!(revision.ts);
        &revision
    } else { e };
    if e.data.get("_field").is_some() && !matches!(e.kind.as_str(),"POLY"|"SEC") {
        let incoming = &e.data["_field"];
        let latest:Option<i64>=tx.query_row("SELECT max(ts) FROM events WHERE room=? AND sender=? AND json_extract(data,'$._field.key')=?",params![r.hash,e.sender,incoming["key"].as_str()],|row|row.get(0))?;
        if latest.is_some_and(|v| v >= e.ts) {
            return Ok(false);
        }
    }
    let alarm = e.kind=="SOS" && e.data["sosId"].is_string();
    let inserted=tx.execute("INSERT INTO events(room,sender,packet,author,kind,ts,source,data,logical) VALUES(?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING",params![r.hash,e.sender,e.packet,e.author,e.kind,e.ts,e.source,e.data.to_string(),if alarm {hash(&format!("{room_hash}|SOS|{}", e.data["sosId"]))}else if let Some(key)=e.data["_field"]["key"].as_str(){hash(&format!("{room_hash}|{key}|{}",if matches!(e.kind.as_str(),"POLY"|"SEC"){ e.packet.clone() }else{ e.ts.to_string() }))}else{e.logical()}])?;
    if inserted == 0 {
        // A second transport confirms delivery without creating another alarm.
        if alarm && matches!(e.source.as_str(),"MESH"|"CLOUD") {
            tx.execute("INSERT OR IGNORE INTO audit(room,event,actor,action,ts,reason)
                SELECT room,seq,?,?,?,? FROM events WHERE room=? AND kind='SOS' AND json_extract(data,'$.sosId')=?",
                params![e.author,if e.source=="MESH" {"SENT_TO_RADIO"} else {"FIREBASE_SENT"},now(),e.source,r.hash,e.data["sosId"].as_str()])?;
            // On RF loss repeat only the latest command receipt, with a new radio packet ID.
            if e.source=="MESH" && mesh_only() && can_reply(&tx,&r.hash)? {
                tx.execute("UPDATE outbox SET done=0,retry=? WHERE dest='mesh' AND done=1 AND retry<=? AND event=(
                    SELECT seq FROM events WHERE room=? AND kind='SACK' AND source='LOCAL'
                    AND json_extract(data,'$.sosId')=? ORDER BY seq DESC LIMIT 1)",
                    params![now(),now(),r.hash,e.data["sosId"].as_str()])?;
            }
            tx.commit()?;
        }
        return Ok(false);
    }
    let id = tx.last_insert_rowid();
    if e.kind == "SOS" {
        for phase in ["CREATED","QUEUED",match e.source.as_str() {
            "MESH" => "SENT_TO_RADIO", "CLOUD" => "FIREBASE_SENT", _ => ""
        }] {
            if !phase.is_empty() {
                tx.execute("INSERT INTO audit(room,event,actor,action,ts,reason) VALUES(?,?,?,?,?,?)",
                    params![r.hash,id,e.author,phase,now(),e.source])?;
            }
        }
        delivered(&tx,&r,id,e)?;
    }
    // A trusted command response may reach another console before the alarm.
    if alarm || (e.kind=="SACK" && e.source=="CLOUD") {
        tx.execute("INSERT OR IGNORE INTO audit(room,event,actor,action,ts,reason)
            SELECT a.room,a.seq,b.author,json_extract(b.data,'$.phase'),b.ts,'Firebase'
            FROM events a JOIN events b ON a.room=b.room
            WHERE a.room=? AND a.kind='SOS' AND b.kind='SACK' AND b.source='CLOUD'
              AND json_extract(a.data,'$.sosId')=? AND json_extract(b.data,'$.sosId')=?
              AND json_extract(b.data,'$.phase') IN ('DELIVERED_TO_CMD','ACKED_BY_CMD','IN_PROGRESS','CLOSED')",
            params![r.hash,e.data["sosId"].as_str(),e.data["sosId"].as_str()])?;
    }
    if e.source == "LOCAL" {
        if mesh_only() {
            if matches!(e.kind.as_str(),"SEC"|"MSG"|"SOS") {
                e.wire(&r)?;
                enqueue(&tx,id,"mesh","put")?;
            }
        } else if matches!(e.kind.as_str(),"POLY"|"SEC"|"MSG"|"SOS"|"PIN") {
            enqueue(&tx,id,"cloud",if editable {"upsert"} else {"put"})?;
        } else {
            enqueue(&tx,id,"local","keep")?;
            tx.execute("UPDATE outbox SET done=1 WHERE event=?", [id])?;
        }
    }
    tx.commit()?;
    Ok(true)
}
pub fn local(c: &mut Connection, expected: &str, kind: &str, mut v: V) -> Result<()> {
    let r = room(c)?;
    ensure!(r.hash == expected, "Oda değişti");
    let author = get(c, "identity")?;
    let packet = Uuid::new_v4().to_string();
    let ts = now();
    match kind {
        "MSG" => { ensure!(v["text"].as_str().is_some_and(|t|!t.trim().is_empty() && t.len()<=120),"Mesaj boyutu geçersiz"); }
        "PROFILE" => {
            ensure!(
                v["name"]
                    .as_str()
                    .is_some_and(|s| !s.trim().is_empty() && s.len() <= 100),
                "Ad gerekli"
            );
        }
        "SOS" | "PIN" => {
            if kind=="SOS" { v["sosId"]=json!(&hash(&packet)[..16]); }
            else {
                ensure!(v["name"].as_str().is_some_and(|n| !n.trim().is_empty() && n.encode_utf16().count()<=100),"Nokta adı geçersiz");
                ensure!(v["note"].as_str().unwrap_or("").encode_utf16().count()<=1000,"Not çok uzun");
                v["pinId"]=json!(i64::from_str_radix(&hash(&packet)[..13],16)?);
            }
            if kind=="SOS" && v["quality"]=="NO_FIX" {
                ensure!(v.get("lat").is_none() && v.get("lon").is_none());
            } else { point(&v)?; }
        }
        "SEC" => {
            point(&v)?;
            let code = v["code"].as_str().context("Alan kodu")?;
            let prefix = code.split('-').next().unwrap_or("");
            let mut q=c.prepare(&format!("{SELECT} WHERE room=? AND kind='POLY' AND NOT EXISTS(SELECT 1 FROM audit WHERE event=e.seq AND action='DELETE') ORDER BY ts DESC"))?;
            let poly = q
                .query_map([&r.hash], Event::row)?
                .filter_map(Result::ok)
                .find(|p| p.data["name"] == prefix)
                .context("Önce üst sektörü çizin")?;
            let (x, y) = point(&v)?;
            ensure!(
                contains(&poly.data["points"], x, y)?,
                "Çalışma alanı sektör dışında"
            );
            v["sector"] = json!(poly.data["uid"].as_str().unwrap_or(&poly.packet));
            if let Some(team) = v.get("team") {
                let team = team.as_str().unwrap_or("").trim();
                ensure!(
                    !team.is_empty() && team.encode_utf16().count() <= 24,
                    "Ekip kodu geçersiz"
                );
                v["team"] = json!(team);
            }
            for k in ["living", "deceased", "trapped"] {
                // Android Worksite.trapped is nullable. Zero is a confirmed count.
                if k == "trapped" && v[k].is_null() {
                    continue;
                }
                ensure!(
                    v[k].as_u64().unwrap_or(u64::MAX) <= 9999,
                    "Kişi sayısı hatalı"
                )
            }
            ensure!(v["hazardsMask"].as_u64().unwrap_or(99) <= 15);
        }
        "POLY" => {
            ensure!(
                regex::Regex::new("^[A-Z]{1,3}$")?.is_match(v["name"].as_str().unwrap_or("")),
                "Sektör kodu A–ZZZ olmalı"
            );
            let pts = v["points"].as_array().context("Köşeler eksik")?;
            ensure!((3..=200).contains(&pts.len()), "3–200 köşe gerekli");
            valid_sector(pts)?;
            ensure!(matches!(
                v["stage"].as_str(),
                Some("PENDING" | "ACTIVE" | "DONE")
            ));

            ensure!(v.to_string().len() < 18000, "Sektör çok büyük");
        }
        "LAYER" => {
            ensure!(
                v["features"].is_array() && v.to_string().len() <= 8000000,
                "Katman geçersiz"
            );
        }
        _ => bail!("Geçersiz işlem"),
    }
    let mut event = Event::new(&short(&author), &packet, kind, ts, "LOCAL", v);
    if kind == "PROFILE" {
        let key = event.data["memberId"]
            .as_str()
            .context("Personel kimliği gerekli")?;
        ensure!(
            regex::Regex::new("^!?[0-9a-f]{8}$")?.is_match(key),
            "Kimlik sekiz küçük onaltılık karakter olmalı"
        );
        event.sender = key.into();
    }
    event.author = author;
    ensure!(
        ingest(c, expected, &event)?,
        "Aynı saniyede yinelenen kayıt"
    );
    Ok(())
}
fn valid_sector(pts: &[V]) -> Result<()> {
    let p = pts.iter().map(point).collect::<Result<Vec<_>>>()?;
    let mut twice = 0.0;
    type P = (f64, f64);
    let cross = |a: P, b: P, c: P| (b.0 - a.0) * (c.1 - a.1) - (b.1 - a.1) * (c.0 - a.0);
    let overlap = |a: f64, b: f64, c: f64, d: f64| a.min(b).max(c.min(d)) <= a.max(b).min(c.max(d));
    for (i, &a) in p.iter().enumerate() {
        let b = p[(i + 1) % p.len()];
        twice += cross(p[0], a, b);
        for j in i + 1..p.len() {
            let u = p[j];
            let v = p[(j + 1) % p.len()];
            ensure!(
                a != u && (a.1 - u.1).abs() < 180.,
                "Köşe yineleniyor veya sektör çok geniş"
            );
            if j == i + 1 || i == 0 && j + 1 == p.len() {
                continue;
            }
            ensure!(
                !(overlap(a.0, b.0, u.0, v.0)
                    && overlap(a.1, b.1, u.1, v.1)
                    && cross(a, b, u) * cross(a, b, v) <= 0.
                    && cross(u, v, a) * cross(u, v, b) <= 0.),
                "Sektör sınırı kendini kesiyor"
            );
        }
    }
    ensure!(
        twice.abs() * 0.5 * 111195_f64.powi(2) * p[0].0.to_radians().cos() >= 0.01,
        "Sektör alanı çok küçük"
    );
    Ok(())
}
fn contains(pts: &V, x: f64, y: f64) -> Result<bool> {
    let p = pts.as_array().context("Sınır eksik")?;
    ensure!(p.len() >= 3);
    let (mut a, mut b) = point(p.last().unwrap())?;
    let mut inside = false;
    for pt in p {
        let (u, v) = point(pt)?;
        if ((x - a) * (v - b) - (y - b) * (u - a)).abs() <= 1e-12 * ((v - b).abs() + (u - a).abs())
            && x >= a.min(u)
            && x <= a.max(u)
            && y >= b.min(v)
            && y <= b.max(v)
        {
            return Ok(true);
        }
        if (b > y) != (v > y) && x < (u - a) * (y - b) / (v - b) + a {
            inside = !inside;
        }
        a = u;
        b = v;
    }
    Ok(inside)
}
pub fn audit(c: &mut Connection, h: &str, id: i64, action: &str, reason: &str) -> Result<()> {
    let tx = c.transaction()?;
    let r = room(&tx)?;
    ensure!(r.hash == h && r.writable(), "Arşiv salt okunur");
    let actor = get(&tx, "identity")?;
    let e = tx.query_row(
        &format!("{SELECT} WHERE e.room=? AND seq=?"),
        params![h, id],
        Event::row,
    )?;
    ensure!(e.kind=="SOS","Alarm değil");
    let action = if action=="ACK" {"ACKED_BY_CMD"} else {action};
    let has = |phase:&str| tx.query_row("SELECT EXISTS(SELECT 1 FROM audit WHERE event=? AND action=?)",params![id,phase],|q|q.get::<_,bool>(0));
    let ack = has("ACKED_BY_CMD")? || has("ACK")? || has("IN_PROGRESS")?;
    ensure!(!has("CLOSED")?, "Çağrı kapalı");
    ensure!(match action {
        "ACKED_BY_CMD" => !ack && (e.source!="LOCAL" || has("RADIO_SENT")? || has("SENT_TO_RADIO")? || has("FIREBASE_SENT")?),
        "IN_PROGRESS" => ack && !has("IN_PROGRESS")?,
        "CLOSED" => has("IN_PROGRESS")? && !has("CLOSED")?,
        _ => false
    }, "Geçersiz SOS geçişi veya iletim bekleniyor");
    ensure!(can_reply(&tx,h)?,"Çevrimdışı komuta yetkisi yok veya süresi doldu • Firebase ile yeniden doğrulayın");
    if let Some(key)=e.data["sosId"].as_str() { reply(&tx,&r,key,action)?; }
    tx.execute("UPDATE outbox SET done=1 WHERE event=? AND done=0",[id])?;
    tx.execute(
        "INSERT INTO audit(room,event,actor,action,ts,reason) VALUES(?,?,?,?,?,?)",
        params![h, id, actor, action, now(), reason],
    )?;
    tx.commit()?;
    Ok(())
}
pub struct SyncCoordinator;
impl SyncCoordinator {
    pub fn state(mesh: bool, cloud: bool) -> &'static str {
        match (mesh, cloud) {
            (true, true) => "HYBRID_LIVE",
            (true, false) => "MESH_CONTINUOUS",
            (false, true) => "CLOUD_ONLY_FALLBACK",
            _ => "LOCAL_ONLY",
        }
    }
    pub fn health(c: &Connection, h: &str, link: &str, err: &str) -> Result<()> {
        if h == get(c, "room")? {
            put(
                c,
                link,
                &if err.is_empty() {
                    now().to_string()
                } else {
                    String::new()
                },
            )?;
            put(c, &format!("{link}Error"), err)?;
        }
        Ok(())
    }
}
pub fn next(c: &Connection, r: &Room, mesh: bool) -> Result<Option<(i64, String, Event)>> {
    if mesh != mesh_only() {return Ok(None)}
    let sql = "SELECT e.seq,e.sender,e.packet,e.author,e.kind,e.ts,e.source,e.data,o.id,o.op
               FROM events e JOIN outbox o ON e.seq=o.event
               WHERE e.room=? AND o.done=0 AND o.retry<=? AND o.dest=?
               AND (e.kind!='SACK' OR ?=1)
               AND (e.kind!='SOS' OR NOT EXISTS(SELECT 1 FROM audit a WHERE a.event=e.seq AND a.action IN ('ACK','ACKED_BY_CMD','IN_PROGRESS','CLOSED')))
               AND (o.dest!='cloud' OR e.kind NOT IN ('POLY','SEC') OR NOT EXISTS(
                 SELECT 1 FROM outbox older JOIN events prior ON prior.seq=older.event
                 WHERE older.dest='cloud' AND older.done=0 AND older.id<o.id
                 AND prior.room=e.room AND prior.kind=e.kind
                 AND coalesce(json_extract(prior.data,'$.uid'),json_extract(prior.data,'$.id'))=
                     coalesce(json_extract(e.data,'$.uid'),json_extract(e.data,'$.id'))))
               ORDER BY (e.kind IN ('SOS','SACK')) DESC,(o.attempt=0) DESC,o.retry,o.id LIMIT 1";
    Ok(c.query_row(
        sql,
        params![
            r.hash,
            now(),
            if mesh { "mesh" } else { "cloud" },
            if !mesh || lease_until(c,&r.hash)?>0 {1} else {0}
        ],
        |row| Ok((row.get(8)?, row.get(9)?, Event::row(row)?)),
    )
    .optional()?)
}
pub fn mark(c: &Connection, id: i64, done: bool) -> Result<()> {
    let tx=c.unchecked_transaction()?;
    tx.execute("UPDATE outbox SET attempt=attempt+1,done=?,retry=?+min(300000,2000*(1<<min(7,attempt))) WHERE id=? AND done=0",params![done,now(),id])?;
    if done {
        tx.execute("UPDATE outbox SET done=0,retry=?+min(300000,60000*(1<<min(3,attempt-1))) WHERE id=? AND dest='mesh'
            AND event IN (SELECT seq FROM events WHERE kind='SOS') AND NOT EXISTS(SELECT 1 FROM audit WHERE event=outbox.event AND action IN ('ACK','ACKED_BY_CMD','IN_PROGRESS','CLOSED'))",params![now(),id])?;
        tx.execute("INSERT OR IGNORE INTO audit(room,event,actor,action,ts,reason)
          SELECT e.room,e.seq,e.author,CASE WHEN o.dest='mesh' THEN 'SENT_TO_RADIO' ELSE 'FIREBASE_SENT' END,?,o.dest
          FROM events e JOIN outbox o ON o.event=e.seq WHERE o.id=? AND e.kind IN ('SOS','SACK')",params![now(),id])?;
    }
    tx.commit()?;
    Ok(())
}
pub fn snapshot(c: &mut Connection, after: i64, expected: &str) -> Result<V> {
    snapshot_since(c, after, expected, 0)
}
pub fn snapshot_since(c: &mut Connection, after: i64, expected: &str, revision: i64) -> Result<V> {
    let tx = c.transaction()?;
    let c = &*tx;
    let master = super::master::summary(c)?;
    let after = if master["revision"] == revision {
        after
    } else {
        0
    };
    let history = c
        .prepare("SELECT code,mode,hash FROM rooms ORDER BY rowid DESC")?
        .query_map([], |r| {
            Ok(json!([
                r.get::<_, String>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, String>(2)?
            ]))
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    let Ok(r) = room(c) else {
        return Ok(json!({"transport":if mesh_only(){LORA}else{FIREBASE},"rooms":history,"master":master,"tile":get(c,"tiles")?,
            "ports":serde_json::from_str::<V>(&get(c,"ports")?).unwrap_or(json!([]))}));
    };
    let mut list = c
        .prepare(&format!(
            "{SELECT} WHERE room=? AND seq>? ORDER BY seq LIMIT 1500"
        ))?
        .query_map(
            params![r.hash, if r.hash == expected { after } else { 0 }],
            Event::row,
        )?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    if !list.is_empty() && c.table_exists(None,"edit_receipts")? {
        let mut receipts = c.prepare_cached("SELECT updated_by,server_ms,state FROM edit_receipts WHERE event=?")?;
        for event in list.iter_mut().filter(|e| e.source=="LOCAL" && matches!(e.kind.as_str(),"POLY"|"SEC")) {
            if let Some((user,stamp,state)) = receipts.query_row([event.id],|r|
                Ok((r.get::<_,String>(0)?,r.get::<_,Option<i64>>(1)?,r.get::<_,String>(2)?))).optional()? {
                event.data["updatedBy"]=json!(user);
                event.data["updatedAtServer"]=json!(stamp);
                event.data["conflictState"]=json!(state);
            }
        }
    }
    let audit=c.prepare("SELECT event,action,ts,reason,actor FROM audit WHERE room=?")?.query_map([&r.hash],|q|Ok(json!({"event":q.get::<_,i64>(0)?,"action":q.get::<_,String>(1)?,"ts":q.get::<_,i64>(2)?,"reason":q.get::<_,String>(3)?,"actor":q.get::<_,String>(4)?})))?.collect::<rusqlite::Result<Vec<_>>>()?;
    let links = c
        .prepare("SELECT node,sender FROM links WHERE room=?")?
        .query_map([&r.hash], |q| {
            Ok((q.get::<_, String>(0)?, V::String(q.get(1)?)))
        })?
        .collect::<rusqlite::Result<serde_json::Map<_, _>>>()?;
    let pending_sites=c.prepare("SELECT e.seq, o.retry FROM outbox o JOIN events e ON e.seq=o.event
        WHERE e.room=? AND e.kind='SEC' AND e.source='LOCAL' AND o.dest='cloud' AND o.done=0")?
        .query_map([&r.hash], |q| Ok((q.get::<_,i64>(0)?.to_string(),
            json!(if q.get::<_,i64>(1)?==i64::MAX {"CONFLICT"} else {"PENDING"}))))?
        .collect::<rusqlite::Result<serde_json::Map<_,_>>>()?;
    let pending:i64=c.query_row(
        "SELECT count(*) FROM outbox o JOIN events e ON e.seq=o.event WHERE e.room=? AND done=0 AND dest=?",
        params![r.hash,if mesh_only() {"mesh"} else {"cloud"}],
        |r| r.get(0),
    )?;
    let live = |k: &str| now() - get(c, k).unwrap_or_default().parse::<i64>().unwrap_or(0) < 35000;
    Ok(
        json!({"transport":if mesh_only(){LORA}else{FIREBASE},"commandUntil":lease_until(c,&r.hash)?,"channelWarning":get(c,"channelWarning")?,"lan":get(c,&format!("lan-{}",r.hash))?,"lanReady":get(c,"lanReady")?=="1","master":master,"room":r,"rooms":history,"pendingSites":pending_sites,"confirmed":get(c,&format!("confirmed-{}",r.hash))?.parse::<i64>().ok(),"radioId":short(&get(c,"identity")?),"self":get(c,"identity")?,"links":links,"events":list,"audit":audit,"queued":pending,"tileCenter":serde_json::from_str::<V>(&get(c,"tileCenter")?).unwrap_or_default(),"tile":get(c,"tiles")?,"ports":serde_json::from_str::<V>(&get(c,"ports")?).unwrap_or(json!([])),"state":SyncCoordinator::state(live("mesh"),live("cloud")),"mesh":live("mesh"),"cloud":live("cloud"),"meshError":get(c,"meshError")?,"invalidWarning":([get(c,&format!("invalid-{}",r.hash))?,get(c,&format!("conflict-{}",r.hash))?].into_iter().filter(|v|!v.is_empty()).collect::<Vec<_>>().join(" • ")),"grantWarning":get(c,"grantWarning")?,"cloudError":get(c,"cloudError")?}),
    )
}
