"use strict";
const $=id=>document.getElementById(id);
const tr={
it:{subtitle:"Archivio amministrativo delle trasmissioni",logout:"Esci",login:"Accesso Super Admin",loginNotice:"Accesso riservato. Attivare la registrazione solo dopo avere informato gli utilizzatori.",token:"Token Super Admin",browserName:"Nome del browser",pin:"PIN Super Admin",filters:"Ricerca e filtri",search:"Cerca",tenant:"Tenant",channel:"Canale",sender:"Mittente",peer:"Dispositivo presente",from:"Da",to:"A",min:"Durata minima (s)",max:"Durata massima (s)",sort:"Ordina",recent:"Più recenti",old:"Più vecchie",long:"Più lunghe",short:"Più brevi",reset:"Azzera",speed:"Velocità",stop:"Chiudi",refresh:"Aggiorna",csv:"CSV",playlist:"Riproduci selezionati",zip:"ZIP",delete:"Elimina",selectAll:"Seleziona pagina",prev:"Precedente",next:"Successiva",browsers:"Browser autorizzati",audit:"Audit amministrativo",presenceNotice:"La presenza sul canale non prova l'ascolto. Orari nel fuso locale del browser.",all:"Tutti",records:"Registrazioni",duration:"Durata totale",space:"Spazio audio",active:"In corso",errors:"Anomalie archivio",warning:"Archivio vicino al limite o con errori. Verificare spazio e log; la radio resta operativa.",present:"Presenti",none:"Nessun altro dispositivo",partial:"parziale",complete:"completa",interrupted:"interrotta",writing:"in corso",play:"Ascolta",download:"Scarica",confirmDelete:"Eliminare definitivamente le registrazioni selezionate?",error:"Operazione non riuscita. Verificare sessione, limiti e disponibilità del server.",wrong:"Credenziali non valide o troppi tentativi. Riprovare dopo un minuto.",current:"corrente",revoke:"Revoca",rename:"Rinomina",confirmRevoke:"Revocare questo browser?",first:"Prima autorizzazione",last:"Ultimo accesso",empty:"Nessun risultato",rx:"solo RX",selected:"selezionati",csvLimit:"Il CSV contiene al massimo 10.000 risultati.",zipLimit:"Lo ZIP è limitato a 100 registrazioni e 250 MB.",browser:"Browser"},
en:{subtitle:"Administrative transmission archive",logout:"Sign out",login:"Super Admin sign-in",loginNotice:"Restricted access. Enable recording only after informing users.",token:"Super Admin token",browserName:"Browser name",pin:"Super Admin PIN",filters:"Search and filters",search:"Search",tenant:"Tenant",channel:"Channel",sender:"Sender",peer:"Connected device",from:"From",to:"To",min:"Minimum duration (s)",max:"Maximum duration (s)",sort:"Sort",recent:"Newest",old:"Oldest",long:"Longest",short:"Shortest",reset:"Reset",speed:"Speed",stop:"Close",refresh:"Refresh",csv:"CSV",playlist:"Play selected",zip:"ZIP",delete:"Delete",selectAll:"Select page",prev:"Previous",next:"Next",browsers:"Trusted browsers",audit:"Administrative audit",presenceNotice:"Presence does not prove listening. Times use the browser's local time zone.",all:"All",records:"Recordings",duration:"Total duration",space:"Audio storage",active:"In progress",errors:"Archive errors",warning:"Archive near its limit or reporting errors. Check storage and logs; radio remains available.",present:"Connected",none:"No other device",partial:"partial",complete:"complete",interrupted:"interrupted",writing:"recording",play:"Play",download:"Download",confirmDelete:"Permanently delete selected recordings?",error:"Operation failed. Check session, limits and server availability.",wrong:"Invalid credentials or too many attempts. Try again after one minute.",current:"current",revoke:"Revoke",rename:"Rename",confirmRevoke:"Revoke this browser?",first:"First authorized",last:"Last login",empty:"No results",rx:"RX only",selected:"selected",csvLimit:"CSV exports at most 10,000 results.",zipLimit:"ZIP is limited to 100 recordings and 250 MB.",browser:"Browser"}
};
Object.assign(tr.it,{deliveryTitle:"Recapito affidabile",deliveryNotice:"Coda indipendente dall’archivio. I candidati di un messaggio diretto possono condividere uno slot; le autorizzazioni attuali possono impedire un recapito.",deliveryDisabled:"Recapito affidabile non attivo",deliveryMessages:"Messaggi acquisiti",deliveryActive:"Messaggi conservati",deliveryExpired:"Messaggi scaduti",deliveryPending:"Slot in attesa",deliveryDelivered:"Slot consegnati",deliveryListened:"Riproduzioni confermate",deliveryExpiredSlots:"Slot scaduti",deliverySpace:"Spazio coda",deliveryEligible:"Messaggi per cui il dispositivo è candidato",deliveryOldest:"Più vecchio",deliveryRetention:"Conservazione (giorni)",deliveryDuration:"Durata massima (s)",deliveryGrace:"Tolleranza gruppo (min)",deliveryDevice:"Dispositivo",deliveryLimit:"Fino a 500 dispositivi, in ordine di attesa."});
Object.assign(tr.en,{deliveryTitle:"Reliable delivery",deliveryNotice:"Queue independent of the archive. Direct candidates may share a slot; current authorization may prevent delivery.",deliveryDisabled:"Reliable delivery is disabled",deliveryMessages:"Accepted messages",deliveryActive:"Retained messages",deliveryExpired:"Expired messages",deliveryPending:"Pending slots",deliveryDelivered:"Delivered slots",deliveryListened:"Confirmed playbacks",deliveryExpiredSlots:"Expired slots",deliverySpace:"Queue storage",deliveryEligible:"Eligible messages per device",deliveryOldest:"Oldest",deliveryRetention:"Retention (days)",deliveryDuration:"Maximum duration (s)",deliveryGrace:"Group grace (min)",deliveryDevice:"Device",deliveryLimit:"Up to 500 devices, oldest waiting first."});
Object.assign(tr.it,{groupTab:"Archivio gruppi",directTab:"Archivio dirette",settingsTab:"Configurazione",recipient:"Destinatario",policyNotice:"Parametri correnti del server",directArchiveDisabled:"Archivio dirette non attivo",directArchiveEnabled:"Archivio dirette attivo",groupQuota:"Archivio gruppi (GB)",directQuota:"Archivio dirette (GB)",groupRetention:"Conservazione gruppi (giorni; 0 = senza scadenza)",directRetention:"Conservazione dirette (giorni; 0 = senza scadenza)",queueQuota:"Quota recapito (MB)",policySave:"Salva impostazioni",policySaved:"Impostazioni salvate",policyEffect:"Le nuove durate di recapito valgono per i nuovi messaggi. Ridurre la conservazione archivio può eliminare registrazioni esistenti. Attivazione e consenso si configurano nel file ENV.",policyConfirm:"Salvare? Le registrazioni oltre la nuova durata di conservazione possono essere eliminate definitivamente."});
Object.assign(tr.en,{groupTab:"Group archive",directTab:"Direct archive",settingsTab:"Settings",recipient:"Recipient",policyNotice:"Current server settings",directArchiveDisabled:"Direct archive disabled",directArchiveEnabled:"Direct archive enabled",groupQuota:"Group archive (GB)",directQuota:"Direct archive (GB)",groupRetention:"Group retention (days; 0 = no expiry)",directRetention:"Direct retention (days; 0 = no expiry)",queueQuota:"Delivery quota (MB)",policySave:"Save settings",policySaved:"Settings saved",policyEffect:"New delivery lifetimes apply to new messages. Shortening archive retention may delete existing recordings. Enablement and user consent remain deployment ENV settings.",policyConfirm:"Save? Recordings outside the new retention period may be permanently deleted."});
let lang=localStorage.getItem("archive_language")||(navigator.language.startsWith("it")?"it":"en");
if(!tr[lang])lang="it";
const t=k=>tr[lang][k]||k;
let activeTab="GROUP", logged=false, offset=0, total=0, rows=[], selection=new Set(), filters=new URLSearchParams(), playlist=[], playingId="", busy=false, lastTouch=0, generation=0, refreshTimer;
function el(tag,txt,cls){const node=document.createElement(tag);if(txt!==undefined)node.textContent=txt;if(cls)node.className=cls;return node}
function button(txt,action,cls){const b=el("button",txt,cls);b.type="button";b.addEventListener("click",action);return b}
function localDate(ms){return new Date(ms).toLocaleString(lang)}
function duration(ms){const sec=Math.floor((ms||0)/1000);return [Math.floor(sec/3600),Math.floor(sec/60)%60,sec%60].map(n=>String(n).padStart(2,"0")).join(":")}
function translate(){if(!policyDirty)policyLoaded=false;document.documentElement.lang=lang;$("lang").value=lang;document.querySelectorAll("[data-t]").forEach(n=>n.textContent=t(n.dataset.t));$("channel").options[0].textContent=t("all");$("tenant").options[0].textContent=t("all");if(logged){renderRows();refresh()}}
$("lang").addEventListener("change",()=>{lang=$("lang").value;localStorage.setItem("archive_language",lang);translate()});
async function api(path,options={}){
 const headers={"X-PTT-Archive-Request":"1",...(options.body?{"Content-Type":"application/json"}:{})};
 const r=await fetch("/archive/api"+path,{credentials:"same-origin",...options,headers});
 if(r.status===401){showLogin();throw Error("session")}
 if(!r.ok)throw Error(String(r.status));return r;
}
async function status(){const r=await fetch("/archive/api/status",{credentials:"same-origin",cache:"no-store"});return r.json()}
async function showLogin(){logged=false;policyLoaded=false;policyDirty=false;$("policyForm").hidden=true;$("policyFields").replaceChildren();generation++;clearInterval(refreshTimer);stopPlayer();selection.clear();$("dashboard").hidden=true;$("records").replaceChildren();$("stats").replaceChildren();$("browsers").replaceChildren();$("audit").replaceChildren();$("deliveryStats").replaceChildren();$("deliveryDevices").replaceChildren();$("deliveryLimits").textContent="";$("logout").hidden=true;$("loginPanel").hidden=false;$("pin").value="";$("token").value="";$("loginError").textContent="";let trusted=false;try{trusted=(await status()).trusted}catch{}$("tokenField").hidden=trusted;$("browserField").hidden=trusted;$("token").required=!trusted;($("token").required?$("token"):$("pin")).focus()}
async function showDashboard(){logged=true;generation++;$("loginPanel").hidden=true;$("dashboard").hidden=false;$("logout").hidden=false;$("pin").value="";$("token").value="";offset=0;selection.clear();await refresh();await loadBrowsers();await loadAudit();clearInterval(refreshTimer);refreshTimer=setInterval(()=>{if(logged)refresh()},10000)}
$("loginForm").addEventListener("submit",async e=>{e.preventDefault();$("loginError").textContent="";const payload={token:$("token").value||null,pin:$("pin").value,name:$("browserName").value};$("pin").value="";$("token").value="";try{await api("/login",{method:"POST",body:JSON.stringify(payload)});await showDashboard()}catch{$("loginError").textContent=t("wrong")}});
$("logout").onclick=async()=>{try{await api("/logout",{method:"POST"})}catch{}await showLogin()};
function touch(){if(!logged||Date.now()-lastTouch<60000)return;lastTouch=Date.now();api("/touch",{method:"POST"}).catch(()=>{})}
document.addEventListener("pointerdown",touch);document.addEventListener("keydown",touch);
for(let n=1;n<=20;n++)$("channel").append(new Option(String(n).padStart(2,"0"),String(n)));
function filterValues(){const p=new URLSearchParams();p.set("kind",activeTab==="DIRECT"?"DIRECT":"GROUP");for(const [k,v] of new FormData($("filters"))){if(!v)continue;if(k==="from"||k==="to"){const n=new Date(v).getTime();if(Number.isFinite(n))p.set(k,n)}else if(k==="min"||k==="max")p.set(k,Math.max(0,Number(v)*1000));else p.set(k,v)}return p}
$("filters").addEventListener("submit",e=>{e.preventDefault();filters=filterValues();offset=0;selection.clear();refresh()});
$("filters").addEventListener("reset",()=>setTimeout(()=>{filters=filterValues();offset=0;selection.clear();refresh()},0));
$("refresh").onclick=()=>refresh();
$("prev").onclick=()=>{offset=Math.max(0,offset-50);selection.clear();refresh()};
$("next").onclick=()=>{if(offset+50<total){offset+=50;selection.clear();refresh()}};
async function refresh(){if(!logged||busy)return;if(activeTab==="DELIVERY"){await loadDelivery();return}if(activeTab==="SETTINGS"){await loadPolicy();return}busy=true;const g=generation;try{
 const query=new URLSearchParams(filters);query.set("kind",activeTab);query.set("offset",offset);
 const [p,s,f]=await Promise.all([api("/records?"+query).then(r=>r.json()),api("/stats?kind="+activeTab).then(r=>r.json()),api("/facets").then(r=>r.json())]);if(!logged||g!==generation)return;
 rows=p.records;total=p.total;const old=$("tenant").value;$("tenant").replaceChildren(new Option(t("all"),""));f.forEach(x=>$("tenant").append(new Option(x.name||x.id,x.id)));$("tenant").value=old;
 renderRows();renderStats(s);
 }catch(e){if(logged)$("archiveWarning").textContent=t("error")}finally{busy=false;if(logged&&g!==generation)refresh()}}
