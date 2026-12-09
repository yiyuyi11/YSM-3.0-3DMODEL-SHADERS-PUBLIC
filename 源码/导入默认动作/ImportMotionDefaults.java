package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationFileProto;
import com.google.gson.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;

final class ImportMotionDefaults {
    private static final String ROOT="/ysm_motion_defaults/";
    private static JsonObject read(String name) throws IOException {
        try(var in=ImportMotionDefaults.class.getResourceAsStream(ROOT+name)){
            if(in==null)throw new IOException("Missing motion resource "+name);
            return JsonParser.parseReader(new InputStreamReader(in,StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }
    private static final class Library {
        static final JsonObject INDEX=load();
        static JsonObject load(){try{return read("index.json");}catch(IOException e){throw new UncheckedIOException(e);}}
    }
    private static double distance(JsonObject profile,Map<String,TaczRetarget.Bone> skeleton){
        double error=0;
        for(var entry:profile.getAsJsonObject("rig").entrySet()){
            var bone=skeleton.get(entry.getKey());var sample=entry.getValue().getAsJsonArray();
            if(bone==null){error+=100;continue;}
            for(int i=0;i<3;i++){
                double delta=bone.pivot().get(i)-sample.get(i).getAsDouble();
                double angle=bone.rest().get(i)-sample.get(3+i).getAsDouble();
                error+=delta*delta+20*(1-Math.cos(angle));
            }
            if(!Objects.equals(bone.parent(),sample.get(6).getAsString()))error+=2;
        }
        return error/profile.getAsJsonObject("rig").size()+Math.min(0.001,Math.abs(profile.get("boneCount").getAsInt()-skeleton.size())*0.000001);
    }
    static AnimationFileProto apply(AnimationFileProto base,HumanoidImport model,RawModelSource source,
            String path,MolangFrontend frontend) throws IOException {
        var rig=model.skeleton();
        var index=Library.INDEX;
        JsonObject chosen=null;double best=Double.POSITIVE_INFINITY;
        for(var item:index.getAsJsonArray("profiles")){
            var profile=item.getAsJsonObject();double score=distance(profile,rig);
            if(score<best){chosen=profile;best=score;}
        }
        var custom=new HashSet<String>();
        if(!HumanoidImport.isHumanoidFile(path)){
            var text=source.readText(path,"animation",true).orElseThrow();
            try{
                var hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
                if(!index.getAsJsonObject("stock").has(hash)){
                    var shipped=JsonParser.parseString(text).getAsJsonObject().getAsJsonObject("animations");
                    var baseline=chosen.has("stockFile") ? read(chosen.get("stockFile").getAsString()).getAsJsonObject("animations") : new JsonObject();
                    for(var clip:shipped.entrySet())
                        if(!clip.getValue().equals(baseline.get(clip.getKey())))custom.add(clip.getKey());
                }
            }catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
        }
        var clips=new JsonObject();
        var defaults=read("common.json");
        for(var key:chosen.getAsJsonArray("omit"))defaults.remove(key.getAsString());
        for(var delta:read(chosen.get("data").getAsString()).entrySet())defaults.add(delta.getKey(),delta.getValue());
        for(var entry:defaults.entrySet()){
            if(custom.contains(entry.getKey()))continue;
            var clip=entry.getValue().getAsJsonObject();
            var bones=clip.getAsJsonObject("bones");
            if(bones!=null)bones.keySet().removeIf(b->!rig.containsKey(b));
            clips.add(entry.getKey(),clip);
        }
        // Partial author manifests can suppress the old importers locomotion synthesis.
        // Supply its model-fitted base tracks before applying any channel-only default.
        var present=new HashSet<String>();
        for(var clip:base.animations())present.add(clip.name());
        var missing=new JsonObject();
        JsonObject generated=null;
        for(var entry:clips.entrySet()){
            if(present.contains(entry.getKey()) || entry.getValue().getAsJsonObject().has("ysm_overlay_mode"))continue;
            if(generated==null)generated=JsonParser.parseString(model.animation()).getAsJsonObject().getAsJsonObject("animations");
            var original=generated.get(entry.getKey());
            if(original!=null)missing.add(entry.getKey(),original);
        }
        if(missing.size()>0){
            var bases=new JsonObject();bases.add("animations",missing);
            var file=com.elfmcys.ysm.format.parser.pojo.animation.AnimationFile.createGson(false)
                .fromJson(bases,com.elfmcys.ysm.format.parser.pojo.animation.AnimationFile.class);
            base=AnimationOverlay.merge(base,AnimationBuilder.build(file,frontend,"motion-defaults-base"));
        }
        var wrapper=new JsonObject();wrapper.addProperty("ysm_overlay_mode","merge");wrapper.add("animations",clips);
        var parsed=AnimationOverlay.parse("import-motion-defaults",wrapper.toString(),frontend,false);
        var compiled=AnimationBuilder.build(parsed.file(),frontend,"import-motion-defaults");
        System.out.println("[YSM] motion defaults: "+chosen.get("id")+" / "+clips.size()+" clips");
        return AnimationOverlay.merge(base,compiled,parsed.merged());
    }
}
