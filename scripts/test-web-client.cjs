const assert = require("node:assert/strict");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const net = require("node:net");
const crypto = require("node:crypto");
const {spawn} = require("node:child_process");
const {chromium} = require("playwright");

(async()=>{
    const root=fs.mkdtempSync(path.join(os.tmpdir(),"wt-web-e2e-"));
    // Deterministic non-silent input, so valid but muted Opus/PCM cannot pass.
    const wav=Buffer.alloc(44+48000*2*5);wav.write("RIFF",0);wav.writeUInt32LE(wav.length-8,4);wav.write("WAVEfmt ",8);wav.writeUInt32LE(16,16);wav.writeUInt16LE(1,20);wav.writeUInt16LE(1,22);wav.writeUInt32LE(48000,24);wav.writeUInt32LE(96000,28);wav.writeUInt16LE(2,32);wav.writeUInt16LE(16,34);wav.write("data",36);wav.writeUInt32LE(wav.length-44,40);
    for(let i=0;i<48000*5;i++)wav.writeInt16LE(Math.round(6500*Math.sin(2*Math.PI*440*i/48000)),44+i*2);
    const inputWav=path.join(root,"mic.wav");fs.writeFileSync(inputWav,wav);
    const listener=net.createServer();
    await new Promise(resolve=>listener.listen(0,"127.0.0.1",resolve));
    const port=listener.address().port;
    await new Promise(resolve=>listener.close(resolve));
    const origin="http://127.0.0.1:"+port;
    const token=crypto.randomBytes(32).toString("hex");
    const pin="004211";
    const server=spawn(path.resolve("build/install/PTTdroidServer/bin/PTTdroidServer"),[],{
        cwd:root,env:{...process.env,PTT_HOST:"127.0.0.1",PTT_PORT:String(port),PTT_HTTP_ENABLED:"true",
            PTT_TLS_ENABLED:"false",PTT_AUTH_TOKEN:crypto.randomBytes(32).toString("hex"),
            PTT_SUPER_ADMIN_TOKEN:token,PTT_ADMIN_PASSWORD:pin,PTT_MULTITENANT_ENABLED:"true",
            PTT_TENANT_DATA_DIR:path.join(root,"tenants"),PTT_CHANNEL_FILE:path.join(root,"channels.json"),
            PTT_ARCHIVE_ENABLED:"false",PTT_DELIVERY_ENABLED:"true",PTT_DELIVERY_USERS_INFORMED:"true",
            PTT_DELIVERY_MAX_SECONDS:"30"},stdio:["ignore","pipe","pipe"]
    });
    let logs="",browser;
    server.stdout.on("data",b=>{logs=(logs+b).slice(-20000)});
    server.stderr.on("data",b=>{logs=(logs+b).slice(-20000)});
    const sleep=ms=>new Promise(r=>setTimeout(r,ms));
    async function request(p,method="GET",body,headers={},expected=200){
        const r=await fetch(origin+p,{method,headers:{...(body!==undefined?{"Content-Type":"application/json"}:{}),...headers},...(body!==undefined?{body:JSON.stringify(body)}:{})});
        const raw=await r.text();assert.equal(r.status,expected,p+": "+raw);
        return raw&&r.headers.get("content-type")?.includes("json")?JSON.parse(raw):raw;
    }
    try{
        let healthy=false;
        for(let i=0;i<100;i++){if(server.exitCode!==null)break;try{healthy=(await fetch(origin+"/health")).ok;if(healthy)break}catch{}await sleep(200)}
        assert.ok(healthy,"server did not start");
        const admin=await request("/api/v3/admin/session","POST",{pin},{"X-PTT-Token":token});
        const superHeaders={"X-PTT-Token":token,"X-PTT-Admin-Session":admin.token};
        const issue=async(name,role="MEMBER")=>request("/api/v4/super/users","POST",{name,memberships:[{tenantId:"family",role}],maxDevices:3,selfPair:true},superHeaders);
        const first=await issue("Browser Alice","ADMIN"),second=await issue("Browser Bob");
        const guest=await request("/api/v4/tenants/family/guest-invites","POST",{name:"Guest Test",kind:"CHANNEL",destination:"1",hours:1},superHeaders);
        browser=await chromium.launch({headless:true,args:["--use-fake-device-for-media-stream","--use-fake-ui-for-media-stream","--use-file-for-fake-audio-capture="+inputWav]});
        const errors=[];
        async function newPage(){const context=await browser.newContext({locale:"it-IT",permissions:["microphone"]});const p=await context.newPage();p.on("pageerror",e=>errors.push(String(e)));return p}
        async function activate(p,code){
            await p.goto(origin+"/guest/");
            await p.locator("#activation").waitFor();
            assert.ok(await p.locator("#radio").isHidden(),"radio visible before authentication");
            await p.locator("#code").fill(code);
            await p.locator("#activate").click();
            await p.locator("#radio").waitFor();
            await p.locator("#activation").waitFor({state:"hidden"});
            // Visibility is the readiness contract: no further delay is allowed
            // before the authenticated identity is available.
            assert.ok((await p.locator("#identity").textContent()).trim(),"radio exposed before identity loaded");
            if(await p.locator("#accountControls").isVisible()){
                const initialized=await p.evaluate(()=>!!profile&&document.querySelector("#tenant").options.length>0&&document.querySelector("#target").options.length>0);
                assert.ok(initialized,"radio exposed before tenant/channel initialization");
            }
        }
        const alice=await newPage();await activate(alice,first.invite.code.toLowerCase().replace(/(.{4})/,"$1-"));
        assert.equal(await alice.locator("#identity").textContent(),"Browser Alice");
        await alice.locator("#accountControls").waitFor();
        const manifest=await request("/guest/manifest.webmanifest");assert.equal(manifest.display,"standalone");
        await alice.evaluate(async()=>{await navigator.serviceWorker.ready});
        assert.ok(await alice.evaluate(async()=>!!(await navigator.serviceWorker.getRegistration("/guest/"))));
        const firstToken=await alice.evaluate(()=>localStorage.getItem("wt.guest.session.v4"));
        await request("/api/v4/web/activate","POST",{code:first.invite.code},{},403);
        await request("/api/v3/admin/pin","GET",undefined,{"X-PTT-Token":firstToken},403);
        await request("/api/v3/device/description","PUT",{platform:"Linux"},{"X-PTT-Token":firstToken},403);
        await alice.reload();await alice.locator("#identity").filter({hasText:"Browser Alice"}).waitFor();await alice.locator("#accountControls").waitFor();
        await alice.locator("#pair").click();await alice.waitForFunction(()=>document.querySelector("#pairCode").textContent.length===8);
        const pairCode=await alice.locator("#pairCode").textContent();
        const paired=await newPage();await activate(paired,pairCode);
        assert.equal(await paired.locator("#identity").textContent(),"Browser Alice");
        const pairedToken=await paired.evaluate(()=>localStorage.getItem("wt.guest.session.v4"));
        const profile=await request("/api/v4/me","GET",undefined,{"X-PTT-Token":firstToken});
        assert.equal(profile.devices.length,2);
        assert.equal(profile.user.id,first.userId);
        const pairId=profile.devices.find(d=>!d.current).id;
        await request("/api/v4/me/devices/"+pairId,"DELETE",undefined,{"X-PTT-Token":firstToken},204);
        await request("/api/v4/me","GET",undefined,{"X-PTT-Token":pairedToken},403);
        await paired.context().close();

        let bob=await newPage();await activate(bob,second.invite.code);
        await bob.waitForFunction(()=>document.querySelector("#target").options.length>0);
        const bobToken=await bob.evaluate(()=>localStorage.getItem("wt.guest.session.v4"));
        async function connect(p){await p.locator("#connect").click();await p.locator("#status").filter({hasText:"Connesso"}).waitFor({timeout:20000});await p.locator("#ptt").isEnabled()}
        await bob.locator("#micSettings summary").click();
        await bob.locator("#micTest").click();
        await bob.locator("#micStatus").filter({hasText:"Segnale microfonico rilevato"}).waitFor({timeout:15000});
        assert.ok(await bob.evaluate(()=>micStats.peak>0.02&&micStats.frames>=30),"local microphone test has no measurable signal");
        assert.ok(await bob.evaluate(()=>!micTestSession&&!ws),"local mic test leaked a radio connection");
        assert.equal(await bob.locator("#forcePcm").count(),0,"unsafe codec selection exposed");
        await connect(bob);
        assert.equal(await bob.evaluate(()=>groupProtocol),2);assert.equal(await bob.evaluate(()=>opusCap),true);
        await bob.locator("#dnd").click();assert.equal(await bob.locator("#dnd").getAttribute("aria-pressed"),"true");assert.ok(await bob.locator("#ptt").isDisabled());
        await bob.locator("#dnd").click();assert.ok(await bob.locator("#ptt").isEnabled());
        await bob.locator("#toggle").click();assert.equal(await bob.locator("#toggle").getAttribute("aria-pressed"),"true");
        await bob.locator("#ptt").click();await bob.locator("#ptt").filter({hasText:"IN ONDA"}).waitFor({timeout:10000});
        await sleep(600);assert.ok(await bob.evaluate(()=>micStats.peak>0.02&&micStats.frames>0),"Group PTT captured silence");await bob.locator("#ptt").click();await bob.locator("#ptt").filter({hasText:"PARLA"}).waitFor();
        // Calls are a negotiated control event. They reach a registered receiver
        // in group mode even with radio DND enabled, without a voice history row.
        await bob.waitForFunction(()=>groupAlertsReady===true);
        await bob.locator("#dnd").click();
        // Alice loaded before Bob activated. Refresh the actual contact directory.
        await alice.reload();
        await alice.locator("#identity").filter({hasText:"Browser Alice"}).waitFor();
        await alice.waitForFunction(()=>contacts.some(c=>c.nickname==="Browser Bob"));
        await alice.locator("#mode").selectOption("DIRECT");
        await alice.locator("#target").selectOption(second.userId);
        await connect(alice);
        await alice.waitForFunction(()=>alertsReady===true);
        const beforeCalls=await alice.evaluate(async()=> (await WTAccount.list(owner)).length);
        await alice.locator("#radioAlertSettings summary").click();
        await alice.locator("#alertTone").selectOption("4");
        await alice.locator("#callAlert").click();
        await alice.locator("#radioAlertNotice").filter({hasText:"Chiamata inviata"}).waitFor();
        await bob.locator("#radioAlertNotice").filter({hasText:"Chiamata da Browser Alice"}).waitFor();
        assert.equal(await alice.evaluate(async()=> (await WTAccount.list(owner)).length),beforeCalls);
        assert.equal(await bob.locator("#dnd").getAttribute("aria-pressed"),"true");
        const callPending=await request("/api/v3/tenants/family/delivery/pending","GET",undefined,{"X-PTT-Token":bobToken});
        assert.ok(!callPending.some(r=>r.kind==="DIRECT"),"call must not create durable message");
        await alice.locator("#connect").click();
        await bob.locator("#dnd").click();
        await bob.locator("#connect").click();
        // A disconnected tab can still have an already-started HTTP sync.
        // Close the page entirely to exercise a genuinely offline recipient,
        // keeping its browser context (credentials and IndexedDB) for recovery.
        const bobContext=bob.context();
        await bob.close();

        // Direct delivery via the actual browser socket and persistent journal.
        await alice.reload();await alice.locator("#identity").filter({hasText:"Browser Alice"}).waitFor();await alice.waitForFunction(()=>document.querySelector("#target").options.length>0);
        await alice.locator("#mode").selectOption("DIRECT");
        await alice.locator("#target").selectOption(second.userId);
        // Capture the actual transmitted ID before the message starts, independently
        // of the journal and the HTTP acknowledgement. Poll IndexedDB from Node
        // with explicit awaits rather than an asynchronous browser predicate.
        let transmittedId=null;
        alice.on("websocket",socket=>{
            if(!new URL(socket.url()).pathname.startsWith("/web/direct/"))return;
            socket.on("framesent",frame=>{
                if(typeof frame.payload!=="string")return;
                try{const packet=JSON.parse(frame.payload);if(packet.type==="start")transmittedId=packet.id}catch{}
            });
        });
        const sentIds=[];
        await alice.locator("#micSettings summary").click();
        assert.equal(await alice.locator("#forcePcm").count(),0);
        // Both normal hold-to-talk and toggle must use compatible audio, even when WebCodecs exists.
        for(const mode of ["toggle","hold"]){
        const codec="opus";
        transmittedId=null;
        await connect(alice);
        assert.equal(await alice.evaluate(()=>directCodec),codec,"wrong negotiated direct codec");
        assert.equal(await alice.evaluate(()=>opusCap),true,"reference browser must advertise verified Opus");
        if((await alice.locator("#toggle").getAttribute("aria-pressed")==="true")!==(mode==="toggle"))await alice.locator("#toggle").click();
        if(mode==="toggle")await alice.locator("#ptt").click();else{await alice.locator("#ptt").hover();await alice.mouse.down()}
        await alice.locator("#ptt").filter({hasText:"IN ONDA"}).waitFor({timeout:10000});
        await sleep(850);
        const capture=await alice.evaluate(()=>({...micStats,rms:Math.sqrt(micStats.energy/Math.max(1,micStats.samples))}));
        assert.ok(capture.peak>0.02&&capture.frames>0&&capture.rms>0.01,"direct PTT captured silence: "+JSON.stringify({codec,capture}));
        if(mode==="toggle")await alice.locator("#ptt").click();else await alice.mouse.up();
        const sent=transmittedId;
        assert.match(sent||"",/^[0-9a-f-]{36}$/,"direct start frame did not carry a message ID");
        const senderProfile=await request("/api/v4/me","GET",undefined,{"X-PTT-Token":firstToken});
        const senderDevice=senderProfile.devices.find(d=>d.current).id;
        let outgoing=null, journal=[];
        for(let i=0;i<100;i++){
            journal=await alice.evaluate(async device=>(await WTAccount.list(device)).map(({id,kind,direction,sent,recipientId,sha256,audio,codec})=>({id,kind,direction,sent,recipientId,sha256,codec,bytes:audio?.byteLength})),senderDevice);
            outgoing=journal.find(r=>r.id===sent&&r.direction==="OUT"&&r.kind==="DIRECT"&&r.sent===true);
            if(outgoing)break;
            await sleep(200);
        }
        assert.ok(outgoing,"direct message not durably accepted: "+JSON.stringify({sent,journal}));
        assert.equal(outgoing.recipientId,second.userId);
        assert.equal(outgoing.codec,codec);
        assert.ok(outgoing.bytes>0,"empty recorded audio");
        const sentStatus=await request("/api/v3/tenants/family/delivery/sent/"+sent,"GET",undefined,{"X-PTT-Token":firstToken});
        assert.ok(sentStatus.slots.some(s=>s.slot==="DESKTOP"&&s.deliveredAt==null),"offline slot missing or prematurely acknowledged: "+JSON.stringify(sentStatus));
        const pending=await request("/api/v3/tenants/family/delivery/pending","GET",undefined,{"X-PTT-Token":bobToken});
        assert.ok(pending.some(r=>r.kind==="DIRECT"&&r.id===sent),"browser message not retained for offline recipient: "+JSON.stringify({status:sentStatus,pending:pending.map(r=>({id:r.id,kind:r.kind,slot:r.slot}))}));
        const pendingDirect=pending.find(r=>r.id===sent&&r.kind==="DIRECT");
        const audioResponse=await fetch(origin+"/api/v3/tenants/family/delivery/messages/"+sent+"/"+encodeURIComponent(pendingDirect.slot)+"/audio",{headers:{"X-PTT-Token":bobToken}});
        assert.equal(audioResponse.status,200);
        const pcm=Buffer.from(await audioResponse.arrayBuffer());let energy=0,peak=0;
        assert.equal(pcm.length,pendingDirect.bytes,"server PCM byte count mismatch");
        assert.equal(crypto.createHash("sha256").update(pcm).digest("hex"),pendingDirect.sha256,"server PCM digest mismatch");
        assert.equal(pcm.length%1280,0,"invalid PCM framing");
        for(let i=0;i+1<pcm.length;i+=2){const n=pcm.readInt16LE(i)/32768;energy+=n*n;peak=Math.max(peak,Math.abs(n))}
        const rms=Math.sqrt(energy/(pcm.length/2));
        console.log("Direct audio signal:",JSON.stringify({codec,capture,rms,peak,bytes:pcm.length,outgoingBytes:outgoing.bytes}));
        assert.ok(rms>0.01,"server-decoded transmitted audio is silent: "+JSON.stringify({codec,capture,rms,peak,bytes:pcm.length}));
        sentIds.push(sent);
        await alice.locator("#connect").click();
        }
        bob=await bobContext.newPage();bob.on("pageerror",e=>errors.push(String(e)));
        await bob.goto(origin+"/guest/");await bob.locator("#identity").filter({hasText:"Browser Bob"}).waitFor();
        await bob.waitForFunction(()=>document.querySelector("#target").options.length>0);
        await connect(bob);
        await bob.waitForFunction(()=>document.querySelector("#history").textContent.includes("↓"),{},{timeout:20000});
        const incoming=bob.locator("#history > div").filter({hasText:"↓"});
        await incoming.nth(1).waitFor({timeout:20000});
        const bobProfile=await request("/api/v4/me","GET",undefined,{"X-PTT-Token":bobToken});
        const bobDevice=bobProfile.devices.find(d=>d.current).id;
        for(const sent of sentIds.slice().reverse()){
        await bob.evaluate(async ({device,id})=>{
            const row=(await WTAccount.list(device)).find(r=>r.id===id&&r.direction==="IN"&&r.kind==="DIRECT");
            if(!row)throw Error("Missing incoming row "+id);
            await playHistory(row);
        },{device:bobDevice,id:sent});
        let received=null;
        for(let i=0;i<100;i++){
            received=await bob.evaluate(async ({device,id})=>{
                const r=(await WTAccount.list(device)).find(r=>r.id===id&&r.direction==="IN"&&r.kind==="DIRECT");
                return r?{id:r.id,read:r.read,bytes:r.audio?.byteLength}:null;
            },{device:bobDevice,id:sent});
            if(received?.read===true)break;
            await sleep(200);
        }
        assert.ok(received?.read===true,"direct message not marked listened: "+JSON.stringify(received));
        const finalStatus=await request("/api/v3/tenants/family/delivery/sent/"+sent,"GET",undefined,{"X-PTT-Token":firstToken});
        assert.ok(finalStatus.slots.some(s=>s.deliveredBy===bobDevice&&s.listenedAt!=null),"recipient did not confirm delivery and playback");
        }
        await bob.locator("#connect").click();

        const visitor=await newPage();await visitor.addInitScript(()=>{globalThis.AudioEncoder=undefined});await activate(visitor,guest.token);
        assert.equal(await visitor.locator("#identity").textContent(),"Guest Test");
        assert.ok(await visitor.locator("#accountControls").isHidden());
        assert.ok(await visitor.locator("#accountExtras").isHidden());
        await visitor.locator("#dnd").click();assert.equal(await visitor.locator("#dnd").getAttribute("aria-pressed"),"true");
        const visitorToken=await visitor.evaluate(()=>localStorage.getItem("wt.guest.session.v4"));
        await request("/api/v4/me","GET",undefined,{"X-PTT-Token":visitorToken},403);
        await visitor.reload();await visitor.locator("#identity").filter({hasText:"Guest Test"}).waitFor();
        await connect(visitor);assert.equal(await visitor.evaluate(()=>groupProtocol),1);assert.equal(await visitor.evaluate(()=>opusCap),false);
        await visitor.locator("#toggle").click();await visitor.locator("#ptt").click();await visitor.locator("#ptt").filter({hasText:"IN ONDA"}).waitFor({timeout:10000});
        await sleep(600);assert.ok(await visitor.evaluate(()=>micStats.frames>0&&Math.sqrt(micStats.energy/Math.max(1,micStats.samples))>0.01),"guest microphone captured silence");
        await visitor.locator("#ptt").click();await visitor.locator("#ptt").filter({hasText:"PARLA"}).waitFor();await visitor.locator("#connect").click();
        assert.deepEqual(errors,[]);
        console.log("Real server + Chromium: activation, persistence, PWA, pairing, revocation, browser restrictions, group PTT, toggle/DND, durable direct delivery and history passed.");
    }catch(e){console.error(logs);throw e}
    finally{if(browser)await browser.close();server.kill("SIGTERM");await Promise.race([new Promise(r=>server.once("exit",r)),sleep(7000)]);if(server.exitCode===null)server.kill("SIGKILL");fs.rmSync(root,{recursive:true,force:true})}
})().catch(e=>{console.error(e);process.exitCode=1});
