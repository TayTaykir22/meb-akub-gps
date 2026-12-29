use crate::sync::coordinator::*;
use anyhow::{bail, Result};
use rusqlite::Connection;
use serde_json::Value;
use std::fmt::Write;
fn xml(s: &str) -> String {
    s.chars()
        .filter(|c| !c.is_control() || *c == '\n')
        .collect::<String>()
        .replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
        .replace('"', "&quot;")
        .replace('\'', "&apos;")
}
fn csv(s: &str) -> String {
    format!(
        "\"{}{}\"",
        if s.trim_start().starts_with(['=', '+', '-', '@']) {
            "'"
        } else {
            ""
        },
        s.replace('"', "\"\"")
    )
}
fn iso(ms: i64) -> String {
    chrono::DateTime::from_timestamp_millis(ms)
        .map(|v| v.to_rfc3339())
        .unwrap_or_default()
}
fn coord(d: &Value) -> Option<(f64, f64)> {
    crate::protocol::akub_mesh::point(d).ok()
}
fn pt(tag: &str, d: &Value, ts: i64, label: &str) -> String {
    if let Some((a, b)) = coord(d) {
        let alt = d["alt"]
            .as_f64()
            .map(|v| format!("<ele>{v}</ele>"))
            .unwrap_or_default();
        format!(
            "<{tag} lat='{a}' lon='{b}'>{alt}<time>{}</time><name>{}</name></{tag}>",
            iso(ts),
            xml(label)
        )
    } else {
        String::new()
    }
}
pub struct Prepared {
    pub summary: String,
    pub body: String,
}

fn current(events: Vec<Event>) -> Vec<Event> {
    let mut heads = std::collections::BTreeMap::<String,Event>::new();
    for mut e in events {
        let key = match e.kind.as_str() {
            "OFF" => {
                heads.remove(&format!("LOC:{}",e.sender));
                heads.remove(&format!("PROFILE:{}",e.sender));
                continue;
            }
            "LOC" | "RADIO" => {
                if coord(&e.data).is_none() { continue; }
                let fix = e.data["positionTime"].as_i64().unwrap_or(e.ts);
                let k = format!("{}:{}",e.kind,e.sender);
                if fix <= 0 || heads.get(&k).is_some_and(|old| old.ts > fix) { continue; }
                e.ts = fix;
                k
            }
            "PROFILE" => format!("PROFILE:{}",e.sender),
            "POLY" => format!("POLY:{}",e.data["name"]),
            "SEC" => {
                let k = format!("SEC:{}",e.data["code"]);
                if e.source=="MESH" || e.data["_field"]["kind"]=="chat" ||
                    ["living","deceased","hazardsMask"].iter().any(|f| !e.data[*f].is_u64()) {
                    let mut merged = heads.remove(&k).unwrap_or_else(|| {
                        let mut first=e.clone();
                        first.data=serde_json::json!({"code":e.data["code"]});
                        first
                    });
                    for field in ["lat","lon","asr","triage","status"] {
                        if !e.data[field].is_null() { merged.data[field]=e.data[field].clone(); }
                    }
                    merged.ts=e.ts;
                    e=merged;
                }
                k
            }
            "PIN" => format!("PIN:{}",crate::sync::master::identity(&e).map_or(&*e.packet,|(_,id)|id)),
            "LAYER" => format!("LAYER:{}:{}",e.author,e.data["id"].as_str().unwrap_or(&e.packet)),
            "SOS" => format!("SOS:{}",e.id),
            _ => continue,
        };
        heads.insert(key,e);
    }
    let mut rows:Vec<_>=heads.into_values().collect();
    rows.sort_by_key(|e|(e.ts,e.id));
    rows
}

pub fn render(c:&Connection,h:&str,format:&str)->Result<String>{
    Ok(prepare(c,h,format,false)?.body)
}

