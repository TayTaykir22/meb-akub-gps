use super::*;
#[test]
#[ignore = "Requires a new provisioned QA invitation and explicit live authorization"]
fn firebase_edit_round_trip() -> Result<()> {
    let t: V = serde_json::from_str(&std::fs::read_to_string("../../build/check-edits.json")?)?;
    let code = string(&t["code"])?;
    ensure!(regex::Regex::new("^AKUB-QA[A-F0-9]{20}$")?.is_match(code));
    let h = hash(code);
    ensure!(t["hash"] == h);
    ensure!(std::env::var_os("AKUB_FIREBASE_API_KEY").is_none());
    ensure!(option_env!("AKUB_BUNDLED_FIREBASE_KEY").is_some());
    let client = client()?;
    let a = login(&client).map_err(|e| anyhow::anyhow!(diagnostic(&e)))?;
    ensure!(a.uid == t["uid"], "UID mismatch");
    let mirror = Mirror {
        client: &client,
        auth: &a,
        api: API,
    };
    ensure!(
        mirror.get(&format!("rooms/{h}"))?.is_none()
            && !mirror.marked(&format!("room_deletions/{h}"))?
    );
    let dir = std::env::temp_dir().join(Uuid::new_v4().to_string());
    std::fs::create_dir(&dir)?;
    let hub = Hub(dir.join("qa.sqlite"));
    hub.init()?;
    let mut c = hub.connect()?;
    enter(&mut c, code, "DRILL", true, "2494")?;

    // Simulate reopening a saved active drill, using the real startup and deletion threads.
    hub.init()?;
    super::super::start(hub.clone());
    let wait = |seconds: u64, ready: &dyn Fn() -> Result<bool>| -> Result<()> {
        let started = std::time::Instant::now();
        while started.elapsed().as_secs() < seconds {
            if ready()? {
                return Ok(());
            }
            thread::sleep(Duration::from_millis(500));
        }
        bail!("Timeout: {}", get(&hub.connect()?, "cloudError")?)
    };
    wait(45, &|| Ok(!get(&c, "cloud")?.is_empty()))?;
    ensure!(
        get(&c, "cloudUid")? == a.uid
            && get(&c, "cloudError")?.is_empty()
            && get(&c, "grantWarning")?.is_empty()
    );
    ensure!(mirror.get(&format!("rooms/{h}"))?.unwrap()["fields"]["owner"] == sv(&a.uid));
    ensure!(
        mirror
            .get(&format!("desktop_grants/{}/rooms/{h}", a.uid))?
            .unwrap()["fields"]["enabled"]["booleanValue"]
            == true
    );
    println!("Startup OK without runtime override: token refresh, grant, room, membership and Firestore pull");
    put(&c, "cloud", "")?;
    put(&c, "manualSync", &Uuid::new_v4().to_string())?;
    wait(45, &|| Ok(!get(&c, "cloud")?.is_empty()))?;
    local(
        &mut c,
        &h,
        "MSG",
        json!({"text":"Tatbikat bağlantı denetimi"}),
    )?;
    wait(45, &|| {
        Ok(c.query_row(
            "SELECT count(*) FROM outbox WHERE dest='cloud' AND done=1",
            [],
            |r| r.get::<_, i64>(0),
        )? == 1)
    })?;
    let mut found = false;
    mirror.list(&format!("rooms/{h}/entries"), |_, doc| {
        found |= doc["fields"]["owner"] == sv(&a.uid) && doc["fields"]["kind"] == sv("chat");
        Ok(())
    })?;
    ensure!(found);
    println!("Retry, desktop write and server readback OK. Ready for Android.");

    let last = |kind: &str| -> Result<Event> {
        Ok(hub.connect()?.query_row(
            &format!("{SELECT} WHERE kind=? ORDER BY ts DESC,seq DESC LIMIT 1"),
            [kind],
            Event::row,
        )?)
    };
    wait(600, &|| Ok(last("SEC").is_ok() && last("POLY").is_ok()))?;
    let original = last("POLY")?;
    ensure!(original.data["stage"] == "ACTIVE" && original.data["name"] == "Q");
    let key = string(&original.data["_field"]["key"])?;
    let initial = last("SEC")?;
    let site = string(&initial.data["_field"]["key"])?;
    let fetch = |id: &str| {
        mirror
            .get(&format!("rooms/{h}/entries/{id}"))?
            .context("missing document")
    };
    println!("Android ACTIVE and Q-1 received. Editing both from desktop.");
    local(
        &mut c,
        &h,
        "POLY",
        json!({"name":"Q","stage":"DONE","points":original.data["points"]}),
    )?;
    local(
        &mut c,
        &h,
        "SEC",
        json!({"code":"Q-1","lat":40.1,"lon":29.2,"alt":30,"asr":3,"triage":"B","team":"Komuta","status":"CLEARED","living":2,"deceased":0,"trapped":null,"hazardsMask":5}),
    )?;
    wait(60, &|| {
        Ok(c.query_row(
            "SELECT count(*) FROM outbox WHERE dest='cloud' AND done=0",
            [],
            |r| r.get::<_, i64>(0),
        )? == 0)
    })?;
    let doc = fetch(key)?;
    let check = normalize(&doc)?;
    ensure!(
        check.data["stage"] == "DONE"
            && check.ts > original.ts
            && check.author == original.author
            && check.data["uid"] == original.data["uid"]
    );
    ensure!(
        doc["fields"]["updatedBy"] == sv(&a.uid)
            && doc["fields"]["time"] == doc["fields"]["updated_at_ms"]
    );
    let work = normalize(&fetch(site)?)?;
    ensure!(
        work.data["status"] == "CLEARED"
            && work.data["hazardsMask"] == 5
            && work.data["id"] == initial.data["id"]
    );
    println!("Firestore in-place DONE + CLEARED read back, author and IDs preserved");
    wait(180, &|| Ok(last("POLY")?.data["stage"] == "PENDING"))?;
    let reverse = last("POLY")?;
    let back = fetch(key)?;
    ensure!(
        reverse.source == "CLOUD"
            && reverse.data["_field"]["key"] == key
            && reverse.ts > check.ts
            && back["fields"]["updatedBy"] == sv(&original.author)
    );
    thread::sleep(Duration::from_secs(7));
    ensure!(fetch(key)?["updateTime"] == back["updateTime"] && last("POLY")?.ts == reverse.ts);
    println!("Android PENDING pulled and stable for 7 seconds");
    let drained = || {
        Ok(c.query_row(
            "SELECT count(*) FROM sync_deletions WHERE status!='synced'",
            [],
            |r| r.get::<_, i64>(0),
        )? == 0)
    };
    crate::sync::master::delete(&hub, &h, "worksite", "Q-1", "2494", true)?;
    wait(45, &drained)?;
    ensure!(mirror.get(&format!("rooms/{h}/entries/{site}"))?.is_none());
    ensure!(mirror.marked(&format!("room_deletions/{h}/entries/{site}"))?);
    println!("Automatic deletion worker removed Q-1 and wrote tombstone");
    thread::sleep(Duration::from_secs(10));
    crate::sync::master::delete(&hub, &h, "sector", "Q", "2494", true)?;
    wait(45, &drained)?;
    ensure!(mirror.get(&format!("rooms/{h}/entries/{key}"))?.is_none());
    ensure!(mirror.marked(&format!("room_deletions/{h}/entries/{key}"))?);
    println!("Sector removed and tombstone verified");
    thread::sleep(Duration::from_secs(10));
    put(&c, "room", "")?;
    crate::sync::master::delete(&hub, &h, "room", &h, "2494", true)?;
    wait(45, &drained)?;
    let report = mirror.verify(&c, &h)?;
    println!("Dedicated drill: {report}");
    ensure!(report["pending_count"] == 0 && report["missing_in_cloud_ok"] == 3);
    Ok(())
}
