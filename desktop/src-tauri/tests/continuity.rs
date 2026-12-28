use akub_command::sync::coordinator::*;
use rusqlite::Connection;
use serde_json::json;
fn setup() -> (Connection, String) {
    let mut c = Connection::open_in_memory().unwrap();
    c.execute_batch(include_str!("../migrations/001.sql"))
        .unwrap();
    c.execute_batch(include_str!("../migrations/002_saved_rooms.sql"))
        .unwrap();
    c.execute_batch(include_str!("../migrations/003_master.sql"))
        .unwrap();
    put(&c, "identity", "installation").unwrap();
    assert!(enter(&mut c, "AKUB-2204", "DRILL", true, "0000").is_err());
    let h = enter(&mut c, " akub-2204 ", "DRILL", true, "2494").unwrap();
    assert_eq!(h, hash("AKUB-2204"));
    (c, h)
}
#[test]
fn relay_and_cloud_replay() {
    let (mut c, h) = setup();
    let mut e = Event::new(
        "12345678",
        "rf-1",
        "MSG",
        now(),
        "MESH",
        json!({"text":"Hazır"}),
    );
    assert!(ingest(&mut c, &h, &e).unwrap());
    assert!(!ingest(&mut c, &h, &e).unwrap());
    e.source = "CLOUD".into();
    e.packet = "fs-1".into();
    assert!(!ingest(&mut c, &h, &e).unwrap());
    assert_eq!(snapshot(&mut c, 0, &h).unwrap()["queued"], 0);
    c.execute("UPDATE rooms SET bridge=1", []).unwrap();
    e.source = "MESH".into();
    e.packet = "rf-2".into();
    e.data = json!({"text":"Yeni"});
    assert!(ingest(&mut c, &h, &e).unwrap());
    assert!(next(&c, &room(&c).unwrap(), false).unwrap().is_some());
    assert!(audit(&mut c, &h, 1, "DELETE", "test").is_err());
}
#[test]
fn transactional_queue() {
    let (mut c, h) = setup();
    assert!(local(&mut c, &h, "MSG", json!({"text":"X".repeat(130)})).is_err());
    local(&mut c, &h, "MSG", json!({"text":"Komuta"})).unwrap();
    let r = room(&c).unwrap();
    let (id, _, e) = next(&c, &r, true).unwrap().unwrap();
    mark(&c, id, true).unwrap();
    assert!(next(&c, &r, true).unwrap().is_none());
    assert_eq!(next(&c, &r, false).unwrap().unwrap().2.id, e.id);
    assert!(audit(&mut c, &h, e.id, "DELETE", "test").is_err());
    assert_eq!(next(&c, &r, false).unwrap().unwrap().1, "put");
    assert!(c.execute("DELETE FROM events", []).is_err());
}
#[test]
fn real_protected() {
    let (mut c, _) = setup();
    let h = enter(&mut c, "AKUB-5555", "REAL", false, "").unwrap();
    local(&mut c, &h, "MSG", json!({"text":"test"})).unwrap();
    assert!(audit(&mut c, &h, 1, "DELETE", "test").is_err());
    assert!(c.execute("UPDATE rooms SET mode='DRILL'", []).is_err());
    assert_eq!(SyncCoordinator::state(true, false), "MESH_CONTINUOUS");
    assert_eq!(SyncCoordinator::state(true, true), "HYBRID_LIVE");
    assert_eq!(SyncCoordinator::state(false, true), "CLOUD_ONLY_FALLBACK");
}
#[test]
fn sector_geometry_audit_and_formats() {
    let (mut c, h) = setup();
    let p = |x: i32, y: i32| json!({"lat":x,"lon":y});
    let sector = |points: serde_json::Value| json!({"name":"A","stage":"PENDING","points":points});
    assert!(local(
        &mut c,
        &h,
        "POLY",
        sector(json!([p(0, 0), p(1, 1), p(1, 0), p(0, 1)]))
    )
    .is_err());
    local(
        &mut c,
        &h,
        "POLY",
        sector(json!([p(0, 0), p(1, 0), p(0, 1)])),
    )
    .unwrap();
    let mut site = json!({"code":"A-1","asr":2,"triage":"A","status":"ACTIVE","lat":2,"lon":0,"living":0,"deceased":0,"trapped":1,"hazardsMask":1});
    assert!(local(&mut c, &h, "SEC", site.clone()).is_err());
    site["lat"] = json!(0.5);
    site["trapped"] = json!(null);
    site["team"] = json!("AKUB 22");
    site["living"] = json!(null);
    assert!(local(&mut c, &h, "SEC", site.clone()).is_err());
    site["living"] = json!(0);
    local(&mut c, &h, "SEC", site).unwrap();
    let data = &snapshot(&mut c, 0, &h).unwrap()["events"][1]["data"];
    assert_eq!(data["living"], 0);
    assert_eq!(data["team"], "AKUB 22");
    assert_eq!(data.get("trapped"), Some(&json!(null)));
    assert!(audit(&mut c, &h, 1, "DELETE", "test").is_err());
    for fmt in ["html", "gpx", "kml", "csv"] {
        let text = akub_command::export::report::render(&c, &h, fmt).unwrap();
        assert!(text.contains("A-1"));
    }
    assert!(audit(&mut c, &h, 2, "DELETE", "test").is_err());
    assert!(audit(&mut c, &h, 1, "DELETE", "test").is_err());
}
#[test]
fn recovery_after_restart() {
    let path = std::env::temp_dir().join(format!("{}.sqlite", uuid::Uuid::new_v4()));
    let hub = Hub(path.clone());
    hub.init().unwrap();
    let mut c = hub.connect().unwrap();
    let h = enter(&mut c, "AKUB-5678", "REAL", true, "2494").unwrap();
    local(&mut c, &h, "MSG", json!({"text":"Deneme"})).unwrap();
    local(
        &mut c,
        &h,
        "SOS",
        json!({"text":"Acil","name":"Ada","role":"Arama","lat":40,"lon":35}),
    )
    .unwrap();
    drop(c);
    hub.init().unwrap();
    let mut c = hub.connect().unwrap();
    let s = snapshot(&mut c, 0, &h).unwrap();
    assert_eq!(s["queued"], 4);
    assert_eq!(
        next(&c, &room(&c).unwrap(), true).unwrap().unwrap().2.kind,
        "SOS"
    );
    drop(c);
    std::fs::remove_file(path).unwrap();
}
