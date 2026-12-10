package de.deltaesc.tool;

import android.app.*;
import android.bluetooth.BluetoothDevice;
import android.content.Intent;
import android.graphics.Color;
import android.os.*;
import android.provider.Settings;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.text.SimpleDateFormat;
import java.util.*;

public class MainActivity extends Activity implements BleUartClient.Listener,IapController.Listener {
    private static final int REQ_PERMS=100;
    private final SimpleDateFormat timeFmt=new SimpleDateFormat("HH:mm:ss.SSS",Locale.GERMANY);
    private BleUartClient ble; private IapController iap;
    private LinearLayout devicesBox; private TextView connectionText,statusText,logText;
    private Button scanBtn,hallBtn,sensorlessBtn,deltaBtn,cancelBtn; private ProgressBar progress;
    private boolean wasConnected, escReadOk;
    private final Handler ui=new Handler(Looper.getMainLooper());

    @Override protected void onCreate(Bundle b){
        super.onCreate(b);ble=new BleUartClient(this,this);iap=new IapController(ble,this);setContentView(buildUi());ensurePermissions();
    }
    @Override protected void onDestroy(){if(iap!=null&&iap.isActive())iap.cancel();if(ble!=null)ble.disconnect();super.onDestroy();}

    private View buildUi(){
        ScrollView sc=new ScrollView(this);LinearLayout root=new LinearLayout(this);root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(14),dp(14),dp(14),dp(30));root.setBackgroundColor(Color.rgb(16,18,22));sc.addView(root);
        root.addView(text("SHUD4 Triple Flash LEGACY",27,true));
        TextView sub=text("v1.1 GATT FIX · MTU 23 · 20 B Write-with-response · Buslog",13,true);sub.setTextColor(Color.rgb(130,210,255));root.addView(sub);

        root.addView(section("VERBINDUNG"));connectionText=text("Nicht verbunden",16,true);root.addView(connectionText);
        LinearLayout row=row();scanBtn=button("BLE scannen",v->startScan());row.addView(scanBtn);row.addView(button("Trennen",v->ble.disconnect()));root.addView(row);
        devicesBox=new LinearLayout(this);devicesBox.setOrientation(LinearLayout.VERTICAL);root.addView(devicesBox);

        root.addView(section("FIRMWARE"));
        hallBtn=button("1 · FLASH HALL · SHUD1 (4)",v->confirm("HALL",IapPlan.HALL_HASH,"Original SHUD1 (4)"));root.addView(hallBtn,full());
        sensorlessBtn=button("2 · FLASH SENSORLESS · G30SL PURE",v->confirm("SENSORLESS",IapPlan.PURE_HASH,"G30SL PURE Sensorless-only"));root.addView(sensorlessBtn,full());
        deltaBtn=button("3 · FLASH STAR/DELTA · PB9 30/28",v->confirm("STARDELTA",IapPlan.STARDELTA_HASH,"SHUD1 (4) PB9 STAR/DELTA 30/28"));root.addView(deltaBtn,full());
        hallBtn.setEnabled(false);sensorlessBtn.setEnabled(false);deltaBtn.setEnabled(false);

