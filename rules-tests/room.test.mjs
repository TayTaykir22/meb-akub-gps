import {initializeTestEnvironment,assertFails,assertSucceeds} from '@firebase/rules-unit-testing'
import {readFileSync} from 'node:fs'
import {doc,getDoc,updateDoc,getDocFromServer,setDoc,deleteDoc,getDocs,collection,serverTimestamp,Timestamp,writeBatch} from 'firebase/firestore'
const env=await initializeTestEnvironment({projectId:'demo-akub',firestore:{
  host:'127.0.0.1',port:Number(process.env.AKUB_TEST_PORT || 8787),rules:readFileSync(new URL('../firestore.rules',import.meta.url),'utf8')}})
try {
await env.clearFirestore()
const a=env.authenticatedContext('alpha').firestore(), b=env.authenticatedContext('bravo').firestore()
const anon=env.unauthenticatedContext().firestore()
const path='rooms/'+'a'.repeat(64), entry=path+'/entries/alpha_live'
const expires=Timestamp.fromMillis(Date.now()+3600000)
const row={owner:'alpha',kind:'live',body:'{}',time:Date.now(),updated:serverTimestamp(),expires}
await assertFails(getDoc(doc(anon,path)))
await assertFails(getDocs(collection(b,'rooms')))
await assertSucceeds(getDoc(doc(a,path)))
for (const extra of [{},{mode:'drill'},{mode:'REAL',role:'Lider'}])
  await assertFails(setDoc(doc(a,path),{owner:'alpha',expires,...extra}))
const admin = async (path, data) => env.withSecurityRulesDisabled(ctx=>setDoc(doc(ctx.firestore(),path),data))
const creator=env.authenticatedContext('creator').firestore()
const pc=env.authenticatedContext('pc').firestore()
await assertFails(setDoc(doc(a,path),{owner:'alpha',expires,mode:'DRILL'}))
await assertFails(setDoc(doc(a,path),{owner:'alpha',expires:null,mode:'REAL'}))
await admin('desktop_devices/creator',{enabled:true})
await admin('desktop_devices/pc',{enabled:true})
await assertFails(setDoc(doc(creator,path),{owner:'alpha',expires,mode:'DRILL'}))
await assertSucceeds(setDoc(doc(creator,path),{owner:'creator',expires,mode:'DRILL'}))
const batch=writeBatch(a)

batch.set(doc(a,path+'/members/alpha'),{uid:'alpha'})
await assertSucceeds(batch.commit())
await assertFails(setDoc(doc(a,path),{owner:'bravo',expires,mode:'DRILL'}))
await assertFails(setDoc(doc(a,path),{owner:'alpha',expires,mode:'REAL'}))
await assertFails(deleteDoc(doc(a,path)))
await assertFails(setDoc(doc(b,path+'/members/alpha'),{uid:'alpha'}))
await assertFails(getDocs(collection(b,path+'/entries')))
await assertSucceeds(setDoc(doc(a,entry),row))
await assertFails(getDoc(doc(b,entry)))
await assertFails(setDoc(doc(b,path+'/entries/bravo_profile'),{...row,owner:'bravo',kind:'profile'}))
await assertSucceeds(setDoc(doc(b,path+'/members/bravo'),{uid:'bravo'}))
await assertSucceeds(getDocs(collection(b,path+'/entries')))
const suffix='00000000-0000-0000-0000-000000000001'
function version(data, baseRevision=0) {
  return {...data,baseRevision,revision:baseRevision+1,deviceTime:data.time,updated_at_ms:data.time,
    updatedBy:data.updatedBy??data.owner,updatedAtServer:serverTimestamp(),conflictState:'SYNCED'}
}
function create(db,path,data) {
  if(!['sector','site'].includes(data.kind)) return setDoc(doc(db,path),data)
  const batch=writeBatch(db),[room,docId]=path.split('/entries/')
  batch.set(doc(db,room+'/claims/'+data.entityKey),{docId})
  batch.set(doc(db,path),version(data))
  return batch.commit()
}
for (const mode of ['REAL','DRILL',null]) {
  const r='rooms/'+({REAL:'b',DRILL:'c',null:'d'}[mode]).repeat(64)
  if(mode) await assertSucceeds(setDoc(doc(creator,r),{owner:'creator',expires:mode==='REAL'?null:expires,mode}))
  else await env.withSecurityRulesDisabled(ctx=>setDoc(doc(ctx.firestore(),r),{owner:'creator',expires}))
  for(const [db,uid] of [[a,'alpha'],[b,'bravo']])
    await assertSucceeds(setDoc(doc(db,r+'/members/'+uid),{uid}))
  for(const kind of ['site','sector','pin','live','chat','profile']) for(const [db,owner] of [[a,'alpha'],[b,'bravo']]){
    const key=r+'/entries/'+owner+'_'+kind+(['live','profile'].includes(kind)?'':kind==='pin'?'_123':'_'+suffix)
    const record={...row,...(kind==='site'?{entityKey:'A-1'}:kind==='sector'?{entityKey:'A'}:{}),active:true,time:Date.now(),expires:mode==="DRILL"?expires:null,owner,kind,body:'{"role":"Lider"}'}
    if(owner==='bravo' && ['site','sector'].includes(kind)) {
      await assertFails(create(db,key,record))
      record.entityKey=kind==='site'?'C-1':'C'
    }
    await assertSucceeds(create(db,key,record))
    await assertFails(setDoc(doc(db,key),{...record,kind:kind==='pin'?'site':'pin'}))
    if (mode!=='DRILL') await assertFails(setDoc(doc(db,key),{...record,expires}))
    if (['live','profile'].includes(kind)) await assertSucceeds(setDoc(doc(db,key),{...record,active:false}))
    else await assertFails(setDoc(doc(db,key),{...record,active:false}))
    await assertFails(deleteDoc(doc(owner==='alpha'?b:a,key)))
    await assertFails(deleteDoc(doc(anon,key)))
    await assertFails(deleteDoc(doc(db,key)))
  }
  if(mode!=='DRILL') await assertFails(deleteDoc(doc(b,r+'/members/bravo')))
  await assertSucceeds(setDoc(doc(b,r+'/members/bravo'),{uid:'bravo',active:false}))
  await assertFails(getDocFromServer(doc(b,r+'/entries/alpha_live')))
}
for(const key of ['profile','chat_'+suffix,'site_'+suffix,'pin_42']) {
  const record=doc(a,path+'/entries/alpha_'+key)
  const packet={...row,...(key.startsWith('site_')?{entityKey:'A-1'}:{}),kind:key.split('_')[0],body:JSON.stringify({profile:{name:'A'}})}
  await assertSucceeds(create(a,record.path,packet))
  await assertSucceeds(getDoc(doc(b,record.path)))
  await assertFails(setDoc(doc(b,record.path),{...packet,owner:'bravo'}))
  await assertFails(deleteDoc(record))
}
await assertFails(setDoc(doc(b,entry),row))
await assertFails(deleteDoc(doc(b,entry)))
await assertFails(setDoc(doc(a,entry),{...row,time:Date.now()-60000}))
await assertFails(setDoc(doc(a,entry),{...row,body:'x'.repeat(20001)}))

await assertFails(deleteDoc(doc(a,entry)))

for(const letter of ["a","b"]){
 const h=letter.repeat(64),room="rooms/"+h,t="room_deletions/"+h
 const grant="desktop_grants/pc/rooms/"+h
 const stamp=Date.now()
 const marker={actor:"desktop_command",uid:"pc",deletedAtMs:stamp,deleted_at_ms:stamp}
 await admin(room+'/members/pc',{uid:'pc',active:true})
 const secPath=room+'/entries/alpha_sector_'+suffix
 const sec={...row,kind:'sector',entityKey:'A',active:true,expires:letter==='a'?expires:null}
 if(letter==='a') await assertSucceeds(create(a,secPath,sec))
 const at=Date.now()-600000
 const patch=version({...sec,body:'{"sector":{"path":{"stage":"DONE"}}}',updatedBy:'pc',time:at,updated_at_ms:at},1)
 await assertFails(setDoc(doc(pc,secPath),patch))
 await assertFails(setDoc(doc(pc,grant),{enabled:true}))
 await assertFails(setDoc(doc(pc,t),marker))
 await env.withSecurityRulesDisabled(ctx=>setDoc(doc(ctx.firestore(),grant),{enabled:true}))
 await admin('desktop_devices/pc',{enabled:false})
 await assertFails(setDoc(doc(pc,secPath),patch))
 await assertFails(setDoc(doc(pc,t),marker))
 await assertFails(updateDoc(doc(pc,room),{closed:true}))
 await admin('desktop_devices/pc',{enabled:true})
 const sos={...row,kind:'sos',expires:sec.expires}
 const state={...sos,kind:'sos_state'}
 await assertSucceeds(setDoc(doc(a,room+'/entries/alpha_sos_'+suffix),sos))
 await assertFails(setDoc(doc(a,room+'/entries/alpha_sos_'+suffix),sos))
 await assertFails(setDoc(doc(a,room+'/entries/alpha_sos_state_'+suffix),state))
 await assertSucceeds(setDoc(doc(pc,room+'/entries/pc_sos_state_'+suffix),{...state,owner:'pc'}))
 await assertSucceeds(setDoc(doc(pc,secPath),patch))
 await assertFails(setDoc(doc(pc,secPath),patch))
 const later=version({...patch,time:at+1},2)
 await assertFails(setDoc(doc(pc,secPath),{...later,owner:'pc'}))
 await assertFails(setDoc(doc(pc,secPath),{...later,entityKey:'B'}))
 await assertFails(setDoc(doc(pc,secPath),{...later,updatedBy:'alpha'}))
 await assertFails(setDoc(doc(pc,secPath.replace('alpha','charlie')),{...later,owner:'charlie'}))
 await assertFails(setDoc(doc(b,secPath),{...later,updatedBy:'bravo'}))
 await assertSucceeds(setDoc(doc(a,secPath),{...later,updatedBy:'alpha'}))
 await assertFails(deleteDoc(doc(pc,room)))
 await assertFails(setDoc(doc(a,t),{...marker,uid:"alpha"}))
 for(const [i,kind] of ['BASE','CLUE','HAZARD','OTHER'].entries()){
   const pin='entries/alpha_pin_'+(901+i)
   const data={...row,kind:'pin',time:Date.now(),expires:letter==='a'?expires:null,body:JSON.stringify({pin:{kind,id:901+i}})}
   await assertSucceeds(setDoc(doc(a,room+'/'+pin),data))
   await assertFails(deleteDoc(doc(a,room+'/'+pin)))
   await assertFails(deleteDoc(doc(pc,room+'/'+pin)))
   await assertFails(setDoc(doc(a,t+'/'+pin),{...marker,uid:'alpha'}))
   await assertSucceeds(setDoc(doc(pc,t+'/'+pin),marker))
   await assertFails(deleteDoc(doc(a,room+'/'+pin)))
   if(i===0) {
     await admin('desktop_devices/pc',{enabled:false})
     await assertFails(deleteDoc(doc(pc,room+'/'+pin)))
     await admin('desktop_devices/pc',{enabled:true})
     await admin(grant,{enabled:false})
     await assertFails(deleteDoc(doc(pc,room+'/'+pin)))
     await admin(grant,{enabled:true})
   }
   await assertSucceeds(deleteDoc(doc(pc,room+'/'+pin)))
   await assertSucceeds(deleteDoc(doc(pc,room+'/'+pin)))
   await assertFails(setDoc(doc(a,room+'/'+pin),data))
 }
 const key="entries/alpha_site_"+suffix
 await assertSucceeds(create(pc,room+'/entries/pc_site_'+suffix,{...patch,owner:'pc',kind:'site',entityKey:'B-4'}))
 const editedSite={...patch,kind:'site',entityKey:'A-1',body:'{"site":{"code":"A-1"}}'}
 await assertSucceeds(setDoc(doc(pc,room+'/'+key),editedSite))
 const lock=doc(pc,t+'/codes/A')
 await assertFails(setDoc(doc(a,lock.path),{phase:'locked',uid:'alpha'}))
 await assertSucceeds(setDoc(lock,{phase:'locked',uid:'pc'}))
 const child=room+'/entries/alpha_site_'+suffix.slice(0,-1)+'3'
 await assertFails(create(a,child,{...sec,kind:'site',entityKey:'A-2'}))
 await assertFails(setDoc(doc(pc,room+'/'+key),version(editedSite,2)))
 await assertSucceeds(deleteDoc(lock))
 await assertFails(deleteDoc(doc(pc,room+"/"+key)))
 const siteLock=doc(pc,t+"/codes/A-1")
 await assertFails(setDoc(siteLock,marker))
 await assertSucceeds(setDoc(siteLock,{phase:'locked',uid:'pc'}))
 await assertSucceeds(setDoc(doc(pc,t+"/"+key),marker))
 await assertFails(deleteDoc(doc(pc,room+"/"+key)))
 await assertSucceeds(setDoc(siteLock,marker))
 await assertFails(deleteDoc(siteLock))
 await assertFails(create(a,room+"/"+key.slice(0,-1)+"2",{...sec,kind:"site",entityKey:"A-1"}))

 await assertSucceeds(getDocs(collection(a,t+"/codes")))
 await assertFails(getDocs(collection(anon,t+"/codes")))
 await assertSucceeds(deleteDoc(doc(pc,room+"/"+key)))
 await assertSucceeds(deleteDoc(doc(pc,room+"/"+key)))
 await assertFails(deleteDoc(doc(pc,t+"/"+key)))
 const data={...row,kind:"site",entityKey:"A-1",expires:letter==='a'?expires:null}
 await assertFails(setDoc(doc(a,room+"/"+key),data))
 await assertFails(setDoc(doc(a,room+"/"+key.slice(0,-1)+"2"),data))
 await assertSucceeds(create(a,room+"/"+key.slice(0,-1)+"2",{...data,entityKey:"B-2"}))
 await assertSucceeds(setDoc(lock,{phase:'locked',uid:'pc'}))
 await assertSucceeds(setDoc(lock,marker))
 await assertFails(create(a,child,{...sec,kind:'site',entityKey:'A-2'}))
 await assertSucceeds(setDoc(doc(pc,t+"/members/bravo"),marker))
 await assertSucceeds(deleteDoc(doc(pc,room+"/members/bravo")))
 await assertSucceeds(getDocFromServer(doc(b,t+"/members/bravo")))
 await assertFails(getDocs(collection(b,t+"/codes")))
 await assertFails(setDoc(doc(b,room+"/members/bravo"),{uid:"bravo"}))
 await assertSucceeds(setDoc(doc(pc,t),marker))
 await assertSucceeds(getDocs(collection(pc,room+"/entries")))
 await assertSucceeds(deleteDoc(doc(pc,room+"/entries/alpha_live")))
 await admin('desktop_devices/pc',{enabled:false})
 await assertFails(deleteDoc(doc(pc,room)))
 await admin('desktop_devices/pc',{enabled:true})
 await assertSucceeds(deleteDoc(doc(pc,room)))
 await assertSucceeds(getDocFromServer(doc(a,t)))
 await assertFails(setDoc(doc(a,room),{owner:"alpha",expires,mode:"DRILL"}))
}
const selfGrant = 'desktop_grants/alpha/rooms/'+'b'.repeat(64)
await assertFails(setDoc(doc(a,selfGrant),{enabled:true}))
await assertFails(setDoc(doc(a,'desktop_devices/alpha'),{enabled:true}))
await env.withSecurityRulesDisabled(ctx=>setDoc(doc(ctx.firestore(),'desktop_devices/alpha'),{enabled:true}))
const newHash='f'.repeat(64)
await assertSucceeds(setDoc(doc(a,'rooms/'+newHash),{owner:'alpha',expires,mode:'DRILL'}))
const own='desktop_grants/alpha/rooms/'+newHash
await assertFails(setDoc(doc(b,own),{enabled:true}))
await assertFails(setDoc(doc(a,own),{enabled:true,extra:true}))
await assertSucceeds(setDoc(doc(a,own),{enabled:true}))
await assertFails(deleteDoc(doc(a,own)))
await env.withSecurityRulesDisabled(ctx=>setDoc(doc(ctx.firestore(),own),{enabled:false}))
await assertFails(setDoc(doc(a,own),{enabled:true}))
const other='e'.repeat(64)
await assertFails(setDoc(doc(b,'rooms/'+other),{owner:'bravo',expires:null,mode:'REAL'}))
await assertSucceeds(setDoc(doc(creator,'rooms/'+other),{owner:'creator',expires:null,mode:'REAL'}))
await assertFails(setDoc(doc(a,'desktop_grants/alpha/rooms/'+other),{enabled:true}))
const drill='rooms/'+newHash
const prior=env.authenticatedContext('prior').firestore()
await admin('desktop_grants/prior/rooms/'+newHash,{enabled:true})
await assertFails(updateDoc(doc(prior,drill),{closed:true}))
await assertFails(getDocFromServer(doc(prior,'desktop_grants/prior/rooms/'+newHash)))
const oldDrill='rooms/'+'2'.repeat(64)
await admin(oldDrill,{mode:'DRILL',owner:'creator',expires:Timestamp.fromMillis(Date.now()-3600000)})
await admin('desktop_grants/creator/rooms/'+'2'.repeat(64),{enabled:true})
await assertFails(setDoc(doc(b,oldDrill+'/members/bravo'),{uid:'bravo'}))
await assertSucceeds(updateDoc(doc(creator,oldDrill),{expires}))
await assertSucceeds(setDoc(doc(b,oldDrill+'/members/bravo'),{uid:'bravo'}))
await assertFails(setDoc(doc(creator,'rooms/'+'3'.repeat(64)),{mode:'DRILL',owner:'creator',expires:Timestamp.fromMillis(Date.now()+80*3600000)}))
await assertFails(setDoc(doc(creator,'rooms/'+'3'.repeat(64)),{mode:'REAL',owner:'creator',expires}))
await assertFails(setDoc(doc(creator,'rooms/'+'3'.repeat(64)),{mode:'DRILL',owner:'creator',expires:null}))
await admin('desktop_devices/pc',{enabled:false})
await assertFails(setDoc(doc(pc,'rooms/'+'4'.repeat(64)),{mode:'REAL',owner:'pc',expires:null}))
await admin('desktop_devices/pc',{enabled:true})
const longer=Timestamp.fromMillis(expires.toMillis()+3600000)
await assertFails(updateDoc(doc(a,drill),{expires:longer}))
await assertFails(setDoc(doc(a,drill+'/members/alpha'),{uid:'alpha'}))
await admin(own,{enabled:true})
await assertFails(updateDoc(doc(b,drill),{expires:longer}))
await assertFails(updateDoc(doc(a,drill),{expires:Timestamp.fromMillis(longer.toMillis()+100*3600000)}))
await assertFails(updateDoc(doc(a,drill),{expires:longer,owner:'bravo'}))
await assertFails(updateDoc(doc(a,drill),{expires:longer,mode:'REAL'}))
await assertFails(updateDoc(doc(a,drill),{expires:Timestamp.fromMillis(Date.now()+60000)}))
await assertSucceeds(updateDoc(doc(a,drill),{expires:longer}))
await assertSucceeds(setDoc(doc(a,drill+'/members/alpha'),{uid:'alpha'}))
await assertSucceeds(setDoc(doc(a,drill+'/entries/alpha_profile'),{...row,kind:'profile',expires:longer}))
await admin('desktop_devices/alpha',{enabled:false})
await assertFails(setDoc(doc(a,drill+'/entries/alpha_profile'),{...row,kind:'profile',expires:longer}))
await assertFails(updateDoc(doc(a,drill),{closed:true}))
await admin('desktop_devices/alpha',{enabled:true})
const real='rooms/'+other
await assertSucceeds(setDoc(doc(creator,'desktop_grants/creator/rooms/'+other),{enabled:true}))
await assertFails(updateDoc(doc(creator,real),{expires:longer}))
const legacy='rooms/'+'1'.repeat(64)
const past=Timestamp.fromMillis(Date.now()-10*86400000)
await admin(legacy,{owner:'creator',mode:'REAL',expires:past})
for (const path of [real,legacy,drill]) {
 const user=doc(b,path+'/members/bravo')
 await assertSucceeds(setDoc(user,{uid:'bravo'}))
 const item=doc(b,path+'/entries/bravo_profile')
 const payload={...row,kind:'profile',owner:'bravo',expires:path===drill?longer:null}
 await assertSucceeds(setDoc(item,payload))
 const cmd=path===drill?a:creator
 if(path===legacy) await admin('desktop_grants/creator/rooms/'+'1'.repeat(64),{enabled:true})
 await assertFails(updateDoc(doc(b,path),{closed:true}))
 await assertSucceeds(updateDoc(doc(cmd,path),{closed:true}))
 await assertSucceeds(getDocFromServer(item))
 await assertFails(setDoc(item,payload))
 await assertFails(setDoc(doc(pc,path+'/members/pc'),{uid:'pc'}))
 await assertFails(deleteDoc(doc(cmd,path+'/entries/bravo_profile')))
 await assertFails(setDoc(user,{uid:'bravo'}))
 await assertFails(updateDoc(doc(cmd,path),{closed:false}))
 await assertFails(updateDoc(doc(cmd,path),{expires:Timestamp.fromMillis(longer.toMillis()+1000)}))
 await assertFails(setDoc(doc(cmd,path.replace('rooms/','room_deletions/')),{uid:path===drill?'alpha':'creator',actor:'desktop_command',deletedAtMs:Date.now()}))
}
console.log('Room security checks passed')
} finally {await env.cleanup()}
