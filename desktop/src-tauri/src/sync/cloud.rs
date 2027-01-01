#[path = "lan.rs"]
pub mod lan;
#[path = "mirror.rs"]
mod mirror;
use super::coordinator::*;
use anyhow::{bail, ensure, Context, Result};
use chrono::{DateTime, SecondsFormat, Utc};
pub use mirror::{verify_deletion_sync,locked_delete};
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
#[derive(Clone)]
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
                Some("USER_DISABLED") => "Masaüstü hesabı devre dışı",
                Some("USER_NOT_FOUND") => "Hesap bulunamadı • Yönetici aynı UID ile oturumu geri yüklemeli",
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
            IDENTITY_ERROR | "Firebase istemci anahtarı yok" | "Oda yok veya süresi doldu" |
            "Oda sahibi veya türü eşleşmiyor" | "Odanın süresi doldu" |
            "Masaüstü oda yetkisi devre dışı" | "Belge çakışması" | "Kayıt büyük" | "Beklenmeyen Firebase yanıtı" => cause,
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
#[derive(Default)]
struct LoginFlight {
    waiters: std::sync::Mutex<Option<Vec<std::sync::mpsc::Sender<Result<Auth, String>>>>>,
}
impl LoginFlight {
    // Share a single keyring refresh/sign-up. No network or keyring I/O under the mutex.
    fn run(&self, fetch: impl FnOnce() -> Result<Auth>) -> Result<Auth> {
        let mut state = self.waiters.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(waiters) = state.as_mut() {
            let (tx, rx) = std::sync::mpsc::channel();
            waiters.push(tx);
            drop(state);
            return rx.recv_timeout(Duration::from_secs(20))
                .context("Oturum bekleme süresi doldu")?.map_err(anyhow::Error::msg);
        }
        *state = Some(Vec::new());
        drop(state);
        let result = fetch();
        let waiters = self.waiters.lock().unwrap_or_else(|e| e.into_inner()).take();
        for waiter in waiters.into_iter().flatten() {
            let _ = waiter.send(result.as_ref().cloned().map_err(diagnostic));
        }
        result
    }
}
const IDENTITY_ERROR: &str = "Kayıtlı masaüstü kimliği doğrulanamadı • Aynı UID ile oturumu geri yükleyin";
fn check_identity(expected: &str, actual: &str) -> Result<()> {
    ensure!(expected.is_empty() || expected == actual, IDENTITY_ERROR);
    Ok(())
}
#[cfg(test)]
fn login(client: &Client) -> Result<Auth> { login_for(client, "") }
fn login_for(client: &Client, expected: &str) -> Result<Auth> {
    static LOGIN: std::sync::LazyLock<LoginFlight> = std::sync::LazyLock::new(LoginFlight::default);
    let auth = LOGIN.run(|| fetch_auth(client, expected))?;
    check_identity(expected, &auth.uid)?;
    Ok(auth)
}
fn fetch_auth(client: &Client, expected: &str) -> Result<Auth> {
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
            check_identity(expected, "")?;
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
    check_identity(expected, &uid)?;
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
        let a = login_for(client, &get(c,"cloudUid")?)?;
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
fn remote_deadline(f: &V) -> Result<i64> {
    if f["closed"]["booleanValue"] == true { return Ok(0); }
    match string(&f["mode"]["stringValue"])? {
        "REAL" => Ok(UNLIMITED),
        "DRILL" => Ok(DateTime::parse_from_rfc3339(string(&f["expires"]["timestampValue"])?)?.timestamp_millis()),
        _ => bail!("Oda türü geçersiz"),
    }
}
fn store_deadline(c: &Connection, hash: &str, value: i64) -> Result<()> {
    // A delayed read may not undo a closure.
    c.execute("UPDATE rooms SET expires=? WHERE hash=? AND expires<>0 AND expires<>?",params![value,hash,value])?;
    Ok(())
}
fn grant(client: &Client, a: &Auth, hash: &str) -> Result<()> {
    // The grant GET itself is restricted to actively registered devices by rules.
    let g = request(client.get(format!("{API}/{ROOT}/desktop_grants/{}/rooms/{hash}",a.uid)).bearer_auth(&a.token))?;
    ensure!(g["fields"]["enabled"]["booleanValue"] == true, "Masaüstü oda yetkisi devre dışı");
    Ok(())
}
pub fn authorize(c: &Connection, hash: &str, change: Option<i64>) -> Result<i64> {
    require_cloud()?;
    ensure!(crate::protocol::akub_mesh::hex(hash,64));
    let client = Client::builder().timeout(Duration::from_secs(12)).build()?;
    let a = login_for(&client, &get(c,"cloudUid")?).map_err(|e| anyhow::anyhow!(diagnostic(&e)))?;
    grant(&client,&a,hash).context("Etkin masaüstü cihazı ve oda yetkisi doğrulanamadı")?;
    let url = format!("{API}/{ROOT}/rooms/{hash}");
    let doc = request(client.get(&url).bearer_auth(&a.token)).context("Oda doğrulanamadı")?;
    let current = remote_deadline(&doc["fields"])?;
    ensure!(current != 0, "Arşiv salt okunur");
    let Some(hours) = change else {
        ensure!(current > now(), "Tatbikat süresi dolmuş");
        return Ok(current);
    };
    let (field, value) = if hours == 0 {
        ("closed",json!({"booleanValue":true}))
    } else {
        ensure!(current != UNLIMITED, "Gerçek operasyon süresizdir");
        ("expires",json!({"timestampValue":iso(drill_deadline(current.max(now()),hours)?)?}))
    };
    let result = request(client.patch(url).bearer_auth(&a.token)
        .query(&[("updateMask.fieldPaths",field),("currentDocument.updateTime",string(&doc["updateTime"])?)])
        .json(&json!({"fields":{(field):value}}))).map_err(|e|anyhow::anyhow!(diagnostic(&e)))?;
    remote_deadline(&result["fields"])
}
pub fn lifecycle(c:&Connection, hash:&str, hours:i64) -> Result<()> {
    if hours == 0 {
        let pending: bool = c.query_row(
            "SELECT EXISTS(SELECT 1 FROM sync_deletions WHERE room_hash=?1 AND status!='synced')
             OR EXISTS(SELECT 1 FROM outbox o JOIN events e ON e.seq=o.event
                       WHERE e.room=?1 AND o.dest='cloud' AND o.done=0)",
            [hash], |row| row.get(0))?;
        ensure!(!pending, "Arşivlemeden önce bekleyen Firebase işlemlerini tamamlayın");
    }
    let updated = authorize(c,hash,Some(hours))?;
    store_deadline(c,hash,updated)?;
    put(c,"manualSync",&Uuid::new_v4().to_string())
}
fn join(client: &Client, a: &Auth, c: &Connection, r: &mut Room) -> Result<()> {
    let url = format!("{API}/{ROOT}/rooms");
    let path = format!("{url}/{}", r.hash);
    let response = client.get(&path).bearer_auth(&a.token).send()?;
    let doc: V = if response.status() == StatusCode::NOT_FOUND {
        ensure!(r.creator && r.writable(), "Oda yok veya süresi doldu");
        let expiry = if r.mode=="REAL" { json!({"nullValue":null}) } else { json!({"timestampValue":iso(r.expires)?}) };
        request(client.post(&url).bearer_auth(&a.token).query(&[("documentId",&r.hash)]).json(&json!({"fields":{"owner":sv(&a.uid),"mode":sv(&r.mode),"expires":expiry}})))?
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
    if !grant_warning.is_empty() {put(c,&lease_key(c,&r.hash)?,"")?;}
    put(c,"grantWarning",grant_warning)?;
    r.expires = remote_deadline(f)?;
    store_deadline(c,&r.hash,r.expires)?;
    if !r.writable() { return Ok(()); }
    grant(client,a,&r.hash)?;
    request(
        client
            .patch(format!("{path}/members/{}", a.uid))
            .bearer_auth(&a.token)
            .json(&json!({"fields":{"uid":sv(&a.uid),"active":{"booleanValue":true}}})),
    )?;
    Ok(())
}
fn normalize(doc: &V) -> Result<Event> {
    let f = &doc["fields"];
    let uid = string(&f["owner"]["stringValue"])?;
    let kind = string(&f["kind"]["stringValue"])?;
    let mut ts = string(&f["time"]["integerValue"])?.parse::<i64>()?;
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
    } else if matches!(kind,"sos"|"sos_state") {
        ensure!(crate::protocol::akub_mesh::hex(string(&b["sosId"])?,16));
        d["sosId"]=b["sosId"].clone();
        if kind=="sos_state" {
            ensure!(matches!(b["phase"].as_str(),Some("DELIVERED_TO_CMD"|"ACKED_BY_CMD"|"IN_PROGRESS"|"CLOSED")));
            d["phase"]=b["phase"].clone();
            "SACK"
        } else {
            d["text"]=b["message"].clone();
            if let Some(q)=b["quality"].as_str() {
                ensure!(match q {
                    "NO_FIX"=>b["attached"].is_null() && b["ageSec"].is_null(),
                    "FRESH"=>b["ageSec"].as_u64().is_some_and(|n|n<=15),
                    "STALE"=>b["ageSec"].as_u64().is_some_and(|n|n>15),
                    _=>false
                });
                d["quality"]=json!(q);
                d["ageSec"]=b["ageSec"].clone();
            }
            if b["quality"]!="NO_FIX" {
                d["lat"]=b["attached"]["lat"].clone();
                d["lon"]=b["attached"]["lon"].clone();
            }
            "SOS"
        }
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
                d["positionTime"] = json!(p["time"].as_i64().unwrap_or(ts));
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
    if matches!(k,"LOC"|"SEC"|"PIN") || (k=="SOS" && d["quality"]!="NO_FIX") || d.get("lat").is_some() {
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
    if matches!(kind,"sector"|"site") {
        let number = |key: &str| -> Result<i64> {
            Ok(f[key]["integerValue"].as_str().unwrap_or("0").parse()?)
        };
        let rev = number("revision")?;
        let base = number("baseRevision")?;
        ensure!(rev == 0 || (base >= 0 && base.checked_add(1)==Some(rev) && f["conflictState"]==sv("SYNCED")));
        d["deviceTime"] = json!(ts);
        d["revision"] = json!(rev);
        d["baseRevision"] = json!(base);
        d["updatedBy"] = json!(f["updatedBy"]["stringValue"].as_str().unwrap_or(uid));
        d["conflictState"] = json!("SYNCED");
        let server = f["updatedAtServer"]["timestampValue"].as_str().unwrap_or(string(&doc["updateTime"])?);
        ts = DateTime::parse_from_rfc3339(server)?.timestamp_millis();
        d["updatedAtServer"] = json!(ts);
        let pk = if kind=="sector" {"uid"} else {"id"};
        ensure!(name == format!("{uid}_{kind}_{}",string(&d[pk])?), "Kayıt kimliği farklı");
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
    consume(c, r, &a.uid, &result)
}
fn checked_event(doc: &V) -> Result<Event> {
    let mut e = normalize(doc)?;
    ensure!(e.ts > 0 && (matches!(e.kind.as_str(),"POLY"|"SEC") || e.ts <= now() + 300000), "Geçersiz kayıt zamanı");
    e.data["_field"] = lan::entry(doc)?;
    Ok(e)
}
fn consume(c: &mut Connection, r: &Room, uid: &str, result: &V) -> Result<()> {
    let mut cursor = None;
    let warning = format!("invalid-{}", r.hash);
    let mut rejected = 0;
    let mut first = String::new();
    for item in result.as_array().context("Geçersiz sorgu")? {
        let doc = &item["document"];
        if doc.is_null() && item.get("readTime").is_some() { continue; }
        let f = &doc["fields"];
        let updated = f["updated"]["timestampValue"].as_str()
            .filter(|t| DateTime::parse_from_rfc3339(t).is_ok());
        if f["updatedBy"]["stringValue"].as_str().or(f["owner"]["stringValue"].as_str()) != Some(uid) {
            match checked_event(doc) {
                Ok(e) if updated.is_some() => {
                    if !super::master::blocked(c, &r.hash, &e)? {
                        let key = string(&doc["name"])?.rsplit('/').next().context("Belge kimliği")?;
                        super::master::remember(c, &r.hash, &e, key)?;
                        ingest(c, &r.hash, &e)?;
                    }
                }
                _ => {
                    rejected += 1;
                    if rejected == 1 { first = short(doc["name"].as_str().unwrap_or("unknown")); }
                }
            }
        }
        if updated.is_some() { cursor = updated; }
    }
    // Persist the warning before advancing. A manual retry replays the entire room.
    if rejected > 0 && (r.cursor.is_empty() || get(c, &warning)?.is_empty()) {
        put(c, &warning, &format!("Firebase • Geçersiz kayıt ({rejected}) • İlk kimlik özeti {first} • Yeniden deneyin"))?;
    } else if rejected == 0 && r.cursor.is_empty() && !get(c, &warning)?.is_empty() {
        put(c, &warning, "")?;
    }
    if let Some(t) = cursor {
        c.execute("UPDATE rooms SET cursor=? WHERE hash=?", params![t, r.hash])?;
    }
    Ok(())
}
fn android(r: &Room, e: &Event, a: &Auth) -> Result<(String, String, V)> {
    let d = &e.data;
    let uid = &a.uid;
    let id = if e.kind=="PIN" && e.source=="LOCAL" && e.data["pinId"].is_i64() { e.data["pinId"].to_string() } else if e.source == "LOCAL" {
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
        "PIN" if e.source=="LOCAL" && d["pinId"].is_i64() => {
            b.as_object_mut().unwrap().remove("akub");
            b["pin"]=json!({"id":d["pinId"],"kind":d["kind"],"point":pos,"name":d["name"],
                "note":d["note"].as_str().unwrap_or(""),"creatorUid":uid,"roomId":r.hash});
            "pin"
        }
        "SOS" if d["sosId"].is_string() => {
            b["sosId"]=d["sosId"].clone();
            b["message"]=d["text"].clone();
            if d["quality"]!="NO_FIX" { b["attached"]=pos; }
            b["quality"]=d["quality"].clone();
            b["ageSec"]=d["ageSec"].clone();
            b["profile"]["name"]=d["name"].clone();
            "sos"
        }
        "SACK" => {
            b["sosId"]=d["sosId"].clone();
            b["phase"]=d["phase"].clone();
            "sos_state"
        }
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
fn code_documents(client:&Client, a:&Auth, r:&Room, code:&str) -> Result<Vec<String>> {
    let query = json!({"structuredQuery":{"from":[{"collectionId":"entries"}],"where":{"fieldFilter":{"field":{"fieldPath":"entityKey"},"op":"EQUAL","value":sv(code)}},"limit":2}});
    let found = request(client.post(format!("{API}/{ROOT}/rooms/{}:runQuery",r.hash)).bearer_auth(&a.token).json(&query))?;
    found.as_array().context("Kod sorgusu")?.iter().filter_map(|item|item.get("document"))
        .map(|doc|string(&doc["name"]).map(str::to_owned)).collect()
}
fn receipt(c:&Connection, e:&Event, uid:&str, stamp:Option<&str>) -> Result<()> {
    let server = stamp.map(DateTime::parse_from_rfc3339).transpose()?.map(|d|d.timestamp_millis());
    let state = if server.is_some() { "SYNCED" } else { "CONFLICT" };
    c.execute("INSERT OR REPLACE INTO edit_receipts SELECT seq,?,?,? FROM events WHERE seq=?",
        params![uid,server,state,e.id])?;
    Ok(())
}
fn push(client: &Client, a: &Auth, c: &Connection, r: &Room, op: &str, e: &Event) -> Result<()> {
    let (mut key, kind, mut b) = android(r, e, a)?;
    let editable = matches!(kind.as_str(), "sector" | "site");
    let separator = format!("_{kind}_");
    if editable {
        let (ty,code) = super::master::identity(e).context("Kayıt kimliği")?;
        let mut q = c.prepare("SELECT doc FROM event_mirrors WHERE room=? AND kind=? AND entity=?")?;
        let docs = q.query_map(params![r.hash,ty,code],|row|row.get::<_,String>(0))?.collect::<rusqlite::Result<Vec<_>>>()?;
        ensure!(docs.len()<=1, "Kod çakışması");
        if let Some(doc) = docs.first() {
            ensure!(doc.rsplit_once(&separator).map(|v|v.1)==key.rsplit_once(&separator).map(|v|v.1), "Kod çakışması");
            key = doc.clone();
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
    ensure!(!super::master::blocked(&tx, &r.hash, e)?, "Kayıt silindi");
    super::master::remember(&tx, &r.hash, e, &key)?;
    tx.commit()?;
    let mut condition = json!({"exists":false});
    let mut writes = Vec::new();
    let mut transforms = vec![json!({"fieldPath":"updated","setToServerValue":"REQUEST_TIME"})];
    if editable {
        let (owner,id) = key.rsplit_once(&separator).context("Belge anahtarı")?;
        Uuid::parse_str(id)?;
        let code = string(&fields["entityKey"]["stringValue"])?;
        if kind=="site" {
            let parents = code_documents(client,a,r,code.split('-').next().unwrap_or_default())?;
            ensure!(!parents.is_empty(),"Üst sektör bekleniyor");
            ensure!(parents.len()==1 && parents[0].ends_with(&format!("_sector_{}",string(&e.data["sector"])?)), "Kod çakışması");
        }
        let claim = format!("{ROOT}/rooms/{}/claims/{code}",r.hash);
        let reservation = client.get(format!("{API}/{claim}")).bearer_auth(&a.token).send()?;
        if reservation.status()==StatusCode::NOT_FOUND {
            ensure!(code_documents(client,a,r,code)?.iter().all(|doc| doc==&name),"Kod çakışması");
            writes.push(json!({"update":{"name":claim,"fields":{"docId":sv(&key)}},"currentDocument":{"exists":false}}));
        } else {
            let existing: V = reservation.error_for_status()?.json()?;
            ensure!(existing["fields"]["docId"]==sv(&key),"Kod çakışması");
        }
        let base = e.data["baseRevision"].as_i64().unwrap_or(0);
        let device = e.data["deviceTime"].as_i64().unwrap_or(e.ts);
        let mut replay = None;
        let response = client.get(format!("{API}/{name}")).bearer_auth(&a.token).send()?;
        if response.status() == StatusCode::NOT_FOUND {
            ensure!(owner == a.uid && base==0 && e.data["legacyBaseTime"].is_null(), "Sürüm çakışması");
        } else {
            let doc: V = response.error_for_status()?.json()?;
            let f = &doc["fields"];
            ensure!(f["owner"]==sv(owner) && f["kind"]==sv(&kind) && f["entityKey"]==fields["entityKey"], "Kayıt kimliği değişti");
            let remote = f["revision"]["integerValue"].as_str().unwrap_or("0").parse::<i64>()?;
            if remote==base+1 && f["updatedBy"]==sv(&a.uid) && f["deviceTime"]["integerValue"]==device.to_string() {
                replay = Some((f["body"].clone(),string(&doc["updateTime"])?.to_owned()));
            } else {
                ensure!(remote==base && (remote>0 || e.data["legacyBaseTime"].as_i64()==Some(string(&f["time"]["integerValue"])?.parse()?)), "Sürüm çakışması");
            }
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
        if let Some((body,stamp)) = replay {
            ensure!(body==fields["body"],"Sürüm çakışması");
            return receipt(c,e,&a.uid,Some(&stamp));
        }
        fields["time"]=json!({"integerValue":device.to_string()});
        fields["deviceTime"]=fields["time"].clone();
        fields["updated_at_ms"]=fields["time"].clone();
        fields["revision"]=json!({"integerValue":(base+1).to_string()});
        fields["baseRevision"]=json!({"integerValue":base.to_string()});
        fields["conflictState"]=sv("SYNCED");
        transforms.push(json!({"fieldPath":"updatedAtServer","setToServerValue":"REQUEST_TIME"}));
    }
    writes.push(json!({"update":{"name":name,"fields":fields},"currentDocument":condition,"updateTransforms":transforms}));
    let commit = json!({"writes":writes});
    let res = client
        .post(format!("{API}/{ROOT}:commit"))
        .bearer_auth(&a.token)
        .json(&commit)
        .send()?;
    if editable && res.status() == StatusCode::CONFLICT { bail!("Sürüm çakışması"); }
    if res.status() == StatusCode::CONFLICT {
        let existing = request(client.get(format!("{API}/{name}")).bearer_auth(&a.token))?;
        ensure!(
            existing["fields"]["body"] == fields["body"],
            "Belge çakışması"
        );
    } else if editable {
        let reply:V=res.error_for_status()?.json()?;
        receipt(c,e,&a.uid,Some(string(&reply["commitTime"])?))?;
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
        if r.writable() { *joined = r.hash.clone(); }
    } else {
        let doc = request(client.get(format!("{API}/{ROOT}/rooms/{}",r.hash)).bearer_auth(&a.token))?;
        let expiry = remote_deadline(&doc["fields"])?;
        if expiry != r.expires {
            store_deadline(c,&r.hash,expiry)?;
            r.expires = expiry;
        }
    }
    if !r.writable() {
        joined.clear();
        pull(client,a,c,r)?;
        return Ok(());
    }
    pull(client, a, c, r).context(Stage("Firestore okuma"))?;
    for index in 0..24 {
        let Some((id, op, e)) = next(c, r, false)? else {
            break;
        };
        let active = room(c)?;
        if active.hash != r.hash || !active.cloud || (e.source == "MESH" && !active.bridge) {
            break;
        }
        if !active.writable() { break; }
        if index == 0 { grant(client,a,&r.hash)?; }
        let sent = push(client, a, c, r, &op, &e);
        if let Err(err) = &sent {
            if matches!(err.to_string().as_str(),"Kod çakışması"|"Sürüm çakışması"|"Kayıt kimliği değişti") {
                receipt(c,&e,&a.uid,None)?;
                let code=super::master::identity(&e).map_or("?",|(_,id)|id);
                put(c,&format!("conflict-{}",r.hash),&format!("Çakışma • {code} • {err}"))?;
                c.execute("UPDATE outbox SET retry=9223372036854775807 WHERE id=?", [id])?;
                continue;
            }
        }
        mark(c, id, sent.is_ok())?;
        sent.context(Stage(match e.kind.as_str() { "POLY"=>"Firestore sektör güncelleme", "SEC"=>"Firestore çalışma alanı güncelleme", _=>"Firestore yazma" }))?;
    }
    // A successful pull must not hide a failed write still waiting for backoff.
    let retrying: bool = c.query_row("SELECT EXISTS(SELECT 1 FROM outbox o JOIN events e ON e.seq=o.event WHERE e.room=? AND o.dest='cloud' AND o.done=0 AND o.attempt>0)",[&r.hash],|row| row.get(0))?;
    if !retrying {
        put(c,&format!("confirmed-{}",r.hash),&now().to_string())?;
        SyncCoordinator::health(c, &r.hash, "cloud", "")?;
    }
    Ok(())
}
pub fn start(h: Hub) {
    if mesh_only() {return}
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
                    if get(&c, &format!("invalid-{}",active.hash)).is_ok_and(|v| !v.is_empty()) {
                        let _ = c.execute("UPDATE rooms SET cursor='' WHERE hash=?", [&active.hash]);
                    }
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
            if !r.cloud {
                joined.clear();
                delay = 1;
                continue;
            }
            if let Err(e) = cycle(&mut c, &client, &mut auth, &mut joined, &mut r) {
                if matches!(e.downcast_ref::<reqwest::Error>().and_then(|e|e.status()),Some(StatusCode::FORBIDDEN|StatusCode::UNAUTHORIZED)) ||
                    e.to_string().contains("yetkisi devre dışı") {
                    if let Ok(key)=lease_key(&c,&r.hash) {let _=put(&c,&key,"");}
                }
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
                delay = if r.writable() { 2 } else { 30 };
            }
        }
    });
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    #[ignore = "Requires an enrolled desktop and an explicit test room hash"]
    fn verify_enrolled_session() -> Result<()> {
        let uid = std::env::var("AKUB_CHECK_UID")?;
        let h = std::env::var("AKUB_CHECK_ROOM")?;
        ensure!(!uid.is_empty() && crate::protocol::akub_mesh::hex(&h,64));
        let client = Client::builder().timeout(Duration::from_secs(12)).build()?;
        let a = login_for(&client, &uid)?;
        grant(&client, &a, &h)?;
        let url = format!("{API}/{ROOT}/rooms/{h}");
        let doc = request(client.get(&url).bearer_auth(&a.token))?;
        ensure!(doc["fields"]["mode"] == sv("DRILL"));
        request(client.get(format!("{url}/entries?pageSize=1")).bearer_auth(&a.token))?;
        Ok(())
    }
    #[test]
    fn enrolled_identity_never_silently_changes() {
        assert!(check_identity("", "first").is_ok());
        assert!(check_identity("old", "old").is_ok());
        for other in ["", "different"] {
            assert!(diagnostic(&check_identity("old",other).unwrap_err()).contains("Aynı UID"));
        }
    }
    #[test]
    fn safe_diagnostics() {
        use std::io::{Read,Write};
        for (status,code,label) in [(400,"USER_NOT_FOUND","aynı UID"),(400,"INVALID_REFRESH_TOKEN","Oturum yenilenemedi"),(401,"UNAUTHENTICATED","Token hatası"),(403,"PERMISSION_DENIED","Yetki reddi"),(503,"UNAVAILABLE","sunucusu kullanılamıyor")] {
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
    fn lifetime_and_archives() -> Result<()> {
        assert_eq!(remote_deadline(&json!({"mode":sv("REAL"),"expires":{"nullValue":null}}))?, UNLIMITED);
        let mut legacy=json!({"mode":sv("REAL"),"expires":{"timestampValue":"2020-01-01T00:00:00Z"}});
        assert_eq!(remote_deadline(&legacy)?, UNLIMITED);
        legacy["closed"]=json!({"booleanValue":true});
        assert_eq!(remote_deadline(&legacy)?,0);
        assert!(drill_deadline(0,0).is_err() && drill_deadline(0,73).is_err());
        assert_eq!(drill_deadline(100,2)?,7_200_100);
        let dir = std::env::temp_dir().join(Uuid::new_v4().to_string());
        std::fs::create_dir(&dir)?;
        let hub = Hub(dir.join("lifetime.sqlite"));
        hub.init()?;
        let mut c = hub.connect()?;
        let hash = enter(&mut c,"AKUB-QA1234","REAL",true,"2494")?;
        c.execute("UPDATE rooms SET expires=1",[])?;
        assert!(room(&c)?.writable());
        store_deadline(&c,&hash,0)?;
        store_deadline(&c,&hash,UNLIMITED)?;
        assert!(!room(&c)?.writable());
        assert!(local(&mut c,&hash,"MSG",json!({"text":"closed"})).is_err());
        put(&c,"room","")?;
        assert!(crate::sync::master::delete(&hub,&hash,"room",&hash,"2494",true).is_err());
        drop(c);
        std::fs::remove_dir_all(dir)?;
        Ok(())
    }
    #[test]
    fn clock_skew_does_not_choose_sector_revision() -> Result<()> {
        let dir = std::env::temp_dir().join(Uuid::new_v4().to_string());
        std::fs::create_dir(&dir)?;
        let hub = Hub(dir.join("skew.sqlite"));
        hub.init()?;
        let mut c = hub.connect()?;
        enter(&mut c,"AKUB-QA1234","DRILL",true,"2494")?;
        let r = room(&c)?;
        let id = Uuid::new_v4().to_string();
        for (rev,device,stage) in [(1,now()+86400000,"ACTIVE"),(2,1,"DONE"),(1,now(),"PENDING")] {
            let stamp=iso(now()+rev)?;
            let body=json!({"profile":{},"sector":{"path":{"name":"A","uid":id,"stage":stage},"points":[{"lat":40,"lon":29},{"lat":40,"lon":30},{"lat":41,"lon":30}]}});
            let doc=json!({"name":format!("entries/user_sector_{id}"),"updateTime":stamp,"fields":{
                "owner":sv("user"),"kind":sv("sector"),"body":sv(&body.to_string()),"entityKey":sv("A"),
                "time":{"integerValue":device.to_string()},"updated":{"timestampValue":stamp},
                "revision":{"integerValue":rev.to_string()},"baseRevision":{"integerValue":(rev-1).to_string()},
                "conflictState":sv("SYNCED")}});
            consume(&mut c,&r,"pc",&json!([{"document":doc}]))?;
        }
        let snap=snapshot(&mut c,0,&r.hash)?;
        assert_eq!(snap["events"].as_array().unwrap().len(),2);
        assert_eq!(snap["events"][1]["data"]["stage"],"DONE");
        assert_eq!(snap["events"][1]["data"]["deviceTime"],1);
        drop(c);
        std::fs::remove_dir_all(dir)?;
        Ok(())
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
        assert_eq!(first.data["revision"],1);
        assert_eq!(second.data["baseRevision"],1);
        assert_eq!(second.data["revision"],2);
        let mut stale = first.data.clone();
        stale["expectedSeq"]=json!(first.id);
        assert!(local(&mut c,&r.hash,"POLY",stale).is_err());
        let mut remote = second.clone();
        remote.source="CLOUD".into();
        remote.packet="other".into();
        remote.data["uid"]=json!(Uuid::new_v4().to_string());
        assert!(!ingest(&mut c,&r.hash,&remote)?);
        assert!(get(&c,&format!("conflict-{}",r.hash))?.contains("Çakışma"));
        drop(c);
        std::fs::remove_dir_all(dir)?;
        Ok(())
    }
    #[test]
    fn invalid_doc_does_not_block_valid_or_hide_warning() -> Result<()> {
        let dir = std::env::temp_dir().join(Uuid::new_v4().to_string());
        std::fs::create_dir(&dir)?;
        let hub = Hub(dir.join("test.sqlite"));
        hub.init()?;
        let mut c = hub.connect()?;
        enter(&mut c,"AKUB-QA1234","DRILL",true,"2494")?;
        let r = room(&c)?;
        let time = iso(now())?;
        let body = json!({"profile":{"name":"Ada","role":"Arama","status":"Hazır","battery":75},"location":{"point":{"lat":41.1,"lon":27.0},"battery":73}});
        let doc = json!({"name":"entries/abc_live","updateTime":time,"fields":{"updated":{"timestampValue":time},"owner":sv("abc"),"time":{"integerValue":now().to_string()},"kind":sv("live"),"body":sv(&body.to_string())}});
        consume(&mut c,&r,"desktop",&json!([{"document":{"name":"invalid"}},{"document":doc}]))?;
        let warning = format!("invalid-{}",r.hash);
        assert!(!get(&c,&warning)?.is_empty());
        assert_eq!(room(&c)?.cursor,time);
        consume(&mut c,&r,"desktop",&json!([{"document":doc}]))?;
        assert!(get(&c,&warning)?.is_empty());
        assert_eq!(c.query_row("SELECT count(*) FROM events WHERE source='CLOUD'",[],|row|row.get::<_,i64>(0))?,1);
        drop(c);
        std::fs::remove_dir_all(dir)?;
        Ok(())
    }
    #[test]
    fn login_does_not_hold_mutex_during_io() -> Result<()> {
        let flight = LoginFlight::default();
        flight.run(|| {
            assert!(flight.waiters.try_lock().is_ok());
            Ok(Auth{uid:"test".into(),token:String::new(),until:0})
        })?;
        Ok(())
    }
    #[test]
    fn desktop_pin_uses_android_document() -> Result<()> {
        let auth=Auth{uid:"pc".into(),token:String::new(),until:0};
        let r=Room{hash:hash("QA"),code:"QA".into(),mode:"DRILL".into(),creator:true,
            expires:now()+60000,cloud:true,bridge:false,port:String::new(),channel:0,base:V::Null,cursor:String::new()};
        for kind in ["BASE","CLUE","HAZARD","OTHER"] {
            let pin=Event::new("12345678","packet","PIN",now(),"LOCAL",
                json!({"pinId":123,"kind":kind,"lat":41,"lon":26,"name":"QA"}));
            let (key,ty,body)=android(&r,&pin,&auth)?;
            assert_eq!(key,"pc_pin_123");
            assert_eq!(ty,"pin");
            assert_eq!(body["pin"]["kind"],kind);
            assert_eq!(body["pin"]["point"]["lat"],41);
            assert_eq!(body["pin"]["roomId"],r.hash);
        }
        Ok(())
    }
    #[test]
    fn android_sos() {
        let body=json!({"profile":{"name":"Ali","role":"Arama"},"sosId":"abcdef0123456789","attached":{"lat":41,"lon":26},"message":"Acil"});
        let doc=json!({"name":"entries/abc_sos_test","updateTime":"2026-01-01T00:00:00Z","fields":{"owner":sv("abc"),"time":{"integerValue":"1700000000000"},"kind":sv("sos"),"body":sv(&body.to_string())}});
        let e=normalize(&doc).unwrap();
        assert_eq!(e.kind,"SOS");
        assert_eq!(e.data["sosId"],body["sosId"]);
        assert_eq!(e.data["lat"],41);
    }
    #[test]
    fn android_without_gps() {
        let b=json!({"profile":{"name":"Ali","role":"Arama"},"sosId":"abcdef0123456789","quality":"NO_FIX","message":"Acil"});
        let doc=json!({"name":"entries/abc_sos_test","updateTime":"2026-01-01T00:00:00Z","fields":{"owner":sv("abc"),"time":{"integerValue":"1700000000000"},"kind":sv("sos"),"body":sv(&b.to_string())}});
        let e=normalize(&doc).unwrap();
        assert_eq!(e.data["quality"],"NO_FIX");
        assert!(e.data.get("lat").is_none());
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
