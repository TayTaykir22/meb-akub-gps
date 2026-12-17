import {initializeTestEnvironment,assertFails,assertSucceeds} from '@firebase/rules-unit-testing'
import {readFileSync} from 'node:fs'
import {doc,getDoc,setDoc,deleteDoc,getDocs,collection,serverTimestamp,Timestamp,writeBatch} from 'firebase/firestore'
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
const batch=writeBatch(a)
batch.set(doc(a,path),{owner:'alpha',expires})
batch.set(doc(a,path+'/members/alpha'),{uid:'alpha'})
await assertSucceeds(batch.commit())
await assertFails(setDoc(doc(a,path),{owner:'bravo',expires}))
await assertFails(setDoc(doc(b,path+'/members/alpha'),{uid:'alpha'}))
await assertFails(getDocs(collection(b,path+'/entries')))
await assertSucceeds(setDoc(doc(a,entry),row))
await assertFails(getDoc(doc(b,entry)))
await assertSucceeds(setDoc(doc(b,path+'/members/bravo'),{uid:'bravo'}))
await assertSucceeds(getDocs(collection(b,path+'/entries')))
const suffix='00000000-0000-0000-0000-000000000001'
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
await assertSucceeds(deleteDoc(doc(a,entry)))
await assertSucceeds(deleteDoc(doc(b,path+'/members/bravo')))
await assertFails(getDocs(collection(b,path+'/entries')))
await env.withSecurityRulesDisabled(async context=>{
  await setDoc(doc(context.firestore(),path),{owner:'alpha',expires:Timestamp.fromMillis(Date.now()-1000)})
})
await assertFails(getDocs(collection(a,path+'/entries')))
await assertFails(setDoc(doc(b,path+'/members/bravo'),{uid:'bravo'}))
console.log('Room security checks passed')
} finally { await env.cleanup() }
