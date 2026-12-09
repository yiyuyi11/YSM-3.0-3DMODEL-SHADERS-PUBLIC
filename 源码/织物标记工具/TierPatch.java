import org.objectweb.asm.*;import java.nio.file.*;import java.util.zip.*;
class TierPatch implements Opcodes {
 public static void main(String[] args)throws Exception {
 String n="com/ysmnpr/endfield/NprRenderer.class";
 try(var z=new ZipFile(args[0])){
 var r=new ClassReader(z.getInputStream(z.getEntry(n)));var w=new ClassWriter(r,ClassWriter.COMPUTE_MAXS);int[] hits={0};
 r.accept(new ClassVisitor(ASM9,w){public MethodVisitor visitMethod(int a,String name,String d,String sig,String[] ex){
 return new MethodVisitor(ASM9,super.visitMethod(a,name,d,sig,ex)){boolean armed;String owner,field;
 public void visitLdcInsn(Object o){if("Minimal".equals(o))armed=true;super.visitLdcInsn(o);}
 public void visitFieldInsn(int op,String o,String f,String d){if(armed&&op==GETFIELD&&f.equals("tier")){owner=o;field=f;}super.visitFieldInsn(op,o,f,d);}
 public void visitMethodInsn(int op,String o,String f,String d,boolean itf){
 if(armed&&field!=null&&d.equals("(F)V")){mv.visitInsn(POP);mv.visitVarInsn(ALOAD,1);mv.visitFieldInsn(GETFIELD,owner,field,"I");mv.visitInsn(ICONST_1);mv.visitInsn(ISUB);mv.visitInsn(I2F);armed=false;hits[0]++;}
 super.visitMethodInsn(op,o,f,d,itf);}
 };}},0);if(hits[0]!=1)throw new Error("tier setter count "+hits[0]);Files.write(Path.of("NprRenderer.class"),w.toByteArray());}
 }
}
