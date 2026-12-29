use super::*;
use std::io::{BufRead, BufReader, Read, Write};
fn queue() -> Result<Connection> {
    let c = Connection::open_in_memory()?;
    for sql in [
        include_str!("../../migrations/001.sql"),
        include_str!("../../migrations/002_saved_rooms.sql"),
        include_str!("../../migrations/003_master.sql"),
        include_str!("../../migrations/004_audit.sql"),
    ] {
        c.execute_batch(sql)?;
    }
    c.execute("INSERT INTO sync_deletions(entity_type,entity_id,room_hash,actor,deleted_at_ms,firebase_path,backup,targets) VALUES('room',?1,?1,'desktop_command',1,'rooms/x','copy','{}')",["a".repeat(64)])?;
    Ok(c)
}
fn simulate<T>(responses: Vec<(u16, V)>, f: impl FnOnce(Mirror) -> Result<T>) -> Result<T> {
    let server = std::net::TcpListener::bind("127.0.0.1:0")?;
    let url = format!("http://{}", server.local_addr()?);
    let handler = thread::spawn(move || -> Result<()> {
        for (code, body) in responses {
            let (mut stream, _) = server.accept()?;
            let mut reader = BufReader::new(&stream);
            let mut len = 0;
            loop {
                let mut line = String::new();
                if reader.read_line(&mut line)? == 0 || line.trim().is_empty() {
                    break;
                }
                if let Some(n) = line.to_lowercase().strip_prefix("content-length: ") {
                    len = n.trim().parse()?;
                }
            }
            reader.read_exact(&mut vec![0; len])?;
            if code == 0 {
                thread::sleep(Duration::from_millis(500));
                continue;
            }
            write!(
                stream,
                "HTTP/1.1 {code} Test\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                body.to_string().len(),
                body
            )?;
        }
        Ok(())
    });
    let client = Client::builder()
        .no_proxy()
        .timeout(Duration::from_millis(300))
        .build()?;
    let auth = Auth {
        uid: "cmd".into(),
        token: "test".into(),
        until: 0,
    };
    let out = f(Mirror {
        client: &client,
        auth: &auth,
        api: &url,
    })?;
    handler.join().unwrap()?;
    Ok(out)
}
fn http(code: u16) -> (u16, V) {
    (code, json!({}))
}
#[test]
fn absent_drains_and_exports() -> Result<()> {
    let c = queue()?;
    let j = next_job(&c)?.unwrap();
    simulate(vec![http(200), http(404), http(404), http(404), http(404)], |m| {
        finish(&c, &j, m.run(&j))
    })?;
    assert_eq!(crate::sync::master::summary(&c)?["pending"], 0);
    use crate::sync::audit::*;
    assert_eq!(report(&c, &j.room)?["counts"]["already_absent"], 1);
    let data: V = serde_json::from_slice(&export(&c, &j.room, "json")?)?;
    assert_eq!(data[0]["status"], "pending");
    assert!(data[1]["synced_at_ms"].is_number());
    assert!(String::from_utf8(export(&c, &j.room, "csv")?)?.contains("already_absent"));
    assert!(c.execute("DELETE FROM deletion_audit_log", []).is_err());
    Ok(())
}
#[test]
fn transient_backoff_then_success() -> Result<()> {
    let c = queue()?;
    let j = next_job(&c)?.unwrap();
    for (i, code) in [503, 0, 429, 503, 503, 503, 503, 503, 401]
        .into_iter()
        .enumerate()
    {
        simulate(vec![http(code)], |m| finish(&c, &j, m.run(&j)))?;
        let (delay, n, status): (i64, i64, String) = c.query_row(
            "SELECT next_retry_ms-changed_ms,retry_count,outcome FROM sync_deletions",
            [],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )?;
        assert_eq!(delay, (1000 << i).min(60000));
        assert_eq!(n, i as i64 + 1);
        assert_eq!(
            status,
            if code == 401 {
                "failed_auth"
            } else {
                "retrying"
            }
        );
        crate::sync::audit::retry(&c, &j.room)?;
    }
    simulate(vec![http(200); 5], |m| finish(&c, &j, m.run(&j)))?;
    assert_eq!(crate::sync::master::summary(&c)?["pending"],0);
    assert!(next_job(&c)?.is_none());
    Ok(())
}
#[test]
fn leftover_child_requeues_and_partial_failure_continues() -> Result<()> {
    let c = queue()?;
    let j = next_job(&c)?.unwrap();
    finish(&c, &j, Ok(true))?;
    let docs = (
        200,
        json!({"documents":[{"name":format!("{ROOT}/rooms/{}/entries/u_live",j.room)},{"name":format!("{ROOT}/rooms/{}/entries/v_live",j.room)}]}),
    );
    let marker = (
        200,
        json!({"fields":{"actor":sv("desktop_command"),"deleted_at_ms":{"integerValue":"1"}}}),
    );
    let report = simulate(vec![marker.clone(), docs.clone(), http(200)], |m| {
        m.verify(&c, &j.room)
    })?;
    assert_eq!(report["still_present_requeued"], 1);
    assert_eq!(report["pending_count"], 1);
    assert!(next_job(&c)?.is_some());
    simulate(
        vec![http(200), docs, http(503), http(200), http(200), http(200)],
        |m| finish(&c, &j, m.run(&j)),
    )?;
    assert_eq!(crate::sync::master::summary(&c)?["failed"], 1);
    let report = simulate(vec![marker, http(200), http(200), http(200), http(404)], |m| {
        m.verify(&c, &j.room)
    })?;
    assert_eq!(report["missing_in_cloud_ok"], 1);
    assert_eq!(report["pending_count"], 0);
    Ok(())
}

