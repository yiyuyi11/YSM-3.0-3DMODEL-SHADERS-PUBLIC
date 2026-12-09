import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import java.nio.file.*;
import java.util.jar.*;
class DefaultHook implements Opcodes {
 public static void main(String[] args)throws Exception{
  String owner="com/elfmcys/ysm/format/parser/RawModelAssembler", pkg=owner.substring(0,owner.lastIndexOf('/')+1);
  String anim="Lcom/elfmcys/ysm/proto/mixel/asset/model/data/AnimationFileProto;", humanoid="L"+pkg+"HumanoidImport;", source="L"+pkg+"RawModelSource;",frontend="Lcom/elfmcys/ysm/expression/frontend/MolangFrontend;";
  ClassNode c=new ClassNode();try(var jar=new JarFile("original-runtime.jar")){new ClassReader(jar.getInputStream(jar.getJarEntry(owner+".class"))).accept(c,0);}
  int hooks=0;
  for(var m:c.methods)for(var ins:m.instructions.toArray())if(ins instanceof MethodInsnNode call && call.owner.equals(owner)&&call.name.equals("earlierClips")){
   int model=m.maxLocals++, path=m.maxLocals++;
   InsnList a=new InsnList();a.add(new VarInsnNode(ASTORE,model));a.add(new VarInsnNode(ASTORE,path));a.add(new VarInsnNode(ALOAD,path));a.add(new VarInsnNode(ALOAD,model));m.instructions.insertBefore(call,a);
   a=new InsnList();a.add(new VarInsnNode(ALOAD,0));a.add(new VarInsnNode(ALOAD,model));a.add(new LdcInsnNode("model"));a.add(new MethodInsnNode(INVOKEVIRTUAL,owner,"humanoid","(Ljava/lang/String;Ljava/lang/String;)"+humanoid,false));
   a.add(new VarInsnNode(ALOAD,0));a.add(new FieldInsnNode(GETFIELD,owner,"source",source));a.add(new VarInsnNode(ALOAD,path));a.add(new VarInsnNode(ALOAD,0));a.add(new FieldInsnNode(GETFIELD,owner,"frontend",frontend));
   a.add(new MethodInsnNode(INVOKESTATIC,pkg+"ImportMotionDefaults","apply","("+anim+humanoid+source+"Ljava/lang/String;"+frontend+")"+anim,false));m.instructions.insert(call,a);hooks++;
  }
  if(hooks!=1)throw new Exception("unexpected hook count "+hooks);
  var w=new ClassWriter(ClassWriter.COMPUTE_MAXS);c.accept(w);Files.write(Path.of("auto-motion/classes/"+owner+".class"),w.toByteArray());
 }
}
