use akub_command::sync::{coordinator::*, master};
use rusqlite::Connection;
use serde_json::json;
struct Fixture(Hub);
impl Fixture {
    fn new() -> Self {
        let d = std::env::temp_dir().join(uuid::Uuid::new_v4().to_string());
        std::fs::create_dir(&d).unwrap();
        let h = Hub(d.join("command.sqlite"));
        let c = h.connect().unwrap();
        c.execute_batch(include_str!("../migrations/001.sql"))
            .unwrap();
        c.execute_batch(include_str!("../migrations/002_saved_rooms.sql"))
            .unwrap();
        put(&c, "identity", "old-user").unwrap();
        drop(c);
        h.init().unwrap();
        Self(h)
    }
}
impl Drop for Fixture {
    fn drop(&mut self) {
        let p = self.0 .0.parent().unwrap();
        assert_eq!(p.parent(), Some(std::env::temp_dir().as_path()));
        assert!(uuid::Uuid::parse_str(p.file_name().unwrap().to_str().unwrap()).is_ok());
        let _ = std::fs::remove_dir_all(p);
    }
}
fn count(c: &Connection, table: &str) -> i64 {
    c.query_row(&format!("SELECT count(*) FROM {table}"), [], |r| r.get(0))
        .unwrap()
}
#[test]
fn both_modes_require_confirmation_backup_and_queue() {
    for mode in ["REAL", "DRILL"] {
        let f = Fixture::new();
        let hub = &f.0;
        let mut c = hub.connect().unwrap();
        let h = enter(&mut c, "AKUB-1111", mode, false, "").unwrap();
        let poly = json!({"name":"A","stage":"ACTIVE","points":[{"lat":40,"lon":30},{"lat":41,"lon":30},{"lat":40,"lon":31}]});
        local(&mut c, &h, "POLY", poly.clone()).unwrap();
        let site = Event::new(
            "abcd1234",
            "radio",
            "SEC",
            now(),
            "MESH",
            json!({"code":"A-1","lat":40.2,"lon":30.2,"asr":3,"triage":"B","status":"ACTIVE"}),
        );
        assert!(ingest(&mut c, &h, &site).unwrap());
        assert!(master::delete(hub, &h, "sector", "A", "2494", true).is_err());
        assert!(master::delete(hub, &h, "worksite", "A-1", "1111", true).is_err());
        assert!(master::delete(hub, &h, "worksite", "A-1", "2494", false).is_err());
        assert!(c.execute("DELETE FROM events", []).is_err());
        let file = master::delete(hub, &h, "worksite", "A-1", "2494", true).unwrap();
        assert_eq!(
            master::delete(hub, &h, "worksite", "A-1", "2494", true).unwrap(),
            file
        );
        assert_eq!(count(&c, "deletion_audit_log"), 1);
        let copy = Connection::open(file).unwrap();
        assert_eq!(count(&copy, "events"), 2);
        assert_eq!(count(&copy, "sync_deletions"), 0);
        assert_eq!(count(&c, "events"), 1);
        assert_eq!(count(&c, "sync_deletions"), 1);
        assert!(!ingest(&mut c, &h, &site).unwrap());
        master::delete(hub, &h, "sector", "A", "2494", true).unwrap();
        assert!(local(&mut c, &h, "POLY", poly).is_err());
        assert!(master::delete(hub, &h, "room", &h, "2494", true).is_err());
        local(&mut c, &h, "MSG", json!({"text":"Test"})).unwrap();
        let keep = enter(&mut c, "AKUB-1234", "DRILL", false, "").unwrap();
        let old = master::delete(hub, &h, "room", &h, "2494", true).unwrap();
        assert_eq!(count(&Connection::open(old).unwrap(), "rooms"), 2);
        assert_eq!(room(&c).unwrap().hash, keep);
        assert_eq!(count(&c, "deletion_audit_log"), 3);
        assert_eq!(count(&c, "outbox"), 0);
        assert_eq!(count(&c, "events"), 0);
        assert!(enter(&mut c, "AKUB-1111", mode, false, "").is_err());
        hub.init().unwrap();
        assert_eq!(master::summary(&c).unwrap()["pending"], 3);
        assert_eq!(get(&c, "identity").unwrap(), "old-user");
        assert_eq!(count(&c, "pragma_foreign_key_check"), 0);
    }
}
#[test]
fn rollback_preserves_member_and_queue() {
    let f = Fixture::new();
    let hub = &f.0;
    let mut c = hub.connect().unwrap();
    let h = enter(&mut c, "AKUB-1111", "REAL", false, "").unwrap();
    let e = Event::new(
        "!abcd1234",
        "rf-02",
        "RADIO",
        now(),
        "MESH",
        json!({"lat":41,"lon":29}),
    );
    ingest(&mut c, &h, &e).unwrap();
    c.execute_batch(
        "CREATE TRIGGER fail BEFORE DELETE ON events BEGIN SELECT RAISE(ABORT,'test'); END;",
    )
    .unwrap();
    assert!(master::delete(hub, &h, "member", "!abcd1234", "2494", true).is_err());
    assert_eq!(count(&c, "events"), 1);
    assert_eq!(count(&c, "sync_deletions"), 0);
    assert_eq!(count(&c, "deletion_audit_log"), 0);
    assert_eq!(
        std::fs::read_dir(hub.0.parent().unwrap().join("backups"))
            .unwrap()
            .count(),
        0
    );
    c.execute_batch("DROP TRIGGER fail; CREATE TRIGGER reject_audit BEFORE INSERT ON deletion_audit_log BEGIN SELECT RAISE(ABORT,'audit fault'); END;").unwrap();
    assert!(master::delete(hub, &h, "member", "!abcd1234", "2494", true).is_err());
    assert_eq!(count(&c, "events"), 1);
    assert_eq!(count(&c, "sync_deletions"), 0);
    c.execute_batch("DROP TRIGGER reject_audit;").unwrap();
    master::delete(hub, &h, "member", "!abcd1234", "2494", true).unwrap();
    assert_eq!(count(&c, "deletion_audit_log"), 1);
    let path: String = c
        .query_row("SELECT backup_path FROM deletion_audit_log", [], |r| {
            r.get(0)
        })
        .unwrap();
    assert_eq!(count(&Connection::open(path).unwrap(), "events"), 1);
    assert!(!ingest(&mut c, &h, &e).unwrap());
    assert_eq!(count(&c, "events"), 0);
}
#[test]
fn backup_failure_stops_delete() {
    let f = Fixture::new();
    let h = &f.0;
    let mut c = h.connect().unwrap();
    let id = enter(&mut c, "AKUB-1111", "REAL", false, "").unwrap();
    put(&c, "room", "").unwrap();
    std::fs::write(h.0.parent().unwrap().join("backups"), b"blocked").unwrap();
    assert!(master::delete(h, &id, "room", &id, "2494", true).is_err());
    assert_eq!(count(&c, "rooms"), 1);
    assert_eq!(count(&c, "sync_deletions"), 0);
}

