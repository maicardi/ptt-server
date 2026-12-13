const assert=require("node:assert/strict");
const http=require("node:http");
const fs=require("node:fs");
const path=require("node:path");
const {chromium}=require("playwright");

(async()=>{
 const root=path.resolve(__dirname,"../src/main/resources/guest");
 const server=http.createServer((req,res)=>{
  if(req.url==="/"){res.writeHead(200,{"Content-Type":"text/html","Content-Security-Policy":"default-src 'none'; script-src 'self'"});return res.end('<script src="/opus.js"></script>')}
  if(req.url!=="/opus.js"){res.writeHead(404);return res.end()}
  res.writeHead(200,{"Content-Type":"application/javascript"});res.end(fs.readFileSync(path.join(root,"opus.js")));
 });
 await new Promise(resolve=>server.listen(0,"127.0.0.1",resolve));
 let browser;
 try {
  browser=await chromium.launch({headless:true});
  const page=await browser.newPage();
  await page.goto("http://127.0.0.1:"+server.address().port);
  const result=await page.evaluate(async()=>{
   const fallback=await (async()=>{
    const original=globalThis.AudioEncoder;
    try{globalThis.AudioEncoder=undefined;return await GuestOpus.probe()}
    finally{globalThis.AudioEncoder=original}
   })();
   const diagnostic=[];const supported=await GuestOpus.probe(v=>diagnostic.push(v));
   if(!supported)return {supported,fallback,available:typeof AudioEncoder!=="undefined",diagnostic};
   const parts=[];let failure=false;
   const encoder=new GuestOpus.Encoder(p=>parts.push(GuestOpus.frame(p)),()=>{failure=true});
   try{
    for(let i=0;i<25;i++){
     const pcm=new Int16Array(640);
     for(let j=0;j<640;j++)pcm[j]=Math.round(6000*Math.sin((i*640+j)*.07));
     encoder.push(pcm.buffer);
     if(i%4===3)await new Promise(r=>setTimeout(r,20));
    }
    await encoder.finish();
   }finally{encoder.close()}
   const size=parts.reduce((n,p)=>n+p.length,0),payload=new Uint8Array(size);
   let pos=0;for(const p of parts){payload.set(p,pos);pos+=p.length}
   let frames=0,energy=0,peak=0,n=0;const decoder=new GuestOpus.Decoder((pcm,rate)=>{frames+=pcm.length/rate*48000;for(const value of pcm){energy+=value*value;peak=Math.max(peak,Math.abs(value));n++}},()=>{failure=true});
   try{for(const p of GuestOpus.packets(payload))decoder.push(p);await decoder.finish()}finally{decoder.close()}
   let truncated=false;try{[...GuestOpus.packets(payload.slice(0,-1))]}catch{truncated=true}
   return {supported,fallback,size,frames,packets:parts.length,failure,truncated,rms:n?Math.sqrt(energy/n):0,peak};
  });
  assert.equal(result.fallback,false);
  // Chromium is the reference browser for this release. A fallback-only result here is
  // a regression, even though unsupported real browsers retain the PCM path.
  assert.equal(result.supported,true,JSON.stringify(result));
  assert.equal(result.failure,false);
  assert.ok(result.packets===25||result.packets===26,JSON.stringify(result));
  assert.equal(result.frames,result.packets*1920);
  assert.ok(result.rms>0.01&&result.peak>0.02,"Opus roundtrip lost audible signal: "+JSON.stringify(result));
  assert.ok(result.size<8000);
  assert.equal(result.truncated,true);
  console.log("Guest WebCodecs Opus roundtrip:",JSON.stringify(result));
 }finally{if(browser)await browser.close();await new Promise(resolve=>server.close(resolve))}
})().catch(err=>{console.error(err);process.exitCode=1});
