"use strict";
const $=id=>document.getElementById(id);
const tr={
it:{subtitle:"Accesso ospite",channel:"Canale",direct:"Utente",expiry:"Scadenza",privacy:"Le comunicazioni possono essere archiviate dal server. Connettendoti confermi di esserne informato.",connect:"Connetti",disconnect:"Disconnetti",connecting:"Connessione…",ready:"Connesso",offline:"Disconnesso",invalid:"Invito non valido, scaduto o revocato.",error:"Connessione non riuscita. Verifica HTTPS e il permesso del microfono.",hold:"PARLA",wait:"ATTENDI",tx:"IN ONDA",rx:"ASCOLTA",hint:"Tieni premuto per parlare.",note:"Mantieni questa pagina aperta per ricevere audio. Il browser può sospenderla in background.",volume:"Volume",accepted:"Messaggio accettato",failed:"Messaggio non accettato",busy:"Occupato",noDirect:"Comunicazioni dirette non disponibili."},
en:{subtitle:"Guest access",channel:"Channel",direct:"User",expiry:"Expires",privacy:"Communications may be recorded by the server. By connecting, you acknowledge this notice.",connect:"Connect",disconnect:"Disconnect",connecting:"Connecting…",ready:"Connected",offline:"Disconnected",invalid:"Invitation invalid, expired or revoked.",error:"Connection failed. Check HTTPS and microphone permission.",hold:"HOLD",wait:"WAIT",tx:"ON AIR",rx:"LISTEN",hint:"Hold to talk.",note:"Keep this page open to receive audio. The browser may suspend it in the background.",volume:"Volume",accepted:"Message accepted",failed:"Message not accepted",busy:"Busy",noDirect:"Direct communications unavailable."}};
let lang=navigator.language.startsWith("it")?"it":"en", info=null, ws=null, ctx=null, stream=null, mic=null, gain=null, nextPlay=0;
let ready=false, held=false, requested=false, transmitting=false, busy=false, directId=null, seq=0, preview=null, previewed=new Map(), polling=false, pendingTimer=null, expiryTimer=null, generation=0, statusKey="offline";
let opusCap=false,groupProtocol=1,directCodec="pcm16le",tx=null,finishing=false,groupRx=null;
let micTestSession=null,micStatusKey="",micStats={frames:0,peak:0,energy:0,samples:0},micInput=null;
Object.assign(tr.it,{micLevel:"Livello microfono",micSettings:"Microfono e diagnostica",micDevice:"Microfono",micDefault:"Predefinito",micGain:"Guadagno ingresso",micDsp:"Elaborazione automatica audio",micCompatibility:"Opus preferito; PCM se non supportato.",micFallback:"PCM: Opus non disponibile o non negoziato.",micOpus:"Opus disponibile. Nei gruppi il codec può variare in base al mittente.",micTest:"Prova microfono",micCancel:"Interrompi prova",micTestNote:"Registra 3 secondi e riascolta solo in questo browser. Nessun audio viene inviato. Usa cuffie per la prova.",micRecording:"Registrazione locale…",micPlayback:"Riascolto locale…",micGood:"Segnale microfonico rilevato",micSilent:"Segnale assente o molto debole: verifica il microfono selezionato e il guadagno.",micError:"Microfono non disponibile. Verifica dispositivo e autorizzazioni.",micIdle:"Il livello si attiva durante PTT o prova locale.",micCodec:"Codec negoziato"});
Object.assign(tr.en,{micLevel:"Microphone level",micSettings:"Microphone and diagnostics",micDevice:"Microphone",micDefault:"Default",micGain:"Input gain",micDsp:"Automatic audio processing",micCompatibility:"Opus preferred; PCM if unsupported.",micFallback:"PCM: Opus unavailable or not negotiated.",micOpus:"Opus available. In groups the codec may vary by sender.",micTest:"Test microphone",micCancel:"Stop test",micTestNote:"Record 3 seconds and play locally in this browser. No audio is sent. Use headphones for the test.",micRecording:"Recording locally…",micPlayback:"Local playback…",micGood:"Microphone signal detected",micSilent:"No or very weak signal: check the selected microphone and input gain.",micError:"Microphone unavailable. Check device and permissions.",micIdle:"Level is active during PTT or local test.",micCodec:"Negotiated codec"});
const storageKey="wt.guest.session.v4";
let token="", dnd=false,toggle=false, permanent=false, profile=null, owner="", tenant="", channels=[], contacts=[], deliveryEnabled=false, groupId=null, groupCreated=0, directCreated=0, journalBusy=false;
const kindKey="wt.web.kind.v4";
const sources=new Set();
let alertSocket=null,groupAlertsReady=false,alertsReady=false,alertNoticeTimer=null,lastFloorAlert=null,lastCallAt=0;
const seenAlertIds=new Set(),alertPatternValues=[[150,150],[450,450],[150,150,150,450],[150,150,150,450,450,450,150,150,150],[150,450,150]];
const alertTones=[[[660,120],[880,120],[1100,180]],[[880,130],[880,130]],[[700,110],[1050,110],[700,110],[1050,110]],[[1200,80],[1200,80],[1200,80],[1200,80]],[[850,120],[850,120],[850,120],[850,360]],[[600,380],[600,380]]];
const alertPrefs={alertVibration:true,alertVibrationDnd:true,alertPattern:2,alertVisual:true,alertToneDnd:false,alertTone:0,alertVolume:.7};
const alertKey="wt.radio.alerts.v245";
try{const saved=JSON.parse(localStorage.getItem(alertKey)||"{}");for(const key of Object.keys(alertPrefs)){
 const value=saved[key];if(typeof value===typeof alertPrefs[key])alertPrefs[key]=value;
}}catch{}
alertPrefs.alertPattern=Math.max(0,Math.min(4,Math.trunc(alertPrefs.alertPattern)));alertPrefs.alertTone=Math.max(0,Math.min(5,Math.trunc(alertPrefs.alertTone)));alertPrefs.alertVolume=Math.max(0,Math.min(1,alertPrefs.alertVolume));
function setupAlerts(){
 $("vibrationOptions").hidden=typeof navigator.vibrate!=="function";
 for(const key of Object.keys(alertPrefs)){
  const input=$(key);if(typeof alertPrefs[key]==="boolean")input.checked=alertPrefs[key];else input.value=String(alertPrefs[key]);
  input.onchange=()=>{alertPrefs[key]=input.type==="checkbox"?input.checked:Number(input.value);try{localStorage.setItem(alertKey,JSON.stringify(alertPrefs))}catch{}};
 }
 $("previewVibration").onclick=()=>vibrateAlert();
 $("previewCallTone").onclick=()=>{if(!busy&&!transmitting&&!requested&&!held)void playCallTone(alertPrefs.alertTone,true)};
 $("callAlert").onclick=()=>{
  if(!direct()||!ready||!alertsReady||Date.now()-lastCallAt<3000)return;
  lastCallAt=Date.now();
  send({type:"call_alert",id:crypto.randomUUID(),recipient:info.invite.destination,recipientId:info.invite.recipientId,tone:alertPrefs.alertTone});
 };
}
function translateAlerts(){
 const labels=lang==="it"?["Avvisi radio","Vibrazione in ricezione","Vibrazione anche in DND","Sequenza vibrazione","Prova vibrazione","Avvisi visivi","Toni di chiamata anche in DND","Tono da inviare","Volume chiamata","Ascolta tono","🔔 Chiama"]:["Radio alerts","Vibrate on incoming messages","Vibrate even in DND","Vibration pattern","Test vibration","Visual alerts","Call tones even in DND","Outgoing call tone","Call volume","Preview tone","🔔 Call"];
 ["radioAlertTitle","alertVibrationLabel","alertVibrationDndLabel","alertPatternLabel","previewVibration","alertVisualLabel","alertToneDndLabel","alertToneLabel","alertVolumeLabel","previewCallTone","callAlert"].forEach((id,i)=>$(id).textContent=labels[i]);
 const tones=lang==="it"?["Walkie Talkie","Doppio beep","Trillo","Digitale","Morse","Classico"]:["Walkie Talkie","Double beep","Trill","Digital","Morse","Classic"];
 Array.from($("alertTone").options).forEach((o,i)=>o.textContent=tones[i]);
}
function vibrateAlert(){
 try{navigator.vibrate?.(alertPatternValues[alertPrefs.alertPattern].flatMap((ms,i)=>i?[150,ms]:[ms]))}catch{}
}
async function playCallTone(tone,preview=false){
 if(!alertTones[tone]||alertPrefs.alertVolume<=0||busy||transmitting||requested||held)return;
 let audio=ctx,own=false;
 try{
  if(!audio&&preview){audio=new AudioContext();own=true;await audio.resume()}
  if(!audio||audio.state!=="running")return;
  let time=audio.currentTime+.02;
  for(const [hz,ms] of alertTones[tone]){
   const osc=audio.createOscillator(),amp=audio.createGain(),end=time+ms/1000;
   osc.frequency.value=hz;amp.gain.setValueAtTime(0,time);amp.gain.linearRampToValueAtTime(.18*alertPrefs.alertVolume,time+.01);amp.gain.setValueAtTime(.18*alertPrefs.alertVolume,end-.01);amp.gain.linearRampToValueAtTime(0,end);
   osc.connect(amp);amp.connect(audio.destination);osc.start(time);osc.stop(end);time=end+.1;
  }
  if(own)setTimeout(()=>audio.close().catch(()=>{}),Math.max(100,(time-audio.currentTime)*1000+100));
 }catch{if(own)audio?.close().catch(()=>{})}
}
function showRadioAlert(text){clearTimeout(alertNoticeTimer);$("radioAlertNotice").textContent=text;alertNoticeTimer=setTimeout(()=>$("radioAlertNotice").textContent="",5000)}
function radioAlert(id,sender,call=false,tone=0){
 if(id){if(seenAlertIds.has(id))return;seenAlertIds.add(id);if(seenAlertIds.size>1024)seenAlertIds.delete(seenAlertIds.values().next().value)}
 if(alertPrefs.alertVibration&&(!dnd||alertPrefs.alertVibrationDnd))vibrateAlert();
 if(alertPrefs.alertVisual)showRadioAlert((lang==="it"?(call?"Chiamata da ":"Messaggio da "):(call?"Call from ":"Message from "))+(sender||""));
 if(call&&(!dnd||alertPrefs.alertToneDnd))void playCallTone(tone);
}
function alertMessage(m){
 if(m.type==="call_alert")radioAlert(m.id,m.senderName,true,m.tone);
 if(m.type==="call_result")showRadioAlert(lang==="it"?(m.recipients>0?"Chiamata inviata":m.recipients===0?"Nessun dispositivo compatibile online":"Chiamata non disponibile o troppo frequente"):(m.recipients>0?"Call sent":m.recipients===0?"No compatible device online":"Call unavailable or too frequent"));
}
function connectGroupAlerts(g){
 const url=new URL("/web/direct/"+encodeURIComponent(tenant),location.origin);url.protocol=location.protocol==="https:"?"wss:":"ws:";
 const socket=new WebSocket(url);alertSocket=socket;
 socket.onopen=()=>{if(g===generation)socket.send(JSON.stringify({token,opus:false,alerts:true,alertsOnly:true}))};
 socket.onmessage=e=>{if(g===generation){try{const m=JSON.parse(e.data);if(m.type==="ready")groupAlertsReady=m.alerts===true;else alertMessage(m)}catch{}}};
 socket.onclose=()=>{if(alertSocket===socket){alertSocket=null;groupAlertsReady=false;if(g===generation&&ws&&permanent&&!direct())setTimeout(()=>{if(g===generation&&ws&&!alertSocket)connectGroupAlerts(g)},3000)}};
}
setupAlerts();