#[test]
fn point_replay_and_collision() {
    let f=Fixture::new();
    let hub=&f.0;
    let mut c=hub.connect().unwrap();
    let h=enter(&mut c,"AKUB-2345","REAL",false,"").unwrap();
    let pin=|uid:&str,sec:i64| {
        let mut e=Event::new(uid,&format!("fs-{uid}_pin_7-2026-01-01T00:00:0{sec}Z"),"PIN",now()+sec,"CLOUD",json!({"id":7,"kind":"BASE","lat":40,"lon":29}));
        e.author=uid.into();
        e
    };
    for e in [pin("alpha",1),pin("alpha",2),pin("bravo",3)] {assert!(ingest(&mut c,&h,&e).unwrap());}
    let id="alpha_pin_7";
    assert!(master::delete(hub,&h,"point",id,"1111",true).is_err());
    let receipt=master::delete(hub,&h,"point",id,"2494",true).unwrap();
    assert_eq!(receipt,master::delete(hub,&h,"point",id,"2494",true).unwrap());
    assert_eq!(count(&c,"events"),1);
    assert_eq!(count(&c,"sync_deletions"),1);
    assert_eq!(count(&c,"deletion_audit_log"),1);
    assert!(!ingest(&mut c,&h,&pin("alpha",4)).unwrap());
    assert_eq!(c.query_row("SELECT author FROM events",[],|r|r.get::<_,String>(0)).unwrap(),"bravo");
    assert_eq!(c.query_row("SELECT firebase_path FROM sync_deletions",[],|r|r.get::<_,String>(0)).unwrap(),format!("rooms/{h}/entries/{id}"));
    assert_eq!(count(&Connection::open(receipt).unwrap(),"events"),3);
}
