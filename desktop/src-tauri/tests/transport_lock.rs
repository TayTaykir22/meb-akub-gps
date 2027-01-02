use akub_command::{protocol::akub_mesh::{decode, encode, Wire},sync::coordinator::*};
use serde_json::json;

#[test]
fn mesh_only_receipt_and_revocation() -> anyhow::Result<()> {
    let file=std::env::temp_dir().join(format!("{}.sqlite",uuid::Uuid::new_v4()));
    let hub=Hub(file.clone());
    hub.init()?;
    let mut c=hub.connect()?;
    put(&c,"transport",LORA)?;
    init_transport(&c)?;
    assert!(require_cloud().is_err());
    let h=enter(&mut c,"AKUB-1234","DRILL",true,"2494")?;
    let r=room(&c)?;
    let alarm=Event::new("12345678","abc","SOS",now(),"MESH",
        json!({"quality":"NO_FIX","sosId":"0123456789abcdef","text":"Acil"}));
    assert!(ingest(&mut c,&h,&alarm)?);
    assert!(audit(&mut c,&h,1,"ACK","").is_err());
    assert!(next(&c,&r,true)?.is_none());
    let lease=lease_key(&c,&h)?;
    put(&c,&lease,&now().to_string())?;
    audit(&mut c,&h,1,"ACK","")?;
    assert!(next(&c,&r,false)?.is_none());
    let (id,_,e)=next(&c,&r,true)?.unwrap();
    assert_eq!(e.data["phase"],"ACKED_BY_CMD");
    put(&c,&lease,"")?;
    assert!(next(&c,&r,true)?.is_none());
    assert!(audit(&mut c,&h,1,"IN_PROGRESS","").is_err());
    mark(&c,id,true)?;
    local(&mut c,&h,"SOS",json!({"name":"Komuta","role":"Lider","quality":"NO_FIX","text":"Acil"}))?;
    let (job,_,event)=next(&c,&r,true)?.unwrap();
    mark(&c,job,true)?;
    assert!(next(&c,&r,true)?.is_none());
    drop(c);
    let c=hub.connect()?;
    c.execute("UPDATE outbox SET retry=0 WHERE id=?",[job])?;
    assert_eq!(next(&c,&r,true)?.unwrap().2.data["sosId"],event.data["sosId"]);
    let remove = |hash:&str, pass:&str, ok:bool|
        akub_command::sync::master::delete(&hub,hash,"room",hash,pass,ok);
    assert!(remove(&h,"2494",true).is_err());
    let mut c=c;
    let real=enter(&mut c,"AKUB-9876","REAL",true,"2494")?;
    put(&c,"room","")?;
    assert!(remove(&real,"2494",true).is_err());
    assert!(remove(&h,"1111",true).is_err());
    assert!(remove(&h,"2494",false).is_err());
    put(&c,&format!("confirmed-{h}"),"1")?;
    assert!(remove(&h,"2494",true).is_err());
    put(&c,&format!("confirmed-{h}"),"")?;
    let backup=remove(&h,"2494",true)?;
    assert_eq!(backup,remove(&h,"2494",true)?);
    let copy=rusqlite::Connection::open(&backup)?;
    assert!(copy.query_row("SELECT EXISTS(SELECT 1 FROM events WHERE room=?)",[&h],|r|r.get::<_,bool>(0))?);
    drop(copy);
    std::fs::remove_file(backup)?;
    let expired=enter(&mut c,"AKUB-5555","DRILL",true,"2494")?;
    put(&c,"room","")?;
    c.execute("UPDATE rooms SET expires=1 WHERE hash=?",[&expired])?;
    std::fs::remove_file(remove(&expired,"2494",true)?)?;
    assert_eq!(akub_command::sync::master::summary(&c)?["rooms"],serde_json::json!([]));
    assert!(c.query_row("SELECT EXISTS(SELECT 1 FROM rooms WHERE hash=?2)
        AND NOT EXISTS(SELECT 1 FROM rooms WHERE hash=?1)
        AND NOT EXISTS(SELECT 1 FROM events WHERE room=?1)
        AND NOT EXISTS(SELECT 1 FROM outbox)
        AND EXISTS(SELECT 1 FROM sync_deletions WHERE room_hash=?1 AND firebase_path='local-only' AND status='synced')",
        [&h,&real],|r|r.get::<_,bool>(0))?);
    drop(c);
    std::fs::remove_file(file)?;
    Ok(())
}

#[test]
fn sos_wire_quality() {
    for quality in ["NO_FIX","FRESH","STALE"] {
        let mut data=json!({"quality":quality,"name":"Ali","role":"Arama","sosId":"0123456789abcdef","text":"Acil"});
        if quality!="NO_FIX" {
            data["lat"]=json!(41.0);
            data["lon"]=json!(26.0);
            data["ageSec"]=json!(if quality=="FRESH"{3}else{90});
        }
        let wire=Wire{room:"0123456789ab".into(),sender:"12345678".into(),kind:"SOS".into(),ts:1700000000,data};
        let bytes=encode(&wire).unwrap();
        assert_eq!(decode(&bytes).unwrap().data,wire.data);
    }
}
