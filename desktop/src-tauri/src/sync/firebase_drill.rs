use super::*;
#[test]
#[ignore = "Requires a new provisioned QA invitation and explicit live authorization"]
fn firebase_android_drill() -> Result<()> {
    let t: V = serde_json::from_str(&std::fs::read_to_string("../../build/check-firebase.json")?)?;
    let code = string(&t["code"])?;
    ensure!(regex::Regex::new("^AKUB-QA[A-F0-9]{20}$")?.is_match(code));
    let h = hash(code);
    ensure!(t["hash"] == h);
    let client = client()?;
    let a = login(&client).map_err(|_| anyhow::anyhow!("desktop authentication failed"))?;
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
    c.execute("UPDATE rooms SET cloud=1 WHERE hash=?", [&h])?;
    let mut r = room(&c)?;
    join(&client, &a, &c, &mut r)?;
    ensure!(mirror.get(&format!("rooms/{h}"))?.unwrap()["fields"]["owner"] == sv(&a.uid));
    ensure!(mirror.get(&format!("desktop_grants/{}/rooms/{h}",a.uid))?.unwrap()["fields"]["enabled"]["booleanValue"] == true);
    println!("Owner auto-grant verified. Ready for Android.");
    let start = std::time::Instant::now();
    let mut site = String::new();
    while start.elapsed().as_secs() < 600 {
        thread::sleep(Duration::from_secs(2));
        pull(&client,&a,&mut c,&room(&hub.connect()?)?)?;
        if c.query_row("SELECT count(*) FROM events WHERE kind='SEC'",[],|r|r.get::<_,i64>(0))? == 1 {
            mirror.list(&format!("rooms/{h}/entries"), |key,doc| {
                if doc["fields"]["entityKey"] == sv("Q-1") { site = key.to_owned(); }
                Ok(())
            })?;
            if !site.is_empty() { break; }
        }
    }
    if !site.is_empty() {
        println!("Firebase Q-1 and one SEC in desktop SQLite verified");
        thread::sleep(Duration::from_secs(6));
        crate::sync::master::delete(&hub,&h,"worksite","Q-1","2494",true)?;
        let j=next_job(&c)?.unwrap();
        finish(&c,&j,Ok(mirror.run(&j)?))?;
        ensure!(mirror.get(&format!("rooms/{h}/entries/{site}"))?.is_none());
        ensure!(mirror.marked(&format!("room_deletions/{h}/codes/Q-1"))?);
        ensure!(mirror.marked(&format!("room_deletions/{h}/entries/{site}"))?);
        println!("Deleted Q-1, verified absent with both tombstones");
        thread::sleep(Duration::from_secs(12));
    }

    put(&c, "room", "")?;
    crate::sync::master::delete(&hub, &h, "room", &h, "2494", true)?;
    let j = next_job(&c)?.unwrap();
    finish(&c, &j, Ok(mirror.run(&j)?))?;
    let v = mirror.verify(&c, &h)?;
    println!("Dedicated drill: {v}");
    ensure!(v["pending_count"] == 0 && v["missing_in_cloud_ok"] == 2);
    Ok(())
}
