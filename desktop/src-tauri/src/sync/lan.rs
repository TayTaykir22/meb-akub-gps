use super::*;
use ring::{
    aead::*,
    digest,
    rand::{SecureRandom, SystemRandom},
};
use std::{
    io::{Read, Write},
    net::{TcpListener, TcpStream},
};

pub(super) fn entry(doc: &V) -> Result<V> {
    let f = &doc["fields"];
    Ok(
        json!({"key":string(&doc["name"])?.rsplit('/').next(),"kind":f["kind"]["stringValue"],"owner":f["owner"]["stringValue"],"body":f["body"]["stringValue"],"time":string(&f["time"]["integerValue"])?.parse::<i64>()?,"inactive":f["active"]["booleanValue"]==false}),
    )
}
fn submit(c: &mut Connection, h: &str, uid: &str, v: &V) -> Result<()> {
    let kind = string(&v["kind"])?;
    let key = string(&v["key"])?;
    let body = string(&v["body"])?;
    let ts = v["time"].as_i64().context("Zaman eksik")?;
    ensure!(body.len() <= 80000 && key.len() <= 100 && super::super::master::valid_segment(key));
    ensure!(
        matches!(
            kind,
            "live" | "profile" | "site" | "sector" | "chat" | "pin"
        ) && (key == kind || key.starts_with(&format!("{kind}_")))
    );
    let b: V = serde_json::from_str(body)?;
    ensure!(b.get("akub").is_none());
    let inactive = v["inactive"] == true;
    ensure!(!inactive || matches!(kind, "live" | "profile"));
    if kind == "live" && !inactive {
        ensure!((now() - 30000..=now() + 5000).contains(&ts));
    }
    let name = format!("{uid}_{key}");
    let doc = json!({"name":name,"updateTime":iso(ts)?,"fields":{"owner":sv(uid),"kind":sv(kind),"body":sv(body),"time":{"integerValue":ts.to_string()},"active":{"booleanValue":!inactive}}});
    let mut e = normalize(&doc)?;
    e.packet = hash(&format!("{h}|{name}|{ts}"));
    e.source = "LAN".into();
    e.data["_field"] = entry(&doc)?;
    ingest(c, h, &e)?;
    Ok(())
}
fn exchange(c: &mut Connection, h: &str, q: &V) -> Result<V> {
    let uid = string(&q["uid"])?;
    ensure!(regex::Regex::new("^[A-Za-z0-9]{8,64}$")?.is_match(uid));
    let marks=c.prepare("SELECT entity_type,entity_id,deleted_at_ms FROM sync_deletions WHERE room_hash=?")?.query_map([h],|r|Ok(json!({"room":h,"type":r.get::<_,String>(0)?,"entity":r.get::<_,String>(1)?,"deleted_at_ms":r.get::<_,i64>(2)?})))?.collect::<rusqlite::Result<Vec<_>>>()?;
    if marks
        .iter()
        .any(|m| m["type"] == "room" || m["type"] == "member" && m["entity"] == short(uid))
    {
        return Ok(json!({"status":"deleted","marks":marks}));
    }
    let Ok(r) = room(c) else {
        return Ok(json!({"status":"closed"}));
    };
    if r.hash != h || r.expires <= now() {
        return Ok(json!({"status":"closed"}));
    }
    let mut ack = vec![];
    if let Some(rows) = q["events"].as_array() {
        ensure!(rows.len() <= 20);
        for row in rows {
            if submit(c, h, uid, row).is_ok() {
                ack.push(row["key"].clone())
            }
        }
    }
    let mut cursor = q["after"].as_i64().unwrap_or(0);
    let mut rows = Vec::new();
    let a = Auth {
        uid: format!("desk{}", short(&get(c, "identity")?)),
        token: String::new(),
        until: 0,
    };
    let mut query = c.prepare(&format!(
        "{SELECT} WHERE room=? AND seq>? ORDER BY seq LIMIT 40"
    ))?;
    let mut count = 0;
    for ev in query.query_map(params![h, cursor], Event::row)? {
        let e = ev?;
        cursor = e.id;
        count += 1;
        if let Some(v) = e.data.get("_field") {
            if v["owner"] != uid {
                rows.push(v.clone())
            }
            continue;
        }
        if e.source == "MESH" && e.sender != short(uid) {
            let owner = format!("mesh{}", e.sender);
            let d = &e.data;
            let mut packet = json!({"profile":{"name":d["name"].as_str().unwrap_or(&e.sender),"role":d["role"].as_str().unwrap_or("Arama"),"status":d["status"].as_str().unwrap_or("Hazır"),"battery":d["battery"].as_i64().unwrap_or(-1)}});
            let pos = json!({"lat":d["lat"],"lon":d["lon"],"h":d["alt"],"time":e.ts});
            let (key, kind) = match e.kind.as_str() {
                "RADIO" | "LOC" if d["lat"].is_number() && d["lon"].is_number() => {
                    packet["location"] =
                        json!({"point":pos,"battery":d["battery"].as_i64().unwrap_or(-1)});
                    (format!("{owner}_live"), "live")
                }
                "MSG" | "SOS" | "SEC" => {
                    packet["message"] = if e.kind == "SEC" {
                        json!(format!(
                            "{} • ASR-{} • {} • {}",
                            d["code"].as_str().unwrap_or(""),
                            d["asr"],
                            d["triage"].as_str().unwrap_or(""),
                            match d["status"].as_str() {
                                Some("CLEARED") => "Tamamlandı",
                                Some("ACTIVE") => "Devam Ediyor",
                                _ => "Beklemede",
                            }
                        ))
                    } else if e.kind == "SOS" {
                        json!(format!("SOS • {}", d["text"].as_str().unwrap_or("")))
                    } else {
                        d["text"].clone()
                    };
                    if d["lat"].is_number() {
                        packet["attached"] = pos;
                    }
                    (format!("{owner}_chat_{}", e.id), "chat")
                }
                _ => continue,
            };
            rows.push(
                json!({"key":key,"owner":owner,"kind":kind,"time":e.ts,"body":packet.to_string()}),
            );
        }
        if e.source == "LOCAL" && matches!(e.kind.as_str(), "SEC" | "POLY" | "MSG" | "SOS" | "PIN")
        {
            if let Ok((key, kind, b)) = android(&r, &e, &a) {
                rows.push(
                    json!({"key":key,"owner":a.uid,"kind":kind,"time":e.ts,"body":b.to_string()}),
                )
            }
        }
    }
    Ok(
        json!({"status":"ok","mode":r.mode,"expires":r.expires,"marks":marks,"ack":ack,"rows":rows,"after":cursor,"more":count==40}),
    )
}
fn serve(hub: &Hub, mut tcp: TcpStream) -> Result<()> {
    tcp.set_read_timeout(Some(Duration::from_secs(4)))?;
    tcp.set_write_timeout(Some(Duration::from_secs(4)))?;
    let mut hash = [0u8; 64];
    tcp.read_exact(&mut hash)?;
    let h = std::str::from_utf8(&hash)?;
    ensure!(crate::protocol::akub_mesh::hex(h, 64));
    let mut c = hub.connect()?;
    let secret = get(&c, &format!("lan-{h}"))?;
    ensure!(secret.len() == 32 && get(&c, "lanEnabled")? == "1");
    let key = digest::digest(
        &digest::SHA256,
        format!("AKUB-LAN-1|{h}|{secret}").as_bytes(),
    );
    let cipher = LessSafeKey::new(
        UnboundKey::new(&AES_256_GCM, key.as_ref()).map_err(|_| anyhow::anyhow!("Anahtar"))?,
    );
    let mut challenge = [0u8; 16];
    SystemRandom::new()
        .fill(&mut challenge)
        .map_err(|_| anyhow::anyhow!("Rastgele sayı"))?;
    tcp.write_all(&challenge)?;
    let mut n = [0; 4];
    tcp.read_exact(&mut n)?;
    let size = u32::from_be_bytes(n) as usize;
    ensure!((28..=2000000).contains(&size));
    let mut msg = vec![0; size];
    tcp.read_exact(&mut msg)?;
    let (nonce, body) = msg.split_at_mut(12);
    let aad = |tag: u8| Aad::from([challenge.as_slice(), &[tag]].concat());
    let raw = cipher
        .open_in_place(
            Nonce::assume_unique_for_key(nonce.try_into()?),
            aad(1),
            body,
        )
        .map_err(|_| anyhow::anyhow!("Kimlik"))?;
    let q: V = serde_json::from_slice(raw)?;
    ensure!(
        get(&c, &format!("lan-{h}"))? == secret,
        "Bağlantı anahtarı iptal edildi"
    );
    let mut response = serde_json::to_vec(&exchange(&mut c, h, &q)?)?;
    let mut iv = [0u8; 12];
    SystemRandom::new()
        .fill(&mut iv)
        .map_err(|_| anyhow::anyhow!("Rastgele sayı"))?;
    cipher
        .seal_in_place_append_tag(Nonce::assume_unique_for_key(iv), aad(2), &mut response)
        .map_err(|_| anyhow::anyhow!("Yanıt"))?;
    tcp.write_all(&((response.len() + 12) as u32).to_be_bytes())?;
    tcp.write_all(&iv)?;
    tcp.write_all(&response)?;
    Ok(())
}
pub(super) fn start(hub: Hub) {
    thread::spawn(move || {
        let mut listener = None;
        let active = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
        loop {
            thread::sleep(Duration::from_millis(400));
            let Ok(c) = hub.connect() else { continue };
            if get(&c, "lanEnabled").unwrap_or_default() != "1" {
                listener = None;
                continue;
            }
            if listener.is_none() {
                listener = TcpListener::bind("0.0.0.0:38194")
                    .ok()
                    .filter(|s| s.set_nonblocking(true).is_ok());
                let _ = put(&c, "lanReady", if listener.is_some() { "1" } else { "0" });
            }
            if let Some(l) = &listener {
                use std::sync::atomic::Ordering::SeqCst;
                while active.load(SeqCst) < 12 {
                    let Ok((stream, _)) = l.accept() else { break };
                    let count = active.clone();
                    let h = hub.clone();
                    count.fetch_add(1, SeqCst);
                    thread::spawn(move || {
                        let _ = serve(&h, stream);
                        count.fetch_sub(1, SeqCst);
                    });
                }
            }
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    fn setup() -> Result<(Hub, String)> {
        let dir = std::env::temp_dir().join(Uuid::new_v4().to_string());
        std::fs::create_dir(&dir)?;
        let hub = Hub(dir.join("qa.sqlite"));
        hub.init()?;
        let mut c = hub.connect()?;
        let h = enter(&mut c, "AKUB-QA1234", "DRILL", true, "2494")?;
        put(&c, "lanEnabled", "1")?;
        put(&c, &format!("lan-{h}"), "1234567890abcdef1234567890abcdef")?;
        Ok((hub, h))
    }
    #[test]
    fn lan_accepts_once_and_respects_deletion() -> Result<()> {
        let (hub, h) = setup()?;
        let mut c = hub.connect()?;
        let row = json!({"kind":"profile","key":"profile","time":now(),"body":json!({"profile":{"name":"QA","role":"Arama","status":"Hazır","battery":85}}).to_string()});
        let request = json!({"uid":"qa12345678","events":[row]});
        ensure!(exchange(&mut c, &h, &request)?["ack"][0] == "profile");
        exchange(&mut c, &h, &request)?;
        let check =
            |c: &Connection| c.query_row("SELECT count(*) FROM events", [], |r| r.get::<_, i64>(0));
        ensure!(check(&c)? == 1);
        crate::sync::master::delete(&hub, &h, "member", &short("qa12345678"), "2494", true)?;
        ensure!(exchange(&mut c, &h, &request)?["status"] == "deleted" && check(&c)? == 0);
        Ok(())
    }
    #[test]
    #[ignore = "Only with an isolated Android emulator using adb reverse"]
    fn android_loopback() -> Result<()> {
        let (hub, h) = setup()?;
        let mut c = hub.connect()?;
        local(&mut c, &h, "MSG", json!({"text":"Komuta QA"}))?;
        let listener = TcpListener::bind("127.0.0.1:38194")?;
        for _ in 0..2 {
            serve(&hub, listener.accept()?.0)?;
        }
        ensure!(
            c.query_row("SELECT count(*) FROM events WHERE source='LAN'", [], |r| {
                r.get::<_, i64>(0)
            })? == 1
        );
        Ok(())
    }
}
