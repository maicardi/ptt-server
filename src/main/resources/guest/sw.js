"use strict";
// Radio audio and authenticated API responses are deliberately never cached.
const CACHE="wt-web-shell-v240-dev2";
const ASSETS=new Set(["/guest/","/guest/app.js","/guest/account.js","/guest/audio.js","/guest/opus.js","/guest/style.css","/guest/icon.svg","/guest/manifest.webmanifest"]);
self.addEventListener("install",event=>event.waitUntil(self.skipWaiting()));
self.addEventListener("activate",event=>event.waitUntil((async()=>{for(const key of await caches.keys())if(key.startsWith("wt-web-shell-")&&key!==CACHE)await caches.delete(key);await self.clients.claim()})()));
self.addEventListener("fetch",event=>{
    const url=new URL(event.request.url);
    if(event.request.method!=="GET"||url.origin!==self.location.origin||url.search||!ASSETS.has(url.pathname))return;
    // Network-first: never use outdated client code while the server is reachable.
    event.respondWith((async()=>{try{const response=await fetch(event.request);if(response.ok){const cache=await caches.open(CACHE);await cache.put(event.request,response.clone())}return response}catch{const cached=await caches.match(event.request);return cached||Response.error()}})());
});
