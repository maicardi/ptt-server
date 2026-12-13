const assert=require("node:assert/strict");
const http=require("node:http");
const fs=require("node:fs");
const path=require("node:path");
const {chromium}=require("playwright");

(async()=>{
 const tenant={id:"family",name:"Famiglia",maxDevices:50,memberInvites:false,suspended:false};
 const devices=[
  {id:"1",name:"Marco",role:"ADMIN",mayInvite:false,mayMultiRx:true},
  {id:"2",name:"Marco",role:"ADMIN",mayInvite:false,mayMultiRx:true,description:{platform:"Linux",manufacturer:"Intel(R) Client Systems",model:"NUC11PHI7"}},
  {id:"3",name:"Giada",role:"MEMBER",mayInvite:false,mayMultiRx:false,description:{platform:"Android",manufacturer:"Xiaomi",model:"2203129G"}}
 ];
 let guests=[],calls=[],failMember=false,overviewGate=null,invites=[];
 let accounts=[
  {user:{id:"target",name:"Marco",memberships:[{tenantId:"family",role:"ADMIN",mayMultiRx:true}],maxDevices:3,selfPair:true,suspended:false},devices:[{id:"2",description:devices[1].description},{id:"web",description:{platform:"Web"}}]},
  {user:{id:"source-a",name:"Marco",legacy:true,memberships:[{tenantId:"family",role:"MEMBER"}],maxDevices:3,selfPair:true,suspended:false},devices:[{id:"1"}]},
  {user:{id:"source-b",name:"A34",legacy:true,memberships:[{tenantId:"family",role:"ADMIN"}],maxDevices:3,selfPair:true,suspended:false},devices:[{id:"phone",description:{platform:"Android",model:"SM-A346B"}}]}
 ];
 let catalog={revision:0,channels:Array.from({length:20},(_,i)=>({id:i+1,name:i===0?"Family":i===2?"Protected":"Old",enabled:i===0||i===2,protected:i===2}))};
 const prefix="/admin/api/tenants/family";
 const root=path.resolve(__dirname,"../src/main/resources");
 const server=http.createServer(async(req,res)=>{
  const url=new URL(req.url,"http://localhost"),p=url.pathname;
  const json=(data,status=200)=>{res.writeHead(status,{"Content-Type":"application/json"});res.end(JSON.stringify(data))};
  const empty=(status=204)=>{res.writeHead(status);res.end()};
  if(p==="/archive/api/status")return json({authenticated:true,trusted:true});
  if(p==="/admin/api/overview"){if(overviewGate)await overviewGate;return json({tenants:[tenant],archiveEnabled:true,deliveryEnabled:true,build:{version:"2.3.6",revision:"a".repeat(40)},telegram:{enabled:false,configured:false,chatId:"",events:[]}});}
  if(p==="/admin/api/users"&&req.method==="GET")return json(accounts);
  if(p==="/admin/api/user-invites"&&req.method==="GET")return json(invites);
  if(p===prefix+"/users"&&req.method==="GET")return json(accounts.filter(a=>a.user.memberships.some(m=>m.tenantId==="family")));
  if(p===prefix+"/users"&&req.method==="POST"){
   let body="";for await(const chunk of req)body+=chunk;const v=JSON.parse(body);calls.push({p,v});
   const row=accounts.find(a=>a.user.id===v.userId);if(!row)return empty(403);
   row.user.memberships.push({tenantId:"family",role:v.role,mayMultiRx:v.mayMultiRx,mayInvite:v.mayInvite});return json(row)
  }
  if(p===prefix+"/users/outsider"&&req.method==="DELETE"){
   accounts.find(a=>a.user.id==="outsider").user.memberships=[];return empty()
  }
  if(p===prefix+"/invites"&&req.method==="POST"){
   let body="";for await(const chunk of req)body+=chunk;const v=JSON.parse(body);calls.push({p,v});
   invites=[{id:"named-1",userId:"new-user",name:v.name,expiresAt:Date.now()+86400000}];
   return json({userId:"new-user",invite:{id:"named-1",code:"K7MR9X4T",expiresAt:Date.now()+86400000}})
  }
  if(p===prefix+"/invites/named-1"&&req.method==="DELETE"){invites=[];return empty()}

  if(p==="/admin/api/users/target/merge-configured"&&req.method==="POST"){
   let body="";for await(const chunk of req)body+=chunk;const v=JSON.parse(body);calls.push({p,v});
   const target=accounts.find(a=>a.user.id==="target"),sources=accounts.filter(a=>v.sourceIds.includes(a.user.id));
   const radios=[...target.devices,...sources.flatMap(a=>a.devices)];
   if(v.maxDevices!==null&&radios.length>v.maxDevices)return json({reason:"device_limit"},409);
   const {sourceIds,...fields}=v;
   const merged={user:{...target.user,...fields,legacy:false},devices:radios};
   accounts=[merged,...accounts.filter(a=>a.user.id!=="target"&&!v.sourceIds.includes(a.user.id))];return json(merged)
  }
  if(p===prefix+"/channels"&&req.method==="GET")return json(catalog);
  if(p===prefix+"/channels"&&req.method==="PUT"){
   let body="";for await(const chunk of req)body+=chunk;const v=JSON.parse(body);
   if(v.revision!==catalog.revision)return empty(409);
   calls.push({p,v});
   for(const edit of v.channels){
    const row=catalog.channels.find(c=>c.id===edit.id);
    row.name=edit.name;row.enabled=edit.enabled;if(edit.pin!=null)row.protected=!!edit.pin;
    if(!row.enabled)guests=guests.filter(g=>g.kind!=="CHANNEL"||g.destination!==String(row.id));
   }
   catalog.revision++;return json(catalog)
  }
  if(p===prefix+"/devices")return json(devices);
  if(p===prefix+"/invites")return json(invites);
  if(p===prefix+"/audit")return json([]);
  if(p===prefix+"/guests"&&req.method==="GET")return json(guests);
  if(p===prefix+"/guest-invites"&&req.method==="POST"){let body="";for await(const chunk of req)body+=chunk;const v=JSON.parse(body);calls.push({p,v});const invite={...v,id:"guest-1",expiresAt:Date.now()+86400000,pending:true,durationHours:v.hours};guests=[invite];return json({invite,token:"ABCD2345"})}
  if(p===prefix+"/guests/guest-1"&&req.method==="DELETE"){guests=[];return empty()}
  if(p.startsWith(prefix+"/users/")&&req.method==="PUT"){
   let body="";for await(const chunk of req)body+=chunk;const v=JSON.parse(body);calls.push({p,v});
   if(failMember)return empty(409);
   const row=accounts.find(a=>a.user.id===p.split("/").at(-1));if(!row)return empty(403);
   Object.assign(row.user.memberships.find(m=>m.tenantId==="family"),v);return json(row)
  }
  if(p.startsWith(prefix+"/devices/")&&p.endsWith("/credential")&&req.method==="DELETE"){
   const id=p.split("/").at(-2),index=devices.findIndex(d=>d.id===id);if(index<0)return empty(403);
   calls.push({p});devices.splice(index,1);for(const row of accounts)row.devices=row.devices.filter(d=>d.id!==id);return empty()
  }
  if(p.startsWith(prefix+"/devices/")&&p.endsWith("/disconnect")&&req.method==="POST"){calls.push({p});return empty()}
  if(p==="/archive/api/browsers")return json({current:"browser-1",browsers:[{id:"browser-1",name:"Desktop",lastAccess:Date.now()}]});
  if(p==="/archive/api/audit")return json([{at:Date.now(),action:"login",browser:"browser-1"}]);
  const name=p==="/admin/"?"/admin/index.html":p==="/guest/"?"/guest/index.html":p==="/admin/icon.svg"||p==="/guest/icon.svg"?"/branding/walkie-talkie.svg":p;
  if(!/^\/(admin|archive|guest|branding)\/[a-z.-]+$/.test(name))return empty(404);
  try{const data=fs.readFileSync(path.join(root,name));res.writeHead(200,{"Content-Type":name.endsWith(".js")?"application/javascript":name.endsWith(".css")?"text/css":name.endsWith(".svg")?"image/svg+xml":"text/html","Content-Security-Policy":"default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; connect-src 'self'; base-uri 'none'; frame-ancestors 'none'"});res.end(data)}catch{return empty(404)}
 });
 await new Promise(resolve=>server.listen(0,"127.0.0.1",resolve));
 let browser;
 try{
  browser=await chromium.launch({headless:true});
  const page=await browser.newPage({viewport:{width:1280,height:900},locale:"it-IT"});
  const errors=[];page.on("pageerror",e=>errors.push(String(e)));
  page.on("dialog",d=>d.accept());
  await page.goto("http://127.0.0.1:"+server.address().port+"/admin/");
  await page.locator("#serverVersion").filter({hasText:"v2.3.6"}).waitFor();
  assert.equal(await page.locator("#serverRevision").textContent(),"a".repeat(40));
  const logo=page.locator("#dashboardHome");
  assert.equal(await logo.getAttribute("title"),"Torna alla dashboard");
  assert.equal(await page.locator('link[rel="icon"]').getAttribute("href"),"/admin/icon.svg");
  await page.waitForFunction(()=>document.querySelector("#dashboardHome img").naturalWidth>0);
  await page.locator('[data-panel="users"]').click();
  const userRows=page.locator(".user-table tbody tr");await userRows.nth(2).waitFor();
  assert.ok(await page.locator("#userForm").isHidden());
  await page.locator("#userSearch").fill("A34");assert.equal(await userRows.count(),1);
  await page.locator("#userSearch").fill("");await page.locator("#userLegacyOnly").check();assert.equal(await userRows.count(),2);
  await page.locator("#userLegacyOnly").uncheck();assert.equal(await userRows.count(),3);
  const targetRow=userRows.filter({hasText:"2/3"});await targetRow.getByRole("button",{name:"Accorpa",exact:true}).click();
  await page.locator("#mergeDialog").waitFor();
  await page.locator('#mergeSources input[value="source-a"]').check();
  await page.locator('#mergeSources input[value="source-b"]').check();
  await page.locator("#mergeConfirm").check();assert.ok(await page.locator("#mergeSubmit").isDisabled());
  await page.locator("#mergeMax").fill("5");assert.ok(await page.locator("#mergeSubmit").isDisabled());
  await page.locator("#mergeConfirm").check();assert.ok(await page.locator("#mergeSubmit").isEnabled());
  await page.locator("#mergeSubmit").click();await page.locator("#mergeDialog").waitFor({state:"hidden"});
  await page.locator(".user-table tbody tr").filter({hasText:"4/5"}).waitFor();
  assert.equal(await userRows.count(),1);
  const merged=calls.find(c=>c.p.endsWith("/merge-configured")).v;
  assert.deepEqual(new Set(merged.sourceIds),new Set(["source-a","source-b"]));
  assert.equal(merged.maxDevices,5);assert.equal(merged.memberships[0].role,"ADMIN");
  accounts.push({user:{id:"outsider",name:"Giulia",memberships:[],maxDevices:3,selfPair:true,suspended:false},devices:[{id:"outside-1"},{id:"outside-2"}]});
  await page.locator('[data-panel="tenants"]').click();
  await page.locator(".device-table tbody tr").first().waitFor();
  await page.locator("#existingUser").selectOption("outsider");
  await page.locator("#existingMultiRx").check();
  await page.locator("#addExistingUser").click();
  await page.locator(".member-table tbody tr").filter({hasText:"Giulia"}).waitFor();
  assert.equal(accounts.find(a=>a.user.id==="outsider").devices.length,2);
  assert.deepEqual(calls.find(c=>c.p===prefix+"/users").v,{userId:"outsider",role:"MEMBER",mayInvite:false,mayMultiRx:true});
  await page.locator(".member-table tbody tr").filter({hasText:"Giulia"}).getByRole("button",{name:"Rimuovi dal tenant"}).click();
  await page.locator(".member-table tbody tr").filter({hasText:"Giulia"}).waitFor({state:"detached"});
  assert.equal(accounts.find(a=>a.user.id==="outsider").devices.length,2);
  await page.locator("#tenantInviteName").fill("Tommy");
  await page.locator("#inviteForm button").click();
  await page.locator("#newInvite").waitFor();
  assert.equal(await page.locator("#inviteCode").inputValue(),"K7MR9X4T");
  await page.locator(".invite-table [data-tip=revokeInvite]").click();
  await page.locator("#invites").filter({hasText:"Nessun elemento"}).waitFor();

  await logo.click();
  assert.ok(await page.locator("#panel-overview").isVisible());
  assert.ok(await page.locator("#panel-tenants").isHidden());
  assert.equal(await page.locator('[data-panel="overview"]').getAttribute("aria-pressed"),"true");
  let releaseOverview;
  overviewGate=new Promise(resolve=>{releaseOverview=resolve});
  try{
   await page.locator('[data-panel="tenants"]').click();
   assert.ok(await page.locator("#panel-tenants").isVisible());
   assert.ok(await page.locator("#tenantDetail").isHidden(),"stale tenant detail must not be editable while loading");
  }finally{releaseOverview();overviewGate=null}
  const rows=page.locator(".device-table tbody tr");
  await rows.nth(2).waitFor();
  assert.equal(await rows.count(),3);
  const channelRows=page.locator(".channel-table tbody tr");
  assert.equal(await channelRows.count(),2);
  assert.equal(await page.locator("#channelCount").textContent(),"2/20 canali attivi");
  const channelNames=channelRows.locator('td[data-col="channelName"] input');
  await channelNames.first().fill("Family draft");
  await page.locator("#addChannel").click();
  await page.locator("#notice").filter({hasText:"Operazione riuscita"}).waitFor();
  assert.equal(await channelRows.count(),3);
  assert.equal(await channelNames.nth(1).inputValue(),"Canale 2");
  assert.equal(await channelNames.first().inputValue(),"Family draft");
  assert.deepEqual(calls.at(-1).v.channels,[{id:2,name:"Canale 2",enabled:true,pin:""}]);
  assert.equal(await channelRows.nth(2).locator('[data-tip=deleteChannel]').getAttribute("title"),"Elimina canale");
  await channelRows.nth(2).locator('[data-tip=deleteChannel]').click();
  await page.locator("#notice").filter({hasText:"Operazione riuscita"}).waitFor();
  assert.equal(await channelRows.count(),2);
  assert.deepEqual(calls.at(-1).v.channels,[{id:3,name:"",enabled:false,pin:""}]);
  assert.ok(!catalog.channels[2].protected);
  assert.equal(await channelNames.first().inputValue(),"Family draft");
  await page.locator("#addChannel").click();
  await page.locator("#notice").filter({hasText:"Operazione riuscita"}).waitFor();
  assert.equal(await channelNames.nth(2).inputValue(),"Canale 3");
  assert.deepEqual(await page.locator("#guestTarget option").evaluateAll(nodes=>nodes.map(n=>n.value)),["1","2","3"]);
  await page.locator("#saveChannels").click();
  await page.locator("#notice").filter({hasText:"Operazione riuscita"}).waitFor();
  assert.equal(catalog.channels[0].name,"Family draft");
  assert.equal(await page.locator(".device-table thead th").count(),2);
  assert.equal(await rows.locator("select,input").count(),0,"device table must not expose user permissions");
  const first=rows.first(),member=page.locator(".member-table tbody tr").filter({hasText:"Marco"}),save=member.locator('[data-tip="saveMember"]');
  assert.equal(await first.locator("button").count(),2);
  assert.equal(await save.getAttribute("title"),"Salva permessi utente");
  assert.equal(await first.locator('[data-tip="disconnectDevice"]').getAttribute("aria-label"),"Disconnetti dispositivo");
  assert.equal(await first.locator('[data-tip="revokeDevice"]').getAttribute("title"),"Revoca dispositivo");
  assert.ok(await save.isDisabled());
  assert.ok(await member.locator('td[data-col="mayInvite"] input').isDisabled());
  await member.locator('td[data-col="role"] select').selectOption("MEMBER");
  await member.locator('td[data-col="multirx"] input').uncheck();
  failMember=true;await save.click();await page.locator("#notice").filter({hasText:"Conflitto"}).waitFor();
  assert.ok(await save.isEnabled());
  assert.equal(accounts.find(a=>a.user.id==="target").user.memberships[0].role,"ADMIN");
  failMember=false;await save.click();await page.locator("#notice").filter({hasText:"Operazione riuscita"}).waitFor();
  assert.deepEqual(calls.at(-1),{p:prefix+"/users/target",v:{role:"MEMBER",mayInvite:false,mayMultiRx:false}});
  assert.equal(accounts.find(a=>a.user.id==="target").user.memberships[0].role,"MEMBER");
  assert.ok(await save.isDisabled());
  assert.ok(!calls.some(c=>c.p.startsWith(prefix+"/devices/")&&c.v),"permissions must never be edited per device");
  await page.locator("#guestName").fill("Visitor");
  await page.locator("#guestKind").selectOption("DIRECT");
  await page.locator("#guestTarget").selectOption("Marco");
  await page.locator("#guestHours").selectOption("24");
  await page.locator("#guestForm button").click();
  await page.locator("#newGuest").waitFor();
  assert.ok((await page.locator("#guestLink").inputValue()).endsWith("/guest/#ABCD2345"));
  assert.equal(await page.locator(".guest-table tbody tr").count(),1);
  assert.deepEqual(calls.find(c=>c.p===prefix+"/guest-invites").v,{name:"Visitor",kind:"DIRECT",destination:"Marco",hours:24});
  await page.locator("#lang").selectOption("en");
  assert.equal(await save.getAttribute("title"),"Save user permissions");
  assert.equal(await logo.getAttribute("aria-label"),"Back to dashboard");
  assert.equal(await channelRows.first().locator("[data-tip=deleteChannel]").getAttribute("title"),"Delete channel");
  assert.equal(await first.locator('[data-tip="revokeDevice"]').getAttribute("aria-label"),"Revoke device");
  await first.locator('[data-tip="revokeDevice"]').click();
  await page.waitForFunction(()=>document.querySelectorAll(".device-table tbody tr").length===2);
  assert.equal(await rows.count(),2);assert.equal(accounts.find(a=>a.user.id==="target").devices.length,3);assert.equal(accounts.find(a=>a.user.id==="target").user.memberships.length,1);
  assert.ok(calls.some(c=>c.p===prefix+"/devices/1/credential"));
  await page.locator(".guest-table [data-tip=revokeGuest]").click();
  await page.locator("#guestRows").filter({hasText:"No items"}).waitFor();
  assert.ok(await page.locator("#newGuest").isHidden());
  for(const width of [768,390,320]){
   await page.setViewportSize({width,height:844});
   const size=await page.evaluate(()=>({w:document.documentElement.clientWidth,s:document.documentElement.scrollWidth}));
   assert.ok(size.s<=size.w+1,"horizontal overflow at "+width+": "+JSON.stringify(size));
  }
  assert.ok(await page.locator(".device-table .mobile-caption").first().isVisible());
  await page.locator('[data-panel="security"]').click();
  await page.locator(".browser-table tbody tr").waitFor();
  assert.equal(await page.locator(".browser-table [data-tip=renameBrowser]").getAttribute("title"),"Save browser name");
  await logo.focus();await page.keyboard.press("Enter");
  assert.ok(await page.locator("#panel-overview").isVisible());
  const guest=await browser.newPage({viewport:{width:390,height:844},locale:"it-IT"});
  await guest.goto("http://127.0.0.1:"+server.address().port+"/guest/");
  assert.equal(await guest.locator('link[rel="icon"]').getAttribute("href"),"/guest/icon.svg");
  await guest.waitForFunction(()=>document.querySelector("header img").naturalWidth>0);
  await guest.close();
  assert.deepEqual(errors,[]);
  console.log("Admin browser regression passed (desktop, tablet, mobile, language, device save and guest lifecycle).");
 }finally{if(browser)await browser.close();await new Promise(resolve=>server.close(resolve))}
})().catch(err=>{console.error(err);process.exitCode=1});
