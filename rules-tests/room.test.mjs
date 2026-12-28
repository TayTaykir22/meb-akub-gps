import {initializeTestEnvironment,assertFails,assertSucceeds} from '@firebase/rules-unit-testing'
import {readFileSync} from 'node:fs'
import {doc,getDoc,getDocFromServer,setDoc,deleteDoc,getDocs,collection,serverTimestamp,Timestamp,writeBatch} from 'firebase/firestore'
const env=await initializeTestEnvironment({projectId:'demo-akub',firestore:{
  host:'127.0.0.1',port:8787,rules:readFileSync(new URL('../firestore.rules',import.meta.url),'utf8')}})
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
const batch=writeBatch(a)
batch.set(doc(a,path),{owner:'alpha',expires,mode:'DRILL'})
batch.set(doc(a,path+'/members/alpha'),{uid:'alpha'})
await assertSucceeds(batch.commit())
await assertFails(setDoc(doc(a,path),{owner:'bravo',expires,mode:'DRILL'}))
await assertFails(setDoc(doc(a,path),{owner:'alpha',expires,mode:'REAL'}))
await assertFails(deleteDoc(doc(a,path)))
await assertFails(setDoc(doc(b,path+'/members/alpha'),{uid:'alpha'}))
await assertFails(getDocs(collection(b,path+'/entries')))
await assertSucceeds(setDoc(doc(a,entry),row))
await assertFails(getDoc(doc(b,entry)))
await assertSucceeds(setDoc(doc(b,path+'/members/bravo'),{uid:'bravo'}))
await assertSucceeds(getDocs(collection(b,path+'/entries')))
const suffix='00000000-0000-0000-0000-000000000001'
for (const mode of ['REAL','DRILL',null]) {
  const r='rooms/'+({REAL:'b',DRILL:'c',null:'d'}[mode]).repeat(64)
  if(mode) await assertSucceeds(setDoc(doc(a,r),{owner:'alpha',expires,mode}))
  else await env.withSecurityRulesDisabled(ctx=>setDoc(doc(ctx.firestore(),r),{owner:'alpha',expires}))
  for(const [db,uid] of [[a,'alpha'],[b,'bravo']])
    await assertSucceeds(setDoc(doc(db,r+'/members/'+uid),{uid}))
  for(const kind of ['site','sector','pin','live','chat','profile']) for(const [db,owner] of [[a,'alpha'],[b,'bravo']]){
    const key=r+'/entries/'+owner+'_'+kind+(['live','profile'].includes(kind)?'':kind==='pin'?'_123':'_'+suffix)
    const record={...row,...(kind==='site'?{entityKey:'A-1'}:kind==='sector'?{entityKey:'A'}:{}),active:true,time:Date.now(),expires:mode==="DRILL"?expires:null,owner,kind,body:'{"role":"Lider"}'}
    await assertSucceeds(setDoc(doc(db,key),record))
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
  await assertSucceeds(setDoc(record,packet))
  await assertSucceeds(getDoc(doc(b,record.path)))
  await assertFails(setDoc(doc(b,record.path),{...packet,owner:'bravo'}))
  await assertFails(deleteDoc(record))
}
await assertFails(setDoc(doc(b,entry),row))
await assertFails(deleteDoc(doc(b,entry)))
await assertFails(setDoc(doc(a,entry),{...row,time:Date.now()-60000}))
await assertFails(setDoc(doc(a,entry),{...row,body:'x'.repeat(20001)}))

await assertFails(deleteDoc(doc(a,entry)))
const pc=env.authenticatedContext("pc").firestore()
for(const letter of ["a","b"]){
 const h=letter.repeat(64),room="rooms/"+h,t="room_deletions/"+h
 const grant="desktop_grants/pc/rooms/"+h
 const stamp=Date.now()
 const marker={actor:"desktop_command",uid:"pc",deletedAtMs:stamp,deleted_at_ms:stamp}
 await assertSucceeds(setDoc(doc(pc,room+'/members/pc'),{uid:'pc',active:true}))
 const secPath=room+'/entries/alpha_sector_'+suffix
 const sec={...row,kind:'sector',entityKey:'A',active:true,expires:letter==='a'?expires:null}
 if(letter==='a') await assertSucceeds(setDoc(doc(a,secPath),sec))
 const at=Date.now()+1000
 const patch={...sec,body:'{"sector":{"path":{"stage":"DONE"}}}',updatedBy:'pc',time:at,updated_at_ms:at}
 await assertFails(setDoc(doc(pc,secPath),patch))
 await assertFails(setDoc(doc(pc,grant),{enabled:true}))
 await assertFails(setDoc(doc(pc,t),marker))
 await env.withSecurityRulesDisabled(ctx=>setDoc(doc(ctx.firestore(),grant),{enabled:true}))
 await assertSucceeds(setDoc(doc(pc,secPath),patch))
 await assertFails(setDoc(doc(pc,secPath),patch))
 const later={...patch,time:at+1,updated_at_ms:at+1}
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
   await assertSucceeds(deleteDoc(doc(pc,room+'/'+pin)))
   await assertSucceeds(deleteDoc(doc(pc,room+'/'+pin)))
   await assertFails(setDoc(doc(a,room+'/'+pin),data))
 }
 const key="entries/alpha_site_"+suffix
 await assertFails(deleteDoc(doc(pc,room+"/"+key)))
 await assertSucceeds(setDoc(doc(pc,t+"/codes/A-1"),marker))
 await assertSucceeds(setDoc(doc(pc,t+"/"+key),marker))
 await assertSucceeds(getDocs(collection(a,t+"/codes")))
 await assertFails(getDocs(collection(anon,t+"/codes")))
 await assertSucceeds(deleteDoc(doc(pc,room+"/"+key)))
 await assertSucceeds(deleteDoc(doc(pc,room+"/"+key)))
 await assertFails(deleteDoc(doc(pc,t+"/"+key)))
 const data={...row,kind:"site",entityKey:"A-1",expires:letter==='a'?expires:null}
 await assertFails(setDoc(doc(a,room+"/"+key),data))
 await assertFails(setDoc(doc(a,room+"/"+key.slice(0,-1)+"2"),data))
 await assertSucceeds(setDoc(doc(a,room+"/"+key.slice(0,-1)+"2"),{...data,entityKey:"B-2"}))
 await assertSucceeds(setDoc(doc(pc,t+"/members/bravo"),marker))
 await assertSucceeds(deleteDoc(doc(pc,room+"/members/bravo")))
 await assertSucceeds(getDocFromServer(doc(b,t+"/members/bravo")))
 await assertFails(getDocs(collection(b,t+"/codes")))
 await assertFails(setDoc(doc(b,room+"/members/bravo"),{uid:"bravo"}))
 await assertSucceeds(setDoc(doc(pc,t),marker))
 await assertSucceeds(getDocs(collection(pc,room+"/entries")))
 await assertSucceeds(deleteDoc(doc(pc,room+"/entries/alpha_live")))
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
await assertSucceeds(setDoc(doc(b,'rooms/'+other),{owner:'bravo',expires,mode:'REAL'}))
await assertFails(setDoc(doc(a,'desktop_grants/alpha/rooms/'+other),{enabled:true}))
console.log('Room security checks passed')
} finally {await env.cleanup()}