function renderStats(s){$("stats").replaceChildren();for(const [k,v] of [["records",s.recordings],["duration",duration(s.audioMs)],["space",(s.bytes/1e9).toFixed(2)+" / "+(s.maxBytes/1e9)+" GB"],["active",s.active],["errors",s.failures]]){const box=el("div",undefined,"stat");box.append(el("small",t(k)),el("strong",String(v)));$("stats").append(box)}$("archiveWarning").textContent=s.failures>0||s.bytes>=s.maxBytes*.95||s.freeBytes<2e9?t("warning"):""}
function available(r){return r&&r.status!=="writing"&&r.status!=="deleting"&&r.durationMs>0}
function renderRows(){$("records").replaceChildren();$("count").textContent=total+" "+t("records")+" · "+selection.size+" "+t("selected");$("page").textContent=(total?offset+1:0)+"–"+Math.min(offset+50,total)+" / "+total;$("prev").disabled=offset===0;$("next").disabled=offset+50>=total;$("selectAll").checked=rows.some(available)&&rows.filter(available).every(r=>selection.has(r.id));
 if(!rows.length)$("records").append(el("p",t("empty")));
 for(const r of rows){const row=el("article",undefined,"record"),check=el("input");check.type="checkbox";check.checked=selection.has(r.id);check.disabled=!available(r);check.setAttribute("aria-label",t("selectAll"));check.onchange=()=>{if(check.checked)selection.add(r.id);else selection.delete(r.id);$("count").textContent=total+" "+t("records")+" · "+selection.size+" "+t("selected")};
 const label=el("label",undefined,"check");label.append(check);const info=el("div");
 info.append(el("div",r.senderName+(r.kind==="DIRECT"?" → "+(r.recipient||""):""),"sender"),el("div",r.tenantName+(r.kind==="DIRECT"?"":" · CH "+String(r.channelId).padStart(2,"0")+(r.channelName?" — "+r.channelName:""))+" · "+localDate(r.startedAt),"metadata"));
 const peers=el("div",undefined,"chips");if(!r.peers.length)peers.append(el("span",t("none"),"chip"));else for(const p of r.peers){const partial=r.endedAt!=null&&(p.joinedAt>r.startedAt||p.leftAt==null||p.leftAt<r.endedAt);const chip=el("span",p.name+(p.receiveOnly?" · "+t("rx"):"")+(partial?" · "+t("partial"):""),"chip");chip.title=p.deviceId+" · "+localDate(p.joinedAt)+(p.leftAt?" → "+localDate(p.leftAt):"");peers.append(chip)}
 if(r.kind!=="DIRECT")info.append(el("div",t("present")+" ("+new Set(r.peers.map(p=>p.deviceId||p.name)).size+")","metadata"),peers);const actions=el("div",undefined,"actions");actions.append(el("span",duration(r.durationMs)+" · "+r.codec.toUpperCase()+" · "+t(r.status),"duration"));
 if(available(r)){actions.append(button(t("play"),()=>{playlist=[];play(r)}),button(t("download"),()=>location.assign("/archive/api/audio/"+encodeURIComponent(r.id)+"?download=1")),button(t("delete"),()=>remove([r.id]),"danger"))}
 row.append(label,info,actions);$("records").append(row)
 }}
