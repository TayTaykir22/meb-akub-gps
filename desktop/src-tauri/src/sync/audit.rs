use super::coordinator::*;
use anyhow::{ensure, Result};
use rusqlite::{params, Connection, OptionalExtension};
use serde_json::{json, Value};

pub fn report(c: &Connection, h: &str) -> Result<Value> {
    let mut counts = json!({});
    let mut q = c.prepare(
        "SELECT outcome,count(*) FROM sync_deletions WHERE room_hash=? GROUP BY outcome",
    )?;
    for row in q.query_map([h], |r| Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)?)))? {
        let (k, n) = row?;
        counts[k] = json!(n);
    }
    let error=c.query_row("SELECT error_detail FROM deletion_audit_log WHERE room_hash=? AND error_detail IS NOT NULL ORDER BY audit_id DESC LIMIT 1",[h],|r|r.get::<_,String>(0)).optional()?;
    let rows=c.prepare("SELECT entity_type,entity_id,status,created_at_ms,retry_count FROM deletion_audit_log WHERE room_hash=? ORDER BY audit_id DESC LIMIT 12")?.query_map([h],|r|Ok(json!([r.get::<_,String>(0)?,r.get::<_,String>(1)?,r.get::<_,String>(2)?,r.get::<_,i64>(3)?,r.get::<_,i64>(4)?])))?.collect::<rusqlite::Result<Vec<_>>>()?;
    Ok(json!({"counts":counts,"last_error":error,"rows":rows}))
}
pub fn retry(c: &Connection, h: &str) -> Result<usize> {
    Ok(c.execute("UPDATE sync_deletions SET next_retry_ms=0,status='pending',outcome='pending',changed_ms=?,error_detail=NULL WHERE room_hash=? AND status!='synced'",params![now(),h])?)
}
pub fn export(c: &Connection, h: &str, format: &str) -> Result<Vec<u8>> {
    ensure!(matches!(format, "json" | "csv"));
    let mut q =
        c.prepare("SELECT * FROM deletion_audit_log WHERE room_hash=? ORDER BY audit_id")?;
    let keys = q
        .column_names()
        .into_iter()
        .map(String::from)
        .collect::<Vec<_>>();
    let mut out = if format == "csv" {
        format!("\u{feff}{}\r\n", keys.join(","))
    } else {
        "[".into()
    };
    let mut rows = q.query([h])?;
    while let Some(row) = rows.next()? {
        let mut record = json!({});
        let mut cells = Vec::new();
        for (i, key) in keys.iter().enumerate() {
            use rusqlite::types::ValueRef;
            let v = match row.get_ref(i)? {
                ValueRef::Integer(n) => json!(n),
                ValueRef::Text(b) => json!(std::str::from_utf8(b)?),
                _ => Value::Null,
            };
            if format == "json" {
                record[key] = v;
            } else {
                let mut s = match v {
                    Value::Null => String::new(),
                    Value::String(s) => s,
                    _ => v.to_string(),
                };
                if s.trim_start().starts_with(['=', '+', '-', '@']) {
                    s.insert(0, '\'');
                }
                cells.push(format!("\"{}\"", s.replace('"', "\"\"")));
            }
        }
        if format == "json" {
            if out.len() > 1 {
                out.push(',')
            }
            out.push_str(&record.to_string());
        } else {
            out.push_str(&cells.join(","));
            out.push_str("\r\n");
        }
    }
    if format == "json" {
        out.push(']')
    }
    Ok(out.into_bytes())
}
