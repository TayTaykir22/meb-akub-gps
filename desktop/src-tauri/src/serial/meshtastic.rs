use crate::{
    protocol::akub_mesh::{decode, point},
    sync::coordinator::*,
};
use anyhow::{bail, ensure, Result};
use prost::Message;
use rusqlite::Connection;
use serde_json::{json, Value};
use std::{
    io::{ErrorKind, Read, Write},
    thread,
    time::{Duration, Instant},
};
pub mod pb {
    include!(concat!(env!("OUT_DIR"), "/mesh.rs"));
}
use pb::*;
const CONFIG: u32 = 0x40a1b2c3;
#[derive(Default)]
pub struct Framer(Vec<u8>);
impl Framer {
    pub fn feed(&mut self, data: &[u8]) -> Vec<Vec<u8>> {
        let mut frames = vec![];
        for &b in data {
            self.0.push(b);
            loop {
                if self.0.first() != Some(&0x94) {
                    self.0.clear();
                    break;
                }
                if self.0.len() > 1 && self.0[1] != 0xc3 {
                    self.0.remove(0);
                    continue;
                }
                if self.0.len() < 4 {
                    break;
                }
                let n = u16::from_be_bytes([self.0[2], self.0[3]]) as usize;
                if !(1..=512).contains(&n) {
                    self.0.remove(0);
                    if let Some(i) = self.0.iter().position(|b| *b == 0x94) {
                        self.0.drain(..i);
                    }
                    continue;
                }
                if self.0.len() == 4 + n {
                    frames.push(self.0.split_off(4));
                    self.0.clear()
                }
                break;
            }
        }
        frames
    }
}
pub fn frame(m: &impl Message) -> Result<Vec<u8>> {
    let b = m.encode_to_vec();
    ensure!(!b.is_empty() && b.len() <= 512);
    let mut bytes = vec![0x94, 0xc3];
    bytes.extend_from_slice(&(b.len() as u16).to_be_bytes());
    bytes.extend(b);
    Ok(bytes)
}
fn position(d: &mut Value, p: Position) -> Result<i64> {
    if let (Some(lat), Some(lon)) = (p.latitude_i, p.longitude_i) {
        d["lat"] = json!(lat as f64 / 1e7);
        d["lon"] = json!(lon as f64 / 1e7);
        point(d)?;
        d["alt"] = json!(p.altitude);
    }
    Ok(if p.timestamp > 0 { p.timestamp } else { p.time } as i64 * 1000)
}
fn metrics(d: &mut Value, m: DeviceMetrics) {
    d["battery"] = json!(m.battery_level.filter(|b| *b <= 100));
    d["voltage"] = json!(m.voltage)
}
fn user(d: &mut Value, u: User) {
    d["name"] = json!(if u.long_name.is_empty() {
        u.short_name
    } else {
        u.long_name
    })
}
fn time(t: i64, otherwise: i64) -> i64 {
    if t >= 946684800000 && t <= now() + 300000 {
        t
    } else {
        otherwise
    }
}
pub fn receive(r: &Room, f: FromRadio, own: u32) -> Result<Option<Event>> {
    if let Some(n) = f.node_info {
        if n.num == 0 || n.num == own || n.channel != r.channel || n.last_heard == 0 {
            return Ok(None);
        }
        let ts = i64::from(n.last_heard) * 1000;
        let mut d = json!({"snr":n.snr,"cached":true});
        if let Some(u) = n.user {
            user(&mut d, u)
        }
        if let Some(m) = n.device_metrics {
            metrics(&mut d, m)
        }
        if let Some(p) = n.position {
            let t = position(&mut d, p)?;
            d["positionTime"] = json!(time(t, 0));
        }
        return Ok(Some(Event::new(
            &format!("!{:08x}", n.num),
            &format!("cache-{ts}"),
            "RADIO",
            ts,
            "MESH",
            d,
        )));
    }
    let Some(p) = f.packet else { return Ok(None) };
    if p.channel != r.channel || p.from == 0 || p.from == own {
        return Ok(None);
    }
    let Some(data) = p.decoded else {
        return Ok(None);
    };
    let node = format!("!{:08x}", p.from);
    let mut ts = time(i64::from(p.rx_time) * 1000, now());
    let packet = if p.id == 0 {
        format!(
            "raw-{}",
            hash(&format!(
                "{}:{:?}:{}",
                data.portnum,
                data.payload,
                ts / 1000
            ))
        )
    } else {
        format!("rf-{}-{}", node, p.id)
    };
    let mut sender = node.clone();
    let mut d = json!({});
    let kind = match data.portnum {
        3 => {
            let fix = position(&mut d, Position::decode(data.payload.as_slice())?)?;
            d["positionTime"] = json!(time(fix, 0));
            "RADIO".into()
        }
        4 => {
            user(&mut d, User::decode(data.payload.as_slice())?);
            "RADIO".into()
        }
        67 => {
            let t = Telemetry::decode(data.payload.as_slice())?;
            ts = time(i64::from(t.time) * 1000, ts);
            if let Some(m) = t.device_metrics {
                metrics(&mut d, m)
            }
            if let Some(m) = t.environment_metrics {
                d["temp"] = json!(m.temperature.filter(|v| v.is_finite()));
            }
            "RADIO".into()
        }
        1 | 256 if data.payload.starts_with(b"A1|") => {
            let mut w = decode(&data.payload)?;
            ensure!(w.kind!="SACK","Komuta yanıtı beklenmiyor");
            if w.kind=="SOS" && w.data["sosId"].is_null() {
                w.data["sosId"]=json!(&hash(std::str::from_utf8(&data.payload)?)[..16]);
            }
            ensure!(r.hash.starts_with(&w.room), "Farklı oda");
            if w.kind == "LOC" {
                ensure!(w.data["mode"] == &r.mode[..1], "Oda türü eşleşmiyor");
            }
            sender = w.sender;
            ts = w.ts * 1000;
            d = w.data;
            w.kind
        }
        1 => {
            let text = std::str::from_utf8(&data.payload)?;
            ensure!(!text.trim().is_empty());
            d["text"] = json!(text);
            "MSG".into()
        }
        _ => return Ok(None),
    };
    d["node"] = json!(node);
    d["snr"] = json!(p.rx_snr);
    d["rssi"] = json!(p.rx_rssi);
    Ok(Some(Event::new(&sender, &packet, &kind, ts, "MESH", d)))
}
fn radio_id(h: &str, id: i64) -> u32 {
    u32::from_str_radix(&hash(&format!("{h}:{id}"))[..8], 16)
        .unwrap()
        .max(256)
}
fn allowed(c:&Connection,r:&Room,e:&Event)->rusqlite::Result<bool>{
    let node=e.data["node"].as_str().unwrap_or(&e.sender);
    c.query_row("SELECT EXISTS(SELECT 1 FROM links WHERE room=? AND node=? AND (sender=? OR node=?))",
        rusqlite::params![r.hash,node,e.sender,e.sender],|row|row.get(0))
}
fn session(c: &mut Connection, r: &Room) -> Result<()> {
    let mut port = serialport::new(&r.port, 115200)
        .timeout(Duration::from_millis(220))
        .open()?;
    port.write_all(&frame(&ToRadio {
        want_config_id: CONFIG,
        ..Default::default()
    })?)?;
    let mut framer = Framer::default();
    let mut buf = [0; 1024];
    let mut own = 0;
    let mut ready = false;
    let mut last = Instant::now();
    let mut beat = Instant::now();
    let mut watch = Instant::now() - Duration::from_secs(3);
    let mut sent = Instant::now() - Duration::from_secs(20);
    let mut pending: Option<(u32, i64)> = None;
    let mut partial = Instant::now();
    let mut disabled = false;
    let mut busy_until = Instant::now();
    loop {
        if watch.elapsed().as_secs() >= 2 {
            let active = room(c)?;
            if active.hash != r.hash || active.port != r.port || active.channel != r.channel {
                return Ok(());
            }
            if ready {
                SyncCoordinator::health(c, &r.hash, "mesh", "")?
            }
            watch = Instant::now()
        }
        if last.elapsed().as_secs() > if ready { 100 } else { 30 } {
            bail!("Telsiz yanıt vermiyor")
        }
        if beat.elapsed().as_secs() >= 20 {
            let cmd = if last.elapsed().as_secs() >= 60 {
                ToRadio {
                    want_config_id: CONFIG,
                    ..Default::default()
                }
            } else {
                ToRadio {
                    heartbeat: Some(Heartbeat { nonce: CONFIG }),
                    ..Default::default()
                }
            };
            port.write_all(&frame(&cmd)?)?;
            beat = Instant::now()
        }
        if ready && !disabled && Instant::now()>=busy_until && sent.elapsed().as_secs() >= 15 {
            let active = room(c)?;
            if active.hash != r.hash || active.port != r.port || active.channel != r.channel {
                return Ok(());
            }
            if !active.writable() {
                bail!("Oda süresi doldu")
            }
            if let Some((_, id)) = pending.take() {
                mark(c, id, false)?
            }
            if let Some((id, _, e)) = next(c, r, true)? {
                let pid = if matches!(e.kind.as_str(),"SOS"|"SACK") {
                    (uuid::Uuid::new_v4().as_u128() as u32).max(256)
                } else { radio_id(&r.hash,id) };
                let msg = ToRadio {
                    packet: Some(MeshPacket {
                        to: u32::MAX,
                        channel: r.channel,
                        id: pid,
                        hop_limit: 3,
                        decoded: Some(Data {
                            portnum: if matches!(e.kind.as_str(),"SEC"|"SACK") { 256 } else { 1 },
                            payload: e.wire(r)?,
                            want_response: false,
                        }),
                        ..Default::default()
                    }),
                    ..Default::default()
                };
                port.write_all(&frame(&msg)?)?;
                port.flush()?;
                pending = Some((pid, id));
                sent = Instant::now();
            }
        }
        match port.read(&mut buf) {
            Ok(0) => bail!("USB bağlantısı kesildi"),
            Ok(n) => {
                if partial.elapsed().as_secs() > 3 {
                    framer.0.clear()
                }
                partial = Instant::now();
                for raw in framer.feed(&buf[..n]) {
                    let Ok(f) = FromRadio::decode(&raw[..]) else {
                        continue;
                    };
                    last = Instant::now();
                    if f.rebooted {
                        bail!("Telsiz yeniden başladı")
                    }
                    if let Some(ch)=&f.channel {
                        if ch.index==r.channel as i32 {
                            disabled=!matches!(ch.role,1|2);
                            if disabled {put(c,"channelWarning",&format!("LoRa kanalı uyuşmuyor • Telsizde {} kapalı",r.channel))?;}
                        }
                    }
                    if f.queue_status.as_ref().is_some_and(|q|q.free==0) {
                        busy_until=Instant::now()+Duration::from_secs(30);
                    }
                    if let Some(metrics)=f.node_info.as_ref().filter(|n| own!=0 && n.num==own).and_then(|n|n.device_metrics.as_ref()) {
                        if metrics.channel_utilization.unwrap_or_default()>50. || metrics.air_util_tx.unwrap_or_default()>5. {
                            busy_until=Instant::now()+Duration::from_secs(60);
                        }
                    }
                    if let Some(m) = &f.my_info {
                        own = m.my_node_num;
                    }
                    if f.config_complete_id == CONFIG {
                        ready = true;
                        SyncCoordinator::health(c, &r.hash, "mesh", "")?
                    }
                    if let (Some((pid, id)), Some(q)) = (pending, &f.queue_status) {
                        if q.mesh_packet_id == pid {
                            mark(c, id, q.res == 0)?;
                            pending = None;
                        }
                    }
                    if let Some(p)=&f.packet {
                        if p.channel!=r.channel && p.decoded.as_ref().is_some_and(|d|d.payload.starts_with(b"A1|")) {
                            put(c,"channelWarning",&format!("LoRa kanalı uyuşmuyor • Beklenen {}, alınan {}",r.channel,p.channel))?;
                        }
                    }
                    if let Ok(Some(e)) = receive(r, f, own) {
                        if allowed(c,r,&e)? { ingest(c, &r.hash, &e)?; }
                    }
                }
            }
            Err(e)
                if matches!(
                    e.kind(),
                    ErrorKind::TimedOut | ErrorKind::WouldBlock | ErrorKind::Interrupted
                ) => {}
            Err(e) => return Err(e.into()),
        }
    }
}
pub fn start(h: Hub) {
    if !mesh_only(){return}
    let other = h.clone();
    thread::spawn(move || loop {
        if let Ok(c) = other.connect() {
            if let Ok(ports) = serialport::available_ports() {
                let list: Vec<_> = ports.into_iter().map(|p| p.port_name).collect();
                let _ = put(&c, "ports", &json!(list).to_string());
            }
        }
        thread::sleep(Duration::from_secs(5));
    });
    thread::spawn(move || loop {
        if let Ok(mut c) = h.connect() {
            if let Ok(r) = room(&c) {
                if r.writable() && !r.port.is_empty() && session(&mut c, &r).is_err() {
                    let _ = SyncCoordinator::health(
                        &c,
                        &r.hash,
                        "mesh",
                        "USB bağlantısı kurulamadı • Yeniden deniyor",
                    );
                }
            }
        }
        thread::sleep(Duration::from_secs(3));
    });
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn room_bound_radio_ids() -> Result<()> {
        let mut c=Connection::open_in_memory()?;
        c.execute_batch(include_str!("../../migrations/001.sql"))?;
        c.execute_batch(include_str!("../../migrations/002_saved_rooms.sql"))?;
        c.execute_batch(include_str!("../../migrations/003_master.sql"))?;
        put(&c,"identity","operator")?;
        enter(&mut c,"AKUB-2204","DRILL",true,"2494")?;
        let mut r=room(&c)?;
        let mut e=Event::new("!12345678","p","RADIO",now(),"MESH",json!({}));
        assert!(!allowed(&c,&r,&e)?);
        c.execute("INSERT INTO links VALUES(?,'!12345678','abcdef01')",[&r.hash])?;
        assert!(allowed(&c,&r,&e)?);
        e.data["node"]=json!(e.sender);
        e.sender="99999999".into();
        assert!(!allowed(&c,&r,&e)?);
        e.sender="abcdef01".into();
        assert!(allowed(&c,&r,&e)?);
        r.hash=hash("AKUB-0000");
        assert!(!allowed(&c,&r,&e)?);
        Ok(())
    }
    #[test]
    fn fragmented() {
        let f = FromRadio {
            config_complete_id: CONFIG,
            ..Default::default()
        };
        let b = frame(&f).unwrap();
        let mut p = Framer::default();
        let mut bad = vec![0x34, 0x94, 0xc3, 2, 1, 0x94];
        bad.extend_from_slice(&b);
        bad.extend_from_slice(&b);
        let frames = bad.chunks(3).flat_map(|b| p.feed(b)).collect::<Vec<_>>();
        assert_eq!(frames.len(), 2);
        assert_eq!(FromRadio::decode(frames[0].as_slice()).unwrap(), f);
    }
    #[test]
    fn known_bytes() {
        let f = FromRadio::decode(&[0x38, 0x2a][..]).unwrap();
        assert_eq!(f.config_complete_id, 42);
        let pos = Position::decode(&[13, 128, 150, 152, 0, 21, 0, 211, 147, 255][..]).unwrap();
        assert_eq!(pos.latitude_i, Some(10000000));
        assert!(pos.longitude_i.unwrap() < 0);
        assert_eq!(
            frame(&ToRadio {
                want_config_id: 42,
                ..Default::default()
            })
            .unwrap(),
            vec![148, 195, 0, 2, 24, 42]
        );
    }
}