function normalizeCode(raw){const code=raw.replace(/[ \t-]/g,"").toUpperCase();return /^[23456789ABCDEFGHJKLMNPQRSTUVWXYZ]{8}$/.test(code)?code:null}
function stored(){try{return localStorage.getItem(storageKey)||""}catch{return ""}}
function save(value){try{if(value)localStorage.setItem(storageKey,value);else localStorage.removeItem(storageKey)}catch{}}
function activation(show){$("activation").hidden=!show;$("radio").hidden=show;render()}
function clearAudio(){for(const source of sources){try{source.stop()}catch{}}sources.clear();nextPlay=ctx?.currentTime||0}
function setDnd(value){dnd=value;if(value){release();clearAudio();if(preview)preview.valid=false}if(gain)gain.gain.value=value?0:Number($("volume").value);$("dnd").setAttribute("aria-pressed",String(value));render()}
function setToggle(value){release();toggle=value;$("toggle").setAttribute("aria-pressed",String(value));translate()}
async function redeem(raw){const code=normalizeCode(raw);if(!code)throw Error("403");const r=await fetch("/api/v4/web/activate",{method:"POST",cache:"no-store",credentials:"omit",headers:{"Content-Type":"application/json"},body:JSON.stringify({code})});if(!r.ok)throw Error(String(r.status));const result=await r.json();if(!/^[A-Za-z0-9_-]{43}$/.test(result.token))throw Error("403");return result}
const direct=()=>info?.invite.kind==="DIRECT";
const t=k=>tr[lang][k]||k;
function status(k){statusKey=k;$("status").textContent=t(k);$("activationStatus").textContent=t(k)}
function translate(){translateAlerts();document.documentElement.lang=lang;for(const k of ["micLevel","micSettings","micDevice","micGain","micDsp"])$(k+"Label").textContent=t(k);$("micCompatibility").textContent=t("micCompatibility");$("micTestNote").textContent=t("micTestNote");$("micDevice").options[0].textContent=t("micDefault");showMicStatus(micStatusKey||"micIdle");$("codeLabel").textContent=lang==="it"?"Codice di attivazione":"Activation code";$("activate").textContent=lang==="it"?"Attiva":"Activate";$("forget").textContent=lang==="it"?"Esci":"Sign out";$("lang").value=lang;for(const k of ["subtitle","hint","note","volume"])$(k==="volume"?"volumeLabel":k).textContent=t(k);if(info){$("identity").textContent=info.invite.name;$("destination").textContent=t(direct()?"direct":"channel")+" · "+info.invite.destination;$("expiry").textContent=permanent?"":t("expiry")+": "+new Date(info.invite.expiresAt).toLocaleString(lang);if(permanent)$("subtitle").textContent=lang==="it"?"Utente registrato":"Registered user";$("privacy").textContent=t("privacy");$("privacy").hidden=!info.archiveEnabled}$("hint").textContent=toggle?(lang==="it"?"Premi per parlare, ripremi per terminare.":"Press to talk, press again to stop."):t("hint");status(statusKey);render()}
function render(){$("callAlert").hidden=!direct();$("callAlert").disabled=!ready||!alertsReady||transmitting||requested||busy;$("micCompatibility").textContent=t(!ready?"micCompatibility":(direct()?directCodec==="opus":groupProtocol===2)?"micOpus":"micFallback");$("micTest").textContent=t(micTestSession?"micCancel":"micTest");$("micTest").disabled=!!ws||!!ctx;for(const id of ["micDevice","micDsp"])$(id).disabled=!!ws||!!ctx||!!micTestSession;$("micCodec").textContent=ready?t("micCodec")+": "+(direct()?directCodec:groupProtocol===2?"Opus / PCM":"PCM"):"";const state=transmitting?"tx":requested?"wait":busy?"rx":"hold";$("ptt").dataset.state=state;$("ptt").textContent=t(state);$("ptt").disabled=!ready||dnd||finishing||busy&&!held;$("connect").textContent=t(ws||ctx?"disconnect":"connect");$("connect").disabled=!!micTestSession||!info||(!permanent&&Date.now()>=info.invite.expiresAt)||(permanent&&(!tenant||!info.invite.destination));for(const id of ["tenant","mode","target","channelPin"])$(id).disabled=!!ws||!!ctx;}
async function api(path,method="GET",hash){const r=await fetch(path,{method,cache:"no-store",credentials:"omit",headers:{"X-PTT-Guest":token,...(directCodec==="opus"?{"X-PTT-Delivery-Opus":"1"}:{}),...(hash?{"X-PTT-SHA256":hash}:{})}});if(!r.ok)throw Error(String(r.status));return r}
function send(p){if(ws?.readyState!==WebSocket.OPEN)return false;ws.send(typeof p==="string"||p instanceof ArrayBuffer?p:JSON.stringify(p));return true}
function record(active){transmitting=active;for(const track of stream?.getAudioTracks()||[])track.enabled=active;mic?.port.postMessage(active);if(active){resetMicStats();showMicStatus("")}else if(micStats.frames){showMicStatus(micStats.peak<0.003?"micSilent":"micGood");$("micLevel").value=0}render()}
function resetMicStats(){micStats={frames:0,peak:0,energy:0,samples:0};$("micLevel").value=0}
function showMicStatus(key){micStatusKey=key;$("micStatus").textContent=key?t(key):""}
function inspectPcm(buffer){
    if(!(buffer instanceof ArrayBuffer)||buffer.byteLength!==1280)throw Error("Invalid microphone frame");
    const v=new DataView(buffer);let peak=0,energy=0;
    for(let i=0;i<640;i++){const value=v.getInt16(i*2,true)/32768;peak=Math.max(peak,Math.abs(value));energy+=value*value}
    micStats.frames++;micStats.peak=Math.max(micStats.peak,peak);micStats.energy+=energy;micStats.samples+=640;
    $("micLevel").value=Math.min(1,Math.sqrt(energy/640)*4);return buffer;
}
function micConstraints(){const device=$("micDevice").value,dsp=$("micDsp").checked;return {audio:{channelCount:{ideal:1},echoCancellation:dsp,noiseSuppression:dsp,autoGainControl:dsp,...(device?{deviceId:{exact:device}}:{})},video:false}}
async function listMics(){
    if(!navigator.mediaDevices?.enumerateDevices)return;
    try{const selected=$("micDevice").value,devices=(await navigator.mediaDevices.enumerateDevices()).filter(d=>d.kind==="audioinput"&&d.deviceId&&d.deviceId!=="default"&&d.deviceId!=="communications");$("micDevice").replaceChildren(option("",t("micDefault")),...devices.map((d,i)=>option(d.deviceId,d.label||t("micDevice")+" "+(i+1))));if(devices.some(d=>d.deviceId===selected))$("micDevice").value=selected}catch{}
}
function inputGain(context,source,node){const input=context.createGain();input.gain.value=Number($("micGain").value);source.connect(input);input.connect(node);return input}
function endMicTest(test=micTestSession){
    if(!test||micTestSession!==test)return;
    micTestSession=null;clearTimeout(test.timer);for(const track of test.stream?.getTracks()||[])track.stop();test.ctx?.close().catch(()=>{});$("micLevel").value=0;render();
}
async function testMic(){
    if(micTestSession){endMicTest();showMicStatus("micIdle");return}
    if(ws||ctx)return;
    const test={ctx:null,stream:null,timer:null,parts:[],bytes:0,input:null};micTestSession=test;resetMicStats();render();
    try{
        if(!isSecureContext||!navigator.mediaDevices?.getUserMedia)throw Error("HTTPS");
        test.ctx=new AudioContext();await test.ctx.resume();const acquired=await navigator.mediaDevices.getUserMedia(micConstraints());
        if(micTestSession!==test){acquired.getTracks().forEach(x=>x.stop());return}
        test.stream=acquired;await listMics();await test.ctx.audioWorklet.addModule("/guest/audio.js");
        if(micTestSession!==test)return;
        const node=new AudioWorkletNode(test.ctx,"guest-mic");test.input=inputGain(test.ctx,test.ctx.createMediaStreamSource(acquired),node);node.connect(test.ctx.destination);
        node.port.onmessage=e=>{if(micTestSession!==test||test.bytes>=96000)return;const p=new Uint8Array(inspectPcm(e.data));test.parts.push(p);test.bytes+=p.length};
        showMicStatus("micRecording");node.port.postMessage(true);
        test.timer=setTimeout(()=>{
            if(micTestSession!==test)return;node.port.postMessage(false);node.disconnect();for(const track of acquired.getTracks())track.stop();
            if(!test.bytes){endMicTest(test);showMicStatus("micSilent");return}
            const bytes=joinParts(test.parts,test.bytes),view=new DataView(bytes.buffer,bytes.byteOffset,bytes.byteLength),audio=test.ctx.createBuffer(1,test.bytes/2,16000),samples=audio.getChannelData(0);
            for(let i=0;i<samples.length;i++)samples[i]=view.getInt16(i*2,true)/32768;
            const source=test.ctx.createBufferSource();source.buffer=audio;source.connect(test.ctx.destination);
            showMicStatus("micPlayback");source.onended=()=>{if(micTestSession===test){const result=micStats.peak<0.003?"micSilent":"micGood";endMicTest(test);showMicStatus(result)}};source.start();
        },3000);
    }catch{if(micTestSession===test){endMicTest(test);showMicStatus("micError")}}
}

