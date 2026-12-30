import {useEffect,useRef,useState,type RefObject} from "react";
import {delta,geometry,MAX_BYTES,pack,restore,unpack} from "./documentDelta";
import type {InkChannel} from "./Ink";

type Link=InkChannel & {buffered:()=>number};
const CHUNK=9000;
const key=()=>Array.from(crypto.getRandomValues(new Uint8Array(8)),v=>v.toString(16).padStart(2,"0")).join("");

export function useDocumentSender(channel:Link, surface:RefObject<HTMLCanvasElement|null>,
  enabled:boolean, active:()=>boolean) {
  const [status,setStatus]=useState("");
  useEffect(()=>{
    setStatus("");
    if (!enabled || typeof CompressionStream==="undefined") return;
    let prefix="", seq=0, waiting=false, busy=false, closed=false;
    let lastTiles=0, lastBytes=0;
    let previous:Uint8ClampedArray|undefined;
    let sent=-Infinity, retry=0, hello=-Infinity;
    function clear() {
      if(prefix) channel.send(prefix+"off");
      prefix=""; seq=0; waiting=false; previous=undefined;
    }
    const unsubscribe=channel.subscribe(message=>{
      if(!prefix && /^doc:ready:[a-f0-9]{16}$/.test(message) && performance.now()-hello<1500) {
        prefix="doc:"+message.slice(10)+":";
      } else if(prefix && waiting && message===prefix+"ack:"+seq) {
        waiting=false;
        setStatus("Блоков доставлено — "+lastTiles+" · "+lastBytes.toLocaleString("ru-RU")+" Б после сжатия");
      }
    });
    async function tick() {
      const now=performance.now();
      if(closed) return;
      if(!active() || document.hidden || channel.buffered()>32768 || (waiting && now-sent>1600)) {
        clear();
        setStatus("Обычное видео · ждём стабильного изображения и свободного канала");
        retry=now+650; return;
      }
      if(now<retry || busy || waiting) return;
      if(!prefix) {
        if(now-hello>=1000) {setStatus("Проверяем поддержку у зрителя…"); hello=now; channel.send("doc:hello");}
        return;
      }
      const canvas=surface.current;
      if(!canvas) return;
      const {width:w,height:h}=canvas;
      const session=prefix;
      busy=true;
      try {
        geometry(w,h);
        const pixels=canvas.getContext("2d")!.getImageData(0,0,w,h).data;
        const change=delta(pixels,w,h,previous);
        if(!change) {
          clear(); setStatus("Обычное видео · большая смена изображения");
          retry=now+800; return;
        }
        if(!change.tiles) {
          if(now-sent>=750) {channel.send(prefix+"ping"); sent=now;}
          return;
        }
        const data=await pack(change.bytes);
        if(closed || prefix!==session) return;
        if(!active() || document.hidden || channel.buffered()>8192 ||
            canvas.width!==w || canvas.height!==h || performance.now()-now>500) {
          clear(); return;
        }
        lastTiles=change.tiles; lastBytes=data.length;
        waiting=true;
        sent=performance.now();
        channel.send(prefix+"begin:"+(++seq)+":"+w+":"+h+":"+data.length);
        for(let i=0;i<data.length;i+=CHUNK) {
          channel.send(prefix+"part:"+btoa(String.fromCharCode(...data.subarray(i,i+CHUNK))));
        }
        previous=pixels;
        retry=sent+data.length/120;
      } catch {
        if(closed) return;
        clear();
        setStatus("Обычное видео · дополнительный слой недоступен для этого кадра");
        retry=performance.now()+3000;
      } finally {busy=false;}
    }
    const timer=window.setInterval(()=>void tick(),250);
    return ()=>{closed=true; clearInterval(timer); unsubscribe(); clear();};
  },[enabled,active,channel,surface]);
  return status;
}

// A single-use receiver nonce prevents delayed batches from a paused share
// from being published after the screen has changed.
export function DocumentLayer({channel}:{channel:Link}) {
  const ref=useRef<HTMLCanvasElement>(null);
  useEffect(()=>{
    if(typeof DecompressionStream==="undefined") return;
    const canvas=ref.current!,ctx=canvas.getContext("2d")!;
    let prefix="",seq=0,expiry=0,decoding=false;
    let prior:Uint8ClampedArray|undefined;
    let batch:{bytes:Uint8Array<ArrayBuffer>;at:number;w:number;h:number}|undefined;
    function reset(){
      clearTimeout(expiry);
      prefix=""; seq=0; batch=undefined; prior=undefined;
      canvas.hidden=true;
      canvas.width=canvas.height=1;
    }
    function refresh(){
      clearTimeout(expiry);
      expiry=window.setTimeout(reset,1900);
    }
    async function publish(session:string,data:Uint8Array<ArrayBuffer>,w:number,h:number) {
      decoding=true;
      try {
        const bytes=await unpack(data,w,h);
        if(session!==prefix) return;
        const pixels=restore(bytes,w,h,prior);
        if(!prior) {canvas.width=w; canvas.height=h;}
        ctx.putImageData(new ImageData(pixels,w,h),0,0);
        prior=pixels;
        canvas.hidden=false;
        refresh();
        channel.send(prefix+"ack:"+seq);
      } catch { if(session===prefix) reset(); }
      finally { decoding=false; }
    }
    let started=0,received=0;
    let lastBatch=-Infinity;
    const unsubscribe=channel.subscribe(message=>{
      if(!message.startsWith("doc:")) return;
      const now=performance.now();
      if(now-started>=1000) {started=now; received=0;}
      if(++received>56) {if(received===57) reset(); return;}
      if(message==="doc:hello") {
        reset();
        if(decoding) return;
        const nonce=key();
        prefix="doc:"+nonce+":";
        refresh();
        channel.send("doc:ready:"+nonce);
        return;
      }
      if(!prefix || !message.startsWith(prefix)) return;
      const body=message.slice(prefix.length);
      if(body==="off" || decoding) return reset();
      if(body==="ping" && prior && !batch) { refresh(); return; }
      const head=/^begin:(\d{1,9}):(\d{1,4}):(\d{1,4}):(\d{1,5})$/.exec(body);
      try {
        if(head) {
          const [,n,w,h,length]=head.map(Number);
          geometry(w,h);
          if(now-lastBatch<100) return reset();
          lastBatch=now;
          if(batch || n!==seq+1 || !length || length>MAX_BYTES ||
            (prior && (canvas.width!==w || canvas.height!==h))) return reset();
          seq=n;
          batch={bytes:new Uint8Array(length),at:0,w,h};
          return;
        }
        if(!batch || !body.startsWith("part:")) return reset();
        const raw=atob(body.slice(5));
        if(raw.length!==Math.min(CHUNK,batch.bytes.length-batch.at)) return reset();
        for(let i=0;i<raw.length;i++) batch.bytes[batch.at++]=raw.charCodeAt(i);
        if(batch.at===batch.bytes.length) {
          const {bytes,w,h}=batch;
          batch=undefined;
          void publish(prefix,bytes,w,h);
        }
      } catch {reset();}
    });
    return ()=>{unsubscribe();reset();};
  },[channel]);
  return <canvas hidden ref={ref} className="document-layer" aria-label="Чёткий документ"/>;
}
