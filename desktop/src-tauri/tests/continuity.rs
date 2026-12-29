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

#[test]
fn scoped_snapshot_and_history() {
    use akub_command::export::report::prepare;
    let (mut c,h)=setup();
    let other=enter(&mut c,"AKUB-9999","DRILL",true,"2494").unwrap();
    local(&mut c,&other,"PIN",json!({"kind":"INCIDENT","name":"OTHER_ROOM","lat":40,"lon":27})).unwrap();
    put(&c,"room",&h).unwrap();
    assert!(prepare(&c,&other,"csv",true).is_err());
    local(&mut c,&h,"POLY",json!({"name":"A","stage":"ACTIVE","points":[{"lat":0,"lon":0},{"lat":1,"lon":0},{"lat":0,"lon":1}]})).unwrap();
    let full = json!({"code":"A-1","team":"FULL","asr":2,"triage":"A","status":"ACTIVE","lat":0.4,"lon":0.1,
        "living":3,"deceased":0,"trapped":null,"hazardsMask":9});
    local(&mut c,&h,"SEC",full).unwrap();
    let patch=Event::new("12345678","rf-1","SEC",now()+100,"MESH",
        json!({"code":"A-1","status":"CLEARED","asr":3,"triage":"B","lat":0.4,"lon":0.1}));
    ingest(&mut c,&h,&patch).unwrap();
    local(&mut c,&h,"MSG",json!({"text":"AUDIT_ONLY"})).unwrap();
    for f in ["gpx","kml","csv","html"] {
        let current=prepare(&c,&h,f,false).unwrap();
        let history=prepare(&c,&h,f,true).unwrap();
        assert!(current.summary.contains("1 çalışma alanı"));
        assert!(history.summary.contains("2 çalışma alanı"));
        assert!(!current.body.contains("OTHER_ROOM") && !history.body.contains("OTHER_ROOM"));
        assert!(history.body.contains("AUDIT_ONLY") && !current.body.contains("AUDIT_ONLY"));
        assert!(current.body.contains("CLEARED"));
        if f=="gpx" { assert!(current.body.contains("L 3 • D 0 • Beklenen ? • Risk maskesi 9")); }
        else { assert!(current.body.contains("FULL")); }
    }
}

#[test]
fn sos_lifecycle_and_delivery_are_independent() {
    let (mut c,h)=setup();
    for _ in 0..2 {
        local(&mut c,&h,"SOS",json!({"text":"Acil","name":"Ada","role":"Arama","lat":40,"lon":35})).unwrap();
    }
    assert!(audit(&mut c,&h,1,"ACK","").is_err());
    let (job,_,e)=next(&c,&room(&c).unwrap(),true).unwrap().unwrap();
    mark(&c,job,true).unwrap();
    assert!(next(&c,&room(&c).unwrap(),false).unwrap().is_some());
    let (_,_,second)=next(&c,&room(&c).unwrap(),true).unwrap().unwrap();
    assert_ne!(second.data["sosId"],e.data["sosId"]);
    assert!(audit(&mut c,&h,1,"CLOSED","").is_err());
    for phase in ["ACKED_BY_CMD","IN_PROGRESS","CLOSED"] {
        audit(&mut c,&h,1,phase,"").unwrap();
        assert!(audit(&mut c,&h,1,phase,"").is_err());
    }
    let path:String=c.query_row("SELECT group_concat(action,',') FROM (SELECT action FROM audit WHERE event=1 ORDER BY seq)",[],|q|q.get(0)).unwrap();
    assert_eq!(path,"CREATED,QUEUED,RADIO_SENT,ACKED_BY_CMD,IN_PROGRESS,CLOSED");
}

#[test]
fn duplicate_sos_records_both_receipts_once() {
    let (mut c,h)=setup();
    let mut e=Event::new("89abcdef","rf-123","SOS",now(),"MESH",
        json!({"sosId":"abcdef0123456789","lat":41,"lon":26,"text":"Acil"}));
    assert!(ingest(&mut c,&h,&e).unwrap());
    e.source="CLOUD".into();
    e.packet="fs-123".into();
    e.ts+=50;
    assert!(!ingest(&mut c,&h,&e).unwrap());
    assert!(!ingest(&mut c,&h,&e).unwrap());
    let counts:(i64,i64)=c.query_row("SELECT count(DISTINCT event),count(*) FROM audit WHERE action IN ('RADIO_SENT','FIREBASE_SENT')",[],|r|Ok((r.get(0)?,r.get(1)?))).unwrap();
    assert_eq!(counts,(1,2));
}

#[test]
fn tactical_points_require_a_current_containing_sector() {
    let (mut c,h)=setup();
    let mut pin=json!({"sector":"A","kind":"BASE","name":"QA","lat":40.1,"lon":29.1});
    assert!(local(&mut c,&h,"PIN",pin.clone()).is_err());
    local(&mut c,&h,"POLY",json!({"name":"A","stage":"ACTIVE","points":[{"lat":40,"lon":29},{"lat":41,"lon":29},{"lat":40,"lon":30}]})).unwrap();
    assert!(local(&mut c,&h,"PIN",pin.clone()).is_err());
    pin["sectorId"]=json!(c.query_row("SELECT json_extract(data,'$.uid') FROM events WHERE kind='POLY'",[],|r|r.get::<_,String>(0)).unwrap());
    for category in ["BASE","CLUE","HAZARD","OTHER"] {
        pin["kind"]=json!(category);
        local(&mut c,&h,"PIN",pin.clone()).unwrap();
        let mut outside=pin.clone();
        outside["lat"]=json!(42);
        assert!(local(&mut c,&h,"PIN",outside).is_err());
    }
}
