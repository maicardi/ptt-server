"use strict";
// Browser delivery journal. Acknowledgement follows the IndexedDB commit, not
// merely a successful download. The credential is never stored in the journal.
const WTAccount=(()=>{
    let dbPromise;
    function db(){
        if(!dbPromise)dbPromise=new Promise((resolve,reject)=>{
            const r=indexedDB.open("walkie-talkie-web",1);
            r.onupgradeneeded=()=>r.result.createObjectStore("messages",{keyPath:"key"});
            r.onsuccess=()=>resolve(r.result);r.onerror=()=>reject(r.error);
        });
        return dbPromise;
    }
    async function transaction(mode,work){
        const d=await db();return new Promise((resolve,reject)=>{
            const t=d.transaction("messages",mode),s=t.objectStore("messages");
            let r;try{r=work(s)}catch(e){t.abort();reject(e);return}
            t.oncomplete=()=>resolve(r?.result);t.onabort=()=>reject(t.error||Error("Storage transaction aborted"));t.onerror=()=>reject(t.error);
        });
    }
    const put=row=>transaction("readwrite",s=>s.put(row));
    const list=async owner=>(await transaction("readonly",s=>s.getAll())).filter(r=>r.owner===owner);
    const get=key=>transaction("readonly",s=>s.get(key));
    const remove=key=>transaction("readwrite",s=>s.delete(key));
    async function request(token,path,method="GET",body,headers={}){
        const r=await fetch(path,{method,cache:"no-store",credentials:"omit",headers:{"X-PTT-Token":token,...headers},...(body===undefined?{}:{body})});
        if(!r.ok)throw Error(String(r.status));return r;
    }
    const base=tenant=>"/api/v3/tenants/"+encodeURIComponent(tenant)+"/delivery";
    async function flush(owner,token){
        for(const row of await list(owner)){
            if(row.direction!=="OUT"||row.sent)continue;
            const prefix=row.codec==="opus"?"/opus":"";
            const dest=row.kind==="DIRECT"?"/direct/":"/group/"+encodeURIComponent(row.destination)+"/";
            const headers={"X-PTT-Created-Ms":String(row.createdAt),"X-PTT-SHA256":row.sha256,"Content-Type":"application/octet-stream"};
            if(row.kind==="DIRECT"){headers["X-PTT-Recipient-Encoded"]=encodeURIComponent(row.destination);if(row.recipientId)headers["X-PTT-Recipient-Id"]=row.recipientId}
            try{
                const r=await request(token,base(row.tenant)+prefix+dest+encodeURIComponent(row.id),"PUT",row.audio,headers);
                const ack=await r.json();if(ack.id!==row.id||ack.sha256!==row.sha256)throw Error("Invalid acknowledgement");
                await put({...row,sent:true});
            }catch(e){if(e.message==="403")throw e;/* retain for retry, never claim accepted */}
        }
    }
    async function download(owner,token,tenant,opus,active=()=>true,onIncoming=()=>{}){
        const headers=opus?{"X-PTT-Delivery-Opus":"1"}:{};
        const prefix=base(tenant),rows=await(await request(token,prefix+"/pending","GET",undefined,headers)).json();
        for(const m of rows){
            if(!active())return;
            const key=[owner,tenant,m.id,m.slot].join(":"),path=prefix+"/messages/"+encodeURIComponent(m.id)+"/"+encodeURIComponent(m.slot);
            let row=await get(key);const isNew=!row;
            if(!row){
                const audio=await(await request(token,path+"/audio","GET",undefined,headers)).arrayBuffer();
                const sha=Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256",audio)),x=>x.toString(16).padStart(2,"0")).join("");
                if(sha!==m.sha256)continue;
                row={...m,key,owner,tenant,direction:"IN",audio,read:false};
                await put(row);
            }
            if(!active())return;
            await request(token,path+"/ack","POST",undefined,{"X-PTT-SHA256":row.sha256});
            if(isNew&&active())onIncoming(row);
        }
    }
    async function listened(token,row){
        if(row.direction!=="IN"||row.read)return;
        await request(token,base(row.tenant)+"/messages/"+encodeURIComponent(row.id)+"/"+encodeURIComponent(row.slot)+"/listened","POST");
        await put({...row,read:true});
    }
    return {request,put,list,get,remove,flush,download,listened};
})();
