use anyhow::{bail, ensure, Context, Result};
use serde_json::{json, Value};
pub const LIMIT: usize = 120;
pub fn crc(buf: &[u8]) -> u16 {
    let mut c = 0xffffu16;
    for b in buf {
        c ^= (*b as u16) << 8;
        for _ in 0..8 {
            c = if c & 0x8000 != 0 {
                (c << 1) ^ 0x1021
            } else {
                c << 1
            };
        }
    }
    c
}
pub fn hex(s: &str, n: usize) -> bool {
    s.len() == n
        && s.bytes()
            .all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase())
}
pub fn point(v: &Value) -> Result<(f64, f64)> {
    let (lat, lon) = (
        v["lat"].as_f64().unwrap_or(f64::NAN),
        v["lon"].as_f64().unwrap_or(f64::NAN),
    );
    ensure!(lat.abs() <= 90. && lon.abs() <= 180., "Koordinat geçersiz");
    Ok((lat, lon))
}
fn coords(v: &Value) -> Result<String> {
    let (a, b) = point(v)?;
    Ok(format!(
        "{}|{}",
        (a * 1e6).round() as i32,
        (b * 1e6).round() as i32
    ))
}
fn field(v: &Value, k: &str) -> Result<String> {
    let f = v[k]
        .as_str()
        .ok_or_else(|| anyhow::anyhow!("Eksik alan: {k}"))?;
    ensure!(
        !f.trim().is_empty() && !f.contains('|') && !f.chars().any(char::is_control),
        "Geçersiz alan"
    );
    Ok(f.to_string())
}
#[derive(Clone, Debug, PartialEq)]
pub struct Wire {
    pub room: String,
    pub sender: String,
    pub kind: String,
    pub ts: i64,
    pub data: Value,
}
pub fn encode(w: &Wire) -> Result<Vec<u8>> {
    let v = &w.data;
    let f = |k| field(v, k);
    let extra = match w.kind.as_str() {
        "MSG" => f("text")?,
        "LOC" => format!(
            "{}|{}|{}|{}|{}|{}|{}",
            f("name")?,
            f("role")?,
            coords(v)?,
            v["alt"]
                .as_i64()
                .map(|x| x.to_string())
                .unwrap_or("-".into()),
            v["battery"]
                .as_i64()
                .map(|x| x.to_string())
                .unwrap_or("-".into()),
            f("mode")?,
            f("status")?
        ),
        "SEC" => format!(
            "{}|{}|{}|{}|{}",
            f("code")?,
            v["asr"],
            f("triage")?,
            coords(v)?,
            f("status")?
        ),
        "SACK" => format!("{}|{}", f("sosId")?,f("phase")?),
        "SOS" if v["quality"]=="NO_FIX"=>format!("{}|{}|-|-|{}|{}|N",f("name")?,f("role")?,f("text")?,f("sosId")?),
        "SOS" if matches!(v["quality"].as_str(),Some("FRESH"|"STALE"))=>format!("{}|{}|{}|{}|{}|{}{}",f("name")?,f("role")?,coords(v)?,f("text")?,f("sosId")?,if v["quality"]=="FRESH" {"F"} else {"S"},v["ageSec"]),
        "SOS" if v.get("sosId").is_some() => format!("{}|{}|{}|{}|{}",f("name")?,f("role")?,coords(v)?,f("text")?,f("sosId")?),
        "SOS" => format!(
            "{}|{}|{}|{}",
            f("name")?,
            f("role")?,
            coords(v)?,
            f("text")?
        ),
        _ => bail!("Bilinmeyen paket"),
    };
    let s = format!("A1|{}|{}|{}|{}|{}", w.kind, w.room, w.sender, w.ts, extra);
    let buf = format!("{}|{:04X}", s, crc(s.as_bytes())).into_bytes();
    ensure!(buf.len() <= LIMIT, "Paket 120 baytı aşıyor");
    decode(&buf)?;
    Ok(buf)
}
pub fn decode(buf: &[u8]) -> Result<Wire> {
    ensure!(buf.len() <= LIMIT, "Uzun paket");
    let (s, c) = std::str::from_utf8(buf)?
        .rsplit_once('|')
        .ok_or_else(|| anyhow::anyhow!("CRC eksik"))?;
    ensure!(
        c.len() == 4 && u16::from_str_radix(c, 16)? == crc(s.as_bytes()),
        "CRC hatası"
    );
    let p: Vec<_> = s.split('|').collect();
    ensure!(
        p.len() >= 6
            && p[0] == "A1"
            && hex(p[2], 12)
            && hex(p[3], 8)
            && p.iter()
                .all(|x| !x.trim().is_empty() && !x.chars().any(char::is_control)),
        "Başlık hatası"
    );
    let ts = p[4].parse::<u32>()? as i64;
    ensure!(ts > 0);
    let coord = |i: usize| -> Result<f64> { Ok(p[i].parse::<i32>()? as f64 / 1e6) };
    let opt = |i: usize| -> Result<Option<i32>> {
        Ok(if p[i] == "-" {
            None
        } else {
            Some(p[i].parse()?)
        })
    };
    let data = match (p[1], p.len()) {
        ("MSG", 6) => json!({"text":p[5]}),
        ("SACK",7) if hex(p[5],16) && matches!(p[6],"DELIVERED_TO_CMD"|"ACKED_BY_CMD"|"IN_PROGRESS"|"CLOSED") => json!({"sosId":p[5],"phase":p[6]}),
        ("SOS",12) if hex(p[10],16) => {
            let mut d=json!({"name":p[5],"role":p[6],"text":p[9],"sosId":p[10]});
            if p[11]=="N" {
                ensure!(p[7]=="-" && p[8]=="-");
                d["quality"]=json!("NO_FIX");
            } else {
                let age=p[11].get(1..).context("GPS yaşı")?.parse::<i64>()?;
                ensure!((0..=ts).contains(&age));
                ensure!(p[11].starts_with(if age<=15 {'F'} else {'S'}));
                d["quality"]=json!(if age<=15 {"FRESH"} else {"STALE"});
                d["ageSec"]=json!(age);
                d["lat"]=json!(coord(7)?);
                d["lon"]=json!(coord(8)?);
            }
            d
        },
        ("SOS",11) if hex(p[10],16) => json!({"name":p[5],"role":p[6],"lat":coord(7)?,"lon":coord(8)?,"text":p[9],"sosId":p[10]}),
        ("SOS", 10) => json!({"name":p[5],"role":p[6],"lat":coord(7)?,"lon":coord(8)?,"text":p[9]}),
        ("LOC", 13) => {
            let alt = opt(9)?;
            let b = opt(10)?;
            ensure!(
                b.is_none_or(|x| (0..=100).contains(&x))
                    && alt.is_none_or(|x| (-12000..=60000).contains(&x))
                    && matches!(p[11], "D" | "R")
            );
            json!({"name":p[5],"role":p[6],"lat":coord(7)?,"lon":coord(8)?,"alt":alt,"battery":b,"mode":p[11],"status":p[12]})
        }
        ("SEC", 11) => {
            let level = p[6].parse::<u8>()?;
            ensure!(
                regex::Regex::new("^[A-Z]{1,3}-[1-9][0-9]{0,4}[a-z]?$")?.is_match(p[5])
                    && (1..=4).contains(&level)
                    && matches!(p[7], "A" | "B" | "C" | "D")
                    && matches!(p[10], "ACTIVE" | "PENDING" | "CLEARED")
            );
            json!({"code":p[5],"asr":level,"triage":p[7],"lat":coord(8)?,"lon":coord(9)?,"status":p[10]})
        }
        _ => bail!("Paket biçimi geçersiz"),
    };
    if !matches!(p[1],"MSG"|"SACK") && data["quality"]!="NO_FIX" {
        point(&data)?;
    }
    Ok(Wire {
        room: p[2].into(),
        sender: p[3].into(),
        ts,
        kind: p[1].into(),
        data,
    })
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn vectors() {
        assert_eq!(crc(b"123456789"), 0x29b1);
        for (k, d) in [
            (
                "LOC",
                json!({"name":"Ada","role":"Sağlık","lat":41.1,"lon":26.0,"alt":-3,"battery":90,"mode":"D","status":"Hazır"}),
            ),
            ("MSG", json!({"text":"Dönüş"})),
            ("SOS",json!({"name":"Ali","role":"Arama","lat":41.0,"lon":26.0,"text":"Acil","sosId":"abcdef0123456789"})),
            ("SACK",json!({"sosId":"abcdef0123456789","phase":"ACKED_BY_CMD"})),
            (
                "SOS",
                json!({"name":"Ada","role":"A","lat":1.0,"lon":-2.0,"text":"Yardım"}),
            ),
            (
                "SEC",
                json!({"code":"B-4a","lat":1.0,"lon":-2.0,"asr":3,"triage":"C","status":"ACTIVE"}),
            ),
        ] {
            let w = Wire {
                room: "0123456789ab".into(),
                sender: "89abcdef".into(),
                kind: k.into(),
                ts: 1700000000,
                data: d,
            };
            let mut b = encode(&w).unwrap();
            assert_eq!(decode(&b).unwrap(), w);
            assert!(include_str!("../../../docs/PROTOCOL.md")
                .lines()
                .any(|line| line.as_bytes() == b));
            b[2] ^= 1;
            assert!(decode(&b).is_err());
            let mut bad = w.clone();
            bad.data["text"] = json!("ş".repeat(65));
            if k == "MSG" {
                assert!(encode(&bad).is_err());
            }
        }
    }
}
