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

/** NinebotCrypto over Nordic-UART. Compatibility handshake first; FAST transport only after 5D auth. */
final class BleUartClient {
    interface Listener {
        void onLog(String s);
        void onDevice(BluetoothDevice device,int rssi);
        void onConnection(boolean connected,String label);
        void onReady(boolean ready);
        void onFrame(NinebotProtocol.Frame frame);
        void onTransport(String label,int mtu,boolean noResponseFallback);
        void onTransportError(String message);
    }

    static final UUID NUS_SERVICE=UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e");
    static final UUID NUS_RX=UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e");
    static final UUID NUS_TX=UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e");
    static final UUID CCCD=UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private final Activity activity;private final Listener listener;private final Handler main=new Handler(Looper.getMainLooper());
    private final BluetoothAdapter adapter;private BluetoothLeScanner scanner;private BluetoothGatt gatt;private BluetoothDevice lastDevice;
    private BluetoothGattCharacteristic rx,tx;private boolean scanning,nusReady,ready,servicesStarted,fastEnabled;
    private final Map<String,BluetoothDevice> seen=new LinkedHashMap<>();
    private final Map<String,String> seenNames=new HashMap<>();
    private NinebotCrypto crypto;private final EncStreamParser encParser=new EncStreamParser();
    private byte[] pairSerial;private int hsStage,hsTries,badMic;private String cryptoName="";
    private int mtu=23,maxAtt=20;private boolean noResponseSupported;private boolean connected;

    private static final class LogicalTx {
        final byte[] data;final Runnable done;int offset;int pendingLen;boolean pendingDefault;int startRetries;
        LogicalTx(byte[] data,Runnable done){this.data=data;this.done=done;}
    }
    private final ArrayDeque<LogicalTx> txQueue=new ArrayDeque<>();private LogicalTx currentTx;
    private final Runnable noRespDrain=this::drainQueue;

    BleUartClient(Activity a,Listener l){
        activity=a;listener=l;BluetoothManager bm=(BluetoothManager)a.getSystemService(Context.BLUETOOTH_SERVICE);adapter=bm!=null?bm.getAdapter():null;
    }
    boolean bluetoothAvailable(){return adapter!=null;}
    boolean bluetoothEnabled(){return adapter!=null&&adapter.isEnabled();}
    boolean isReady(){return ready;}
    boolean isConnected(){return connected;}
    int mtu(){return mtu;}
    int maxAttPayload(){return maxAtt;}
    BluetoothDevice lastDevice(){return lastDevice;}

    static String[] runtimePermissions(){
        if(Build.VERSION.SDK_INT>=31)return new String[]{Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT};
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }
    boolean permissionsGranted(){for(String p:runtimePermissions())if(activity.checkSelfPermission(p)!=PackageManager.PERMISSION_GRANTED)return false;return true;}

    @SuppressLint("MissingPermission") void startScan(){
        if(!permissionsGranted()||adapter==null||!adapter.isEnabled())return;stopScan();seen.clear();seenNames.clear();scanner=adapter.getBluetoothLeScanner();if(scanner==null)return;
        scanning=true;listener.onLog("BLE Scan gestartet");scanner.startScan(scanCallback);main.postDelayed(this::stopScan,12000);
    }
    @SuppressLint("MissingPermission") void stopScan(){if(scanning&&scanner!=null&&permissionsGranted())try{scanner.stopScan(scanCallback);}catch(Exception ignored){}scanning=false;}

    @SuppressLint("MissingPermission") void connect(BluetoothDevice d){
        stopScan();closeGatt();lastDevice=d;
        String n=seenNames.get(d.getAddress());
        if(n==null||n.trim().isEmpty())try{n=d.getName();}catch(SecurityException ignored){}
        cryptoName=(n==null||n.trim().isEmpty())?"NBScooter2088":n.trim();
        resetProtocol();
        listener.onLog("Crypto-Name: "+cryptoName);
        listener.onConnection(false,"Verbinde "+safeName(d));
        gatt=d.connectGatt(activity,false,callback,BluetoothDevice.TRANSPORT_LE);
    }
    @SuppressLint("MissingPermission") void reconnectLast(){if(lastDevice!=null)connect(lastDevice);}
    @SuppressLint("MissingPermission") void disconnect(){closeGatt();listener.onConnection(false,"Getrennt");}

