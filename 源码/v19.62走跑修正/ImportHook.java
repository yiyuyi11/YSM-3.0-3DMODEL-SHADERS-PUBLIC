import java.nio.file.*;
import org.objectweb.asm.*;
public final class ImportHook {
    public static void main(String[] args) throws Exception {
        var reader=new ClassReader(Files.readAllBytes(Path.of(args[0])));var writer=new ClassWriter(reader,0);var hooks=new int[1];
        reader.accept(new ClassVisitor(Opcodes.ASM9,writer){
            @Override public MethodVisitor visitMethod(int a,String n,String d,String sig,String[] ex) {
                var target=super.visitMethod(a,n,d,sig,ex);
                if(!n.equals("geoModel") || !d.endsWith("GeoModelProto;"))return target;
                return new MethodVisitor(Opcodes.ASM9,target){
                    @Override public void visitInsn(int opcode) {
                        if(opcode==Opcodes.ARETURN){
                            String geo="Lcom/elfmcys/ysm/proto/mixel/asset/model/data/GeoModelProto;";
                            super.visitMethodInsn(Opcodes.INVOKESTATIC,"com/elfmcys/ysm/format/parser/GarmentSurface","apply","("+geo+")"+geo,false);hooks[0]++;
                        }
                        super.visitInsn(opcode);
                    }
                };
            }
        },0);
        if(hooks[0]!=1)throw new IllegalArgumentException("Unexpected importer layout "+hooks[0]);
        Files.write(Path.of(args[1]),writer.toByteArray());
    }
}
