package de.deltaesc.tool;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.*;
import android.os.ParcelUuid;
import java.io.ByteArrayOutputStream;
import java.util.*;

final class BleUartClient {
    interface Listener {
        void onLog(String s); void onDevice(BluetoothDevice device,int rssi);
        void onConnection(boolean connected,String label); void onReady(boolean ready);
        void onBytes(byte[] data);
    }
    static final UUID NUS_SERVICE=UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e");
    static final UUID NUS_RX=UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e");
    static final UUID NUS_TX=UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e");
    static final UUID CCCD=UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private final Activity activity; private final Listener listener; private final Handler main=new Handler(Looper.getMainLooper());
    private final BluetoothAdapter adapter; private BluetoothLeScanner scanner; private BluetoothGatt gatt;
    private BluetoothGattCharacteristic rx,tx; private boolean scanning,nusReady,ready,txBusy;
    private final Map<String,BluetoothDevice> seen=new LinkedHashMap<>(); private final ArrayDeque<byte[]> txQueue=new ArrayDeque<>();
    private NinebotCrypto crypto; private final EncStreamParser encParser=new EncStreamParser();
    private byte[] pairSerial; private int hsStage,hsTries,badMic; private String cryptoName="";
    private Runnable flashQueueDone;
    private final ArrayDeque<byte[]> deferredRx=new ArrayDeque<>();
    private int startRetries;
    private String phase="idle";
    private final Runnable setupTimeout=()->{if(gatt!=null&&!ready)failLink("Timeout: "+phase);};
    private final Runnable writeTimeout=()->{if(txBusy)failLink("GATT write callback timeout");};

