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
pub fn render(c: &Connection, h: &str, format: &str) -> Result<String> {
    let mut q=c.prepare(&format!("{SELECT} WHERE e.room=? AND NOT EXISTS(SELECT 1 FROM audit WHERE event=e.seq AND action='DELETE') ORDER BY e.ts,e.seq"))?;
    let events = q.query_map([h], Event::row)?;
    let mut tracks = std::collections::BTreeMap::<String, Vec<Event>>::new();
    let mut out=match format{
 "csv"=>"\u{feff}UTC,Kaynak,Kimlik,Tür,Kod,ASR,Triyaj,Durum,Enlem,Boylam,İçerik\r\n".into(),
 "html"=>format!("<!doctype html><html lang='tr'><meta charset='utf-8'><title>AKUB • Operasyon raporu</title><style>body{{font:13px Arial}}table{{border-collapse:collapse;width:100%;table-layout:fixed}}td,th{{border:1px solid #888;padding:5px;overflow-wrap:anywhere}}tr{{break-inside:avoid}}@media print{{button{{display:none}}}}</style><button onclick='window.print()'>Yazdır / PDF olarak kaydet</button><h1>MEB AKUB • Operasyon raporu</h1><p>Oda {} • {}</p><table><thead><tr><th>UTC</th><th>Kaynak / Kimlik</th><th>Kayıt</th><th style='width:53%'>Ayrıntılar</th></tr></thead><tbody>",xml(&h[..12]),iso(now())),
 "gpx"=>"<?xml version='1.0'?><gpx version='1.1' creator='MEB AKUB' xmlns='http://www.topografix.com/GPX/1/1'>".into(),
 "kml"=>"<?xml version='1.0'?><kml xmlns='http://www.opengis.net/kml/2.2'><Document>".into(),
 _=>bail!("Bilinmeyen biçim")};
    let mut routes = String::new();
    for event in events {
        let e = event?;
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
        if format == "gpx" {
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
        out += "</tbody></table><h2>Denetim geçmişi</h2>";
        let mut q =
            c.prepare("SELECT ts,action,event,actor,reason FROM audit WHERE room=? ORDER BY seq")?;
        for row in q.query_map([h], |r| {
            Ok(format!(
                "{} {} #{} {} {}",
                iso(r.get(0)?),
                r.get::<_, String>(1)?,
                r.get::<_, i64>(2)?,
                r.get::<_, String>(3)?,
                r.get::<_, String>(4)?
            ))
        })? {
            write!(out, "<p>{}</p>", xml(&row?))?
        }
        out += "</html>"
    } else if format == "gpx" {
        out += "</gpx>"
    } else if format == "kml" {
        out += "</Document></kml>"
    }
    Ok(out)
}
