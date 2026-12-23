// Run after KSP generates the migration, using Node 22.13 or newer.
import {DatabaseSync} from 'node:sqlite'
import {readFileSync} from 'node:fs'
import assert from 'node:assert/strict'
const db=new DatabaseSync(':memory:')
const schema=n=>JSON.parse(readFileSync('app/schemas/tr.akub.field.FieldDb/'+n+'.json')).database.entities
db.exec('PRAGMA foreign_keys=ON')
for(const table of schema(1)){
  for(const sql of [table.createSql,...(table.indices||[]).map(x=>x.createSql)])
    db.exec(sql.replaceAll('$'+'{TABLE_NAME}',table.tableName))
}
db.exec("INSERT INTO Path VALUES('A','PENDING','s'); INSERT INTO Vertex VALUES('s',1,41,26,NULL,123); INSERT INTO Pin VALUES('Üs','BASE','not',1,41,26,42,123);")
const code=readFileSync('app/build/generated/ksp/debug/kotlin/tr/akub/field/FieldDb_AutoMigration_1_2_Impl.kt','utf8')
for(const match of code.matchAll(/connection\.execSQL\("([^"]+)"\)/g)) db.exec(match[1])
for(const table of schema(2)){
  const cols=db.prepare('PRAGMA table_info('+table.tableName+')').all().map(c=>c.name)
  assert.deepEqual(cols,table.fields.map(f=>f.columnName))
}
assert.equal(db.prepare('SELECT name FROM Pin').get().name,'Üs')
assert.equal(db.prepare('SELECT lat FROM Vertex').get().lat,41)
db.exec("INSERT INTO Worksite VALUES('s','A-1','T','A',2,0,0,null,1,'ACTIVE',100,'i',41,26,null,123)")
assert.throws(()=>db.exec("DELETE FROM Path WHERE uid='s'"))
db.exec("INSERT INTO Pending VALUES('r','profile','profile','new'); DELETE FROM Pending WHERE room='r' AND key='profile' AND revision='old'")
assert.equal(db.prepare('SELECT count(*) AS total FROM Pending').get().total,1)
db.exec("INSERT INTO Operation VALUES('r','AKUB-1234',1,123456,1)")
const next=readFileSync('app/build/generated/ksp/debug/kotlin/tr/akub/field/FieldDb_AutoMigration_2_3_Impl.kt','utf8')
for(const match of next.matchAll(/connection\.execSQL\("([^"]+)"\)/g)) db.exec(match[1])
for(const t of schema(3)) assert.deepEqual(db.prepare('PRAGMA table_info('+t.tableName+')').all().map(x=>x.name).sort(), t.fields.map(x=>x.columnName).sort())
assert.equal(db.prepare('SELECT roomId FROM Path').get().roomId,null)
assert.equal(db.prepare('SELECT count(*) AS n FROM Operation WHERE mode IS NULL AND ownerUid IS NULL AND joined=1').get().n,1)
assert.equal(db.prepare('SELECT code FROM Worksite').get().code,'A-1')
assert.throws(()=>db.exec("DELETE FROM Path WHERE uid='s'"))
assert.equal(db.prepare('SELECT revision FROM Pending').get().revision,'new')
db.exec("UPDATE Operation SET mode='DRILL',ownerUid='leader'; UPDATE Path SET roomId='r'; INSERT INTO Entry VALUES('r','site_i','self','site','{}',123)")
const v4=readFileSync('app/build/generated/ksp/debug/kotlin/tr/akub/field/FieldDb_AutoMigration_3_4_Impl.kt','utf8')
for(const match of v4.matchAll(/connection\.execSQL\("([^"]+)"\)/g)) db.exec(match[1])
for(const t of schema(4)) assert.deepEqual(db.prepare('PRAGMA table_info('+t.tableName+')').all().map(x=>x.name).sort(),t.fields.map(x=>x.columnName).sort())
for(const t of ['Path','Pin','Worksite']) assert.equal(db.prepare('SELECT creatorUid FROM '+t).get().creatorUid,null)
assert.equal(db.prepare('SELECT memberUid FROM Operation').get().memberUid,null)
assert.equal(db.prepare('SELECT ownerUid FROM Operation').get().ownerUid,'leader')
assert.equal(db.prepare('SELECT revision FROM Pending').get().revision,'new')
assert.equal(db.prepare('SELECT key FROM Entry').get().key,'site_i')
assert.throws(()=>db.exec("DELETE FROM Path WHERE uid='s'"))
console.log('Migration, parent protection and queue revision checks passed')
db.close()
