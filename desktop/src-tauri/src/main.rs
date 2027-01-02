#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]
use akub_command::{
    export::report,
    map::mbtiles,
    serial::meshtastic,
    sync::{audit, cloud, coordinator::*, master},
};
use anyhow::{bail, ensure, Context, Result};
use rfd::FileDialog;
use rusqlite::params;
use serde_json::{json, Value as V};
use std::{fs, path::Path};
use tauri::Manager;

fn execute(hub: Hub, op: &str, b: V) -> Result<V> {
    let mut c = hub.connect()?;
    let s = |key: &str| b[key].as_str().unwrap_or_default();
    let h = s("hash");
    match op {
        "command_trust" => {
            ensure!(room(&c)?.hash==h && b["confirmed"]==true,"Oda veya onay geçersiz");
            let key=lease_key(&c,h)?;
            put(&c,&key,"")?;
            if b["enable"]==true {
                require_cloud()?;
                cloud::authorize(&c,h,None)?;
                ensure!(!get(&c,"cloudUid")?.is_empty() && room(&c)?.hash==h,"Önce Firebase bağlantısını doğrulayın");
                put(&c,&key,&now().to_string())?;
            }
        }
        "map_trail" => {
            ensure!(room(&c)?.hash == h, "Oda değişti");
            let id = s("person");
            ensure!(!id.is_empty(), "Personel seçilmedi");
            let mut query = c.prepare(
                "SELECT json_extract(e.data,'$.lat') AS lat, json_extract(e.data,'$.lon') AS lon
                 FROM events e
                 LEFT JOIN links l ON l.room=e.room AND l.node=e.sender
                 WHERE e.room=?1 AND COALESCE(l.sender,e.sender)=?2 AND e.kind IN ('LOC','RADIO')
                 AND NOT EXISTS (SELECT 1 FROM audit a WHERE a.room=e.room AND a.event=e.seq AND a.action='DELETE')
                 AND lat BETWEEN -90 AND 90 AND lon BETWEEN -180 AND 180
                 AND COALESCE(json_extract(e.data,'$.positionTime'),e.ts)>0
                 ORDER BY COALESCE(json_extract(e.data,'$.positionTime'),e.ts),e.seq"
            )?;
            let mut trail = Vec::new();
            for row in query.query_map(params![h,id], |r| Ok([r.get::<_,f64>(0)?,r.get::<_,f64>(1)?]))? {
                let point = row?;
                if trail.last() != Some(&point) { trail.push(point); }
            }
            return Ok(json!(trail));
        }
        "snapshot" => {
            return snapshot_since(
                &mut c,
                b["after"].as_i64().unwrap_or(0),
                h,
                b["revision"].as_i64().unwrap_or(0),
            )
        }
        "enter" => {
            enter_with_ttl(&mut c, s("code"), s("mode"), b["create"] == true, s("pass"), b["hours"].as_i64().unwrap_or(72))?;
        }
        _ => {
            let r = room(&c)?;
            ensure!(r.hash == h, "Oda değişti");
            if !r.writable() {
                ensure!(matches!(op,"leave"|"tiles"|"load"|"export"|"retry_firebase"|"extend"),"Arşiv salt okunur");
            }
            match op {
                "close" | "extend" => {
                    ensure!(b["confirmed"] == true && s("pass") == "2494","Komuta onayı gerekli");
                    let hours = if op=="close" { 0 } else {
                        let n = b["hours"].as_i64().context("Saat girin")?;
                        ensure!(r.mode=="DRILL" && (1..=72).contains(&n),"Geçersiz tatbikat süresi");
                        n
                    };
                    cloud::lifecycle(&c,h,hours)?;
                }
                "retry_firebase" => {
                    require_cloud()?;
                    put(&c, "manualSync", &uuid::Uuid::new_v4().to_string())?;
                }
                "leave" => {
                    put(&c, "room", "")?;
                }
                "create" => local(&mut c, h, s("kind"), b["data"].clone())?,
                "audit" => {
                    if !mesh_only() {cloud::authorize(&c,h,None)?;}
                    audit(
                    &mut c,
                    h,
                    b["id"].as_i64().context("Kayıt seçin")?,
                    s("action"),
                    s("reason"),
                    )?;
                }
                "config" => {
                    let tx = c.transaction()?;
                    let v = &b["value"];
                    let key = s("key");
                    match key {
                        "lan" => {
                            let secret = if v == true {
                                uuid::Uuid::new_v4().simple().to_string()
                            } else {
                                String::new()
                            };
                            put(&tx, &format!("lan-{h}"), &secret)?;
                            let enabled:bool=tx.query_row("SELECT EXISTS(SELECT 1 FROM settings WHERE k LIKE 'lan-%' AND length(v)=32)",[],|row|row.get(0))?;
                            put(&tx, "lanEnabled", if enabled { "1" } else { "0" })?;
                        }
                        "bridge" => bail!("Taşıyıcılar arası köprü kapalı"),
                        "cloud" => {
                            require_cloud()?;
                            let on = v.as_bool().context("Seçim gerekli")?;
                            tx.execute(
                                &format!("UPDATE rooms SET {key}=? WHERE hash=?"),
                                params![on, h],
                            )?;
                            if key == "cloud" {
                                put(&tx, "cloud", "")?;
                                put(&tx, "cloudError", "")?;
                            }
                        }
                        "port" | "channel" => {
                            ensure!(mesh_only(),"USB için LoRa Mesh modunu seçin");
                            if key == "port" {
                                let ports: Vec<String> =
                                    serde_json::from_str(&get(&tx, "ports")?).unwrap_or_default();
                                ensure!(
                                    v == "" || ports.iter().any(|p| v == p),
                                    "Bağlantı noktası bulunamadı"
                                );
                                tx.execute(
                                    "UPDATE rooms SET port=? WHERE hash=?",
                                    params![s("value"), h],
                                )?;
                                put(&tx,"channelWarning","")?;
                            } else {
                                put(&tx,"channelWarning","")?;
                                let n = v.as_u64().context("Kanal seçin")?;
                                ensure!(n < 8);
                                tx.execute(
                                    "UPDATE rooms SET channel=? WHERE hash=?",
                                    params![n, h],
                                )?;
                            }
                            put(&tx, "mesh", "")?;
                            put(&tx, "meshError", "")?;
                        }
                        "base" => {
                            akub_command::protocol::akub_mesh::point(v)?;
                            tx.execute(
                                "UPDATE rooms SET base=? WHERE hash=?",
                                params![v.to_string(), h],
                            )?;
                        }
                        _ => bail!("Ayar tanınmadı"),
                    }
                    tx.commit()?;
                }
                "link" => {
                    let node = s("node");
                    let id = s("sender");
                    ensure!(
                        regex::Regex::new("^![0-9a-f]{8}$")?.is_match(node),
                        "Cihaz kimliği geçersiz"
                    );
                    if id.is_empty() {
                        c.execute(
                            "DELETE FROM links WHERE room=? AND node=?",
                            params![h, node],
                        )?;
                    } else {
                        ensure!(
                            regex::Regex::new("^[0-9a-f]{8}$")?.is_match(id),
                            "Uygulama kimliği geçersiz"
                        );
                        c.execute("INSERT INTO links VALUES(?,?,?) ON CONFLICT(room,node) DO UPDATE SET sender=excluded.sender",params![h,node,id]).context("Bu personel zaten eşleştirilmiş")?;
                    }
                }
                "tiles" => {
                    let dialog = FileDialog::new().set_title("Çevrimdışı harita seçin");
                    if let Some(p) = if b["folder"] == true {
                        dialog.pick_folder()
                    } else {
                        dialog.add_filter("MBTiles", &["mbtiles"]).pick_file()
                    } {
                        mbtiles::validate(&p)?;
                        let tx = c.transaction()?;
                        put(&tx, "tiles", p.to_str().context("Dosya yolu geçersiz")?)?;
                        put(&tx, "tileCenter", &json!(mbtiles::center(&p)).to_string())?;
                        tx.commit()?;
                        return Ok(json!(true));
                    }
                }
                "load" => {
                    if let Some(p) = FileDialog::new()
                        .set_title("Katman aç")
                        .add_filter("GPS", &["gpx", "kml"])
                        .pick_file()
                    {
                        ensure!(
                            fs::metadata(&p)?.len() <= 8000000,
                            "Katman 8 MB sınırını aşıyor"
                        );
                        return Ok(json!(fs::read_to_string(p)?));
                    }
                }
                "export" => {
                    let f = s("format");
                    ensure!(matches!(f, "gpx" | "kml" | "html" | "csv"));
                    let history = match s("mode") {
                        "current"=>false, "history"=>true, _=>bail!("Rapor kapsamını seçin"),
                    };
                    let preview=report::prepare(&c,h,f,history)?;
                    let answer=rfd::MessageDialog::new()
                        .set_title("Dışa aktarmayı onaylayın")
                        .set_description(&preview.summary)
                        .set_buttons(rfd::MessageButtons::OkCancel).show();
                    if answer != rfd::MessageDialogResult::Ok { return Ok(V::Null); }
                    if let Some(p) = FileDialog::new()
                        .set_title("Raporu kaydet")
                        .set_file_name(format!("{}-{}.{}", r.code, now(), f))
                        .add_filter(f, &[f])
                        .save_file()
                    {
                        ensure!(
                            p.extension().is_some_and(|x| x.eq_ignore_ascii_case(f)),
                            "Dosya uzantısını kontrol edin"
                        );
                        ensure!(room(&c)?.hash==h,"Oda değişti");
                        fs::write(p, preview.body)?;
                        return Ok(json!(true));
                    }
                }
                _ => bail!("Bilinmeyen komut"),
            }
        }
    }
    Ok(V::Null)
}
async fn perform<T: Send + 'static>(
    action: impl FnOnce() -> Result<T> + Send + 'static,
) -> Result<T, String> {
    tauri::async_runtime::spawn_blocking(action)
        .await
        .map_err(|_| "İşlem kesildi".to_owned())?
        .map_err(|e| e.to_string())
}
#[tauri::command]
fn lock_transport(app:tauri::AppHandle,hub:tauri::State<'_,Hub>,mode:String,confirmed:bool)->Result<(),String>{
    if !confirmed || !matches!(mode.as_str(),LORA|FIREBASE) {return Err("Bağlantı onayı gerekli".into())}
    hub.connect().and_then(|c|put(&c,"transport",&mode)).map_err(|e|e.to_string())?;
    app.restart()
}
#[tauri::command]
async fn delete_saved_room(
    hub: tauri::State<'_, Hub>,
    room_hash: String,
    local_only: bool,
    passcode: String,
    confirmed: bool,
) -> Result<String, String> {
    let h = hub.inner().clone();
    perform(move || {
        ensure!(confirmed && passcode=="2494","Komuta onayı gerekli");
        ensure!(local_only == mesh_only(), "Bağlantı modu değişti. Silme kapsamını yeniden onaylayın.");
        if !local_only {
            cloud::authorize(&h.connect()?,&room_hash,None)?;
        }
        master::delete(&h, &room_hash, "room", &room_hash, &passcode, confirmed)
    }).await
}
#[tauri::command]
async fn delete_entity_and_queue_sync(
    hub: tauri::State<'_, Hub>,
    room_hash: String,
    entity_type: String,
    entity_id: String,
    passcode: String,
    confirmed: bool,
) -> Result<String, String> {
    let h = hub.inner().clone();
    perform(move || {
        ensure!(entity_type != "room" && confirmed && passcode=="2494","Komuta onayı gerekli");
        cloud::authorize(&h.connect()?,&room_hash,None)?;
        if matches!(entity_type.as_str(),"sector"|"worksite") {
            return cloud::locked_delete(&h,&room_hash,&entity_type,&entity_id,&passcode,confirmed);
        }
        master::delete(
            &h,
            &room_hash,
            &entity_type,
            &entity_id,
            &passcode,
            confirmed,
        )
    })
    .await
}
#[tauri::command]
async fn verify_deletion_sync(hub: tauri::State<'_, Hub>, room_hash: String) -> Result<V, String> {
    let h = hub.inner().clone();
    perform(move || { require_cloud()?; cloud::verify_deletion_sync(&h, &room_hash) }).await
}
#[tauri::command]
async fn deletion_audit(
    hub: tauri::State<'_, Hub>,
    room_hash: String,
    action: String,
) -> Result<V, String> {
    let h = hub.inner().clone();
    perform(move || {
        ensure!(
            akub_command::protocol::akub_mesh::hex(&room_hash, 64),
            "Oda geçersiz"
        );
        let c = h.connect()?;
        match action.as_str() {
            "retry" => {
                audit::retry(&c, &room_hash)?;
            }
            "json" | "csv" => {
                let tx=c.unchecked_transaction()?;
                let count:i64=tx.query_row("SELECT count(*) FROM deletion_audit_log WHERE room_hash=?",[&room_hash],|row|row.get(0))?;
                ensure!(count>0 || get(&tx,"room")?==room_hash,"Oda seçimini kontrol edin");
                let data=audit::export(&tx,&room_hash,&action)?;
                tx.commit()?;
                if rfd::MessageDialog::new().set_title("Silme denetimi")
                    .set_description(format!("Seçili oda {} • {} denetim kaydı",&room_hash[..12],count))
                    .set_buttons(rfd::MessageButtons::OkCancel).show()!=rfd::MessageDialogResult::Ok {
                    return Ok(V::Null);
                }
                let Some(path) = FileDialog::new()
                    .set_title("Silme denetimini dışa aktar")
                    .add_filter("Denetim", &[&action])
                    .set_file_name(format!("akub-denetim-{}.{}", &room_hash[..8], action))
                    .save_file()
                else {
                    return Ok(V::Null);
                };
                ensure!(
                    path.extension().and_then(|s| s.to_str()) == Some(action.as_str()),
                    "Dosya uzantısı geçersiz"
                );
                use std::io::Write;
                let mut file = fs::File::create_new(path).context("Yeni bir dosya adı seçin")?;
                file.write_all(&data)?;
                file.sync_all()?;
            }
            "read" => {}
            _ => bail!("İşlem geçersiz"),
        }
        audit::report(&c, &room_hash)
    })
    .await
}
#[tauri::command]
async fn backup_and_sync(hub: tauri::State<'_, Hub>) -> Result<String, String> {
    let h = hub.inner().clone();
    perform(move || master::backup_and_sync(&h)).await
}
#[tauri::command]
async fn dispatch(hub: tauri::State<'_, Hub>, op: String, body: V) -> Result<V, String> {
    let h = hub.inner().clone();
    tauri::async_runtime::spawn_blocking(move || execute(h, &op, body))
        .await
        .map_err(|_| "İşlem kesildi".to_string())?
        .map_err(|e| e.to_string())
}
fn tile(h: &Hub, path: &str) -> Result<(&'static str, Vec<u8>)> {
    let xyz = path
        .trim_matches('/')
        .split('/')
        .map(str::parse::<u32>)
        .collect::<Result<Vec<_>, _>>()?;
    ensure!(xyz.len() == 3);
    let src = get(&h.connect()?, "tiles")?;
    ensure!(!src.is_empty());
    mbtiles::tile(Path::new(&src), xyz[0], xyz[1], xyz[2])
}
fn main() {
    tauri::Builder::default()
        .setup(|app| {
            let dir = app.path().app_data_dir()?;
            fs::create_dir_all(&dir)?;
            let h = Hub(dir.join("command.sqlite"));
            h.init()?;
            init_transport(&h.connect()?)?;
            app.manage(h.clone());
            if mesh_only() {meshtastic::start(h)} else {cloud::start(h)}
            Ok(())
        })
        .register_asynchronous_uri_scheme_protocol("akubtile", |ctx, req, responder| {
            let h = ctx.app_handle().state::<Hub>().inner().clone();
            tauri::async_runtime::spawn_blocking(move || {
                let (status, mime, body) = match tile(&h, req.uri().path()) {
                    Ok((mime, d)) => (200, mime, d),
                    Err(_) => (404, "text/plain", vec![]),
                };
                responder.respond(
                    tauri::http::Response::builder()
                        .status(status)
                        .header("Content-Type", mime)
                        .header("Cache-Control", "no-store")
                        .header("X-Content-Type-Options", "nosniff")
                        .body(body)
                        .unwrap(),
                );
            });
        })
        .invoke_handler(tauri::generate_handler![
            lock_transport,
            dispatch,
            delete_saved_room,
            delete_entity_and_queue_sync,
            verify_deletion_sync,
            deletion_audit,
            backup_and_sync
        ])
        .run(tauri::generate_context!())
        .expect("Komuta merkezi başlatılamadı");
}
