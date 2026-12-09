package de.deltaesc.tool;

import android.app.*;
import android.bluetooth.BluetoothDevice;
import android.graphics.Color;
import android.os.*;
import android.widget.*;
import java.io.*;
import java.util.Locale;

public final class MainActivity extends Activity implements BleUartClient.Listener,IapController.Listener {
    private static final int REQ_PERMS=1001;
    private BleUartClient ble;private IapController iap;
    private LinearLayout devices;private TextView conn,transport,status,detail;private Button scan,hall,sensorless,stardelta,cancel;private ProgressBar progress;
    private boolean wasConnected;

    @Override public void onCreate(Bundle b){
        super.onCreate(b);ble=new BleUartClient(this,this);iap=new IapController(ble,this);buildUi();ensurePermissions();
    }

    private TextView text(String s,int sp,int color){TextView v=new TextView(this);v.setText(s);v.setTextSize(sp);v.setTextColor(color);v.setPadding(0,6,0,6);return v;}
    private void buildUi(){
        ScrollView sv=new ScrollView(this);LinearLayout root=new LinearLayout(this);root.setOrientation(LinearLayout.VERTICAL);int pad=(int)(18*getResources().getDisplayMetrics().density);root.setPadding(pad,pad,pad,pad);root.setBackgroundColor(Color.rgb(17,22,30));sv.addView(root);
        root.addView(text("SHUD4 Triple Flash",28,Color.WHITE));root.addView(text("HALL = originale SHUD1 (4)  •  SENSORLESS = G30SL PURE\nSTAR/DELTA = SHUD1 (4) PB9 30/28  •  FAST-IAP automatisch.",15,0xffcbd5e1));
        conn=text("Nicht verbunden",16,0xfff8fafc);root.addView(conn);transport=text("Transport: –",14,0xff94a3b8);root.addView(transport);
        scan=new Button(this);scan.setText("SCOOTER SUCHEN");root.addView(scan);scan.setOnClickListener(v->{devices.removeAllViews();ble.startScan();});
        devices=new LinearLayout(this);devices.setOrientation(LinearLayout.VERTICAL);root.addView(devices);
        TextView sep=text("Firmware",18,Color.WHITE);sep.setPadding(0,18,0,8);root.addView(sep);
        hall=new Button(this);hall.setText("FLASH HALL · SHUD1 (4)");root.addView(hall);hall.setEnabled(false);hall.setOnClickListener(v->confirmFlash("HALL",IapPlan.HALL_HASH,"Original SHUD1 (4) Hall"));
        sensorless=new Button(this);sensorless.setText("FLASH SENSORLESS · G30SL PURE");root.addView(sensorless);sensorless.setEnabled(false);sensorless.setOnClickListener(v->confirmFlash("SENSORLESS",IapPlan.PURE_HASH,"G30SL PURE Sensorless-only"));
        stardelta=new Button(this);stardelta.setText("FLASH STAR/DELTA · PB9 30/28");root.addView(stardelta);stardelta.setEnabled(false);stardelta.setOnClickListener(v->confirmFlash("STARDELTA",IapPlan.STARDELTA_HASH,"SHUD1 (4) PB9 STAR/DELTA 30/28"));
        progress=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);progress.setMax(100);progress.setProgress(0);root.addView(progress,new LinearLayout.LayoutParams(-1,(int)(24*getResources().getDisplayMetrics().density)));
        detail=text("0 %",14,0xffcbd5e1);root.addView(detail);status=text("Bereit.",15,0xffe2e8f0);root.addView(status);
        cancel=new Button(this);cancel.setText("FLASH ABBRECHEN");cancel.setEnabled(false);root.addView(cancel);cancel.setOnClickListener(v->iap.cancel());
        root.addView(text("Wichtig: Rad frei, Gas/Bremse loslassen. Während FLASH nicht ausschalten. Nach RESET verbindet sich die App erneut und akzeptiert den Vorgang erst nach erfolgreicher NinebotCrypto-Anmeldung als beendet.",13,0xfffbbf24));
        setContentView(sv);
    }

    private void ensurePermissions(){
        if(!ble.bluetoothAvailable()){status.setText("Dieses Gerät hat kein Bluetooth.");return;}
        if(!ble.permissionsGranted())requestPermissions(BleUartClient.runtimePermissions(),REQ_PERMS);
    }
    @Override public void onRequestPermissionsResult(int r,String[] p,int[] g){super.onRequestPermissionsResult(r,p,g);if(r==REQ_PERMS&&!ble.permissionsGranted())status.setText("Bluetooth-Berechtigung fehlt.");}

    private byte[] asset(String name)throws IOException{try(InputStream in=getAssets().open(name+".bin.enc");ByteArrayOutputStream o=new ByteArrayOutputStream()){byte[] b=new byte[4096];int n;while((n=in.read(b))!=-1)o.write(b,0,n);return o.toByteArray();}}
    private void confirmFlash(String asset,String hash,String label){
        if(iap.isActive()||!ble.isReady())return;
        new AlertDialog.Builder(this).setTitle(label).setMessage("Der ESC wird jetzt über den nativen DRV126-IAP aktualisiert.\n\n• Rad frei\n• Gas = 0\n• Bremse = 0\n• Versorgung stabil\n• App/Handy nicht beenden\n\nFortfahren?")
                .setNegativeButton("Abbrechen",null).setPositiveButton("FLASH",(d,w)->startFlash(asset,hash,label)).show();
    }
    private void startFlash(String asset,String hash,String label){
        try{byte[] img=asset(asset);setBusy(true);status.setText(label+" wird vorbereitet …");iap.start(label,img,hash);}catch(Exception e){setBusy(false);status.setText("ABBRUCH: "+e.getMessage());}
    }
    private void setBusy(boolean b){scan.setEnabled(!b);hall.setEnabled(!b&&ble.isReady());sensorless.setEnabled(!b&&ble.isReady());stardelta.setEnabled(!b&&ble.isReady());cancel.setEnabled(b);}

    @Override public void onLog(String s){runOnUiThread(()->status.setText(s));}
    @Override public void onDevice(BluetoothDevice d,int rssi){runOnUiThread(()->{Button b=new Button(this);String name="Ninebot";try{if(d.getName()!=null)name=d.getName();}catch(SecurityException ignored){}b.setText(name+"  ·  "+rssi+" dBm");b.setOnClickListener(v->{devices.removeAllViews();ble.connect(d);});devices.addView(b);});}
    @Override public void onConnection(boolean connected,String label){runOnUiThread(()->{conn.setText(label);boolean dropped=wasConnected&&!connected&&label.startsWith("Getrennt");if(connected)wasConnected=true;else if(label.startsWith("Getrennt"))wasConnected=false;if(dropped)iap.onDisconnected();});}
    @Override public void onReady(boolean ready){runOnUiThread(()->{hall.setEnabled(ready&&!iap.isActive());sensorless.setEnabled(ready&&!iap.isActive());stardelta.setEnabled(ready&&!iap.isActive());if(ready)iap.onReady();});}
    @Override public void onFrame(NinebotProtocol.Frame f){runOnUiThread(()->iap.onFrame(f));}
    @Override public void onTransport(String label,int mtu,boolean noResp){runOnUiThread(()->transport.setText("Transport: "+label+" · MTU "+mtu));}
    @Override public void onTransportError(String m){runOnUiThread(()->{status.setText("BLE: "+m);iap.onTransportError(m);});}

    @Override public void onIapStatus(String s){runOnUiThread(()->status.setText(s));}
    @Override public void onIapProgress(int p,String d){runOnUiThread(()->{progress.setProgress(p);detail.setText(p+" % · "+d);});}
    @Override public void onIapDone(String name,long ms){runOnUiThread(()->{setBusy(false);status.setText(name+" fertig · Neustart/Anmeldung bestätigt");detail.setText(String.format(Locale.ROOT,"100 %% · %.1f s",ms/1000.0));new AlertDialog.Builder(this).setTitle("FLASH FERTIG").setMessage(name+" wurde übertragen. Der Controller hat neu gestartet und die App konnte sich erneut anmelden.").setPositiveButton("OK",null).show();});}
    @Override public void onIapError(String m){runOnUiThread(()->{setBusy(false);status.setText("ABBRUCH: "+m);new AlertDialog.Builder(this).setTitle("FLASH ABGEBROCHEN").setMessage(m+"\n\nEs wurde von der App kein weiterer IAP-Schritt ausgeführt.").setPositiveButton("OK",null).show();});}

    @Override protected void onDestroy(){super.onDestroy();if(iap!=null&&iap.isActive())iap.cancel();if(ble!=null)ble.disconnect();}
}
