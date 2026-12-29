import { symbol } from "./mapPolicy";
export function PointIcon({kind}:{kind:unknown}) {
  const spec=symbol(kind);
  return spec ? <svg role="img" aria-label={spec[0]} className="point-symbol" width="22" height="22" viewBox="0 0 24 24" style={{background:spec[1]}}>
    <path d={spec[2]} stroke="#08131e" fill="none" strokeWidth="2.3" strokeLinejoin="round" strokeLinecap="round"/>
  </svg> : null;
}