#[test]
fn verify_code_replay_under_another_document_id() -> Result<()> {
    let c = queue()?;
    let room = "b".repeat(64);
    c.execute("INSERT INTO sync_deletions(entity_type,entity_id,room_hash,actor,deleted_at_ms,firebase_path,backup,targets) VALUES('worksite','A-1',?1,'desktop_command',1,'rooms/b/entries','copy',?2)",params![room,json!({"docs":[],"users":[]}).to_string()])?;
    let docs = (
        200,
        json!({"documents":[{"name":format!("{ROOT}/rooms/{room}/entries/other_site_x"),"fields":{"kind":sv("site"),"entityKey":sv("A-1")}}]}),
    );
    let report = simulate(vec![http(404), docs, http(200), http(404)], |m| {
        m.verify(&c, &room)
    })?;
    assert_eq!(report["still_present_requeued"], 1);
    let report = simulate(vec![http(404), http(200), http(200), http(404)], |m| {
        m.verify(&c, &room)
    })?;
    assert_eq!(report["marker_requeued"], 1);
    assert_eq!(report["pending_count"], 1);
    Ok(())
}

#[test]
fn sector_lock_checks_children_before_finalizing() -> Result<()> {
    let room="f".repeat(64);
    let job=Job{key:1,room:room.clone(),kind:"sector".into(),id:"A".into(),time:100,
        targets:json!({"docs":["alpha_sector_1"],"users":[]})};
    let locked=(200,json!({"fields":{"phase":sv("locked"),"uid":sv("cmd")},"updateTime":"2026-01-01T00:00:00Z"}));
    let page=|key:&str,kind:&str,code:&str| (200,json!({"documents":[{
        "name":format!("{ROOT}/rooms/{room}/entries/{key}"),
        "fields":{"kind":sv(kind),"entityKey":sv(code)}
    }]}));
    simulate(vec![http(404),http(200),page("user_site_1","site","A-1")],|m|{
        assert!(m.run(&job).unwrap_err().to_string().contains("bağlı"));
        Ok(())
    })?;
    simulate(vec![locked.clone(),page("other_sector_2","sector","A")],|m|{
        assert!(m.run(&job).unwrap_err().to_string().contains("çakışması"));
        Ok(())
    })?;
    simulate(vec![locked.clone(),page("alpha_sector_1","sector","A"),locked,http(200),http(200),http(200)],|m|{
        assert!(m.run(&job)?);
        Ok(())
    })
}
