import {useEffect, useRef, useState, type RefObject} from "react";
import {ZoomIn} from "lucide-react";
import {WIDTH,HEIGHT,COUNT,applyTile,changedTiles} from "./tiles";
import type {InkChannel} from "./Ink";

type Link = InkChannel & {buffered:()=>number};
const token = () => Array.from(crypto.getRandomValues(new Uint8Array(8)),n=>n.toString(16).padStart(2,"0")).join("");

export function ShareLens({channel, surface, active, stop}: {
  channel:Link; surface:RefObject<HTMLCanvasElement|null>; active:()=>boolean; stop:()=>void
}) {
  const preview = useRef<HTMLCanvasElement>(null);
  const position = useRef([50,50]);
  const [status,setStatus] = useState("Ожидаем зрителя");
  useEffect(()=>{
    const canvas=surface.current!, ctx=preview.current!.getContext("2d",{alpha:false,willReadFrequently:true})!;
    let previous: Uint8ClampedArray | undefined;
    let nextSend=0;
    let prefix="", seq=0, waiting=false, sent=0, lastHello=-Infinity;
    function clear() {
      if (prefix) channel.send(prefix+"off");
      prefix=""; previous=undefined; waiting=false; seq=0;
    }
    const unsubscribe=channel.subscribe(message=>{
      if (/^lens:ready:[a-f0-9]{16}$/.test(message)) {
        const next="lens:"+message.slice(11)+":";
        if (next!==prefix) { clear(); prefix=next; }
      } else if (prefix && message===prefix+"ack:"+seq) {
        waiting=false;
        setStatus("Фрагмент передан");
      }
    });
    function tick() {
      if (!active() || document.hidden) { clear(); return; }
      const now=performance.now();
      const x=Math.round(Math.max(0,canvas.width-WIDTH)*position.current[0]/100);
      const y=Math.round(Math.max(0,canvas.height-HEIGHT)*position.current[1]/100);
      ctx.clearRect(0,0,WIDTH,HEIGHT);
      ctx.drawImage(canvas,x,y,WIDTH,HEIGHT,0,0,WIDTH,HEIGHT);
      if (waiting && now-sent>2500) { clear(); setStatus("Повторное подключение"); }
      if (!prefix) {
        if (now-lastHello>1000) { channel.send("lens:hello"); lastHello=now; }
        return;
      }
      if (channel.buffered()>8192) {
        setStatus("Ждём освобождения канала");
        return;
      }
      if (waiting || now<nextSend) return;
      const pixels=ctx.getImageData(0,0,WIDTH,HEIGHT).data;
      const tiles=changedTiles(pixels,previous);
      if (!tiles.length && now-sent<1000) return;
      // The reliable channel is ordered. Do not start a second batch until
      // the viewer has committed the first one.
      // Pace high-entropy updates at roughly 96 KiB/s of application data.
      // Even at the maximum batch size the next slot is less than a second away.
      const bytes=tiles.reduce((sum,tile)=>sum+tile.length+prefix.length+5,40);
      nextSend=now+1000*bytes/(96*1024);
      waiting=true;
      sent=now;
      channel.send(prefix+"begin:"+(++seq)+":"+tiles.length);
      for (const tile of tiles) channel.send(prefix+"tile:"+tile);
      previous=pixels;
    }
    tick();
    const timer=window.setInterval(tick,200);
    return ()=>{clearInterval(timer); unsubscribe(); clear();};
  },[channel,surface,active]);
  return <section className="focus-lens">
    <strong>Лупа · область отправки</strong>
    <canvas ref={preview} width={WIDTH} height={HEIGHT} aria-label="Область лупы"/>
    {["По горизонтали","По вертикали"].map((label,i)=><label key={label}>{label}
      <input type="range" min="0" max="100" defaultValue="50"
        onChange={event=>{position.current[i]=event.target.valueAsNumber;}}/></label>)}
    <small>{status}</small>
    <button type="button" onClick={stop}>Выключить лупу</button>
  </section>;
}

export function ViewLens({channel}:{channel:Link}) {
  const canvas=useRef<HTMLCanvasElement>(null);
  const [visible,show]=useState(false);
  useEffect(()=>{
    const ctx=canvas.current!.getContext("2d")!;
    let key=token(), seq=0, remaining=0, expiry=0;
    const seen=new Set<number>();
    const stage=ctx.createImageData(WIDTH,HEIGHT);
    function reset(){
      clearTimeout(expiry);
      key=token(); seq=remaining=0; seen.clear();
      stage.data.fill(0);
      ctx.clearRect(0,0,WIDTH,HEIGHT);
      show(false);
    }
    let start=0, messages=0;
    const unsubscribe=channel.subscribe(message=>{
      if (!message.startsWith("lens:")) return;
      const now=performance.now();
      if (now-start>=1000) {messages=0; start=now;}
      if (++messages>140) {if (messages===141) reset(); return;}
      if (message==="lens:hello") {
        reset();
        channel.send("lens:ready:"+key);
        return;
      }
      const prefix="lens:"+key+":";
      if (!message.startsWith(prefix)) return;
      const body=message.slice(prefix.length);
      const header=/^begin:(\d{1,9}):(\d{1,2})$/.exec(body);
      if (header) {
        if (remaining || +header[1]!==seq+1 || +header[2]>COUNT || (!seq && +header[2]!==COUNT)) return reset();
        seq++; remaining=+header[2]; seen.clear();
      } else if (body.startsWith("tile:") && remaining) {
        try {
          const id=applyTile(stage.data,body.slice(5));
          if (seen.has(id)) return reset();
          seen.add(id);
          remaining--;
        } catch {return reset();}
      } else return reset();
      if (!remaining) {
        if (seen.size) ctx.putImageData(stage,0,0);
        show(true);
        clearTimeout(expiry);
        expiry=window.setTimeout(reset,3000);
        channel.send(prefix+"ack:"+seq);
      }
    });
    return ()=>{unsubscribe(); clearTimeout(expiry);};
  },[channel]);
  return <section hidden={!visible} className="focus-lens">
    <strong><ZoomIn size={18}/> Лупа · фрагмент экрана</strong>
    <canvas ref={canvas} width={WIDTH} height={HEIGHT} aria-label="Увеличенный фрагмент"/>
  </section>;
}
