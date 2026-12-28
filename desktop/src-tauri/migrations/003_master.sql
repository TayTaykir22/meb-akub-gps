BEGIN IMMEDIATE;
-- No FK to rooms: jobs must survive removal of their parent and app restart.
CREATE TABLE sync_deletions(
 id INTEGER PRIMARY KEY AUTOINCREMENT,
 entity_type TEXT NOT NULL CHECK(entity_type IN ('worksite','sector','member','room')),
 entity_id TEXT NOT NULL,room_hash TEXT NOT NULL,
 deleted_at_ms INTEGER NOT NULL,actor TEXT NOT NULL CHECK(actor='desktop_command'),
 firebase_path TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'pending' CHECK(status IN ('pending','synced','failed')),
 retry_count INTEGER NOT NULL DEFAULT 0, next_retry_ms INTEGER NOT NULL DEFAULT 0,
 backup TEXT NOT NULL, targets TEXT NOT NULL, UNIQUE(room_hash,entity_type,entity_id)
);
CREATE INDEX deletion_due ON sync_deletions(status,next_retry_ms,id);
CREATE TRIGGER keep_tombstones BEFORE DELETE ON sync_deletions BEGIN SELECT RAISE(ABORT,'Silme günlüğü korunuyor'); END;
CREATE TRIGGER immutable_tombstones BEFORE UPDATE OF entity_type,entity_id,room_hash,deleted_at_ms,actor,backup,targets,firebase_path ON sync_deletions BEGIN SELECT RAISE(ABORT,'Silme günlüğü korunuyor'); END;
CREATE TABLE purge_targets(seq INTEGER PRIMARY KEY,job INTEGER NOT NULL REFERENCES sync_deletions(id));
CREATE TABLE event_mirrors(room TEXT NOT NULL,doc TEXT NOT NULL,kind TEXT NOT NULL,entity TEXT NOT NULL,PRIMARY KEY(room,doc));
-- A v2 pending withdrawal lacks a passcode and a pre-delete snapshot.
UPDATE outbox SET done=2 WHERE op='delete' AND done=0;
DROP TRIGGER protect_rooms;
DROP TRIGGER protect_events;
DROP TRIGGER protect_audit;
DROP TRIGGER purge_saved_drill;
CREATE TRIGGER protect_rooms BEFORE DELETE ON rooms WHEN
 EXISTS(SELECT 1 FROM settings WHERE k='room' AND v=OLD.hash)
 OR NOT EXISTS(SELECT 1 FROM sync_deletions WHERE room_hash=OLD.hash AND entity_type='room' AND entity_id=OLD.hash AND status='pending')
 BEGIN SELECT RAISE(ABORT,'Komuta onayı gerekli'); END;
CREATE TRIGGER protect_events BEFORE DELETE ON events WHEN
 NOT EXISTS(SELECT 1 FROM purge_targets p JOIN sync_deletions d ON p.job=d.id WHERE p.seq=OLD.seq AND d.room_hash=OLD.room AND d.status='pending')
 BEGIN SELECT RAISE(ABORT,'Kayıt korunuyor'); END;
CREATE TRIGGER protect_audit BEFORE DELETE ON audit WHEN
 NOT EXISTS(SELECT 1 FROM purge_targets p JOIN sync_deletions d ON p.job=d.id WHERE p.seq=OLD.event AND d.room_hash=OLD.room AND d.status='pending')
 BEGIN SELECT RAISE(ABORT,'Denetim korunuyor'); END;
CREATE TRIGGER reject_deleted_room BEFORE INSERT ON rooms WHEN EXISTS(SELECT 1 FROM sync_deletions WHERE room_hash=NEW.hash AND entity_type='room')
 BEGIN SELECT RAISE(ABORT,'Silinen oda kodu yeniden kullanılamaz'); END;
PRAGMA user_version=3;
COMMIT;