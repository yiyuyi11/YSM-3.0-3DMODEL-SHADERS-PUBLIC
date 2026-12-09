package com.elfmcys.ysm.format.parser;
import com.google.gson.*;
import java.util.*;
public final class WovenTags extends HashSet<String> {
    final BitSet vertices=new BitSet();
    private static final int BLUE = 81;
    static Set<String> read(JsonObject root) {
        JsonElement items=root.remove("woven_materials");
        JsonElement ranges=root.remove("woven_vertex_ranges");
        if (items==null && ranges==null) return Collections.emptySet();
        WovenTags names=new WovenTags();
        if(ranges!=null) for(JsonElement item:ranges.getAsJsonArray()){var pair=item.getAsJsonArray();names.vertices.set(pair.get(0).getAsInt(),pair.get(1).getAsInt());}
        if(items!=null) for(JsonElement item:items.getAsJsonArray()) names.add(item.getAsString());
        return names;
    }
    static byte mark(byte original, Set<?> names,String name,
        it.unimi.dsi.fastutil.ints.IntArrayList sources,it.unimi.dsi.fastutil.ints.IntArrayList triangles,int t) {
        if (names instanceof WovenTags tags && !tags.vertices.isEmpty() && (original==0 || original==1 || original==2)) {
            if(tags.vertices.get(sources.getInt(triangles.getInt(t)))
                && tags.vertices.get(sources.getInt(triangles.getInt(t+1)))
                && tags.vertices.get(sources.getInt(triangles.getInt(t+2)))) return 10;
        }
        return (original==0 || original==1) && names!=null && names.contains(name) ? (byte)10 : original;
    }
    static int[] colors(int[] original) {
        if(original.length!=10) throw new IllegalStateException("Unexpected surface palette");
        int[] result=Arrays.copyOf(original,11);
        result[10]=(original[1]&0xff00ffff)|(BLUE<<16);
        return result;
    }
    static int sheer(int rgba) {
        return ((rgba>>>16)&255)==BLUE ? ((rgba&0xff00ffff)|(11<<16)) : rgba;
    }
}
