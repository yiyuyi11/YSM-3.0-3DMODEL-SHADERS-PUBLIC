package com.elfmcys.ysm.format.parser;
import java.nio.file.*;
import java.util.*;
import com.google.gson.*;
import it.unimi.dsi.fastutil.ints.IntArrayList;
public class VerifyWoven {
 public static void main(String[] args) throws Exception {
  var atlas=Class.forName("com.elfmcys.ysm.format.parser.SpecularAtlas");
  var texel=atlas.getDeclaredMethod("texel",byte.class);
  int color=(int)texel.invoke(null,(byte)10);
  if((color>>>16&255)!=81 || WovenTags.sheer(color)!=(int)texel.invoke(null,(byte)1))throw new AssertionError();
  Class.forName("com.elfmcys.ysm.format.parser.HumanoidImport$Layout",false,atlas.getClassLoader()).getDeclaredMethods();
  var root=Path.of("payload");int count=0;
  for(var path:Files.walk(root).filter(Files::isRegularFile).toList()){
   var json=JsonParser.parseString(Files.readString(path)).getAsJsonObject();
   var source=new HumanoidSource();
   HumanoidMapping.applyOverride(source,java.nio.ByteBuffer.wrap(Files.readAllBytes(path)));
   var tags=source.wovenMaterials;
   if(!(tags instanceof WovenTags))throw new AssertionError(path);
   var vs=new IntArrayList(new int[]{0,1,2});
   if(json.has("woven_materials")){
    for(var name:json.getAsJsonArray("woven_materials"))
     if(WovenTags.mark((byte)1,tags,name.getAsString(),vs,vs,0)!=10)throw new AssertionError(path);
   }else {
    int start=json.getAsJsonArray("woven_vertex_ranges").get(0).getAsJsonArray().get(0).getAsInt();
    var sourceIndices=new IntArrayList(new int[]{start,start,start});
    if(WovenTags.mark((byte)1,tags,"",sourceIndices,vs,0)!=10)throw new AssertionError(path);
   }
   if(WovenTags.mark((byte)6,tags,"Cloth1",vs,vs,0)!=6)throw new AssertionError(path);
   count++;
  }if(count!=92)throw new AssertionError(count);
  System.out.println("92 model configs passed importer and tag checks; palette and sheer classification OK");
 }
}