    @SuppressLint("MissingPermission") private void closeGatt(){
        main.removeCallbacks(handshakeRetry);main.removeCallbacks(noRespDrain);
        ready=false;nusReady=false;connected=false;servicesStarted=false;fastEnabled=false;clearTx();listener.onReady(false);
        if(gatt!=null){try{gatt.disconnect();}catch(Exception ignored){}try{gatt.close();}catch(Exception ignored){}}
        gatt=null;rx=null;tx=null;
    }
    private void resetProtocol(){
        main.removeCallbacks(handshakeRetry);crypto=new NinebotCrypto(cryptoName);encParser.reset();pairSerial=null;badMic=0;hsStage=0;hsTries=0;
        ready=false;nusReady=false;servicesStarted=false;fastEnabled=false;mtu=23;maxAtt=20;noResponseSupported=false;clearTx();
    }
    private synchronized void clearTx(){txQueue.clear();currentTx=null;}

    synchronized boolean send(byte[] plain,Runnable onSent){
        if(!ready||crypto==null||!NinebotProtocol.valid(plain))return false;
        int cmd=plain[5]&255;
        boolean allowed=cmd==NinebotProtocol.READ||NinebotProtocol.isIap(plain)||NinebotProtocol.isCtlLock(plain);
        if(!allowed){listener.onLog("BLOCK TX cmd=0x"+String.format(Locale.ROOT,"%02X",cmd));return false;}
        try{return queueEncrypted(crypto.encrypt(plain),onSent);}catch(Exception e){listener.onTransportError("Crypto TX: "+e.getMessage());return false;}
    }

    private synchronized boolean queueEncrypted(byte[] data,Runnable done){
        if(!nusReady||gatt==null||rx==null)return false;txQueue.add(new LogicalTx(Arrays.copyOf(data,data.length),done));drainQueue();return true;
    }

    @SuppressLint("MissingPermission") private synchronized void drainQueue(){
        if(gatt==null||rx==null||!nusReady)return;
        if(currentTx==null){currentTx=txQueue.poll();if(currentTx==null)return;}
        if(currentTx.pendingDefault)return;
        if(currentTx.offset>=currentTx.data.length){
            Runnable done=currentTx.done;currentTx=null;if(done!=null)main.post(done);main.post(this::drainQueue);return;
        }

        // Compatibility mode for 5B/5C/5D: exactly the old write path, one WRITE_TYPE_DEFAULT request.
        if(!fastEnabled){
            byte[] whole=Arrays.copyOfRange(currentTx.data,currentTx.offset,currentTx.data.length);
            boolean ok;
            if(Build.VERSION.SDK_INT>=33)ok=gatt.writeCharacteristic(rx,whole,BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)==BluetoothStatusCodes.SUCCESS;
            else{rx.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);rx.setValue(whole);ok=gatt.writeCharacteristic(rx);}
            if(!ok){
                if(++currentTx.startRetries>20){String m="BLE handshake write failed";clearTx();listener.onTransportError(m);return;}
                main.postDelayed(this::drainQueue,40);return;
            }
            currentTx.startRetries=0;currentTx.pendingDefault=true;currentTx.pendingLen=whole.length;return;
        }

