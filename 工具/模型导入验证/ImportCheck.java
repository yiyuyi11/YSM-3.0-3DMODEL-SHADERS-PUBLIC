package com.elfmcys.ysm.format.parser;
import java.nio.file.*;
import java.nio.ByteBuffer;
public class ImportCheck {
 static ByteBuffer read(Path p) throws java.io.IOException {
  if(!Files.isRegularFile(p))return null;
  byte[] data=Files.readAllBytes(p);
  return ByteBuffer.allocateDirect(data.length).put(data).flip();
 }
 public static void main(String[] args) throws Exception {
  com.elfmcys.ysm.natives.NativeRuntime.load(args[0]);
  com.elfmcys.ysm.natives.NativeRuntime.initialize(com.elfmcys.ysm.natives.NativeRuntime.JavaConfig.fromLog4j(org.apache.logging.log4j.Level.WARN));
  Path p=Path.of(args[1]);try(var m=HumanoidImport.load(p.getFileName().toString(),read(p),s->read(p.getParent().resolve(s)))){
   var mesh=m.main(); var tex=m.atlasImage(); var spec=m.specularImage();String anim=m.animation(); byte[] pack=m.nprPackage();if(mesh==null||tex==null||spec==null||anim.isEmpty()||pack==null||pack.length==0)throw new IllegalStateException();
   System.out.println("OK "+p.getFileName()+" animationChars="+anim.length()+" nprBytes="+pack.length);
  }
 }
}