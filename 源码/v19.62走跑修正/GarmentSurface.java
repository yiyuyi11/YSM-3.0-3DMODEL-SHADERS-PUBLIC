package com.elfmcys.ysm.format.parser;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoModelProto;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;

public final class GarmentSurface {
    private static final String ROOT="/ysm/garment_surface/";
    private static final Map<String, Set<String>> INDEX=loadIndex();
    private static Map<String, Set<String>> loadIndex() {
        var result=new HashMap<String, Set<String>>();
        try(var stream=GarmentSurface.class.getResourceAsStream(ROOT+"index.tsv")){
            if(stream==null) return Map.of();
            for(String line:new String(stream.readAllBytes(), StandardCharsets.US_ASCII).lines().toList()){
                String[] fields=line.split("\t");
                result.computeIfAbsent(fields[0], ignored->new HashSet<>()).add(fields[1]);
            }
            return result;
        } catch(IOException e){throw new UncheckedIOException(e);}
    }
    private static String digest(ByteBuffer data) {
        try {var md=MessageDigest.getInstance("SHA-256");md.update(data.duplicate());return HexFormat.of().formatHex(md.digest());}
        catch(NoSuchAlgorithmException e){throw new AssertionError(e);}
    }
    public static GeoModelProto apply(GeoModelProto model) throws IOException {
        ByteBuffer springs=model.springs(),mesh=model.mesh();
        if(springs==null || mesh==null)return model;
        String springKey=digest(springs);
        var matches=INDEX.get(springKey);
        if(matches==null)return model;
        String meshKey=digest(mesh);
        if(!matches.contains(meshKey))return model;
        String key=springKey+"_"+meshKey;
        try(var input=GarmentSurface.class.getResourceAsStream(ROOT+key+".pb")){
            if(input==null)throw new IOException("Missing garment surface profile "+key);
            return model.withSprings(ByteBuffer.wrap(input.readAllBytes()));
        }
    }
    private GarmentSurface(){}
}