pub fn prepare(c:&Connection,h:&str,format:&str,history:bool)->Result<Prepared>{
    let tx=c.unchecked_transaction()?;
    let r=room(&tx)?;
    anyhow::ensure!(!h.is_empty() && r.hash==h,"Oda değişti");
    let mut events=tx.prepare(&format!("{SELECT} WHERE e.room=? AND (? OR NOT EXISTS(
        SELECT 1 FROM audit a WHERE a.room=e.room AND a.event=e.seq
        AND (a.action='DELETE' OR (e.kind='SOS' AND a.action='CLOSED')))) ORDER BY e.ts,e.seq"))?
        .query_map(rusqlite::params![h,history],Event::row)?.collect::<rusqlite::Result<Vec<_>>>()?;
    if !history {
        events=current(events);
        if format=="gpx" {
            events.retain(|e|coord(&e.data).is_some() || e.data["points"].as_array().is_some_and(|p|p.len()>2));
        }
    }
    let count=|kind:&str| events.iter().filter(|e|e.kind==kind).count();
    let mut summary=format!("{} • {}\n{} kayıt • {} sektör • {} çalışma alanı • {} nokta • {} GPS konumu",
        r.code, if history {"Tüm denetim geçmişi"} else {"Güncel görünüm"},
        events.len(),count("POLY"),count("SEC"),count("PIN"),
        events.iter().filter(|e|matches!(e.kind.as_str(),"LOC"|"RADIO") && coord(&e.data).is_some()).count());
    if history {
        let start=events.len();
        for item in tx.prepare("SELECT ts,action,event,actor,reason FROM audit WHERE room=? ORDER BY seq")?
            .query_map([h],|row|Ok(Event::new(&row.get::<_,String>(3)?,"","AUDIT",row.get(0)?,"LOCAL",
                serde_json::json!({"action":row.get::<_,String>(1)?,"event":row.get::<_,i64>(2)?,"reason":row.get::<_,String>(4)?}))))? {
            events.push(item?);
        }
        if tx.table_exists(None,"deletion_audit_log")? {
            let rows:Vec<Value>=serde_json::from_slice(&crate::sync::audit::export(&tx,h,"json")?)?;
            for data in rows {
                events.push(Event::new("desktop_command","","DELETE_AUDIT",data["created_at_ms"].as_i64().unwrap_or(0),"LOCAL",data));
            }
        }
        write!(summary," • {} denetim kaydı",events.len()-start)?;
        events.sort_by_key(|e|(e.ts,e.id));
    }
    tx.commit()?;
    let body=encode(events,h,format,history)?;
    Ok(Prepared{summary,body})
}

