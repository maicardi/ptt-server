"use strict";
/* Raw WebCodecs Opus with the same 40 ms packet contract as Android/Desktop.
 * Probe actual encoding AND decoding before advertising protocol v2. */
const GuestOpus=(()=>{
    const encoderConfig={codec:"opus",sampleRate:48000,numberOfChannels:1,bitrate:24000,bitrateMode:"variable",
        opus:{format:"opus",frameDuration:40000,signal:"voice",application:"voip",usedtx:false,useinbandfec:false}};
    const decoderConfig={codec:"opus",sampleRate:48000,numberOfChannels:1};
    function samples(p){
        if(!p.length)return 0;
        const toc=p[0],c=toc>>3,per=c>=16?120<<(c&3):c>=12?480<<(c&1):(c&3)===3?2880:480<<(c&3);
        return per*((toc&3)===0?1:(toc&3)!==3?2:p.length>=2?p[1]&63:0)
    }
    function check(p){if(!p.length||p.length>1275||samples(p)!==1920)throw Error("Invalid Opus packet");return p}
    function frame(p){check(p);const b=new Uint8Array(p.length+2);new DataView(b.buffer).setUint16(0,p.length);b.set(p,2);return b}
    function* packets(buffer){const bytes=new Uint8Array(buffer),v=new DataView(bytes.buffer,bytes.byteOffset,bytes.byteLength);let pos=0,n=0;
        if(!bytes.length)throw Error("Empty Opus");
        while(pos<bytes.length){if(bytes.length-pos<2||++n>90000)throw Error("Invalid Opus framing");
            const size=v.getUint16(pos);pos+=2;if(size>bytes.length-pos)throw Error("Truncated Opus");
            yield check(bytes.slice(pos,pos+size));pos+=size
        }
    }
    class Encoder {
        constructor(output,error){this.count=0;this.emitted=0;this.failed=false;this.flushing=false;
            this.codec=new AudioEncoder({output:chunk=>{
                try{
                    const p=new Uint8Array(chunk.byteLength);chunk.copyTo(p);check(p);
                    // Chromium flushes one additional 40 ms packet to preserve the encoder lookahead.
                    // Forward it as part of the canonical burst, never silently discard the tail.
                    if(this.emitted>=this.count+(this.flushing&&this.count>0?1:0))throw Error("Unexpected Opus output");
                    this.emitted++;output(p)
                }catch(e){this.failed=true;error(e)}
            },error:e=>{this.failed=true;error(e)}});
            this.codec.configure(encoderConfig)
        }
        push(buffer){
            if(this.flushing||this.failed||this.codec.encodeQueueSize>16||buffer.byteLength!==1280)throw Error("Opus encoder unavailable");
            const v=new DataView(buffer),pcm=new Float32Array(1920);
            // The worklet produces 16 kHz. WebCodecs implementations commonly require 48 kHz.
            for(let i=0;i<640;i++){const a=v.getInt16(i*2,true)/32768,b=i<639?v.getInt16(i*2+2,true)/32768:a;
                pcm[i*3]=a;pcm[i*3+1]=(2*a+b)/3;pcm[i*3+2]=(a+2*b)/3}
            const data=new AudioData({format:"f32-planar",sampleRate:48000,numberOfFrames:1920,numberOfChannels:1,timestamp:this.count*40000,data:pcm});
            this.count++;try{this.codec.encode(data)}finally{data.close()}
        }
        async finish(){this.flushing=true;await this.codec.flush();if(this.failed||this.emitted<this.count||this.emitted>this.count+(this.count>0?1:0))throw Error("Incomplete Opus encoding")}
        close(){if(this.codec.state!=="closed")this.codec.close()}
    }
    class Decoder {
        constructor(output,error){this.count=0;this.frames=0;this.failed=false;
            this.codec=new AudioDecoder({output:data=>{
                try{
                    if(data.numberOfChannels!==1)throw Error("Invalid Opus channels");
                    const pcm=new Float32Array(data.numberOfFrames);data.copyTo(pcm,{planeIndex:0,format:"f32-planar"});
                    this.frames+=data.numberOfFrames/data.sampleRate*48000;
                    output(pcm,data.sampleRate)
                }catch(e){this.failed=true;error(e)}finally{data.close()}
            },error:e=>{this.failed=true;error(e)}});
            this.codec.configure(decoderConfig)
        }
        push(packet){check(packet);if(this.failed||this.codec.decodeQueueSize>128)throw Error("Opus decoder unavailable");
            this.codec.decode(new EncodedAudioChunk({type:"key",timestamp:this.count++*40000,duration:40000,data:packet}))
        }
        async finish(){await this.codec.flush();if(this.failed||Math.abs(this.frames-this.count*1920)>1)throw Error("Incomplete Opus decoding")}
        close(){if(this.codec.state!=="closed")this.codec.close()}
    }
    async function probe(diagnostic=()=>{}){
        let enc,dec;
        try{
            if(typeof AudioEncoder==="undefined"||typeof AudioDecoder==="undefined"){diagnostic("missing WebCodecs");return false;}
            const es=await AudioEncoder.isConfigSupported(encoderConfig),ds=await AudioDecoder.isConfigSupported(decoderConfig);diagnostic({es,ds});if(!es.supported||!ds.supported)return false;
            const output=[];let failed=false;
            enc=new Encoder(p=>{output.push(p);diagnostic({packet:p.length,toc:p[0]})},e=>{failed=true;diagnostic(String(e))});
            // A silent round trip cannot distinguish a working codec from a muted one.
            for(let i=0;i<12;i++){const buffer=new ArrayBuffer(1280),v=new DataView(buffer);for(let j=0;j<640;j++)v.setInt16(j*2,Math.round(6000*Math.sin((i*640+j)*2*Math.PI*440/16000)),true);enc.push(buffer)}
            await enc.finish();
            let frames=0,energy=0,peak=0,n=0;dec=new Decoder((pcm,rate)=>{frames+=pcm.length/rate*48000;for(const value of pcm){energy+=value*value;peak=Math.max(peak,Math.abs(value));n++}diagnostic({frames:pcm.length,rate})},e=>{failed=true;diagnostic(String(e))});
            for(const p of output)dec.push(p);
            await dec.finish();
            const rms=n?Math.sqrt(energy/n):0;diagnostic({rms,peak});return !failed&&output.length>=12&&output.length<=13&&Math.abs(frames-output.length*1920)<=1&&rms>0.01&&peak>0.02
        }catch(e){diagnostic(String(e));return false}finally{enc?.close();dec?.close()}
    }
    return {Encoder,Decoder,frame,packets,probe,check}
})();
