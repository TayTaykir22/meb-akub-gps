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
    const record={...row,active:true,time:Date.now(),expires:mode==="DRILL"?expires:null,owner,kind,body:'{"role":"Lider"}'}
    await assertSucceeds(setDoc(doc(db,key),record))
    await assertFails(setDoc(doc(db,key),{...record,kind:kind==='pin'?'site':'pin'}))
    if (mode!=='DRILL') await assertFails(setDoc(doc(db,key),{...record,expires}))
    if (['live','profile'].includes(kind)) await assertSucceeds(setDoc(doc(db,key),{...record,active:false}))
    else await assertFails(setDoc(doc(db,key),{...record,active:false}))
    await assertFails(deleteDoc(doc(owner==='alpha'?b:a,key)))
    await assertFails(deleteDoc(doc(anon,key)))
    await (mode==='DRILL'?assertSucceeds:assertFails)(deleteDoc(doc(db,key)))
  }
  if(mode!=='DRILL') await assertFails(deleteDoc(doc(b,r+'/members/bravo')))
  await assertSucceeds(setDoc(doc(b,r+'/members/bravo'),{uid:'bravo',active:false}))
  await assertFails(getDocFromServer(doc(b,r+'/entries/alpha_live')))
}
for(const key of ['profile','chat_'+suffix,'site_'+suffix,'pin_42']) {
  const record=doc(a,path+'/entries/alpha_'+key)
  const packet={...row,kind:key.split('_')[0],body:JSON.stringify({profile:{name:'A'}})}
  await assertSucceeds(setDoc(record,packet))
  await assertSucceeds(getDoc(doc(b,record.path)))
  await assertFails(setDoc(doc(b,record.path),{...packet,owner:'bravo'}))
  await assertSucceeds(deleteDoc(record))
}
await assertFails(setDoc(doc(b,entry),row))
await assertFails(deleteDoc(doc(b,entry)))
await assertFails(setDoc(doc(a,entry),{...row,time:Date.now()-60000}))
await assertFails(setDoc(doc(a,entry),{...row,body:'x'.repeat(20001)}))
await assertSucceeds(deleteDoc(doc(a,entry)))
await assertFails(deleteDoc(doc(a,entry)))
await assertSucceeds(deleteDoc(doc(b,path+'/members/bravo')))
await assertFails(getDocs(collection(b,path+'/entries')))
await env.withSecurityRulesDisabled(async context=>{
  await setDoc(doc(context.firestore(),path),{owner:'alpha',expires:Timestamp.fromMillis(Date.now()-60000)})
})
await assertFails(getDocFromServer(doc(env.authenticatedContext('alpha').firestore(),path+'/members/alpha')))
await assertFails(setDoc(doc(b,path+'/members/bravo'),{uid:'bravo'}))
console.log('Room security checks passed')
} finally { await env.cleanup() }