fn encode(events: Vec<Event>, h:&str, format:&str,history:bool)->Result<String>{
    let mut tracks = std::collections::BTreeMap::<String, Vec<Event>>::new();
    let mut out=match format{
 "csv"=>"\u{feff}UTC,Kaynak,Kimlik,Tür,Kod,ASR,Triyaj,Durum,Enlem,Boylam,İçerik\r\n".into(),
 "html"=>format!("<!doctype html><html lang='tr'><meta charset='utf-8'><title>AKUB • Operasyon raporu</title><style>body{{font:13px Arial}}table{{border-collapse:collapse;width:100%;table-layout:fixed}}td,th{{border:1px solid #888;padding:5px;overflow-wrap:anywhere}}tr{{break-inside:avoid}}@media print{{button{{display:none}}}}</style><button onclick='window.print()'>Yazdır / PDF olarak kaydet</button><h1>MEB AKUB • Operasyon raporu</h1><p>Oda {} • {}</p><table><thead><tr><th>UTC</th><th>Kaynak / Kimlik</th><th>Kayıt</th><th style='width:53%'>Ayrıntılar</th></tr></thead><tbody>",xml(&h[..12]),iso(now())),
 "gpx"=>"<?xml version='1.0'?><gpx version='1.1' creator='MEB AKUB' xmlns='http://www.topografix.com/GPX/1/1'>".into(),
 "kml"=>"<?xml version='1.0'?><kml xmlns='http://www.opengis.net/kml/2.2'><Document>".into(),
 _=>bail!("Bilinmeyen biçim")};
    let mut routes = String::new();
    if history && matches!(format,"gpx"|"kml") {
        let log=xml(&serde_json::to_string(&events)?);
        if format=="gpx" { write!(out,"<metadata><desc>{log}</desc></metadata>")?; }
        else { write!(out,"<description>{log}</description>")?; }
    }
    for e in events {
        let d = &e.data;
        let val = |k: &str| {
            if d[k].is_null() {
                String::new()
            } else {
                d[k].as_str()
                    .map(String::from)
                    .unwrap_or_else(|| d[k].to_string())
            }
        };
        let label = format!(
            "{} {} {} {} {} {}",
            e.kind,
            e.sender,
            val("code"),
            val("name"),
            val("status"),
            val("text")
        );
        let label = if e.kind=="SEC" {
            let count=|k:&str| d[k].as_u64().map_or_else(||"?".into(),|v|v.to_string());
            format!("{label} • L {} • D {} • Beklenen {} • Risk maskesi {}",count("living"),count("deceased"),count("trapped"),count("hazardsMask"))
        } else {label};
        match format {
            "csv" => {
                out.push_str(
                    &[
                        iso(e.ts),
                        e.source,
                        e.sender,
                        e.kind,
                        val("code"),
                        val("asr"),
                        val("triage"),
                        val("status"),
                        val("lat"),
                        val("lon"),
                        d.to_string(),
                    ]
                    .iter()
                    .map(|s| csv(s))
                    .collect::<Vec<_>>()
                    .join(","),
                );
                out.push_str("\r\n")
            }
            "html" => write!(
                out,
                "<tr><td>{}</td><td>{} {}</td><td>{}</td><td>{}</td></tr>",
                iso(e.ts),
                xml(&e.source),
                xml(&e.sender),
                xml(&label),
                xml(&d.to_string())
            )?,
            _ => {
                if matches!(e.kind.as_str(), "RADIO" | "LOC") && coord(d).is_some() {
                    tracks.entry(e.sender.clone()).or_default().push(e);
                    continue;
                }
                if let Some(pts) = d["points"].as_array().filter(|v| v.len() > 2) {
                    if format == "gpx" {
                        write!(routes, "<rte><name>{}</name>", xml(&label))?;
                        for p in pts.iter().chain(pts.first()) {
                            routes += &pt("rtept", p, e.ts, &val("name"))
                        }
                        routes += "</rte>";
                    } else {
                        write!(out,"<Placemark><name>{}</name><Polygon><outerBoundaryIs><LinearRing><coordinates>",xml(&label))?;
                        for p in pts.iter().chain(pts.first()) {
                            if let Some((a, b)) = coord(p) {
                                write!(out, "{b},{a} ")?
                            }
                        }
                        out +=
                            "</coordinates></LinearRing></outerBoundaryIs></Polygon></Placemark>";
                    }
                } else if format == "gpx" {
                    out += &pt("wpt", d, e.ts, &label)
                } else {
                    write!(
                        out,
                        "<Placemark><name>{}</name><description>{}</description>",
                        xml(&label),
                        xml(&d.to_string())
                    )?;
                    if let Some((a, b)) = coord(d) {
                        write!(out, "<Point><coordinates>{b},{a}</coordinates></Point>")?
                    }
                    out += "</Placemark>";
                }
            }
        }
    }
    out += &routes;
    for (name, rows) in tracks {
        if format == "kml" && rows.len()==1 {
            let d=&rows[0].data;
            if let Some((a,b))=coord(d) {
                write!(out,"<Placemark><name>{}</name><Point><coordinates>{b},{a}</coordinates></Point></Placemark>",xml(&name))?;
            }
        } else if format == "gpx" {
            write!(out, "<trk><name>{}</name><trkseg>", xml(&name))?;
            for e in rows {
                out += &pt("trkpt", &e.data, e.ts, &name)
            }
            out += "</trkseg></trk>"
        } else {
            write!(
                out,
                "<Placemark><name>{}</name><LineString><coordinates>",
                xml(&name)
            )?;
            for e in rows {
                if let Some((a, b)) = coord(&e.data) {
                    write!(out, "{b},{a},{} ", e.data["alt"].as_f64().unwrap_or(0.))?
                }
            }
            out += "</coordinates></LineString></Placemark>"
        }
    }
    if format == "html" {
        out += "</tbody></table></html>"
    } else if format == "gpx" {
        out += "</gpx>"
    } else if format == "kml" {
        out += "</Document></kml>"
    }
    Ok(out)
}