function b64(buffer){return btoa(String.fromCharCode(...new Uint8Array(buffer)))}
function from64(s){return Uint8Array.from(atob(s),x=>x.charCodeAt(0)).buffer}
function playFloat(samples,rate){if(dnd||!ctx||ctx.state!=="running"||!gain||!samples.length)return 0;const audio=ctx.createBuffer(1,samples.length,rate);audio.getChannelData(0).set(samples);const source=ctx.createBufferSource();source.buffer=audio;source.connect(gain);sources.add(source);source.onended=()=>sources.delete(source);const start=Math.max(ctx.currentTime+.06,nextPlay);source.start(start);nextPlay=start+audio.duration;return nextPlay}
function play(buffer){if(!buffer.byteLength||buffer.byteLength%2)return 0;const v=new DataView(buffer),samples=new Float32Array(buffer.byteLength/2);for(let i=0;i<samples.length;i++)samples[i]=v.getInt16(i*2,true)/32768;return playFloat(samples,16000)}
function failAudio(){stop(false);status("failed")}
function startRecording(codec){if(codec!=="pcm16le"&&(codec!=="opus"||!opusCap))throw Error("Unsupported codec");const current={codec,id:direct()?directId:groupId,socket:ws,g:generation,encoder:null,parts:[],bytes:0,owner,tenant,kind:direct()?"DIRECT":"GROUP",destination:info.invite.destination,recipientId:direct()?info.invite.recipientId:null,createdAt:direct()?directCreated:groupCreated};tx=current;if(codec==="opus")current.encoder=new GuestOpus.Encoder(p=>{if(tx===current&&current.g===generation)sendPacket(p,current)},failAudio);record(true)}
function sendPacket(packet,current){if(ws!==current.socket||ws?.readyState!==WebSocket.OPEN||ws.bufferedAmount>131072)throw Error("Audio socket unavailable");const buffer=packet instanceof ArrayBuffer?packet:packet.buffer.slice(packet.byteOffset,packet.byteOffset+packet.byteLength);if(permanent&&deliveryEnabled&&current.id){const p=current.codec==="opus"?GuestOpus.frame(new Uint8Array(buffer)):new Uint8Array(buffer);if(current.bytes+p.length>8*1024*1024)throw Error("Message too long");current.parts.push(p);current.bytes+=p.length}if(direct())send({type:"frame",id:current.id,sequence:seq++,pcm:b64(buffer),codec:current.codec});else send(buffer)}
function abortTx(){const current=tx;tx=null;current?.encoder?.close();finishing=false;record(false)}
function bounded(promise){return Promise.race([promise,new Promise((_,reject)=>setTimeout(()=>reject(Error("Audio timeout")),2500))])}
function finishTx(current,id){if(finishing)return;const g=generation;finishing=true;render();(async()=>{try{if(current?.encoder)await bounded(current.encoder.finish());if(g!==generation||current&&tx!==current)return;if(direct()){if(id)send({type:"end",id});if(directId===id)directId=null}else send({type:"talk_release"});if(permanent&&current?.id&&current.bytes){const audio=joinParts(current.parts,current.bytes).buffer;await WTAccount.put({key:[current.owner,current.tenant,current.id,"out"].join(":"),owner:current.owner,tenant:current.tenant,id:current.id,kind:current.kind,destination:current.destination,recipientId:current.recipientId,direction:"OUT",audio,codec:current.codec,createdAt:current.createdAt,sha256:await sha(audio),sent:false});await refreshHistory();void syncAccount()}}catch{if(g===generation)failAudio()}finally{current?.encoder?.close();if(g===generation){if(tx===current)tx=null;finishing=false;render()}}})()}
async function finishGroupRx(){const old=groupRx;groupRx=null;if(old){try{await bounded(old.decoder.finish())}finally{old.decoder.close()}}}
async function groupAudio(buffer){if(groupProtocol!==2){play(buffer);return}if(buffer.byteLength<=5)throw Error("Invalid frame");const v=new DataView(buffer),codec=v.getUint8(0),id=v.getUint32(1),payload=buffer.slice(5);if(codec===0){await finishGroupRx();play(payload);return}if(codec!==1||!opusCap)throw Error("Unsupported audio");if(groupRx?.id!==id){await finishGroupRx();const g=generation;groupRx={id,decoder:new GuestOpus.Decoder((p,r)=>{if(g===generation)playFloat(p,r)},failAudio)}}groupRx.decoder.push(new Uint8Array(payload))}
async function sha(buffer){return Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256",buffer)),x=>x.toString(16).padStart(2,"0")).join("")}
function joinParts(parts,size){const out=new Uint8Array(size);let offset=0;for(const p of parts){out.set(p,offset);offset+=p.length}return out}
async function playEncoded(buffer){const g=generation;let failure=false,end=0;const decoder=new GuestOpus.Decoder((p,r)=>{if(g===generation)end=playFloat(p,r)},()=>{failure=true});try{let count=0;for(const p of GuestOpus.packets(buffer)){if(g!==generation||document.hidden)throw Error("Playback interrupted");decoder.push(p);if(++count%32===0)await bounded(decoder.finish())}await bounded(decoder.finish());if(failure)throw Error("Decode failed");return end}finally{decoder.close()}}
function press(){if(dnd||!ready||busy||held||requested||transmitting||finishing||polling)return;held=true;requested=true;ctx.resume().catch(()=>stop());if(direct()){directId=crypto.randomUUID();directCreated=Date.now();seq=0;send({type:"start",id:directId,codec:directCodec,...(permanent?{recipient:info.invite.destination,recipientId:info.invite.recipientId,createdAt:directCreated}:{})})}else send({type:"talk_request"});render()}
function release(){if(!held&&!requested&&!transmitting)return;held=false;record(false);requested=false;finishTx(tx,directId);render()}
async function groupMessage(m){if(m.type==="welcome"){groupProtocol=m.protocolVersion===2?2:1;ready=true;status("ready")}if(m.type==="floor"){const key=m.deliveryId||m.holderId;if(m.holderId&&!m.isSelf&&key!==lastFloorAlert)radioAlert(m.deliveryId,m.holderName);lastFloorAlert=m.holderId&&!m.isSelf?key:null;busy=!!m.holderId&&!m.isSelf;$("speaker").textContent=busy?m.holderName||"":"";if(m.isSelf){groupId=m.deliveryId||null;groupCreated=m.deliveryStartedAtMs||Date.now();await finishGroupRx();requested=false;if(held&&!transmitting)startRecording(m.encoding||"pcm16le");else if(!held&&!finishing)send({type:"talk_release"})}else{if(transmitting||tx){abortTx();requested=false;held=false}if(!busy)await finishGroupRx();if(busy){requested=false;held=false}}}if(m.type==="error"){requested=false;held=false;abortTx();if(m.code==="floor_busy")status("busy");else if(!ready){status("invalid");stop(false)}}render()}
async function directMessage(m){alertMessage(m);if(m.type==="ready"){alertsReady=m.alerts===true;directCodec=opusCap&&m.codec==="opus"?"opus":"pcm16le";ready=true;status("ready")}if(m.type==="started"&&m.id===directId){requested=false;if(m.recipients<0){held=false;directId=null;status("busy")}else if(held)startRecording(directCodec);else if(!finishing)finishTx(null,directId)}if(m.type==="begin"){radioAlert(m.id,m.senderName);release();busy=true;const v={id:m.id,seq:0,valid:true,end:0,codec:m.codec||"pcm16le",decoder:null,parts:[],bytes:0};preview=v;if(v.codec==="opus"){if(!opusCap)throw Error("Unsupported Opus");const g=generation;v.decoder=new GuestOpus.Decoder((p,r)=>{if(g===generation){v.end=playFloat(p,r);if(!v.end)v.valid=false}},()=>{v.valid=false})}$("speaker").textContent=m.senderName||""}if(m.type==="frame"&&preview?.id===m.id){const v=preview;if(m.sequence!==v.seq||(m.codec||"pcm16le")!==v.codec)v.valid=false;v.seq++;const buffer=from64(m.pcm),p=new Uint8Array(buffer);if(v.codec==="opus")v.decoder.push(p);else{v.end=play(buffer);if(!v.end)v.valid=false}const framed=v.codec==="opus"?GuestOpus.frame(p):p;if(v.bytes+framed.length<=8*1024*1024){v.parts.push(framed);v.bytes+=framed.length}else v.valid=false}if(m.type==="end"&&preview?.id===m.id){const v=preview;if(v.decoder){try{await bounded(v.decoder.finish())}catch{v.valid=false}finally{v.decoder.close()}}if(v.valid&&v.end&&v.seq===m.sequence&&v.seq>0&&!document.hidden){previewed.set(m.id,await sha(joinParts(v.parts,v.bytes)));if(previewed.size>200)previewed.delete(previewed.keys().next().value)}preview=null;busy=false;$("speaker").textContent=""}if(m.type==="accepted"||m.type==="failed")status(m.type);render()}
async function poll(){if(dnd||!direct()||!ready||busy||held||finishing||polling||document.hidden||!ctx||ctx.state!=="running")return;polling=true;const g=generation;try{const rows=await(await api("/guest/api/direct/pending")).json();for(const m of rows){if(g!==generation||dnd||!ready||held||busy||document.hidden)break;const p="/guest/api/direct/messages/"+encodeURIComponent(m.id);const audio=await(await api(p+"/audio")).arrayBuffer();radioAlert(m.id,m.senderName);if(g!==generation||!ready)break;const hash=await sha(audio);if(hash!==m.sha256)continue;if(previewed.get(m.id)!==hash){const end=m.codec==="opus"?await playEncoded(audio):play(audio);if(!end)break;while(ctx&&ctx.currentTime<end&&g===generation&&!document.hidden)await new Promise(r=>setTimeout(r,150));if(g!==generation||dnd||document.hidden||!ready)break}else if(ctx){while(ctx.currentTime<nextPlay&&g===generation&&!document.hidden)await new Promise(r=>setTimeout(r,150));if(g!==generation||dnd||document.hidden)break}if(dnd)break;await api(p+"/ack","POST",hash);await api(p+"/listened","POST");previewed.delete(m.id)}}catch(e){if(e.message==="403"){status("invalid");stop(false)}}finally{polling=false}}
function stop(setStatus=true){const a=alertSocket;alertSocket=null;groupAlertsReady=false;if(a)a.close();alertsReady=false;lastFloorAlert=null;clearTimeout(alertNoticeTimer);$("radioAlertNotice").textContent="";endMicTest();generation++;clearAudio();abortTx();ready=false;held=false;requested=false;busy=false;preview?.decoder?.close();preview=null;groupRx?.decoder.close();groupRx=null;opusCap=false;groupProtocol=1;directCodec="pcm16le";directId=null;previewed.clear();nextPlay=0;const old=ws;ws=null;if(old){old.onclose=null;old.close()}for(const track of stream?.getTracks()||[])track.stop();stream=null;if(ctx)ctx.close().catch(()=>{});ctx=null;mic=null;micInput=null;gain=null;clearInterval(pendingTimer);pendingTimer=null;$("speaker").textContent="";if(setStatus)status("offline");render()}
async function connect(){if(ws||ctx){stop();return}if(!info||micTestSession)return;const g=++generation;try{if(!isSecureContext||!navigator.mediaDevices?.getUserMedia)throw Error("HTTPS");status("connecting");ctx=new AudioContext();await ctx.resume();const acquired=await navigator.mediaDevices.getUserMedia(micConstraints());if(g!==generation){acquired.getTracks().forEach(x=>x.stop());return}stream=acquired;stream.getAudioTracks().forEach(x=>x.enabled=false);void listMics();await ctx.audioWorklet.addModule("/guest/audio.js");if(g!==generation)return;// Candidate: advertise Opus only after an audible local encoder/decoder round trip.
let supported=false;try{supported=await bounded(GuestOpus.probe())}catch{}if(g!==generation)return;opusCap=supported;gain=ctx.createGain();gain.gain.value=dnd?0:Number($("volume").value);gain.connect(ctx.destination);mic=new AudioWorkletNode(ctx,"guest-mic");micInput=inputGain(ctx,ctx.createMediaStreamSource(stream),mic);mic.connect(ctx.destination);mic.port.onmessage=e=>{if(!transmitting||!held||!tx||ws?.readyState!==WebSocket.OPEN)return;try{const frame=inspectPcm(e.data);if(tx.encoder)tx.encoder.push(frame);else sendPacket(frame,tx)}catch{failAudio()}};const path=permanent?(direct()?"/web/direct/"+encodeURIComponent(tenant):"/web/channel/"+encodeURIComponent(tenant)+"/"+encodeURIComponent(info.invite.destination)):(direct()?"/guest/direct":"/guest/channel");const url=new URL(path,location.origin);url.protocol=location.protocol==="https:"?"wss:":"ws:";ws=new WebSocket(url);ws.binaryType="arraybuffer";ws.onopen=()=>send({token,opus:opusCap,alerts:true,...(permanent&&!direct()?{pin:$("channelPin").value}:{})});let messages=Promise.resolve();ws.onmessage=e=>{messages=messages.then(async()=>{if(g!==generation)return;if(e.data instanceof ArrayBuffer){if(!direct())await groupAudio(e.data);return}const m=JSON.parse(e.data);if(direct())await directMessage(m);else await groupMessage(m)}).catch(()=>{if(g===generation){stop();status("error")}})};ws.onclose=()=>{stop(false);status(!permanent&&Date.now()>=info.invite.expiresAt?"invalid":"offline")};ws.onerror=()=>{stop(false);status("error")};if(permanent&&deliveryEnabled){if(!direct())connectGroupAlerts(g);pendingTimer=setInterval(syncAccount,2500);void syncAccount()}else if(direct())pendingTimer=setInterval(poll,2500);render()}catch{if(g===generation){stop(false);status("error")}}}
$("lang").onchange=()=>{lang=$("lang").value;translate()};
$("micGain").oninput=()=>{const value=Number($("micGain").value);$("micGainValue").textContent=value+"×";if(micInput)micInput.gain.value=value;if(micTestSession?.input)micTestSession.input.gain.value=value};
$("micTest").onclick=testMic;
void listMics();navigator.mediaDevices?.addEventListener?.("devicechange",()=>{if(!ws&&!ctx&&!micTestSession)void listMics()});
$("volume").oninput=()=>{if(gain&&!dnd)gain.gain.value=Number($("volume").value)};
$("connect").onclick=connect;$("dnd").onclick=()=>setDnd(!dnd);$("toggle").onclick=()=>setToggle(!toggle);
const ptt=$("ptt");
function togglePress(){if(toggle&&(held||requested||transmitting))release();else press()}
ptt.onpointerdown=e=>{if(e.button!==0)return;e.preventDefault();ptt.setPointerCapture(e.pointerId);togglePress()};
ptt.addEventListener("pointerup",()=>{if(!toggle)release()});ptt.addEventListener("pointercancel",release);
ptt.addEventListener("lostpointercapture",()=>{if(!toggle)release()});
ptt.onkeydown=e=>{if([" ","Enter"].includes(e.key)){e.preventDefault();if(!e.repeat)togglePress()}};
ptt.onkeyup=e=>{if([" ","Enter"].includes(e.key)){e.preventDefault();if(!toggle)release()}};
ptt.onblur=()=>{if(!toggle)release()};ptt.oncontextmenu=e=>e.preventDefault();window.addEventListener("blur",release);window.addEventListener("pagehide",()=>stop());document.addEventListener("visibilitychange",()=>{if(document.hidden){release();endMicTest()}});
async function loadGuest(value){
    permanent=false;profile=null;owner="";$("accountControls").hidden=true;$("accountExtras").hidden=true;token=value;info=await(await api("/guest/api/status")).json();
    if(direct()&&!info.directEnabled){status("noDirect");info=null;activation(true);return}
    save(token);try{localStorage.setItem(kindKey,"GUEST")}catch{}status("offline");translate();activation(false);
    clearInterval(expiryTimer);expiryTimer=setInterval(()=>{if(info&&Date.now()>=info.invite.expiresAt){clearInterval(expiryTimer);stop(false);info=null;token="";save("");activation(true);status("invalid")}},1000);
}

function option(value,label){const o=document.createElement("option");o.value=value;o.textContent=label;return o}
const accountApi=async(path,method="GET")=>{const r=await WTAccount.request(token,path,method);return r.status===204?null:r.json()};
const tenantBase=()=>"/api/v3/tenants/"+encodeURIComponent(tenant);
async function chooseTenant(){
    stop();tenant=$("tenant").value;channels=[];contacts=[];deliveryEnabled=false;
    if(tenant){const catalog=await accountApi(tenantBase()+"/channels");channels=catalog.channels.filter(c=>c.enabled);
    try{const caps=await accountApi(tenantBase()+"/delivery/capabilities");deliveryEnabled=!!caps.direct;contacts=deliveryEnabled?await accountApi(tenantBase()+"/delivery/contacts"):[]}catch(e){if(e.message!=="404")throw e}}
    $("mode").querySelector('[value="DIRECT"]').disabled=!deliveryEnabled;
    if(!deliveryEnabled)$("mode").value="CHANNEL";
    chooseMode();void refreshHistory();
}
function chooseMode(){stop();const isDirect=$("mode").value==="DIRECT";$("target").replaceChildren(...(isDirect?contacts.map(c=>option(c.recipientId||c.nickname,c.nickname+(contacts.filter(x=>x.nickname===c.nickname).length>1&&c.recipientId?' · '+c.recipientId.slice(0,8):''))):channels.map(c=>option(c.id,c.name||String(c.id)))));chooseTarget()}
function chooseTarget(){stop();info.invite.kind=$("mode").value;const contact=direct()?contacts.find(c=>(c.recipientId||c.nickname)===$("target").value):null;info.invite.destination=contact?.nickname||$("target").value;info.invite.recipientId=contact?.recipientId||null;$("channelPin").value="";$("pinField").hidden=direct()||!channels.some(c=>String(c.id)===$("target").value&&c.protected);translate()}
function renderDevices(){
    $("devices").replaceChildren();
    for(const device of profile.devices){const row=document.createElement("div"),name=document.createElement("span");name.textContent=(device.description?.model||device.description?.platform||device.id)+(device.current?(lang==="it"?" (questo)":" (this device)"):"");row.append(name);
    if(!device.current){const b=document.createElement("button");b.type="button";b.textContent=lang==="it"?"Revoca":"Revoke";b.onclick=async()=>{if(!confirm(b.textContent+"?"))return;try{await accountApi("/api/v4/me/devices/"+encodeURIComponent(device.id),"DELETE");profile=await accountApi("/api/v4/me");renderDevices()}catch{status("error")}};row.append(b)}$("devices").append(row)}
    $("pair").disabled=!profile.user.selfPair||(profile.user.maxDevices!=null&&profile.devices.length>=profile.user.maxDevices);
}
async function refreshHistory(){
    if(!permanent||!owner)return;const currentOwner=owner;const rows=(await WTAccount.list(owner)).filter(r=>r.tenant===tenant).sort((a,b)=>b.createdAt-a.createdAt).slice(0,50);if(!permanent||currentOwner!==owner)return;
    $("history").replaceChildren();
    for(const row of rows){const div=document.createElement("div"),label=document.createElement("span");label.textContent=(row.direction==="OUT"?"↑ ":"↓ ")+(row.destination||row.senderName||row.id)+" · "+new Date(row.createdAt).toLocaleString(lang)+(row.direction==="OUT"&&!row.sent?" …":"");const b=document.createElement("button");b.type="button";b.textContent=lang==="it"?"Ascolta":"Play";b.onclick=()=>void playHistory(row);div.append(label,b);$("history").append(div)}
}
async function playHistory(row){
    if(!permanent||dnd||!ready||busy||held||finishing||polling||!ctx||document.hidden)return;polling=true;const g=generation;try{const end=row.codec==="opus"?await playEncoded(row.audio):play(row.audio);if(!end)return;while(ctx&&ctx.currentTime<end&&g===generation&&!document.hidden&&!dnd)await new Promise(r=>setTimeout(r,150));if(g===generation&&!document.hidden&&!dnd&&row.direction==="IN"){await WTAccount.listened(token,row);await refreshHistory()}}catch{status("error")}finally{polling=false}
}
async function syncAccount(){
    if(!permanent||!deliveryEnabled||!owner||!tenant||journalBusy||!ws)return;journalBusy=true;const currentOwner=owner,currentToken=token,currentTenant=tenant,g=generation,currentOpus=opusCap;const active=()=>g===generation&&owner===currentOwner&&token===currentToken&&!!ws;try{await WTAccount.flush(currentOwner,currentToken);if(active())await WTAccount.download(currentOwner,currentToken,currentTenant,currentOpus,active,row=>radioAlert(row.id,row.senderName));if(active())await refreshHistory()}catch(e){if(active()&&e.message==="403"){status("invalid");stop(false)}}finally{journalBusy=false}
}
async function loadUser(value){
    permanent=true;token=value;clearInterval(expiryTimer);profile=await accountApi("/api/v4/me");owner=profile.devices.find(d=>d.current)?.id;if(!owner)throw Error("403");
    const memberships=await accountApi("/api/v3/tenants");$("tenant").replaceChildren(...memberships.map(m=>option(m.tenant.id,m.tenant.name)));
    info={invite:{name:profile.user.name,kind:"CHANNEL",destination:"",expiresAt:8640000000000000},archiveEnabled:true};
    $("accountControls").hidden=false;$("accountExtras").hidden=false;renderDevices();$("pairCode").textContent="";
    save(token);try{localStorage.setItem(kindKey,"USER")}catch{}await chooseTenant();status("offline");translate();activation(false);
}
async function loadAccess(result){if(result.kind==="USER")await loadUser(result.token);else await loadGuest(result.token)}
$("tenant").onchange=()=>chooseTenant().catch(()=>status("error"));
$("mode").onchange=chooseMode;$("target").onchange=chooseTarget;
$("pair").onclick=async()=>{try{const invite=await accountApi("/api/v4/me/devices/invite","POST");$("pairCode").textContent=invite.code}catch{status("error")}};

$("activate").onclick=async()=>{if($("activate").disabled)return;$("activate").disabled=true;try{const value=await redeem($("code").value);await loadAccess(value);$("code").value=""}catch{status("invalid")}finally{$("activate").disabled=false}};
$("code").onkeydown=e=>{if(e.key==="Enter")$("activate").click()};
$("forget").onclick=()=>{if(!confirm(lang==="it"?"Rimuovere l'accesso da questo browser? Il codice è monouso.":"Remove access from this browser? The code is single-use."))return;stop();clearInterval(expiryTimer);token="";info=null;permanent=false;owner="";profile=null;save("");try{localStorage.removeItem(kindKey)}catch{}$("devices").replaceChildren();$("history").replaceChildren();$("pairCode").textContent="";activation(true)};
translate();
(async()=>{let fragment=location.hash.slice(1);if(fragment)history.replaceState(null,"",location.pathname+location.search);try{const value=normalizeCode(fragment)?await redeem(fragment):(/^[A-Za-z0-9_-]{43}$/.test(fragment)?{kind:"GUEST",token:fragment}:{kind:localStorage.getItem(kindKey)||"GUEST",token:stored()});if(!value.token){activation(true);return}await loadAccess(value)}catch(e){if(e.message==="403"){token="";save("")}activation(true);status(e.message==="403"?"invalid":"error")}})();
if("serviceWorker" in navigator&&isSecureContext)navigator.serviceWorker.register("/guest/sw.js",{scope:"/guest/"}).catch(()=>{});
