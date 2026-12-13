/* Resample the actual device rate to 16 kHz mono PCM, 40 ms frames. */
class GuestMic extends AudioWorkletProcessor {
    constructor() {
        super(); this.active=false; this.selected=0; this.reset();
        this.port.onmessage=e=>{this.active=e.data===true;this.reset()};
    }
    reset(){this.phase=0;this.sum=0;this.count=0;this.index=0;this.frame=new Int16Array(640)}
    process(inputs,outputs){
        for(const channel of outputs[0]||[])channel.fill(0);
        const channels=inputs[0];
        if(!this.active||!channels?.length)return true;
        // USB headsets and sound cards sometimes expose a silent first input
        // channel and a working second one. Do not blindly choose channel zero.
        let best=0,bestEnergy=-1,currentEnergy=0;
        for(let i=0;i<channels.length;i++){
            let e=0;for(const value of channels[i])e+=value*value;
            if(i===this.selected)currentEnergy=e;
            if(e>bestEnergy){bestEnergy=e;best=i}
        }
        if(this.selected>=channels.length||bestEnergy>currentEnergy*2+1e-8)this.selected=best;
        const input=channels[this.selected];
        if(!input)return true;
        for(const value of input){
            this.sum+=value;this.count++;this.phase+=16000;
            if(this.phase>=sampleRate){
                this.phase-=sampleRate;
                const x=Math.max(-1,Math.min(1,this.sum/this.count));
                this.frame[this.index++]=Math.round(x<0?x*32768:x*32767);
                this.sum=0;this.count=0;
                if(this.index===640){
                    const bytes=new ArrayBuffer(1280),v=new DataView(bytes);
                    for(let i=0;i<640;i++)v.setInt16(i*2,this.frame[i],true);
                    this.port.postMessage(bytes,[bytes]);this.index=0;
                }
            }
        }
        return true;
    }
}
registerProcessor("guest-mic",GuestMic);