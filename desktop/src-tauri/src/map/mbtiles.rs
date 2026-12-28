use anyhow::{bail, ensure, Result};
use rusqlite::{params, Connection, OpenFlags};
use std::{fs, path::Path};
fn open(p: &Path) -> Result<Connection> {
    let c = Connection::open_with_flags(
        p,
        OpenFlags::SQLITE_OPEN_READ_ONLY | OpenFlags::SQLITE_OPEN_NO_MUTEX,
    )?;
    c.execute_batch("PRAGMA trusted_schema=OFF;PRAGMA query_only=ON;")?;
    Ok(c)
}
pub fn center(path: &Path) -> Option<[f64; 3]> {
    if path.is_dir() {
        return None;
    }
    let c = open(path).ok()?;
    let metadata: String = c
        .query_row("SELECT value FROM metadata WHERE name='center'", [], |r| {
            r.get(0)
        })
        .ok()?;
    let mut values = metadata.split(',').map(|s| s.trim().parse::<f64>().ok());
    let lon = values.next()??;
    let lat = values.next()??;
    let zoom = values.next()??;
    (lon.abs() <= 180. && lat.abs() <= 85.05113 && (0.0..=24.0).contains(&zoom))
        .then_some([lat, lon, zoom])
}
pub fn validate(p: &Path) -> Result<()> {
    if p.is_dir() {
        return Ok(());
    }
    let c = open(p)?;
    let format: String =
        c.query_row("SELECT value FROM metadata WHERE name='format'", [], |r| {
            r.get(0)
        })?;
    ensure!(
        matches!(format.as_str(), "png" | "jpg" | "jpeg" | "webp"),
        "Yalnızca raster MBTiles desteklenir"
    );
    c.query_row("SELECT 1 FROM tiles LIMIT 1", [], |_| Ok(()))?;
    Ok(())
}
pub fn tile(path: &Path, z: u32, x: u32, y: u32) -> Result<(&'static str, Vec<u8>)> {
    ensure!(z <= 24 && x < (1 << z) && y < (1 << z));
    let bytes: Vec<u8> = if path.is_dir() {
        let root = path.canonicalize()?;
        let dir = root.join(z.to_string()).join(x.to_string());
        let file = ["png", "jpg", "jpeg", "webp"]
            .iter()
            .map(|ext| dir.join(format!("{y}.{ext}")))
            .find(|p| p.is_file())
            .ok_or_else(|| anyhow::anyhow!("Karo yok"))?
            .canonicalize()?;
        ensure!(file.starts_with(&root) && file.metadata()?.len() <= 8388608);
        fs::read(file)?
    } else {
        let c = open(path)?;
        let tms = (1u32 << z) - 1 - y;
        c.query_row("SELECT tile_data FROM tiles WHERE zoom_level=? AND tile_column=? AND tile_row=? AND length(tile_data)<=8388608",params![z,x,tms],|r|r.get(0))?
    };
    let mime = if bytes.starts_with(b"\x89PNG\r\n\x1a\n") {
        "image/png"
    } else if bytes.starts_with(&[255, 216, 255]) {
        "image/jpeg"
    } else if bytes.starts_with(b"RIFF") && bytes.get(8..12) == Some(b"WEBP") {
        "image/webp"
    } else {
        bail!("Geçersiz karo")
    };
    Ok((mime, bytes))
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn flips_tms_and_rejects_invalid() {
        let dir = std::env::temp_dir().join(uuid::Uuid::new_v4().to_string());
        fs::create_dir_all(dir.join("2/1")).unwrap();
        let p = dir.join("a.mbtiles");
        let c = Connection::open(&p).unwrap();
        c.execute_batch("CREATE TABLE tiles(zoom_level,tile_column,tile_row,tile_data);CREATE TABLE metadata(name,value);INSERT INTO metadata VALUES('format','png');INSERT INTO tiles VALUES(2,1,3,x'89504E470D0A1A0A');").unwrap();
        drop(c);
        validate(&p).unwrap();
        let (mime, b) = tile(&p, 2, 1, 0).unwrap();
        assert_eq!(mime, "image/png");
        assert!(tile(&p, 2, 1, 3).is_err());
        assert!(tile(&p, 32, 1, 0).is_err());
        fs::write(dir.join("2/1/0.png"), &b).unwrap();
        assert_eq!(tile(&dir, 2, 1, 0).unwrap().1, b);
        fs::remove_dir_all(dir).unwrap();
    }
}
