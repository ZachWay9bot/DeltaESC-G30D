package de.deltaesc.tool;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;

public final class IapPlan {
    public static final int MAX=0xD800;
    public static final int BLOCK=128;
    public static final String HALL_HASH="cf10b36f96752b109e4117a678094315a2edf4750407c2a14568c4f27eb70985";
    public static final String PURE_HASH="4d269cc083ece9eaacd1909455fd51e1d84b84d5db746dca69b7c153b4d3aa68";
    public static final String STARDELTA_HASH="1ca3667d36e14144c0731f27e3d7ff00bbb831c9e6a3983b64a9995a2db756cc";

    private IapPlan() {}

    public static String sha256(byte[] b)throws Exception{
        StringBuilder s=new StringBuilder();
        for(byte v:MessageDigest.getInstance("SHA-256").digest(b))s.append(String.format(Locale.ROOT,"%02x",v&255));
        return s.toString();
    }

    public static int complementSum(byte[] b){
        int sum=0;for(byte v:b)sum+=(v&255);return ~sum;
    }

    public static final class State {
        private final byte[] image;
        private final int crc;
        private int sent;
        private int step;
        private int retries;
        private boolean awaitingAck;
        private byte[] current;

        public State(byte[] image,String expected)throws Exception{
            if(image==null||image.length<=0||(image.length&7)!=0)throw new IllegalArgumentException("Firmware-Länge muss >0 und 8-Byte-ausgerichtet sein");
            if(image.length+BLOCK>MAX||((image.length+BLOCK+1023)/1024)*1024>MAX)throw new IllegalArgumentException("OTA layout");
            if(!expected.equals(HALL_HASH)&&!expected.equals(PURE_HASH)&&!expected.equals(STARDELTA_HASH))throw new SecurityException("Unknown image hash");
            if(!sha256(image).equals(expected))throw new SecurityException("SHA256 mismatch");
            this.image=image.clone();this.crc=complementSum(image);
        }

        public byte[] nextNew(){
            if(awaitingAck||step>=4)throw new IllegalStateException("No new frame");
            retries=0;current=buildCurrent();
            if(step<3)awaitingAck=true;else step=4;
            return current.clone();
        }

        public byte[] retry(){
            if(!awaitingAck||current==null)throw new IllegalStateException("Nothing to retry");
            retries++;return current.clone();
        }
        public int retries(){return retries;}

        private byte[] buildCurrent(){
            if(step==0){
                byte[] p=ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(image.length).array();
                return NinebotProtocol.iap(NinebotProtocol.IAP_BEGIN,0,p);
            }
            if(step==1){
                byte[] p=new byte[BLOCK];int n=Math.min(BLOCK,image.length-sent);System.arraycopy(image,sent,p,0,n);
                return NinebotProtocol.iap(NinebotProtocol.IAP_WRITE,(sent/BLOCK)&255,p);
            }
            if(step==2){
                byte[] p=ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(crc).array();
                return NinebotProtocol.iap(NinebotProtocol.IAP_CRC,0,p);
            }
            if(step==3)return NinebotProtocol.iap(NinebotProtocol.IAP_RESET,0,new byte[0]);
            throw new IllegalStateException("complete");
        }

        public boolean ack(int status){
            if(!awaitingAck||step>=3)throw new IllegalStateException("Unexpected ACK");
            if(status!=0){awaitingAck=false;return false;}
            awaitingAck=false;
            if(step==0)step=1;
            else if(step==1){sent=Math.min(sent+BLOCK,image.length);if(sent>=image.length)step=2;}
            else if(step==2)step=3;
            current=null;retries=0;return true;
        }

        public int bytesAcknowledged(){return sent;}
        public int imageBytes(){return image.length;}
        public int blockIndex(){return sent/BLOCK;}
        public int blocksTotal(){return (image.length+BLOCK-1)/BLOCK;}
        public int stage(){return step;}
        public boolean awaitingAck(){return awaitingAck;}
        public boolean readyForReset(){return step==3&&!awaitingAck;}
        public boolean resetSent(){return step==4;}
        public int crc(){return crc;}
        public byte[] imageCopy(){return Arrays.copyOf(image,image.length);}
    }
}
