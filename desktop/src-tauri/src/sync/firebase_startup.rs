use super::*;
#[test]
#[ignore = "Requires a new provisioned QA invitation and explicit live authorization"]
fn firebase_release_startup() -> Result<()> {
    let t: V = serde_json::from_str(&std::fs::read_to_string("../../build/check-connection.json")?)?;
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
    let wait = |seconds:u64,ready:&dyn Fn()->Result<bool>| -> Result<()> {
        let started=std::time::Instant::now();
        while started.elapsed().as_secs()<seconds {
            if ready()? { return Ok(()) }
            thread::sleep(Duration::from_millis(500));
        }
        bail!("Timeout: {}",get(&hub.connect()?,"cloudError")?)
    };
    wait(45,&||Ok(!get(&c,"cloud")?.is_empty()))?;
    ensure!(get(&c,"cloudUid")?==a.uid && get(&c,"cloudError")?.is_empty() && get(&c,"grantWarning")?.is_empty());
    ensure!(mirror.get(&format!("rooms/{h}"))?.unwrap()["fields"]["owner"]==sv(&a.uid));
    ensure!(mirror.get(&format!("desktop_grants/{}/rooms/{h}",a.uid))?.unwrap()["fields"]["enabled"]["booleanValue"]==true);
    println!("Startup OK without runtime override: token refresh, grant, room, membership and Firestore pull");
    put(&c,"cloud","")?;
    put(&c,"manualSync",&Uuid::new_v4().to_string())?;
    wait(45,&||Ok(!get(&c,"cloud")?.is_empty()))?;
    local(&mut c,&h,"MSG",json!({"text":"Tatbikat bağlantı denetimi"}))?;
    wait(45,&||Ok(c.query_row("SELECT count(*) FROM outbox WHERE dest='cloud' AND done=1",[],|r|r.get::<_,i64>(0))?==1))?;
    let mut found=false;
    mirror.list(&format!("rooms/{h}/entries"),|_,doc|{
        found |= doc["fields"]["owner"] == sv(&a.uid) && doc["fields"]["kind"]==sv("chat");
        Ok(())
    })?;
    ensure!(found);
    println!("Retry, desktop write and server readback OK. Ready for Android.");
    wait(600,&||Ok(c.query_row("SELECT count(*) FROM events WHERE kind='SEC'",[],|r|r.get::<_,i64>(0))?==1))?;
    let mut site=String::new();
    mirror.list(&format!("rooms/{h}/entries"),|key,doc|{
        if doc["fields"]["entityKey"]==sv("Q-1"){site=key.to_owned();}
        Ok(())
    })?;
    ensure!(!site.is_empty());
    println!("Android Q-1 received via automatic desktop pull");
    thread::sleep(Duration::from_secs(6));
    let drained=||Ok(c.query_row("SELECT count(*) FROM sync_deletions WHERE status!='synced'",[],|r|r.get::<_,i64>(0))?==0);
    crate::sync::master::delete(&hub,&h,"worksite","Q-1","2494",true)?;
    wait(45,&drained)?;
    ensure!(mirror.get(&format!("rooms/{h}/entries/{site}"))?.is_none());
    ensure!(mirror.marked(&format!("room_deletions/{h}/entries/{site}"))?);
    println!("Automatic deletion worker removed Q-1 and wrote tombstone");
    thread::sleep(Duration::from_secs(10));
    put(&c,"room","")?;
    crate::sync::master::delete(&hub,&h,"room",&h,"2494",true)?;
    wait(45,&drained)?;
    let report=mirror.verify(&c,&h)?;
    println!("Dedicated drill: {report}");
    ensure!(report["pending_count"]==0 && report["missing_in_cloud_ok"]==2);
    Ok(())
}
