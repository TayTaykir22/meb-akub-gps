-- Expand the v4 CHECK without renumbering jobs or rewriting audit history.
PRAGMA foreign_keys=OFF;
PRAGMA legacy_alter_table=ON;
BEGIN IMMEDIATE;
ALTER TABLE sync_deletions RENAME TO deletion_v4;
CREATE TABLE sync_deletions(
 id INTEGER PRIMARY KEY AUTOINCREMENT,
 entity_type TEXT NOT NULL CHECK(entity_type IN ('point','worksite','sector','member','room')),
 entity_id TEXT NOT NULL,room_hash TEXT NOT NULL,
 deleted_at_ms INTEGER NOT NULL,actor TEXT NOT NULL CHECK(actor='desktop_command'),
 firebase_path TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'pending' CHECK(status IN ('pending','synced','failed')),
 retry_count INTEGER NOT NULL DEFAULT 0, next_retry_ms INTEGER NOT NULL DEFAULT 0,
 backup TEXT NOT NULL, targets TEXT NOT NULL, UNIQUE(room_hash,entity_type,entity_id)
);
ALTER TABLE sync_deletions ADD COLUMN outcome TEXT NOT NULL DEFAULT 'pending'
 CHECK(outcome IN ('pending','retrying','failed_auth','synced','already_absent'));
ALTER TABLE sync_deletions ADD COLUMN error_detail TEXT;
ALTER TABLE sync_deletions ADD COLUMN changed_ms INTEGER;
INSERT INTO sync_deletions SELECT * FROM deletion_v4;
DROP TABLE deletion_v4;
CREATE INDEX deletion_due ON sync_deletions(status,next_retry_ms,id);
CREATE TRIGGER keep_tombstones BEFORE DELETE ON sync_deletions BEGIN SELECT RAISE(ABORT,'Silme günlüğü korunuyor'); END;
CREATE TRIGGER immutable_tombstones BEFORE UPDATE OF entity_type,entity_id,room_hash,deleted_at_ms,actor,backup,targets,firebase_path ON sync_deletions BEGIN SELECT RAISE(ABORT,'Silme günlüğü korunuyor'); END;
CREATE TRIGGER audit_enqueue AFTER INSERT ON sync_deletions BEGIN
 INSERT INTO deletion_audit_log VALUES(NULL,NEW.id,NEW.room_hash,NEW.entity_type,NEW.entity_id,
 NEW.firebase_path,NEW.actor,NEW.backup,'pending',NULL,NEW.deleted_at_ms,NULL,NEW.deleted_at_ms,0);
END;
CREATE TRIGGER audit_progress AFTER UPDATE OF outcome ON sync_deletions BEGIN
 INSERT INTO deletion_audit_log VALUES(NULL,NEW.id,NEW.room_hash,NEW.entity_type,NEW.entity_id,
 NEW.firebase_path,NEW.actor,NEW.backup,NEW.outcome,NEW.error_detail,NEW.changed_ms,
 CASE WHEN NEW.status='synced' THEN NEW.changed_ms END,NEW.deleted_at_ms,NEW.retry_count);
END;
PRAGMA user_version=5;
COMMIT;
PRAGMA legacy_alter_table=OFF;
PRAGMA foreign_keys=ON;
