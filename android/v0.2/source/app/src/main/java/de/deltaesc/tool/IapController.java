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

    private final BleUartClient ble;private final Listener listener;private final Handler main=new Handler(Looper.getMainLooper());
    private IapPlan.State state;private String imageName;private boolean active,awaitingReboot;private long startedAt;private int lockCount;
    private final Runnable timeout=this::onTimeout;
    private final Runnable verifyReconnect=this::forceReconnectForVerification;

    IapController(BleUartClient ble,Listener listener){this.ble=ble;this.listener=listener;}
    boolean isActive(){return active;}
    boolean awaitingReboot(){return awaitingReboot;}

    void start(String name,byte[] encryptedImage,String expectedHash){
        if(active){listener.onIapError("Es läuft bereits ein Flashvorgang.");return;}
        if(!ble.isReady()){listener.onIapError("Dashboard ist noch nicht angemeldet.");return;}
        try{state=new IapPlan.State(encryptedImage,expectedHash);}catch(Exception e){listener.onIapError("Firmware-Prüfung: "+e.getMessage());return;}
        imageName=name;active=true;awaitingReboot=false;lockCount=0;startedAt=SystemClock.elapsedRealtime();
        listener.onIapProgress(0,"Firmware geprüft · "+state.imageBytes()+" B · "+state.blocksTotal()+" Blöcke");
        listener.onIapStatus("DRV wird vor IAP gesperrt …");sendNextLock();
    }

    void cancel(){
        if(!active)return;main.removeCallbacks(timeout);main.removeCallbacks(verifyReconnect);active=false;awaitingReboot=false;listener.onIapError("Flashvorgang lokal abgebrochen. Kein RESET gesendet.");
    }

    private void sendNextLock(){
        if(!active)return;
        if(lockCount>=3){main.postDelayed(this::sendNewIapFrame,300);return;}
        byte[] lock=NinebotProtocol.write(NinebotProtocol.NB_CTL_LOCK,new byte[]{1,0});
        boolean ok=ble.send(lock,()->{lockCount++;listener.onIapStatus("DRV LOCK "+lockCount+"/3");main.postDelayed(this::sendNextLock,200);});
        if(!ok)fail("DRV LOCK konnte nicht gesendet werden.");
    }

    private void sendNewIapFrame(){
        if(!active||state==null)return;
        final byte[] frame;try{frame=state.nextNew();}catch(Exception e){fail("IAP State: "+e.getMessage());return;}
        int cmd=frame[5]&255;
        if(cmd==NinebotProtocol.IAP_RESET){
            awaitingReboot=true;listener.onIapStatus("Prüfung bestätigt · RESET wird gesendet …");
            if(!ble.send(frame,()->{
                listener.onIapProgress(100,"RESET gesendet · warte auf Neustart und erneute Anmeldung");
                main.removeCallbacks(verifyReconnect);main.postDelayed(verifyReconnect,2500);
            }))fail("RESET konnte nicht gesendet werden.");
            return;
        }
        listener.onIapStatus(stageLabel(cmd));
        if(!ble.send(frame,()->armTimeout(cmd)))fail("IAP Frame konnte nicht gesendet werden.");
    }

    private void armTimeout(int cmd){
        if(!active||state==null||!state.awaitingAck())return;main.removeCallbacks(timeout);
        long ms=cmd==NinebotProtocol.IAP_BEGIN?5600:(cmd==NinebotProtocol.IAP_CRC?1800:1100);main.postDelayed(timeout,ms);
    }

    private void onTimeout(){
        if(!active||state==null||!state.awaitingAck())return;
        if(state.retries()>=4){fail("IAP Timeout nach 5 Versuchen bei "+stageLabel(currentCmdGuess())+".");return;}
        byte[] f;try{f=state.retry();}catch(Exception e){fail("Retry: "+e.getMessage());return;}
        int attempt=state.retries()+1;listener.onIapStatus("Keine ACK · Wiederholung "+attempt+"/5");
        if(!ble.send(f,()->armTimeout(f[5]&255)))fail("IAP Retry konnte nicht gesendet werden.");
    }

    private int currentCmdGuess(){int st=state==null?-1:state.stage();return st==0?7:st==1?8:st==2?9:10;}

    void onFrame(NinebotProtocol.Frame f){
        if(!active||state==null)return;
        if(f.address!=NinebotProtocol.ESC||f.dst!=NinebotProtocol.PHONE||f.type!=NinebotProtocol.IAP_ACK)return;
        main.removeCallbacks(timeout);int status=f.command;
        if(status!=0){fail("IAP Fehler "+status+": "+statusText(status));return;}
        try{if(!state.ack(status)){fail("IAP ACK wurde abgelehnt.");return;}}catch(Exception e){fail("Unerwartete IAP ACK: "+e.getMessage());return;}
        updateProgress();sendNewIapFrame();
    }

    void onTransportError(String message){if(active)fail("BLE-Transport: "+message);}

    void onDisconnected(){
        if(!active)return;
        main.removeCallbacks(timeout);
        if(awaitingReboot){listener.onIapStatus("Neustart erkannt · verbinde erneut zur Kontrolle …");main.removeCallbacks(verifyReconnect);main.postDelayed(ble::reconnectLast,1400);}
        else fail("BLE-Verbindung während des IAP abgebrochen. Kein RESET durch die App gesendet.");
    }

    void onReady(){
        if(!active||!awaitingReboot)return;
        main.removeCallbacks(verifyReconnect);long elapsed=SystemClock.elapsedRealtime()-startedAt;active=false;awaitingReboot=false;
        listener.onIapProgress(100,"Neustart + NinebotCrypto-Anmeldung bestätigt");listener.onIapDone(imageName,elapsed);
    }

    private void forceReconnectForVerification(){
        if(!active||!awaitingReboot)return;listener.onIapStatus("Prüfe Neustart durch Neuverbindung …");ble.reconnectLast();
    }

    private void updateProgress(){
        int done=state.bytesAcknowledged(),total=state.imageBytes();int p=Math.min(99,(int)((done*100L)/total));long dt=Math.max(1,SystemClock.elapsedRealtime()-startedAt);double kib=(done*1000.0/dt)/1024.0;
        String detail=String.format(Locale.ROOT,"%d/%d B · Block %d/%d · %.1f KiB/s",done,total,Math.min(state.blocksTotal(),state.blockIndex()),state.blocksTotal(),kib);
        if(state.readyForReset())detail="Prüfung PASS · "+detail;listener.onIapProgress(p,detail);
    }

    private void fail(String m){main.removeCallbacks(timeout);main.removeCallbacks(verifyReconnect);active=false;awaitingReboot=false;listener.onIapError(m);}
    private static String stageLabel(int cmd){if(cmd==7)return"IAP BEGIN / Staging löschen";if(cmd==8)return"FLASH schreiben";if(cmd==9)return"IAP Abschlussprüfung";if(cmd==10)return"RESET";return"IAP";}
    private static String statusText(int s){
        switch(s){case 1:return"Schreiblänge außerhalb des erlaubten Bereichs";case 2:return"Flash-Löschen fehlgeschlagen";case 3:return"Flash-Schreiben fehlgeschlagen";case 4:return"Fahrzeug/DRV ist nicht im gesperrten Zustand";case 5:return"Blockindex/Sequenz stimmt nicht";case 6:return"IAP beschäftigt";case 7:return"Frameformat ungültig";case 8:return"Prüfung fehlgeschlagen";default:return"unbekannter nativer IAP-Status";}
    }
}