        int n=Math.min(maxAtt,currentTx.data.length-currentTx.offset);
        byte[] part=Arrays.copyOfRange(currentTx.data,currentTx.offset,currentTx.offset+n);
        boolean fragmented=currentTx.data.length>maxAtt;
        boolean useNoResp=fragmented&&noResponseSupported;
        boolean ok;
        if(Build.VERSION.SDK_INT>=33){
            int wt=useNoResp?BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE:BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
            ok=gatt.writeCharacteristic(rx,part,wt)==BluetoothStatusCodes.SUCCESS;
        }else{
            rx.setWriteType(useNoResp?BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE:BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            rx.setValue(part);ok=gatt.writeCharacteristic(rx);
        }
        if(!ok){
            if(++currentTx.startRetries>40){String m="BLE write busy/failed";clearTx();listener.onTransportError(m);return;}
            main.postDelayed(this::drainQueue,10);return;
        }
        currentTx.startRetries=0;
        if(useNoResp){currentTx.offset+=n;main.postDelayed(noRespDrain,7);}
        else{currentTx.pendingDefault=true;currentTx.pendingLen=n;}
    }

    private void startHandshake(){
        ready=false;fastEnabled=false;listener.onReady(false);hsStage=1;hsTries=0;
        listener.onConnection(true,"Melde am Dashboard an (Kompatibilitätsmodus)");
        sendHandshake(NinebotProtocol.init());
        main.removeCallbacks(handshakeRetry);main.postDelayed(handshakeRetry,3000);
    }
    private void sendHandshake(byte[] plain){
        if(crypto==null)return;
        try{queueEncrypted(crypto.encrypt(plain),null);listener.onLog("Handshake TX 0x"+String.format(Locale.ROOT,"%02X",plain[5]&255));}
        catch(Exception e){listener.onTransportError("Handshake TX: "+e.getMessage());}
    }
    private final Runnable handshakeRetry=new Runnable(){@Override public void run(){
        if(ready||!nusReady)return;hsTries++;
        if(hsTries>35){listener.onConnection(true,"NinebotCrypto Anmeldung fehlgeschlagen; neu verbinden");return;}
        if(hsStage==1){listener.onConnection(true,"Keine 5B-Antwort; neu verbinden empfohlen");return;}
        if(hsStage==2){sendHandshake(NinebotProtocol.setKey());main.postDelayed(this,900);}
        else if(hsStage==3&&pairSerial!=null){sendHandshake(NinebotProtocol.pair(pairSerial));main.postDelayed(this,700);}
    }};

