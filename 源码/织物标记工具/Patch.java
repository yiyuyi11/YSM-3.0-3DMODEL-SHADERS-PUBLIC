import org.objectweb.asm.*;
import java.nio.file.*;
import java.util.zip.*;
public class Patch implements Opcodes {
 static final String P="com/elfmcys/ysm/format/parser/", S=P+"HumanoidSource", H=P+"WovenTags";
 public static void main(String[] args) throws Exception {
  try(var zip=new ZipFile(args[0])) {
   for(String name:new String[]{"HumanoidSource","HumanoidMapping","HumanoidImport$Layout","SpecularAtlas"}) {
    String owner=P+name;
    var r=new ClassReader(zip.getInputStream(zip.getEntry(owner+".class")));
    var w=new ClassWriter(r,ClassWriter.COMPUTE_MAXS);
    int[] hits={0};
    r.accept(new ClassVisitor(ASM9,w){
     public void visitEnd(){
      if(name.equals("HumanoidSource")){super.visitField(0,"wovenMaterials","Ljava/util/Set;",null,null).visitEnd();hits[0]++;}
      super.visitEnd();
     }
     public MethodVisitor visitMethod(int a,String m,String desc,String sig,String[] ex){
      return new MethodVisitor(ASM9,super.visitMethod(a,m,desc,sig,ex)){
       boolean first=true;
       public void visitMethodInsn(int op,String o,String n,String d,boolean itf){
        if(m.equals("applyOverride") && first && n.equals("entrySet") && o.equals("com/google/gson/JsonObject")){
         first=false;hits[0]++;
         mv.visitInsn(DUP);mv.visitVarInsn(ALOAD,0);mv.visitInsn(SWAP);
         mv.visitMethodInsn(INVOKESTATIC,H,"read","(Lcom/google/gson/JsonObject;)Ljava/util/Set;",false);
         mv.visitFieldInsn(PUTFIELD,S,"wovenMaterials","Ljava/util/Set;");
        }
        if(m.equals("classifySurfaces") && o.endsWith("/ByteArrayList") && n.equals("add") && d.equals("(B)Z")){
         hits[0]++;mv.visitVarInsn(ALOAD,0);mv.visitFieldInsn(GETFIELD,owner,"source","L"+S+";");
         mv.visitFieldInsn(GETFIELD,S,"wovenMaterials","Ljava/util/Set;");mv.visitVarInsn(ALOAD,19);
         mv.visitVarInsn(ALOAD,3);mv.visitVarInsn(ALOAD,1);
         mv.visitFieldInsn(GETFIELD,P+"HumanoidImport","triangles","Lit/unimi/dsi/fastutil/ints/IntArrayList;");
         mv.visitVarInsn(ILOAD,13);
         mv.visitMethodInsn(INVOKESTATIC,H,"mark","(BLjava/util/Set;Ljava/lang/String;Lit/unimi/dsi/fastutil/ints/IntArrayList;Lit/unimi/dsi/fastutil/ints/IntArrayList;I)B",false);
        }
        super.visitMethodInsn(op,o,n,d,itf);
       }
       public void visitVarInsn(int op,int v){
        if(m.equals("sheerCounts") && op==ISTORE && v==10){
         hits[0]++;mv.visitMethodInsn(INVOKESTATIC,H,"sheer","(I)I",false);
        }
        super.visitVarInsn(op,v);
       }
       public void visitFieldInsn(int op,String o,String n,String d){
        if(m.equals("<clinit>") && op==PUTSTATIC && n.equals("TEXELS")){
         hits[0]++;mv.visitMethodInsn(INVOKESTATIC,H,"colors","([I)[I",false);
        }super.visitFieldInsn(op,o,n,d);
       }
      };
     }
    },0);
    if(hits[0]!=(name.equals("SpecularAtlas")?2:1))throw new Error(name+" unexpected sites "+hits[0]);
    Path out=Path.of("classes",owner+".class");Files.createDirectories(out.getParent());Files.write(out,w.toByteArray());
   }
  }
 }
}
