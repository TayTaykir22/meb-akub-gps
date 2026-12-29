// Paths use a 24 x 24 viewport shared with Android PointSymbols.
export const symbols:Record<string,[string,string,string]> = {
  "BASE": [
    "Toplanma / Üs",
    "#64bcff",
    "M2 20 L14 3 M10 3 L22 20 L2 20 M8 20 L12 13 L16 20"
  ],
  "CLUE": [
    "Kazazede / Bulgu",
    "#ffdb5e",
    "M2 6 L5 14 L22 14 M6 10 L11 10 L14 8 L20 10 M7 14 L17 19 M17 14 L7 19 M5 19 L7 19 M17 19 L19 19 M7 6 L7 6.5"
  ],
  "HAZARD": [
    "Tehlike / Engel",
    "#ff6578",
    "M12 3 L22 21 L2 21 Z M12 9 L12 14 M12 17 L12 17.2"
  ],
  "OTHER": [
    "Diğer Nokta",
    "#c2b1ff",
    "M12 2 A10 10 0 1 1 11.99 2 Z M12 7 L12 7.2 M10 11 L12 11 L12 17 M10 17 L14 17"
  ]
};
export function symbol(kind:unknown) {
  return typeof kind==="string" && Object.hasOwn(symbols,kind) ? symbols[kind] : undefined;
}
export function fallbackLayer(layer:string,online:boolean,failures:number,successes:number) {
  return layer!=="local" && (!online || (failures>0 && successes===0)) ? "local" : layer;
}

// Same WGS84 Krüger series, zone exceptions and metre rounding as Geo.kt.
export function metricGrid(lat:number,lon:number) {
  if (!(lat>=-80 && lat<=84 && lon>=-180 && lon<=180)) throw RangeError();
  let zone=Math.min(60,Math.floor((lon+180)/6)+1);
  if(lat>=56 && lat<64 && lon>=3 && lon<12) zone=32;
  if(lat>=72 && lon>=0 && lon<42) zone=lon<9?31:lon<21?33:lon<33?35:37;
  const {sin,cos,sinh,cosh,tan,atanh,asinh,atan2,hypot,sqrt,PI}=Math;
  const n=1/(2*298.257223563-1), e=2*sqrt(n)/(1+n);
  const a=6378137/(1+n)*(1+n*n/4+n**4/64);
  const alpha=[n/2-2*n*n/3+5*n**3/16+41*n**4/180,13*n*n/48-3*n**3/5+557*n**4/1440,61*n**3/240-103*n**4/140,49561*n**4/161280];
  const phi=lat*PI/180,l=(lon-(6*zone-183))*PI/180;
  const t=sinh(asinh(tan(phi))-e*atanh(e*sin(phi)));
  const u=atan2(t,cos(l)),v=asinh(sin(l)/hypot(t,cos(l)));
  let x=v,y=u;
  alpha.forEach((c,i)=>{const k=2*(i+1);x+=c*cos(k*u)*sinh(k*v);y+=c*sin(k*u)*cosh(k*v)});
  const east=500000+0.9996*a*x,north=(lat<0?10000000:0)+0.9996*a*y;
  const band="CDEFGHJKLMNPQRSTUVWXX"[Math.floor((lat+80)/8)];
  const col="ABCDEFGHJKLMNPQRSTUVWXYZ"[(zone-1)%3*8+Math.floor(east/100000)-1];
  const row="ABCDEFGHJKLMNPQRSTUV"[(Math.floor(north/100000)+(zone%2===0?5:0))%20];
  const five=(m:number)=>String(Math.floor(m)%100000).padStart(5,"0");
  const z=String(zone).padStart(2,"0");
  return {UTM:z+(lat<0?"S":"N")+" ("+band+") "+Math.round(east)+" E "+Math.round(north)+" N",
    MGRS:z+band+" "+col+row+" "+five(east)+" "+five(north)};
}
