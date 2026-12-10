package de.deltaesc.tool;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.util.Locale;

final class IapController {
    interface Listener {
        void onIapStatus(String s);
        void onIapProgress(int percent,String detail);
        void onIapDone(String imageName,long elapsedMs);
        void onIapError(String message);
    }
    private final BleUartClient ble; private final Listener listener; private final Handler main=new Handler(Looper.getMainLooper());
    private IapPlan.State state; private String imageName; private boolean active,resetSent; private long started; private int locks;
    private final Runnable timeout=this::onTimeout;

    IapController(BleUartClient b,Listener l){ble=b;listener=l;}
    boolean isActive(){return active;}
    void start(String name,byte[] image,String hash){
        if(active){listener.onIapError("Flash läuft bereits.");return;}
        if(!ble.isReady()){listener.onIapError("NinebotCrypto nicht bereit.");return;}
        try{state=new IapPlan.State(image,hash);}catch(Exception e){listener.onIapError("Image-Prüfung: "+e.getMessage());return;}
        imageName=name;active=true;resetSent=false;locks=0;started=SystemClock.elapsedRealtime();
        listener.onIapProgress(0,"SHA256 PASS · "+state.bytes()+" B · "+state.blocks()+" Blöcke");
        sendLock();
    }
    void cancel(){if(!active)return;main.removeCallbacks(timeout);active=false;listener.onIapError("Lokal abgebrochen; kein weiterer IAP-Schritt.");}
    private void sendLock(){
        if(!active)return;
        if(locks>=3){main.postDelayed(this::sendNext,250);return;}
        byte[] f=NinebotProtocol.write(NinebotProtocol.NB_CTL_LOCK,new byte[]{1,0});
        if(!ble.writeFlashFrame(f,()->{locks++;listener.onIapStatus("LOCK "+locks+"/3");main.postDelayed(this::sendLock,150);}))
            fail("LOCK konnte nicht gesendet werden.");
    }
    private void sendNext(){
        if(!active)return; final byte[] f;
        try{f=state.nextNew();}catch(Exception e){fail("IAP State: "+e.getMessage());return;}
        int cmd=f[5]&255;
        if(cmd==NinebotProtocol.IAP_RESET){
            resetSent=true;listener.onIapStatus("RESET");
            if(!ble.writeFlashFrame(f,()->{listener.onIapProgress(100,"RESET gesendet");main.removeCallbacks(timeout);main.postDelayed(()->finish(),1800);}))
                fail("RESET konnte nicht gesendet werden.");
            return;
        }
        listener.onIapStatus(label(cmd));
        if(!ble.writeFlashFrame(f,()->armTimeout(cmd)))fail("IAP Frame konnte nicht gesendet werden.");
    }
    private void armTimeout(int cmd){
        main.removeCallbacks(timeout);
        long ms=cmd==NinebotProtocol.IAP_BEGIN?6500:(cmd==NinebotProtocol.IAP_FINALIZE?3500:3000);
        main.postDelayed(timeout,ms);
    }
    private void onTimeout(){
        if(!active||state==null||!state.awaiting())return;
        if(state.retries()>=4){fail("Timeout nach 5 Versuchen bei "+label(currentCmd())+".");return;}
        byte[] f;try{f=state.retry();}catch(Exception e){fail(e.getMessage());return;}
        listener.onIapStatus("Retry "+(state.retries()+1)+"/5 · "+label(f[5]&255));
        if(!ble.writeFlashFrame(f,()->armTimeout(f[5]&255)))fail("Retry konnte nicht gesendet werden.");
    }
    private int currentCmd(){return state.stage()==0?7:state.stage()==1?8:state.stage()==2?9:10;}
    void onFrame(NinebotProtocol.Frame f){
        if(!active||state==null)return;
        if(f.address!=NinebotProtocol.ESC||f.dst!=NinebotProtocol.PHONE||f.type!=NinebotProtocol.IAP_ACK)return;
        main.removeCallbacks(timeout);
        if(f.command!=0){fail("IAP Fehlerstatus "+f.command);return;}
        try{state.ack(0);}catch(Exception e){fail("ACK: "+e.getMessage());return;}
        int p=Math.min(99,(int)(state.done()*100L/state.bytes()));
        listener.onIapProgress(p,String.format(Locale.ROOT,"%d/%d B · Block %d/%d",state.done(),state.bytes(),Math.min(state.blocks(),state.block()),state.blocks()));
        sendNext();
    }
    void onDisconnected(){if(active&&!resetSent)fail("BLE während Flash getrennt.");}
    private void finish(){if(!active)return;active=false;listener.onIapDone(imageName,SystemClock.elapsedRealtime()-started);}
    private void fail(String s){main.removeCallbacks(timeout);active=false;listener.onIapError(s);}
    private static String label(int c){return c==7?"BEGIN":c==8?"WRITE":c==9?"FINALIZE":c==10?"RESET":"IAP";}
}
