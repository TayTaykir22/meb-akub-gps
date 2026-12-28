use super::*;
#[test]
#[ignore = "Requires a new provisioned QA invitation and explicit live authorization"]
fn firebase_android_points() -> Result<()> {
    let t: V = serde_json::from_str(&std::fs::read_to_string("../../build/check-points.json")?)?;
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
    let mut pins = std::collections::BTreeMap::new();
    while start.elapsed().as_secs() < 480 {
        thread::sleep(Duration::from_secs(2));
        r=room(&c)?;
        pull(&client,&a,&mut c,&r)?;
        let mut q=c.prepare(&format!("{SELECT} WHERE kind='PIN'"))?;
        for row in q.query_map([],Event::row)? {
            let e=row?;
            let name=string(&e.data["kind"])?;
            let (kind,id)=identity(&e).context("Missing point identity")?;
            ensure!(kind=="point" && id==e.data["_field"]["key"]);
            pins.insert(name.to_owned(),id.to_owned());
        }
        if pins.len()==4 {break;}
    }
    ensure!(pins.len()==4);
    println!("4 Android pins received by desktop");
    for (index,kind) in ["BASE","CLUE","HAZARD","OTHER"].into_iter().enumerate() {
        thread::sleep(Duration::from_secs(5));
        let id=&pins[kind];
        let path=format!("rooms/{h}/entries/{id}");
        let doc=mirror.get(&path)?.context("point missing before delete")?;
        ensure!(doc["fields"]["kind"]==sv("pin"));
        let backup=crate::sync::master::delete(&hub,&h,"point",id,"2494",true)?;
        ensure!(std::path::Path::new(&backup).is_file());
        ensure!(crate::sync::master::delete(&hub,&h,"point",id,"2494",true)?==backup);
        let j=next_job(&c)?.context("missing point job")?;
        ensure!(j.id==*id && j.kind=="point");
        let changed=mirror.run(&j)?;
        finish(&c,&j,Ok(changed))?;
        ensure!(changed && !mirror.run(&j)?);
        ensure!(mirror.get(&path)?.is_none() && mirror.marked(&format!("room_deletions/{h}/entries/{id}"))?);
        ensure!(c.query_row("SELECT count(*) FROM events WHERE kind='PIN'",[],|r|r.get::<_,i64>(0))?==3-index as i64);
        let v=mirror.verify(&c,&h)?;
        ensure!(v["pending_count"]==0 && v["missing_in_cloud_ok"]==index+1);
        println!("{kind}: backup, audit, replay, cloud absence, marker and verification OK");
    }
    ensure!(c.query_row("SELECT count(*) FROM deletion_audit_log WHERE entity_type='point' AND status='synced'",[],|r|r.get::<_,i64>(0))?==4);
    thread::sleep(Duration::from_secs(6));
    put(&c, "room", "")?;
    crate::sync::master::delete(&hub, &h, "room", &h, "2494", true)?;
    let j = next_job(&c)?.unwrap();
    finish(&c, &j, Ok(mirror.run(&j)?))?;
    let v = mirror.verify(&c, &h)?;
    println!("Dedicated drill: {v}");
    ensure!(v["pending_count"] == 0 && v["missing_in_cloud_ok"] == 5);
    Ok(())
}