    BleUartClient(Activity a,Listener l){activity=a;listener=l;BluetoothManager bm=(BluetoothManager)a.getSystemService(Context.BLUETOOTH_SERVICE);adapter=bm!=null?bm.getAdapter():null;}
    boolean bluetoothAvailable(){return adapter!=null;} boolean bluetoothEnabled(){return adapter!=null&&adapter.isEnabled();} boolean isReady(){return ready;}
    static String[] runtimePermissions(){if(Build.VERSION.SDK_INT>=31)return new String[]{Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT};return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};}
    boolean permissionsGranted(){for(String p:runtimePermissions())if(activity.checkSelfPermission(p)!=PackageManager.PERMISSION_GRANTED)return false;return true;}

    @SuppressLint("MissingPermission") void startScan(){if(!permissionsGranted()||adapter==null||!adapter.isEnabled())return;stopScan();seen.clear();scanner=adapter.getBluetoothLeScanner();if(scanner==null)return;scanning=true;listener.onLog("BLE Scan gestartet");scanner.startScan(scanCallback);main.postDelayed(this::stopScan,12000);}
    @SuppressLint("MissingPermission") void stopScan(){if(scanning&&scanner!=null&&permissionsGranted())try{scanner.stopScan(scanCallback);}catch(Exception ignored){}scanning=false;}
    @SuppressLint("MissingPermission") void connect(BluetoothDevice d){
        stopScan();disconnect();String n=null;try{n=d.getName();}catch(SecurityException ignored){}
        cryptoName=(n==null||n.isEmpty())?"NBScooter2020":n;crypto=new NinebotCrypto(cryptoName);encParser.reset();pairSerial=null;badMic=0;hsStage=0;hsTries=0;
        listener.onLog("CONNECT "+safeName(d)+" | Crypto="+cryptoName+" | MTU 23");
        listener.onConnection(false,"Verbinde "+safeName(d));gatt=d.connectGatt(activity,false,callback,BluetoothDevice.TRANSPORT_LE);
        if(gatt==null){failLink("connectGatt returned null");return;} watchSetup("GATT CONNECT",15000);
    }
    @SuppressLint("MissingPermission") void disconnect(){
        main.removeCallbacks(handshakeRetry);main.removeCallbacks(setupTimeout);main.removeCallbacks(writeTimeout);ready=false;nusReady=false;txBusy=false;hsStage=0;txQueue.clear();deferredRx.clear();flashQueueDone=null;startRetries=0;phase="idle";listener.onReady(false);
        BluetoothGatt old=gatt;gatt=null;rx=null;tx=null;if(old!=null){try{old.disconnect();}catch(Exception ignored){}try{old.close();}catch(Exception ignored){}}
    }

    synchronized boolean write(byte[] plain){
        if(!ready||crypto==null||!NinebotProtocol.valid(plain))return false;
        if(NinebotProtocol.isEscWrite(plain)){listener.onLog("BLOCK WRITE: legacy read path");return false;}
        try{return queueEncrypted(crypto.encrypt(plain));}catch(Exception e){listener.onLog("Crypto TX Fehler: "+e.getMessage());return false;}
    }

    synchronized boolean writeFlashFrame(byte[] plain,Runnable done){
        if(!ready||crypto==null||!NinebotProtocol.valid(plain))return false;
        if(!(NinebotProtocol.isIap(plain)||NinebotProtocol.isCtlLock(plain)))return false;
        if(flashQueueDone!=null||txBusy||!txQueue.isEmpty())return false;
        try{
            byte[] enc=crypto.encrypt(plain);
            for(int off=0;off<enc.length;off+=20){
                int n=Math.min(20,enc.length-off);
                txQueue.add(Arrays.copyOfRange(enc,off,off+n));
            }
            flashQueueDone=done;
            drainQueue();
            return true;
        }catch(Exception e){
            flashQueueDone=null;
            listener.onLog("Flash TX Fehler: "+e.getMessage());
            return false;
        }
    }

    private synchronized boolean queueEncrypted(byte[] data){if(!nusReady||gatt==null||rx==null)return false;for(int off=0;off<data.length;off+=20)txQueue.add(Arrays.copyOfRange(data,off,Math.min(off+20,data.length)));drainQueue();return true;}
    @SuppressLint("MissingPermission") private synchronized void drainQueue(){
        if(txBusy||txQueue.isEmpty()||gatt==null||rx==null)return;byte[] data=txQueue.peek();txBusy=true;boolean ok;
        if(Build.VERSION.SDK_INT>=33)ok=gatt.writeCharacteristic(rx,data,BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)==android.bluetooth.BluetoothStatusCodes.SUCCESS;
        else{rx.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);rx.setValue(data);ok=gatt.writeCharacteristic(rx);}
        if(!ok){txBusy=false;if(++startRetries>12){failLink("GATT write rejected repeatedly");return;}listener.onLog("GATT write busy; retry "+startRetries);BluetoothGatt attempt=gatt;main.postDelayed(()->{if(gatt==attempt)drainQueue();},80);}
        else{txQueue.poll();startRetries=0;main.removeCallbacks(writeTimeout);main.postDelayed(writeTimeout,5000);}
    }
    private void watchSetup(String p,long ms){phase=p;listener.onLog(p);main.removeCallbacks(setupTimeout);main.postDelayed(setupTimeout,ms);}
    private void failLink(String reason){listener.onLog("FAIL "+reason);disconnect();listener.onConnection(false,"Getrennt: "+reason);}
    @SuppressLint("MissingPermission") private void discover(BluetoothGatt g,int attempt){
        if(g!=gatt)return;
        boolean ok=g.discoverServices();listener.onLog("discoverServices start="+ok+" attempt="+attempt);
        if(ok){watchSetup("GATT SERVICE DISCOVERY",10000);return;}
        if(attempt>=5){failLink("discoverServices rejected");return;}
        main.postDelayed(()->discover(g,attempt+1),400);
    }
    private void startHandshake(){watchSetup("NUS CCCD OK; HANDSHAKE 5B",45000);ready=false;listener.onReady(false);hsStage=1;hsTries=0;listener.onConnection(true,"Melde am Dashboard an (NinebotCrypto)");sendHandshake(NinebotProtocol.init());main.removeCallbacks(handshakeRetry);main.postDelayed(handshakeRetry,3000);}
    private void sendHandshake(byte[] plain){if(crypto==null)return;try{queueEncrypted(crypto.encrypt(plain));listener.onLog("Handshake TX cmd=0x"+String.format("%02X",plain[5]&255));}catch(Exception e){listener.onLog("Handshake TX Fehler: "+e.getMessage());}}
    private final Runnable handshakeRetry=new Runnable(){@Override public void run(){
        if(ready||!nusReady)return;hsTries++;if(hsTries>35){listener.onConnection(true,"NinebotCrypto Anmeldung fehlgeschlagen; neu verbinden");return;}
        if(hsStage==1){failLink("Keine verifizierte 5B-Antwort");return;}
        if(hsStage==2){sendHandshake(NinebotProtocol.setKey());main.postDelayed(this,900);}
        else if(hsStage==3&&pairSerial!=null){sendHandshake(NinebotProtocol.pair(pairSerial));main.postDelayed(this,700);}
    }};
    private void handlePlain(byte[] plain){
        NinebotProtocol.Frame f;try{f=NinebotProtocol.decode(plain);}catch(Exception e){listener.onLog("Plain frame ungültig");return;}
        if(f.address==NinebotProtocol.BLE&&f.dst==NinebotProtocol.PHONE&&f.type==0x5B&&f.payload.length>=30){
            pairSerial=Arrays.copyOfRange(f.payload,16,30);hsStage=2;hsTries=0;listener.onConnection(true,"Power-Taste am Scooter kurz drücken, um die Bluetooth-Anmeldung zu bestätigen");sendHandshake(NinebotProtocol.setKey());main.removeCallbacks(handshakeRetry);main.postDelayed(handshakeRetry,900);return;
        }
        if(f.address==NinebotProtocol.BLE&&f.dst==NinebotProtocol.PHONE&&f.type==0x5C){if(f.command==1&&pairSerial!=null){hsStage=3;hsTries=0;main.removeCallbacks(handshakeRetry);sendHandshake(NinebotProtocol.pair(pairSerial));main.postDelayed(handshakeRetry,700);}return;}
        if(f.address==NinebotProtocol.BLE&&f.dst==NinebotProtocol.PHONE&&f.type==0x5D&&f.command==1){main.removeCallbacks(handshakeRetry);hsStage=4;ready=true;phase="READY";main.removeCallbacks(setupTimeout);listener.onReady(true);listener.onConnection(true,"NinebotCrypto/MIC bestätigt • "+cryptoName);return;}
        if(ready){if(flashQueueDone!=null&&f.type==NinebotProtocol.IAP_ACK)deferredRx.add(plain);else listener.onBytes(plain);}
    }
    private void handleIncoming(byte[] chunk){for(byte[] enc:encParser.push(chunk)){try{handlePlain(crypto.decryptVerified(enc));}catch(SecurityException e){badMic++;listener.onLog("RX verworfen: "+e.getMessage()+" (#"+badMic+")");}catch(Exception e){listener.onLog("RX Crypto Fehler: "+e.getMessage());}}}
    @SuppressLint("MissingPermission") private String safeName(BluetoothDevice d){try{String n=d.getName();return(n==null||n.isEmpty())?d.getAddress():n+" ("+d.getAddress()+")";}catch(SecurityException e){return"BLE Gerät";}}

    private final ScanCallback scanCallback=new ScanCallback(){@Override public void onScanResult(int t,ScanResult r){BluetoothDevice d=r.getDevice();String key=d.getAddress();if(seen.containsKey(key))return;boolean interesting=false;String name=null;try{name=d.getName();}catch(SecurityException ignored){}if(name!=null){String low=name.toLowerCase();interesting=low.contains("miscooter")||low.contains("ninebot")||low.contains("scooter");}if(r.getScanRecord()!=null&&r.getScanRecord().getServiceUuids()!=null)for(ParcelUuid u:r.getScanRecord().getServiceUuids())if(NUS_SERVICE.equals(u.getUuid())){interesting=true;break;}if(interesting){seen.put(key,d);listener.onDevice(d,r.getRssi());}}@Override public void onScanFailed(int e){listener.onLog("BLE Scanfehler: "+e);}};
    private final BluetoothGattCallback callback=new BluetoothGattCallback(){
        @SuppressLint("MissingPermission") @Override public void onConnectionStateChange(BluetoothGatt g,int status,int state){
            main.post(()->{if(g!=gatt)return;listener.onLog("GATT state="+state+" status="+status);
                if(status!=BluetoothGatt.GATT_SUCCESS){failLink("GATT connection status="+status);return;}
                if(state==BluetoothProfile.STATE_CONNECTED){
                    listener.onConnection(true,"BLE verbunden; suche UART-Service (MTU 23)");
                    watchSetup("GATT connected; discovery queued",10000);
                    // Do not request MTU or PHY while discovering services.
                    main.postDelayed(()->discover(g,1),250);
                }else if(state==BluetoothProfile.STATE_DISCONNECTED)failLink("BLE disconnected");
            });
        }
        @SuppressLint("MissingPermission") @Override public void onServicesDiscovered(BluetoothGatt g,int status){
            main.post(()->{if(g!=gatt)return;listener.onLog("onServicesDiscovered status="+status);
                if(status!=BluetoothGatt.GATT_SUCCESS){failLink("Service discovery status="+status);return;}
                BluetoothGattService svc=g.getService(NUS_SERVICE);
                if(svc==null){failLink("Nordic UART service not found");return;}
                rx=svc.getCharacteristic(NUS_RX);tx=svc.getCharacteristic(NUS_TX);
                if(rx==null||tx==null){failLink("NUS RX/TX missing");return;}
                if((rx.getProperties()&BluetoothGattCharacteristic.PROPERTY_WRITE)==0){failLink("NUS write-with-response unsupported");return;}
                listener.onLog("NUS RX/TX found; write-with-response");
                if(!g.setCharacteristicNotification(tx,true)){failLink("setCharacteristicNotification rejected");return;}
                BluetoothGattDescriptor d=tx.getDescriptor(CCCD);
                if(d==null){failLink("CCCD missing");return;}
                boolean ok;
                if(Build.VERSION.SDK_INT>=33)ok=g.writeDescriptor(d,BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)==BluetoothStatusCodes.SUCCESS;
                else{d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);ok=g.writeDescriptor(d);}
                listener.onLog("CCCD write start="+ok);
                if(!ok){failLink("CCCD write rejected");return;}
                watchSetup("NUS CCCD write",8000);
            });
        }
        @Override public void onDescriptorWrite(BluetoothGatt g,BluetoothGattDescriptor d,int status){
            main.post(()->{if(g!=gatt||!CCCD.equals(d.getUuid()))return;
                listener.onLog("onDescriptorWrite status="+status);
                if(status!=BluetoothGatt.GATT_SUCCESS){failLink("CCCD status="+status);return;}
                nusReady=true;startHandshake();
            });
        }
        @Override public void onCharacteristicWrite(BluetoothGatt g,BluetoothGattCharacteristic c,int status){
            main.post(()->{if(g!=gatt||!NUS_RX.equals(c.getUuid())||!txBusy)return;
                main.removeCallbacks(writeTimeout);txBusy=false;
                if(status!=BluetoothGatt.GATT_SUCCESS){failLink("GATT write status="+status);return;}
                drainQueue();
                if(!txBusy&&txQueue.isEmpty()&&flashQueueDone!=null){
                    Runnable done=flashQueueDone;flashQueueDone=null;done.run();
                    while(!deferredRx.isEmpty())listener.onBytes(deferredRx.remove());
                }
            });
        }
        @Override public void onCharacteristicChanged(BluetoothGatt g,BluetoothGattCharacteristic c){
            if(NUS_TX.equals(c.getUuid())){byte[] v=c.getValue();if(v!=null){byte[] copy=v.clone();main.post(()->{if(g==gatt)handleIncoming(copy);});}}
        }
        @Override public void onCharacteristicChanged(BluetoothGatt g,BluetoothGattCharacteristic c,byte[] v){
            if(NUS_TX.equals(c.getUuid())&&v!=null){byte[] copy=v.clone();main.post(()->{if(g==gatt)handleIncoming(copy);});}
        }
    };
    private static final class EncStreamParser{
        private final ByteArrayOutputStream b=new ByteArrayOutputStream();void reset(){b.reset();}
        synchronized List<byte[]> push(byte[] c){try{b.write(c);}catch(Exception ignored){}byte[] d=b.toByteArray();List<byte[]> out=new ArrayList<>();int p=0;
            while(p+3<=d.length){if((d[p]&255)!=0x5A||(d[p+1]&255)!=0xA5){p++;continue;}int total=(d[p+2]&255)+13;if(total<13||total>280){p++;continue;}if(p+total>d.length)break;out.add(Arrays.copyOfRange(d,p,p+total));p+=total;}
            b.reset();if(p<d.length)b.write(d,p,d.length-p);return out;}
    }
}