    private void enableFastAfterAuth(){
        fastEnabled=true;
        if(gatt!=null){
            try{gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);}catch(Exception ignored){}
            if(Build.VERSION.SDK_INT>=26)try{
                gatt.setPreferredPhy(BluetoothDevice.PHY_LE_2M_MASK|BluetoothDevice.PHY_LE_1M_MASK,
                        BluetoothDevice.PHY_LE_2M_MASK|BluetoothDevice.PHY_LE_1M_MASK,
                        BluetoothDevice.PHY_OPTION_NO_PREFERRED);
            }catch(Exception ignored){}
            if(mtu<144)try{gatt.requestMtu(247);}catch(Exception ignored){}
        }
        listener.onTransport(maxAtt>=141?"FAST · 1 GATT write / IAP-Block":
                (noResponseSupported?"FAST-FALLBACK · fragmentiert ohne ATT-Antwort":"SAFE-FALLBACK · fragmentiert mit ATT-Antwort"),
                mtu,noResponseSupported);
    }

    private void handlePlain(byte[] plain){
        NinebotProtocol.Frame f;try{f=NinebotProtocol.decode(plain);}catch(Exception e){listener.onLog("Plain frame ungültig");return;}
        if(f.address==NinebotProtocol.BLE&&f.dst==NinebotProtocol.PHONE&&f.type==0x5B&&f.payload.length>=30){
            pairSerial=Arrays.copyOfRange(f.payload,16,30);hsStage=2;hsTries=0;
            listener.onConnection(true,"Power-Taste am Scooter kurz drücken, um die Bluetooth-Anmeldung zu bestätigen");
            sendHandshake(NinebotProtocol.setKey());main.removeCallbacks(handshakeRetry);main.postDelayed(handshakeRetry,900);return;
        }
        if(f.address==NinebotProtocol.BLE&&f.dst==NinebotProtocol.PHONE&&f.type==0x5C){
            if(f.command==1&&pairSerial!=null){hsStage=3;hsTries=0;main.removeCallbacks(handshakeRetry);sendHandshake(NinebotProtocol.pair(pairSerial));main.postDelayed(handshakeRetry,700);}return;
        }
        if(f.address==NinebotProtocol.BLE&&f.dst==NinebotProtocol.PHONE&&f.type==0x5D&&f.command==1){
            main.removeCallbacks(handshakeRetry);hsStage=4;ready=true;listener.onReady(true);
            listener.onConnection(true,"NinebotCrypto/MIC bestätigt • "+cryptoName);
            enableFastAfterAuth();return;
        }
        if(ready)listener.onFrame(f);
    }

    private void handleIncoming(byte[] chunk){
        for(byte[] enc:encParser.push(chunk)){
            try{handlePlain(crypto.decryptVerified(enc));}
            catch(SecurityException e){
                badMic++;
                listener.onLog("RX verworfen: "+e.getMessage()+" (#"+badMic+") · Crypto="+cryptoName);
            }catch(Exception e){listener.onLog("RX Crypto: "+e.getMessage());}
        }
    }

    @SuppressLint("MissingPermission") private String safeName(BluetoothDevice d){
        try{String n=seenNames.get(d.getAddress());if(n==null||n.isEmpty())n=d.getName();return(n==null||n.isEmpty())?d.getAddress():n+" ("+d.getAddress()+")";}
        catch(SecurityException e){return"BLE Gerät";}
    }

    private final ScanCallback scanCallback=new ScanCallback(){
        @Override public void onScanResult(int t,ScanResult r){
            BluetoothDevice d=r.getDevice();String key=d.getAddress();if(seen.containsKey(key))return;
            boolean interesting=false;String name=null;
            if(r.getScanRecord()!=null)name=r.getScanRecord().getDeviceName();
            if(name==null||name.isEmpty())try{name=d.getName();}catch(SecurityException ignored){}
            if(name!=null){
                seenNames.put(key,name);String low=name.toLowerCase(Locale.ROOT);
                interesting=low.contains("miscooter")||low.contains("ninebot")||low.contains("scooter");
            }
            if(r.getScanRecord()!=null&&r.getScanRecord().getServiceUuids()!=null)
                for(ParcelUuid u:r.getScanRecord().getServiceUuids())if(NUS_SERVICE.equals(u.getUuid())){interesting=true;break;}
            if(interesting){seen.put(key,d);listener.onDevice(d,r.getRssi());}
        }
        @Override public void onScanFailed(int e){listener.onLog("BLE Scanfehler: "+e);}
    };

    private final BluetoothGattCallback callback=new BluetoothGattCallback(){
        @SuppressLint("MissingPermission") @Override public void onConnectionStateChange(BluetoothGatt g,int status,int state){
            if(state==BluetoothProfile.STATE_CONNECTED){
                connected=true;listener.onConnection(true,"BLE verbunden; suche UART-Service");
                // Same order as the earlier working 2-FW app: MTU request + immediate service discovery.
                try{g.requestMtu(247);}catch(Exception ignored){}
                servicesStarted=true;
                if(!g.discoverServices()){servicesStarted=false;listener.onTransportError("Service discovery konnte nicht gestartet werden");}
            }else if(state==BluetoothProfile.STATE_DISCONNECTED){
                connected=false;ready=false;nusReady=false;fastEnabled=false;main.removeCallbacks(handshakeRetry);main.removeCallbacks(noRespDrain);clearTx();
                listener.onReady(false);listener.onConnection(false,"Getrennt"+(status==0?"":" (status="+status+")"));
                try{g.close();}catch(Exception ignored){}if(g==gatt)gatt=null;
            }
        }
        @SuppressLint("MissingPermission") @Override public void onMtuChanged(BluetoothGatt g,int newMtu,int status){
            if(status==BluetoothGatt.GATT_SUCCESS&&newMtu>=23){mtu=newMtu;maxAtt=Math.max(20,newMtu-3);}else{mtu=23;maxAtt=20;}
            listener.onLog("ATT MTU "+mtu+" · Nutzlast "+maxAtt+" B");
            if(ready)enableFastAfterAuth();
        }
        @Override public void onPhyUpdate(BluetoothGatt g,int txPhy,int rxPhy,int status){if(status==BluetoothGatt.GATT_SUCCESS)listener.onLog("BLE PHY TX="+txPhy+" RX="+rxPhy);}
        @SuppressLint("MissingPermission") @Override public void onServicesDiscovered(BluetoothGatt g,int status){
            if(status!=BluetoothGatt.GATT_SUCCESS){listener.onTransportError("Service discovery fehlgeschlagen: "+status);return;}
            BluetoothGattService s=g.getService(NUS_SERVICE);if(s==null){listener.onTransportError("Nordic UART Service nicht gefunden");return;}
            rx=s.getCharacteristic(NUS_RX);tx=s.getCharacteristic(NUS_TX);if(rx==null||tx==null){listener.onTransportError("NUS RX/TX fehlt");return;}
            noResponseSupported=(rx.getProperties()&BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)!=0;
            listener.onTransport("HANDSHAKE COMPAT",mtu,noResponseSupported);
            g.setCharacteristicNotification(tx,true);BluetoothGattDescriptor d=tx.getDescriptor(CCCD);if(d==null){listener.onTransportError("CCCD fehlt");return;}
            if(Build.VERSION.SDK_INT>=33)g.writeDescriptor(d,BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            else{d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);g.writeDescriptor(d);}
        }
        @Override public void onDescriptorWrite(BluetoothGatt g,BluetoothGattDescriptor d,int status){
            if(CCCD.equals(d.getUuid())&&status==BluetoothGatt.GATT_SUCCESS){nusReady=true;startHandshake();}
        }
        @Override public void onCharacteristicWrite(BluetoothGatt g,BluetoothGattCharacteristic c,int status){
            synchronized(BleUartClient.this){
                if(currentTx==null||!currentTx.pendingDefault)return;
                currentTx.pendingDefault=false;
                if(status!=BluetoothGatt.GATT_SUCCESS){String m="BLE write status="+status;clearTx();listener.onTransportError(m);return;}
                currentTx.offset+=currentTx.pendingLen;currentTx.pendingLen=0;drainQueue();
            }
        }
        @Override public void onCharacteristicChanged(BluetoothGatt g,BluetoothGattCharacteristic c){
            if(NUS_TX.equals(c.getUuid())){byte[] v=c.getValue();if(v!=null)handleIncoming(v.clone());}
        }
        @Override public void onCharacteristicChanged(BluetoothGatt g,BluetoothGattCharacteristic c,byte[] v){
            if(NUS_TX.equals(c.getUuid())&&v!=null)handleIncoming(v.clone());
        }
    };

    private static final class EncStreamParser {
        private final ByteArrayOutputStream b=new ByteArrayOutputStream();void reset(){b.reset();}
        synchronized List<byte[]> push(byte[] c){
            try{b.write(c);}catch(Exception ignored){}byte[] d=b.toByteArray();List<byte[]> out=new ArrayList<>();int p=0;
            while(p+3<=d.length){
                if((d[p]&255)!=0x5A||(d[p+1]&255)!=0xA5){p++;continue;}
                int total=(d[p+2]&255)+13;if(total<13||total>280){p++;continue;}
                if(p+total>d.length)break;out.add(Arrays.copyOfRange(d,p,p+total));p+=total;
            }
            b.reset();if(p<d.length)b.write(d,p,d.length-p);return out;
        }
    }
}
