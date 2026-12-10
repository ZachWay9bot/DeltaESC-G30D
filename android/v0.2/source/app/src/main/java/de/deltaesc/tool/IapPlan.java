package de.deltaesc.tool;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.Locale;

final class IapPlan {
    static final int MAX=0xD800;
    static final int BLOCK=128;
    static final String HALL_HASH="cf10b36f96752b109e4117a678094315a2edf4750407c2a14568c4f27eb70985";
    static final String PURE_HASH="4d269cc083ece9eaacd1909455fd51e1d84b84d5db746dca69b7c153b4d3aa68";
    static final String STARDELTA_HASH="1ca3667d36e14144c0731f27e3d7ff00bbb831c9e6a3983b64a9995a2db756cc";

    static String sha256(byte[] b)throws Exception{
        StringBuilder s=new StringBuilder();
        for(byte v:MessageDigest.getInstance("SHA-256").digest(b))s.append(String.format(Locale.ROOT,"%02x",v&255));
        return s.toString();
    }
    static int complementSum(byte[] b){int sum=0;for(byte v:b)sum+=(v&255);return ~sum;}

    static final class State {
        private final byte[] image; private final int finalizeWord;
        private int sent,step,retries; private boolean awaitingAck; private byte[] current;

        State(byte[] image,String expected)throws Exception{
            if(image==null||image.length<=0||(image.length&7)!=0)throw new IllegalArgumentException("Firmware-Länge");
            if(image.length+BLOCK>MAX)throw new IllegalArgumentException("IAP-Staging überschritten");
            if(!expected.equals(HALL_HASH)&&!expected.equals(PURE_HASH)&&!expected.equals(STARDELTA_HASH))throw new SecurityException("Unbekanntes Image");
            if(!sha256(image).equals(expected))throw new SecurityException("SHA256 mismatch");
            this.image=image.clone(); this.finalizeWord=complementSum(image);
        }
        byte[] nextNew(){
            if(awaitingAck||step>=4)throw new IllegalStateException("IAP state");
            retries=0;current=buildCurrent();if(step<3)awaitingAck=true;else step=4;return current.clone();
        }
        byte[] retry(){if(!awaitingAck||current==null)throw new IllegalStateException("kein Retry");retries++;return current.clone();}
        private byte[] buildCurrent(){
            if(step==0)return NinebotProtocol.iap(NinebotProtocol.IAP_BEGIN,0,ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(image.length).array());
            if(step==1){byte[] p=new byte[BLOCK];int n=Math.min(BLOCK,image.length-sent);System.arraycopy(image,sent,p,0,n);return NinebotProtocol.iap(NinebotProtocol.IAP_WRITE,(sent/BLOCK)&255,p);}
            if(step==2)return NinebotProtocol.iap(NinebotProtocol.IAP_FINALIZE,0,ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(finalizeWord).array());
            if(step==3)return NinebotProtocol.iap(NinebotProtocol.IAP_RESET,0,new byte[0]);
            throw new IllegalStateException();
        }
        boolean ack(int status){
            if(!awaitingAck||step>=3)throw new IllegalStateException("unerwartete ACK");
            if(status!=0){awaitingAck=false;return false;}
            awaitingAck=false;
            if(step==0)step=1;
            else if(step==1){sent=Math.min(sent+BLOCK,image.length);if(sent>=image.length)step=2;}
            else if(step==2)step=3;
            current=null;retries=0;return true;
        }
        int bytes(){return image.length;} int done(){return sent;} int blocks(){return (image.length+BLOCK-1)/BLOCK;}
        int block(){return sent/BLOCK;} int stage(){return step;} int retries(){return retries;}
        boolean awaiting(){return awaitingAck;} boolean readyReset(){return step==3&&!awaitingAck;}
    }
}
