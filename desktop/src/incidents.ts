import type { Entry, Snapshot } from "./model";

export function openIncidents(events: Entry[], audit: Snapshot["audit"]) {
  const phases=new Map<number,Set<string>>();
  for (const a of audit) {
    if(!phases.has(a.event)) phases.set(a.event,new Set());
    phases.get(a.event)!.add(a.action);
  }
  return events.filter(e=>e.kind==="SOS").flatMap(e=>{
    const seen=phases.get(e.id) ?? new Set<string>();
    if(seen.has("CLOSED") || seen.has("DELETE")) return [];
    const step=seen.has("IN_PROGRESS") ? 2 : seen.has("ACK") || seen.has("ACKED_BY_CMD") ? 1 : 0;
    return [{e,step, label:step===2?"Müdahalede":step===1?"Komuta onayladı":
      seen.has("DELIVERED_TO_CMD")?"Komutaya ulaştı":(seen.has("RADIO_SENT") || seen.has("SENT_TO_RADIO"))?"Telsize aktarıldı":
      seen.has("FIREBASE_SENT")?"Firebase'e yazıldı":"Kuyrukta"}];
  }).sort((a,b)=>a.step-b.step || a.e.ts-b.e.ts || a.e.id-b.e.id);
}
