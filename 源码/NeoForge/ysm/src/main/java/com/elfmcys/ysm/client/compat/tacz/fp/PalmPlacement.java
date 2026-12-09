package com.elfmcys.ysm.client.compat.tacz.fp;

import it.unimi.dsi.fastutil.objects.Object2IntMap;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** First-person only. Offsets move the arm as a whole; size changes start at the wrist. */
public final class PalmPlacement {
    private record Fit(float x, float y, float z, float scale, float rx, float ry, float rz) {}
    private static final Map<String, Fit[]> DATA = read();
    private static Map<String, Fit[]> read() {
        Map<String, Fit[]> data = new HashMap<>();
        try (var stream = PalmPlacement.class.getResourceAsStream("palm-placement.tsv")) {
            if (stream == null) return Map.of();
            var reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8));
            for (String line; (line=reader.readLine())!=null;) {
                String[] a=line.split("\t");
                data.computeIfAbsent(a[0], ignored -> new Fit[2])["Left".equals(a[1])?0:1]=
                    new Fit(Float.parseFloat(a[2]), Float.parseFloat(a[3]), Float.parseFloat(a[4]), Float.parseFloat(a[5]),
                            Float.parseFloat(a[6]), Float.parseFloat(a[7]), Float.parseFloat(a[8]));
            }
        } catch (Exception e) { throw new IllegalStateException("Invalid first-person palm calibration",e); }
        return data;
    }
    static void apply(String gun, TaczFpPose.ActiveClips active,Object2IntMap<String> bones,float[] attributes) {
        Fit[] fits=DATA.get(gun);
        if (fits==null) return;
        float weight=1;
        for(int i=0;i<active.count;i++){
            String n=active.names[i];
            if(n==null || n.contains("idle") || n.contains("walk") || n.contains("sprint") || n.equals("shoot"))continue;
            float time=active.times[i], length=active.lengths[i];
            if(time<0 || time>=length)continue;
            float t=Math.min(1f,Math.min(time,length-time)/.18f);
            weight=Math.min(weight,1f-t*t*(3-2*t)*active.fades[i]);
        }
        for(int side=0;side<2;side++){
            Fit f=fits[side]; if(f==null)continue;
            String arm=side==0?"LeftArm":"RightArm",hand=side==0?"LeftHand":"RightHand";
            if(!bones.containsKey(arm)||!bones.containsKey(hand))continue;
            int a=bones.getInt(arm)*14+3,h=bones.getInt(hand)*14+6;
            if(a<3||h<6||a+2>=attributes.length||h+2>=attributes.length)continue;
            attributes[a]+=weight*f.x; attributes[a+1]+=weight*f.y; attributes[a+2]+=weight*f.z;
            attributes[h-6]+=weight*f.rx; attributes[h-5]+=weight*f.ry; attributes[h-4]+=weight*f.rz;
            float size=1+weight*(f.scale-1);
            for(int j=0;j<3;j++)attributes[h+j]*=size;
        }
    }
}