$("selectAll").onchange=()=>{for(const r of rows.filter(available)){if($("selectAll").checked)selection.add(r.id);else selection.delete(r.id)}renderRows()};
function play(r){playingId=r.id;$("playerPanel").hidden=false;$("playing").textContent=r.senderName+(r.kind==="DIRECT"?" → "+(r.recipient||""):"");$("playingInfo").textContent=r.tenantName+(r.kind==="DIRECT"?"":" · CH "+r.channelId+" — "+r.channelName)+" · "+localDate(r.startedAt);$("audio").src="/archive/api/audio/"+encodeURIComponent(r.id);$("audio").playbackRate=Number($("speed").value);$("audio").play().catch(()=>{})}
function stopPlayer(){playlist=[];playingId="";$("audio").pause();$("audio").removeAttribute("src");$("audio").load();$("playerPanel").hidden=true;$("playing").textContent="";$("playingInfo").textContent=""}
$("speed").value="1";$("speed").onchange=()=>{$("audio").playbackRate=Number($("speed").value)};$("stop").onclick=stopPlayer;
$("audio").onended=()=>{if(playlist.length)play(playlist.shift())};
$("audio").onerror=()=>{if(playingId)status().then(s=>{if(!s.authenticated)showLogin()}).catch(()=>{})};
$("playlist").onclick=()=>{playlist=rows.filter(r=>selection.has(r.id)&&available(r)).sort((a,b)=>a.startedAt-b.startedAt);if(playlist.length)play(playlist.shift())};
async function remove(ids){if(!ids.length||!confirm(t("confirmDelete")))return;try{if(ids.includes(playingId))stopPlayer();await api("/delete",{method:"POST",body:JSON.stringify({ids})});ids.forEach(id=>selection.delete(id));refresh();loadAudit()}catch{alert(t("error"))}}
$("deleteSelected").onclick=()=>remove([...selection]);
$("csv").onclick=()=>{if(total>10000&&!confirm(t("csvLimit")))return;const p=new URLSearchParams(filters);p.set("kind",activeTab);location.assign("/archive/api/csv?"+p)};
$("zip").onclick=async()=>{const ids=[...selection];if(!ids.length)return;try{const r=await api("/zip",{method:"POST",body:JSON.stringify({ids})});const url=URL.createObjectURL(await r.blob());const a=el("a");a.href=url;a.download="walkie-talkie-archive.zip";a.click();setTimeout(()=>URL.revokeObjectURL(url),1000)}catch{alert(t("zipLimit"))}};
async function loadBrowsers(){if(!logged)return;try{const data=await api("/browsers").then(r=>r.json());$("browsers").replaceChildren();for(const b of data.browsers){const row=el("div",undefined,"browser-row"),info=el("div");info.append(el("strong",b.name+(b.id===data.current?" ("+t("current")+")":"")),el("p",t("first")+": "+localDate(b.createdAt)+" · "+t("last")+": "+localDate(b.lastAccess)));row.append(info,button(t("rename"),async()=>{const name=prompt(t("browserName"),b.name);if(!name)return;try{await api("/browsers/"+b.id,{method:"PUT",body:JSON.stringify({name})});loadBrowsers()}catch{alert(t("error"))}}),button(t("revoke"),async()=>{if(!confirm(t("confirmRevoke")))return;try{await api("/browsers/"+b.id,{method:"DELETE"});if(b.id===data.current)showLogin();else loadBrowsers()}catch{alert(t("error"))}},"danger"));$("browsers").append(row)}}catch{}}
async function loadAudit(){if(!logged)return;try{const rows=await api("/audit").then(r=>r.json());$("audit").replaceChildren();for(const r of rows)$("audit").append(el("div",localDate(r.at)+" · "+r.action+" · "+r.browser+" · "+r.target,"audit-row"))}catch{}}
async function loadDelivery(){
 if(!logged)return;const g=generation;
 try{
  const result=await api("/delivery/stats").then(r=>r.json());if(!logged||g!==generation)return;
  $("deliveryStats").replaceChildren();$("deliveryDevices").replaceChildren();$("deliveryLimits").textContent="";
  if(!result.enabled||!result.summary){$("deliveryLimits").textContent=t("deliveryDisabled");return}
  const s=result.summary;
  for(const [k,v] of [["deliveryMessages",s.messages],["deliveryActive",s.activeMessages],["deliveryExpired",s.expiredMessages],["deliveryPending",s.pendingSlots],["deliveryDelivered",s.deliveredSlots],["deliveryListened",s.listenedSlots],["deliveryExpiredSlots",s.expiredSlots],["deliverySpace",(s.audioBytes/1e6).toFixed(1)+" / "+(result.maxBytes/1e6).toFixed(0)+" MB"]]){
   const box=el("div",undefined,"stat");box.append(el("small",t(k)),el("strong",String(v)));$("deliveryStats").append(box)
  }
  $("deliveryLimits").textContent=t("deliveryRetention")+": "+result.retentionDays+" · "+t("deliveryDuration")+": "+result.maxSeconds+" · "+t("deliveryGrace")+": "+result.graceMinutes;
  const list=el("div",undefined,"delivery-device-list");list.append(el("p",t("deliveryLimit")));
  for(const d of s.pendingDevices){const row=el("div",undefined,"browser-row"),info=el("div");
   info.append(el("strong",d.tenantId+" · "+d.deviceId),el("p",t("deliveryEligible")+": "+d.eligibleMessages+" · "+t("deliveryOldest")+": "+localDate(d.oldestCreatedAt)));row.append(info);list.append(row)}
  if(!s.pendingDevices.length)list.append(el("p",t("empty")));$("deliveryDevices").append(list);
 }catch(e){if(logged&&g===generation)$("deliveryLimits").textContent=t("error")}
}
$("deliveryRefresh").onclick=loadDelivery;
const policyFields=[
 ["archiveMaxBytes","groupQuota",1e9,1,10000],["archiveDirectMaxBytes","directQuota",1e9,1,10000],
 ["archiveGroupRetentionDays","groupRetention",1,0,3650],["archiveDirectRetentionDays","directRetention",1,0,3650],
 ["deliveryMaxBytes","queueQuota",1e6,100,100000],["deliveryMaxSeconds","deliveryDuration",1,1,3600],
 ["deliveryRetentionDays","deliveryRetention",1,1,30],["deliveryGroupGraceMinutes","deliveryGrace",1,0,1440]
];
let policyDirty=false,policyLoaded=false,policyBusy=false;
function renderPolicy(result){
 $("policyInfo").textContent=t(result.directArchiveEnabled?"directArchiveEnabled":"directArchiveDisabled");
 $("policyFields").replaceChildren();
 for(const [key,label,scale,min,max] of policyFields){const wrap=el("label"),input=el("input");wrap.append(el("span",t(label)));input.type="number";input.name=key;input.min=min;input.max=max;input.step="1";input.required=true;input.value=String(result.values[key]/scale);wrap.append(input);$("policyFields").append(wrap)}
 $("policyForm").hidden=false;policyDirty=false;policyLoaded=true;
}
async function loadPolicy(force=false){
 if(!logged||activeTab!=="SETTINGS"||policyBusy||(!force&&(policyDirty||policyLoaded)))return;
 const g=generation;policyBusy=true;
 try{const result=await api("/policy").then(r=>r.json());if(logged&&g===generation)renderPolicy(result)}
 catch{if(g===generation)$("policyInfo").textContent=t("error")}finally{policyBusy=false}
}
$("policyForm").oninput=()=>{policyDirty=true};
$("policyReload").onclick=()=>loadPolicy(true);
$("policyForm").onsubmit=async e=>{
 e.preventDefault();if(!logged||activeTab!=="SETTINGS"||policyBusy||!confirm(t("policyConfirm")))return;
 const data=new FormData($("policyForm")),value={};
 for(const [key,,scale,min,max] of policyFields){const n=Number(data.get(key));if(!Number.isInteger(n)||n<min||n>max)return;value[key]=n*scale}
 policyBusy=true;const g=generation;try{const result=await api("/policy",{method:"PUT",body:JSON.stringify(value)}).then(r=>r.json());if(g===generation){renderPolicy(result);$("policyInfo").textContent=t("policySaved")}}
 catch{if(g===generation)$("policyInfo").textContent=t("error")}finally{policyBusy=false}
};
const tabFilters={GROUP:new URLSearchParams(),DIRECT:new URLSearchParams()};
function activateTab(tab){if(activeTab==="SETTINGS"&&policyDirty&&!confirm(t("policyConfirm")))return;if(tab==="SETTINGS"){policyLoaded=false;policyDirty=false;}if(activeTab==="GROUP"||activeTab==="DIRECT")tabFilters[activeTab]=filterValues();activeTab=tab;generation++;stopPlayer();selection.clear();rows=[];total=0;offset=0;$("records").replaceChildren();$("stats").replaceChildren();$("archiveWarning").textContent="";const isArchive=tab==="GROUP"||tab==="DIRECT";$("archivePanel").hidden=!isArchive;$("deliveryPanel").hidden=tab!=="DELIVERY";$("settingsPanel").hidden=tab!=="SETTINGS";document.querySelectorAll("[data-tab]").forEach(b=>{b.classList.toggle("primary",b.dataset.tab===tab);b.setAttribute("aria-pressed",String(b.dataset.tab===tab))});if(isArchive){$("channelField").hidden=tab==="DIRECT";$("channel").disabled=tab==="DIRECT";$("peerField").hidden=tab==="DIRECT";$("filters").elements.peer.disabled=tab==="DIRECT";$("recipientField").hidden=tab!=="DIRECT";$("filters").elements.recipient.disabled=tab!=="DIRECT";const saved=tabFilters[tab];for(const input of $("filters").elements){if(!input.name)continue;let value=saved.get(input.name)||"";if(input.name==="sort"&&!value)value="recent";if((input.name==="from"||input.name==="to")&&value){const date=new Date(Number(value));value=new Date(date.getTime()-date.getTimezoneOffset()*60000).toISOString().slice(0,16)}if((input.name==="min"||input.name==="max")&&value)value=String(Number(value)/1000);input.value=value}filters=filterValues()}refresh()}
document.querySelectorAll("[data-tab]").forEach(b=>b.onclick=()=>activateTab(b.dataset.tab));
document.querySelectorAll("details").forEach(d=>d.addEventListener("toggle",()=>{if(d.open){if(d.id==="deliveryPanel")loadDelivery();else{loadBrowsers();loadAudit()}}}));
activateTab("GROUP");translate();status().then(s=>s.authenticated?showDashboard():showLogin()).catch(()=>showLogin());
