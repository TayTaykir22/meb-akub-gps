#[path = "lan.rs"]
pub mod lan;
#[path = "mirror.rs"]
mod mirror;
use super::coordinator::*;
use anyhow::{bail, ensure, Context, Result};
use chrono::{DateTime, SecondsFormat, Utc};
pub use mirror::verify_deletion_sync;
use reqwest::{
    blocking::{Client, RequestBuilder},
    StatusCode,
};
use rusqlite::{params, Connection};
use serde_json::{json, Value as V};
use std::{thread, time::Duration};
use uuid::Uuid;

const ROOT: &str = "projects/meb-akub-gps/databases/(default)/documents";
const API: &str = "https://firestore.googleapis.com/v1";
struct Auth {
    uid: String,
    token: String,
    until: i64,
}
fn string(v: &V) -> Result<&str> {
    v.as_str().context("Beklenmeyen Firebase yanıtı")
}
fn request(rb: RequestBuilder) -> Result<V> {
    let response = rb.send().map_err(reqwest::Error::without_url)?;
    if let Err(http) = response.error_for_status_ref() {
        let body = response.json::<V>().unwrap_or_default();
        let message = body["error"]["message"].as_str().unwrap_or_default();
        let code = ["API_KEY_INVALID","API_KEY_SERVICE_BLOCKED","PROJECT_NUMBER_MISMATCH",
            "INVALID_REFRESH_TOKEN","TOKEN_EXPIRED","USER_DISABLED","USER_NOT_FOUND",
            "OPERATION_NOT_ALLOWED","TOO_MANY_ATTEMPTS_TRY_LATER","INVALID_GRANT"]
            .into_iter().find(|v| message.to_ascii_uppercase().contains(v) ||
                body["error"]["details"][0]["reason"] == *v);
        let cause = anyhow::Error::new(http.without_url());
        return Err(if let Some(token) = code { cause.context(AuthCode(token)) } else { cause });
    }
    Ok(response.json().map_err(reqwest::Error::without_url)?)
}
#[derive(Debug)]
struct AuthCode(&'static str);
impl std::fmt::Display for AuthCode {
    fn fmt(&self,f:&mut std::fmt::Formatter<'_>)->std::fmt::Result { f.write_str(self.0) }
}

// Return only allow-listed descriptions. Never expose URLs, bearer tokens or response bodies.
fn diagnostic(e:&anyhow::Error) -> String {
    let stage = e.downcast_ref::<Stage>()
        .map(|s|s.0).unwrap_or("Firebase");
    let reason = if let Some(http) = e.downcast_ref::<reqwest::Error>() {
        if let Some(status) = http.status() {
            let code = e.downcast_ref::<AuthCode>().map(|c|c.0);
            let reason = match code {
                Some("API_KEY_INVALID" | "API_KEY_SERVICE_BLOCKED" | "PROJECT_NUMBER_MISMATCH") => "Firebase istemci anahtarı veya proje hatalı",
                Some("OPERATION_NOT_ALLOWED") => "Anonim oturum açılamıyor",
                Some("USER_DISABLED" | "USER_NOT_FOUND") => "Firebase hesabı kullanılamıyor",
                Some("INVALID_REFRESH_TOKEN" | "TOKEN_EXPIRED" | "INVALID_GRANT") => "Oturum yenilenemedi",
                Some("TOO_MANY_ATTEMPTS_TRY_LATER") => "Çok fazla deneme",
                _ => match status.as_u16() {
                    400 => "Geçersiz istek",
                    401 => "Token hatası (UNAUTHENTICATED)",
                    403 => "Yetki reddi (PERMISSION_DENIED)",
                    404 => "Belge veya veritabanı bulunamadı",
                    409 => "Kayıt çakışması",
                    429 => "Kota aşıldı",
                    500..=599 => "Firebase sunucusu kullanılamıyor",
                    _ => "HTTP isteği başarısız",
                }
            };
            format!("{} {reason} {}",status.as_u16(),code.unwrap_or_default()).trim_end().to_owned()
        } else if http.is_timeout() { "İstek zaman aşımına uğradı".into() }
        else if http.is_decode() { "Sunucu yanıtı okunamadı".into() }
        else {
            let tls=e.chain().any(|c| {
                let t=c.to_string().to_ascii_lowercase();
                ["tls","certificate","ssl","sertifika"].iter().any(|w|t.contains(w))
            });
            if tls { "TLS / sertifika hatası".into() } else { "Ağ/DNS hatası".into() }
        }
    } else if e.downcast_ref::<keyring::Error>().is_some() {
        "Güvenli oturum deposuna erişilemedi".into()
    } else if e.downcast_ref::<rusqlite::Error>().is_some() {
        "Yerel SQLite işlemi başarısız".into()
    } else {
        let cause=e.root_cause().to_string();
        match cause.as_str() {
            "Firebase istemci anahtarı yok" | "Oda yok veya süresi doldu" |
            "Oda sahibi veya türü eşleşmiyor" | "Odanın süresi doldu" |
            "Belge çakışması" | "Kayıt büyük" | "Beklenmeyen Firebase yanıtı" => cause,
            _ => "İşlem doğrulanamadı".to_owned(),
        }
    };
    format!("{stage} • {reason}")
}
#[derive(Debug)]
struct Stage(&'static str);
impl std::fmt::Display for Stage {
    fn fmt(&self,f:&mut std::fmt::Formatter<'_>)->std::fmt::Result {f.write_str(self.0)}
}
impl std::error::Error for Stage {}
fn login(client: &Client) -> Result<Auth> {
    static LOGIN: std::sync::Mutex<()> = std::sync::Mutex::new(());
    let _guard = LOGIN.lock().unwrap_or_else(|e| e.into_inner());
    let key = std::env::var("AKUB_FIREBASE_API_KEY")
        .ok()
        .filter(|v| !v.trim().is_empty())
        .or_else(|| option_env!("AKUB_BUNDLED_FIREBASE_KEY").map(String::from))
        .context("Firebase istemci anahtarı yok")?;
    let entry = keyring::Entry::new("tr.akub.command", "meb-akub-gps")?;
    let (uid, token, refresh) = match entry.get_password() {
        Ok(refresh) => {
            let v = request(
                client
                    .post("https://securetoken.googleapis.com/v1/token")
                    .query(&[("key", &key)])
                    .form(&[
                        ("grant_type", "refresh_token"),
                        ("refresh_token", refresh.as_str()),
                    ]),
            ).context(Stage("Oturum yenileme"))?;
            (
                string(&v["user_id"])?.to_string(),
                string(&v["id_token"])?.to_string(),
                string(&v["refresh_token"])?.to_string(),
            )
        }
        Err(keyring::Error::NoEntry) => {
            let v = request(
                client
                    .post("https://identitytoolkit.googleapis.com/v1/accounts:signUp")
                    .query(&[("key", &key)])
                    .json(&json!({"returnSecureToken":true})),
            ).context(Stage("Anonim oturum"))?;
            (
                string(&v["localId"])?.to_string(),
                string(&v["idToken"])?.to_string(),
                string(&v["refreshToken"])?.to_string(),
            )
        }
        Err(e) => return Err(e.into()),
    };
    entry.set_password(&refresh)?;
    Ok(Auth {
        uid,
        token,
        until: now() + 3300000,
    })
}
fn authenticate<'a>(
    c: &Connection,
    client: &Client,
    auth: &'a mut Option<Auth>,
) -> Result<&'a Auth> {
    if auth.as_ref().is_none_or(|a| a.until <= now()) {
        let a = login(client)?;
        put(c, "cloudUid", &a.uid)?;
        *auth = Some(a);
    }
    auth.as_ref().context("Oturum bulunamadı")
}
fn iso(ts: i64) -> Result<String> {
    Ok(DateTime::<Utc>::from_timestamp_millis(ts)
        .context("Geçersiz tarih")?
        .to_rfc3339_opts(SecondsFormat::Millis, true))
}
fn sv(v: &str) -> V {
    json!({"stringValue":v})
}
fn join(client: &Client, a: &Auth, c: &Connection, r: &mut Room) -> Result<()> {
    let url = format!("{API}/{ROOT}/rooms");
    let path = format!("{url}/{}", r.hash);
    let response = client.get(&path).bearer_auth(&a.token).send()?;
    let doc: V = if response.status() == StatusCode::NOT_FOUND {
        ensure!(r.creator && r.expires > now(), "Oda yok veya süresi doldu");
        request(client.post(&url).bearer_auth(&a.token).query(&[("documentId",&r.hash)]).json(&json!({"fields":{"owner":sv(&a.uid),"mode":sv(&r.mode),"expires":{"timestampValue":iso(r.expires)?}}})))?
    } else {
        response.error_for_status()?.json()?
    };
    let f = &doc["fields"];
    ensure!(
        f["mode"]["stringValue"] == r.mode && (!r.creator || f["owner"]["stringValue"] == a.uid),
        "Oda sahibi veya türü eşleşmiyor"
    );
    let mut grant_warning = "";
    if f["owner"]["stringValue"] == a.uid {
        let grant = format!("{API}/{ROOT}/desktop_grants/{}/rooms/{}", a.uid, r.hash);
        let result = client.get(&grant).bearer_auth(&a.token).send()?;
        if result.status() == StatusCode::NOT_FOUND {
            // Only an administrator-enrolled desktop can create its own grant.
            let response = client.patch(&grant).query(&[("currentDocument.exists", "false")])
                .bearer_auth(&a.token).json(&json!({"fields":{"enabled":{"booleanValue":true}}})).send()?;
            if response.status() == StatusCode::FORBIDDEN {
                grant_warning = "403 Yetki reddi • Silme izni için masaüstü cihaz kaydını kontrol edin";
            } else if !matches!(response.status().as_u16(), 409 | 412) {
                response.error_for_status()?;
            }
        } else {
            let grant:V = result.error_for_status()?.json()?;
            if grant["fields"]["enabled"]["booleanValue"] != true {
                grant_warning = "Masaüstü silme izni devre dışı";
            }
        }
    }
    put(c,"grantWarning",grant_warning)?;
    let expiry =
        DateTime::parse_from_rfc3339(string(&f["expires"]["timestampValue"])?)?.timestamp_millis();
    ensure!(expiry > now(), "Odanın süresi doldu");
    request(
        client
            .patch(format!("{path}/members/{}", a.uid))
            .bearer_auth(&a.token)
            .json(&json!({"fields":{"uid":sv(&a.uid),"active":{"booleanValue":true}}})),
    )?;
    c.execute(
        "UPDATE rooms SET expires=? WHERE hash=?",
        params![expiry, r.hash],
    )?;
    r.expires = expiry;
    Ok(())
}
fn normalize(doc: &V) -> Result<Event> {
    let f = &doc["fields"];
    let uid = string(&f["owner"]["stringValue"])?;
    let kind = string(&f["kind"]["stringValue"])?;
    let ts = string(&f["time"]["integerValue"])?.parse::<i64>()?;
    let name = string(&doc["name"])?.rsplit('/').next().unwrap_or_default();
    ensure!(name.starts_with(&format!("{uid}_{kind}")));
    let sender = short(uid);
    let packet = format!("fs-{name}-{}", string(&doc["updateTime"])?);
    let b: V = serde_json::from_str(string(&f["body"]["stringValue"])?)?;
    let profile = &b["profile"];
    let mut d = profile.clone();
    ensure!(d.is_object() || f["active"]["booleanValue"] == false);
    let mut source_id = sender;
    let k = if f["active"]["booleanValue"] == false {
        d = json!({"inactive":true});
        "OFF"
    } else if let Some(o) = b["akub"].as_object() {
        let value = &b["akub"];
        let k = string(&value["kind"])?;
        ensure!(matches!(
            k,
            "MSG" | "LOC" | "SOS" | "RADIO" | "SEC" | "POLY" | "PIN"
        ));
        ensure!(matches!(
            (kind, k),
            ("sector", "POLY")
                | ("site", "SEC")
                | ("chat", "MSG" | "LOC" | "SOS" | "RADIO" | "SEC" | "PIN")
        ));
        let id = string(&value["sender"])?;
        ensure!(crate::protocol::akub_mesh::hex(
            id.trim_start_matches('!'),
            8
        ));
        source_id = id.into();
        d = o.get("data").context("Veri eksik")?.clone();
        k
    } else {
        match kind {
            "live" => {
                let l = &b["location"];
                let p = &l["point"];
                d["lat"] = p["lat"].clone();
                d["lon"] = p["lon"].clone();
                d["alt"] = p["h"].clone();
                d["battery"] = l["battery"].clone();
                "LOC"
            }
            "profile" => "PROFILE",
            "chat" => {
                d["text"] = b["message"].clone();
                let p = &b["attached"];
                if p.is_object() {
                    d["lat"] = p["lat"].clone();
                    d["lon"] = p["lon"].clone();
                }
                "MSG"
            }
            "site" | "pin" => {
                d = b[kind].clone();
                ensure!(d.is_object());
                let p = d["point"].clone();
                d["lat"] = p["lat"].clone();
                d["lon"] = p["lon"].clone();
                d["alt"] = p["h"].clone();
                d["status"] = d["state"].clone();
                if kind == "site" {
                    "SEC"
                } else {
                    "PIN"
                }
            }
            "sector" => {
                let s = &b["sector"];
                d = s["path"].clone();
                ensure!(d.is_object());
                d["points"] = s["points"].clone();
                "POLY"
            }
            _ => bail!("Kayıt türü tanınmadı"),
        }
    };
    ensure!(d.is_object());
    if k == "SEC" {
        ensure!(
            regex::Regex::new("^[A-Z]{1,3}-[1-9][0-9]{0,4}[a-z]?$")?.is_match(string(&d["code"])?)
        );
        ensure!(
            matches!(string(&d["triage"])?, "A" | "B" | "C" | "D")
                && matches!(d["asr"].as_u64(), Some(1..=4))
                && matches!(string(&d["status"])?, "PENDING" | "ACTIVE" | "CLEARED")
        );
    }
    if k == "POLY" {
        ensure!(regex::Regex::new("^[A-Z]{1,3}$")?.is_match(string(&d["name"])?));
    }
    if k == "MSG" || k == "SOS" {
        ensure!(!string(&d["text"])?.is_empty());
    }
    if matches!(k, "LOC" | "SOS" | "SEC" | "PIN") || d.get("lat").is_some() {
        crate::protocol::akub_mesh::point(&d)?;
    }
    if k == "POLY" {
        let ps = d["points"].as_array().context("Sınır yok")?;
        ensure!((3..=1000).contains(&ps.len()));
        for p in ps {
            crate::protocol::akub_mesh::point(p)?;
        }
    }
    if let Some(key) = f["entityKey"]["stringValue"].as_str() {
        if k == "SEC" {
            ensure!(d["code"] == key);
        }
        if k == "POLY" {
            ensure!(d["name"] == key);
        }
    }
    let mut e = Event::new(&source_id, &packet, k, ts, "CLOUD", d);
    e.author = uid.into();
    Ok(e)
}
fn pull(client: &Client, a: &Auth, c: &mut Connection, r: &Room) -> Result<()> {
    let mut query = json!({"from":[{"collectionId":"entries"}],"orderBy":[{"field":{"fieldPath":"updated"},"direction":"ASCENDING"}]});
    if !r.cursor.is_empty() {
        query["where"] = json!({"fieldFilter":{"field":{"fieldPath":"updated"},"op":"GREATER_THAN_OR_EQUAL","value":{"timestampValue":r.cursor}}});
    }
    let result = request(
        client
            .post(format!("{API}/{ROOT}/rooms/{}:runQuery", r.hash))
            .bearer_auth(&a.token)
            .json(&json!({"structuredQuery":query})),
    )?;
    let mut cursor = None;
    for item in result.as_array().context("Geçersiz sorgu")? {
        let doc = &item["document"];
        if doc.is_null() {
            continue;
        }
        if doc["fields"]["updatedBy"]["stringValue"].as_str().unwrap_or_else(|| doc["fields"]["owner"]["stringValue"].as_str().unwrap_or_default()) != a.uid {
            if let Ok(e) = normalize(doc) {
                if e.ts > 0 && e.ts <= now() + 300000 {
                    if !super::master::blocked(c, &r.hash, &e)? {
                        let key = string(&doc["name"])?
                            .rsplit('/')
                            .next()
                            .context("Belge kimliği")?;
                        super::master::remember(c, &r.hash, &e, key)?;
                        let mut e = e;
                        e.data["_field"] = lan::entry(doc)?;
                        ingest(c, &r.hash, &e)?;
                    }
                }
            }
        }
        cursor = doc["fields"]["updated"]["timestampValue"].as_str();
    }
    if let Some(t) = cursor {
        c.execute("UPDATE rooms SET cursor=? WHERE hash=?", params![t, r.hash])?;
    }
    Ok(())
}
fn android(r: &Room, e: &Event, a: &Auth) -> Result<(String, String, V)> {
    let d = &e.data;
    let uid = &a.uid;
    let id = if e.source == "LOCAL" {
        match e.kind.as_str() {
            "POLY" => d["uid"].as_str(),
            "SEC" => d["id"].as_str(),
            _ => None,
        }.unwrap_or(&e.packet).to_owned()
    } else {
        Uuid::new_v5(
            &Uuid::NAMESPACE_URL,
            format!("{}:{}:{}", r.hash, e.sender, e.packet).as_bytes(),
        )
        .to_string()
    };
    let mut b = json!({"profile":{"name":"Komuta","role":"Lider","battery":-1,"status":"Hazır"},"akub":{"kind":e.kind,"sender":e.sender,"data":d}});
    let pos = json!({"lat":d["lat"],"lon":d["lon"],"h":d["alt"],"time":e.ts});
    let kind = match e.kind.as_str() {
        "POLY" => {
            b["sector"] = json!({"path":{"uid":id,"name":d["name"],"stage":d["stage"],"roomId":r.hash,"creatorUid":uid},"points":d["points"]});
            "sector"
        }
        "SEC" if e.source == "LOCAL" => {
            b["site"] = json!({"sector":d["sector"],"id":id,"code":d["code"],"team":d["team"].as_str().unwrap_or("Komuta"),"point":pos,"triage":d["triage"],"asr":d["asr"],"living":d["living"],"deceased":d["deceased"],"trapped":d["trapped"],"hazardsMask":d["hazardsMask"],"state":d["status"],"modified":e.ts,"creatorUid":uid});
            "site"
        }
        _ => {
            let msg = match e.kind.as_str() {
                "MSG" => string(&d["text"])?.to_string(),
                "SOS" => format!(
                    "SOS • {} • {}",
                    e.sender,
                    d["text"].as_str().unwrap_or_default()
                ),
                _ => format!("{} • {} • {}", e.sender, e.kind, d),
            };
            b["message"] = json!(msg.chars().take(250).collect::<String>());
            if d["lat"].is_number() {
                b["attached"] = pos;
            }
            "chat"
        }
    };
    ensure!(b.to_string().len() <= 20000, "Kayıt büyük");
    Ok((format!("{uid}_{kind}_{id}"), kind.into(), b))
}
fn merge_missing(target: &mut V, old: &V) {
    if let (Some(dst), Some(src)) = (target.as_object_mut(), old.as_object()) {
        for (k,v) in src {
            if let Some(existing) = dst.get_mut(k) { merge_missing(existing,v); }
            else { dst.insert(k.clone(),v.clone()); }
        }
    }
}
fn push(client: &Client, a: &Auth, c: &Connection, r: &Room, op: &str, e: &Event) -> Result<()> {
    use rusqlite::OptionalExtension;
    let (mut key, kind, mut b) = android(r, e, a)?;
    let editable = matches!(kind.as_str(), "sector" | "site");
    let separator = format!("_{kind}_");
    if editable {
        let (ty,code) = super::master::identity(e).context("Kayıt kimliği")?;
        // Prefer the original mobile record over duplicate legacy command saves.
        if let Some(doc) = c.query_row(
            "SELECT doc FROM event_mirrors WHERE room=? AND kind=? AND entity=? AND instr(doc,?)>0 ORDER BY (instr(doc,?||'_')=1), rowid ASC LIMIT 1",
            params![r.hash,ty,code,separator,a.uid], |row|row.get::<_,String>(0)).optional()? {
            key = doc;
        }
        ensure!(super::master::valid_segment(&key));
        b.as_object_mut().unwrap().remove("akub");
    }
    let name = format!("{ROOT}/rooms/{}/entries/{key}", r.hash);
    ensure!(op == "put" || (editable && op == "upsert"), "Eski silme isteği reddedildi");
    let expiry = if r.mode == "DRILL" {
        json!({"timestampValue":iso(r.expires)?})
    } else {
        json!({"nullValue":null})
    };
    let mut fields = json!({"owner":sv(&a.uid),"kind":sv(&kind),"body":sv(&b.to_string()),"time":{"integerValue":e.ts.to_string()},"active":{"booleanValue":true},"expires":expiry});
    if kind == "site" {
        fields["entityKey"] = sv(string(&e.data["code"])?);
    }
    if kind == "sector" {
        fields["entityKey"] = sv(string(&e.data["name"])?);
    }
    let latest = room(c)?;
    ensure!(latest.hash == r.hash && latest.cloud && (e.source != "MESH" || latest.bridge));
    let tx = c.unchecked_transaction()?;
    if super::master::blocked(&tx, &r.hash, e)? {
        return Ok(());
    }
    super::master::remember(&tx, &r.hash, e, &key)?;
    tx.commit()?;
    let mut condition = json!({"exists":false});
    if editable {
        let (owner,id) = key.rsplit_once(&separator).context("Belge anahtarı")?;
        Uuid::parse_str(id)?;
        let response = client.get(format!("{API}/{name}")).bearer_auth(&a.token).send()?;
        if response.status() == StatusCode::NOT_FOUND {
            ensure!(owner == a.uid, "Kaynak belge bulunamadı");
        } else {
            let doc: V = response.error_for_status()?.json()?;
            let f = &doc["fields"];
            ensure!(f["owner"]==sv(owner) && f["kind"]==sv(&kind) && f["entityKey"]==fields["entityKey"], "Kayıt kimliği değişti");
            if string(&f["time"]["integerValue"])?.parse::<i64>()? >= e.ts { return Ok(()); }
            condition = json!({"updateTime":string(&doc["updateTime"])?});
            let old: V = serde_json::from_str(string(&f["body"]["stringValue"])?)?;
            if kind=="site" {
                b["site"]["sector"] = old["site"]["sector"].clone();
            }
            merge_missing(&mut b[&kind], &old[&kind]);
        }
        if kind=="site" {
            b["site"]["id"]=json!(id);
            b["site"]["creatorUid"]=json!(owner);
        } else {
            b["sector"]["path"]["uid"]=json!(id);
            b["sector"]["path"]["creatorUid"]=json!(owner);
        }
        fields["body"]=sv(&b.to_string());
        fields["owner"]=sv(owner);
        fields["updatedBy"]=sv(&a.uid);
        fields["updated_at_ms"]=fields["time"].clone();
    }
    let commit = json!({"writes":[{"update":{"name":name,"fields":fields},"currentDocument":condition,"updateTransforms":[{"fieldPath":"updated","setToServerValue":"REQUEST_TIME"}]}]});
    let res = client
        .post(format!("{API}/{ROOT}:commit"))
        .bearer_auth(&a.token)
        .json(&commit)
        .send()?;
    if res.status() == StatusCode::CONFLICT {
        let existing = request(client.get(format!("{API}/{name}")).bearer_auth(&a.token))?;
        ensure!(
            existing["fields"]["body"] == fields["body"],
            "Belge çakışması"
        );
    } else {
        res.error_for_status()?;
    }
    Ok(())
}
fn cycle(
    c: &mut Connection,
    client: &Client,
    auth: &mut Option<Auth>,
    joined: &mut String,
    r: &mut Room,
) -> Result<()> {
    let a = authenticate(c, client, auth)?;
    if *joined != r.hash {
        join(client, a, c, r).context(Stage("Odaya bağlantı"))?;
        *joined = r.hash.clone();
    }
    pull(client, a, c, r).context(Stage("Firestore okuma"))?;
    for _ in 0..24 {
        let Some((id, op, e)) = next(c, r, false)? else {
            break;
        };
        let active = room(c)?;
        if active.hash != r.hash || !active.cloud || (e.source == "MESH" && !active.bridge) {
            break;
        }
        let sent = push(client, a, c, r, &op, &e);
        mark(c, id, sent.is_ok())?;
        sent.context(Stage(match e.kind.as_str() { "POLY"=>"Firestore sektör güncelleme", "SEC"=>"Firestore çalışma alanı güncelleme", _=>"Firestore yazma" }))?;
    }
    // A successful pull must not hide a failed write still waiting for backoff.
    let retrying: bool = c.query_row("SELECT EXISTS(SELECT 1 FROM outbox o JOIN events e ON e.seq=o.event WHERE e.room=? AND o.dest='cloud' AND o.done=0 AND o.attempt>0)",[&r.hash],|row| row.get(0))?;
    if !retrying { SyncCoordinator::health(c, &r.hash, "cloud", "")?; }
    Ok(())
}
pub fn start(h: Hub) {
    // LAN state replication paused while Firestore is authoritative.
    mirror::start(h.clone());
    thread::spawn(move || {
        let Ok(client) = Client::builder()
            .timeout(Duration::from_secs(12))
            .connect_timeout(Duration::from_secs(5))
            .build()
        else {
            return;
        };
        let mut auth = None;
        let mut joined = String::new();
        let mut delay = 1;
        let mut manual = String::new();
        loop {
            thread::sleep(Duration::from_secs(1));
            let Ok(mut c) = h.connect() else { continue };

            let trigger = get(&c, "manualSync").unwrap_or_default();
            if trigger != manual {
                if let Ok(active) = room(&c) {
                    let _ = c.execute("UPDATE outbox SET retry=0 WHERE done=0 AND dest='cloud' AND event IN (SELECT seq FROM events WHERE room=?)",[active.hash]);
                }
                manual = trigger;
                joined.clear();
                auth = None;
                delay = 1;
            }
            if delay > 1 {
                delay -= 1;
                continue;
            }
            let Ok(mut r) = room(&c) else {
                joined.clear();
                delay = 1;
                continue;
            };
            if !r.cloud || r.expires <= now() {
                joined.clear();
                delay = 1;
                continue;
            }
            if let Err(e) = cycle(&mut c, &client, &mut auth, &mut joined, &mut r) {
                if e.downcast_ref::<reqwest::Error>().and_then(|e|e.status()) == Some(StatusCode::UNAUTHORIZED) {
                    auth = None;
                }
                joined.clear();
                delay = 10;
                let _ = SyncCoordinator::health(
                    &c,
                    &r.hash,
                    "cloud",
                    &diagnostic(&e),
                );
            } else {
                delay = 2;
            }
        }
    });
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn safe_diagnostics() {
        use std::io::{Read,Write};
        for (status,code,label) in [(400,"INVALID_REFRESH_TOKEN","Oturum yenilenemedi"),(401,"UNAUTHENTICATED","Token hatası"),(403,"PERMISSION_DENIED","Yetki reddi"),(503,"UNAVAILABLE","sunucusu kullanılamıyor")] {
            let socket=std::net::TcpListener::bind("127.0.0.1:0").unwrap();
            let addr=socket.local_addr().unwrap();
            let handler=thread::spawn(move || {
                let (mut stream,_)=socket.accept().unwrap();
                let mut buf=[0;1024];
                let _=stream.read(&mut buf).unwrap();
                let data=json!({"error":{"message":format!("{code} PRIVATE_BODY")}}).to_string();
                write!(stream,"HTTP/1.1 {status} Test\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",data.len(),data).unwrap();
            });
            let client=Client::builder().no_proxy().build().unwrap();
            let e=request(client.get(format!("http://{addr}/?key=PRIVATE_KEY"))).context(Stage("Test")).unwrap_err();
            let text=diagnostic(&e);
            assert!(text.contains(label) && text.contains(&status.to_string()) && text.contains("Test"),"{text}");
            assert!(!text.contains("PRIVATE"));
            handler.join().unwrap();
        }
    }
    #[test]
    fn same_sector_distinct_revisions() -> Result<()> {
        let dir = std::env::temp_dir().join(Uuid::new_v4().to_string());
        std::fs::create_dir(&dir)?;
        let hub = Hub(dir.join("revisions.sqlite"));
        hub.init()?;
        let mut c = hub.connect()?;
        enter(&mut c,"AKUB-QA1234","DRILL",true,"2494")?;
        let r = room(&c)?;
        for stage in ["ACTIVE","DONE"] {
            local(&mut c,&r.hash,"POLY",json!({"name":"A","stage":stage,"points":[{"lat":40,"lon":29},{"lat":40,"lon":30},{"lat":41,"lon":30}]}))?;
        }
        let (id,op,first)=next(&c,&r,false)?.unwrap();
        assert_eq!(op,"upsert");
        mark(&c,id,true)?;
        let (_,_,second)=next(&c,&r,false)?.unwrap();
        assert_ne!(first.packet,second.packet);
        assert_eq!(first.data["uid"],second.data["uid"]);
        assert!(second.ts>first.ts);
        assert_eq!(second.data["updated_at_ms"],second.ts);
        drop(c);
        std::fs::remove_dir_all(dir)?;
        Ok(())
    }
    #[test]
    fn android_live() {
        let body = json!({"profile":{"name":"Ada","role":"Arama","status":"Hazır","battery":75},"location":{"point":{"lat":41.1,"lon":27.0,"h":54.5},"battery":73}});
        let mut doc = json!({"name":"entries/abc_live","updateTime":"2026-01-01T00:00:00Z","fields":{"owner":sv("abc"),"time":{"integerValue":"1700000000000"},"kind":sv("live"),"body":sv(&body.to_string())}});
        let e = normalize(&doc).unwrap();
        assert_eq!(e.data["alt"], 54.5);
        assert_eq!(e.sender, short("abc"));
        doc["fields"]["body"] = sv(r#"{"profile":"x"}"#);
        assert!(normalize(&doc).is_err());
    }
}