        progress=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);progress.setMax(100);root.addView(progress,full());
        statusText=mono("Bereit.");root.addView(statusText);
        cancelBtn=button("Flash abbrechen",v->iap.cancel());cancelBtn.setEnabled(false);root.addView(cancelBtn,full());

        TextView warn=text("Rad frei · Gas/Bremse loslassen · stabile Versorgung · während WRITE/FINALIZE nicht ausschalten.",13,true);
        warn.setTextColor(Color.rgb(255,190,70));warn.setPadding(0,dp(16),0,dp(8));root.addView(warn);

        root.addView(section("BUS LOG"));logText=mono("");logText.setTextIsSelectable(true);root.addView(logText);
        return sc;
    }

    private void ensurePermissions(){
        if(!ble.bluetoothAvailable()){connectionText.setText("Bluetooth LE nicht verfügbar");return;}
        if(!ble.permissionsGranted())requestPermissions(BleUartClient.runtimePermissions(),REQ_PERMS);
        if(!ble.bluetoothEnabled()){connectionText.setText("Bluetooth ist aus");startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));}
    }
    private void startScan(){ensurePermissions();if(!ble.permissionsGranted()||!ble.bluetoothEnabled())return;devicesBox.removeAllViews();ble.startScan();connectionText.setText("Suche NBScooter/MIScooter/Ninebot/NUS …");}

    private byte[] asset(String n)throws IOException{
        try(InputStream in=getAssets().open(n+".bin.enc");ByteArrayOutputStream o=new ByteArrayOutputStream()){
            byte[] b=new byte[4096];int r;while((r=in.read(b))!=-1)o.write(b,0,r);return o.toByteArray();
        }
    }
    private void confirm(String asset,String hash,String label){
        if(!ble.isReady()||!escReadOk||iap.isActive())return;
        new AlertDialog.Builder(this).setTitle(label)
            .setMessage("Über den bewährten Legacy-IAP flashen?\n\nRad frei, Gas/Bremse loslassen, Versorgung stabil.")
            .setNegativeButton("Abbrechen",null)
            .setPositiveButton("FLASH",(d,w)->startFlash(asset,hash,label)).show();
    }
    private void startFlash(String asset,String hash,String label){
        try{
            byte[] fw=asset(asset);setBusy(true);appendLog("FLASH START "+label+" · "+fw.length+" B");
            iap.start(label,fw,hash);
        }catch(Exception e){setBusy(false);onIapError(e.getMessage());}
    }
    private void setBusy(boolean b){
        scanBtn.setEnabled(!b);cancelBtn.setEnabled(b);
        boolean e=!b&&ble.isReady()&&escReadOk;hallBtn.setEnabled(e);sensorlessBtn.setEnabled(e);deltaBtn.setEnabled(e);
    }

    @Override public void onReady(boolean ready){runOnUiThread(()->{
        escReadOk=false;if(!iap.isActive())setBusy(false);
        if(ready){appendLog("NinebotCrypto/MIC bereit. READ-ONLY ESC 0x1A folgt.");
            ui.postDelayed(()->{if(ble.isReady()&&!iap.isActive()){if(ble.write(NinebotProtocol.read(0x1A,2)))appendLog("TX READ ESC 0x1A");else appendLog("READ nicht gestartet");}},250);
            ui.postDelayed(()->{if(ble.isReady()&&!escReadOk&&!iap.isActive())appendLog("ESC READ timeout; Flash bleibt gesperrt.");},5000);
        }
    });}
    @Override public void onBytes(byte[] data){runOnUiThread(()->{appendLog("RX "+Hex.of(data));try{NinebotProtocol.Frame f=NinebotProtocol.decode(data);
        if(!iap.isActive()&&ble.isReady()&&f.address==NinebotProtocol.ESC&&f.dst==NinebotProtocol.PHONE&&f.type==NinebotProtocol.READ_ACK&&f.command==0x1A&&f.payload.length>=2){
            escReadOk=true;setBusy(false);statusText.setText("ESC READ PASS · Firmware "+String.format(Locale.ROOT,"0x%04X",(f.payload[0]&255)|((f.payload[1]&255)<<8)));appendLog("ESC READ PASS");
        }
        iap.onFrame(f);}catch(Exception e){appendLog("Decode: "+e.getMessage());}});}
    @Override public void onLog(String s){runOnUiThread(()->appendLog("BLE "+s));}
    @Override public void onConnection(boolean c,String label){runOnUiThread(()->{connectionText.setText(label);boolean dropped=wasConnected&&!c;if(c)wasConnected=true;else wasConnected=false;if(dropped)iap.onDisconnected();});}
    @Override public void onDevice(BluetoothDevice d,int rssi){runOnUiThread(()->{String n;try{n=d.getName();}catch(SecurityException e){n=null;}if(n==null)n="Unbenannt";Button b=button(n+"   "+rssi+" dBm\n"+d.getAddress(),v->ble.connect(d));devicesBox.addView(b,full());});}

    @Override public void onIapStatus(String s){runOnUiThread(()->{statusText.setText(s);appendLog("IAP "+s);});}
    @Override public void onIapProgress(int p,String d){runOnUiThread(()->{progress.setProgress(p);statusText.setText(p+" % · "+d);});}
    @Override public void onIapDone(String name,long ms){runOnUiThread(()->{setBusy(false);progress.setProgress(100);statusText.setText(name+" übertragen · RESET gesendet");appendLog("DONE "+name+" · "+ms+" ms");new AlertDialog.Builder(this).setTitle("Flash übertragen").setMessage(name+" wurde per IAP übertragen und RESET wurde gesendet. Scooter anschließend neu verbinden.").setPositiveButton("OK",null).show();});}
    @Override public void onIapError(String m){runOnUiThread(()->{setBusy(false);statusText.setText("ABBRUCH: "+m);appendLog("ERROR "+m);new AlertDialog.Builder(this).setTitle("Flash abgebrochen").setMessage(m).setPositiveButton("OK",null).show();});}

    private void appendLog(String s){if(logText==null)return;String old=logText.getText().toString();if(old.length()>18000)old=old.substring(old.length()-14000);logText.setText(old+timeFmt.format(new Date())+"  "+s+"\n");}
    private TextView section(String s){TextView v=text(s,13,true);v.setTextColor(Color.rgb(255,90,80));v.setPadding(0,dp(20),0,dp(6));return v;}
    private TextView text(String s,int sp,boolean bold){TextView v=new TextView(this);v.setText(s);v.setTextSize(sp);v.setTextColor(Color.WHITE);if(bold)v.setTypeface(android.graphics.Typeface.DEFAULT,android.graphics.Typeface.BOLD);return v;}
    private TextView mono(String s){TextView v=text(s,13,false);v.setTypeface(android.graphics.Typeface.MONOSPACE);v.setPadding(dp(8),dp(8),dp(8),dp(8));v.setBackgroundColor(Color.rgb(26,29,34));return v;}
    private Button button(String label,View.OnClickListener l){Button b=new Button(this);b.setText(label);b.setAllCaps(false);b.setOnClickListener(l);LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(0,LinearLayout.LayoutParams.WRAP_CONTENT,1f);p.setMargins(dp(2),dp(3),dp(2),dp(3));b.setLayoutParams(p);return b;}
    private LinearLayout row(){LinearLayout l=new LinearLayout(this);l.setOrientation(LinearLayout.HORIZONTAL);l.setGravity(Gravity.CENTER_VERTICAL);return l;}
    private LinearLayout.LayoutParams full(){return new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,LinearLayout.LayoutParams.WRAP_CONTENT);}
    private int dp(int x){return Math.round(x*getResources().getDisplayMetrics().density);}
    @Override public void onRequestPermissionsResult(int r,String[] p,int[] g){super.onRequestPermissionsResult(r,p,g);if(r==REQ_PERMS&&ble.permissionsGranted())connectionText.setText("Bereit zum Scannen");}
}
