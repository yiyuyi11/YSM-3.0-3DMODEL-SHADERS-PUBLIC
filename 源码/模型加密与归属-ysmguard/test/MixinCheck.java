import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Static check of every mixin in the built jar against the production classes it targets, so nothing has to be
 * launched: target classes exist; each injector's target selector matches exactly one method; INVOKE targets occur in
 * that method; handler descriptors and static modifiers follow Mixin 0.8.5's rules (callback info for @Inject; receiver,
 * call arguments and an optional prefix of the target's arguments for @Redirect; {@code (T)T} for an argsOnly
 * @ModifyVariable at HEAD, whose type must pick exactly one target argument); @Shadow members and @Accessor fields
 * exist with the same descriptor. Every mixin listed in the config must exist and every class of the mixin package must
 * be listed.
 *
 * <p>Usage: {@code MixinCheck <built mod jar> <target class path (jars, ':'-separated, first match wins)>}
 */
public class MixinCheck {
    private static final String MIXIN = "Lorg/spongepowered/asm/mixin/Mixin;";
    private static final String SHADOW = "Lorg/spongepowered/asm/mixin/Shadow;";
    private static final String FINAL = "Lorg/spongepowered/asm/mixin/Final;";
    private static final String ACCESSOR = "Lorg/spongepowered/asm/mixin/gen/Accessor;";
    private static final String INJECT = "Lorg/spongepowered/asm/mixin/injection/Inject;";
    private static final String REDIRECT = "Lorg/spongepowered/asm/mixin/injection/Redirect;";
    private static final String MODIFY_VARIABLE = "Lorg/spongepowered/asm/mixin/injection/ModifyVariable;";
    private static final String COERCE = "Lorg/spongepowered/asm/mixin/injection/Coerce;";
    private static final Type CALLBACK_INFO = Type.getObjectType("org/spongepowered/asm/mixin/injection/callback/CallbackInfo");
    private static final Type CALLBACK_INFO_RETURNABLE =
        Type.getObjectType("org/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable");

    private final List<ZipFile> classPath = new ArrayList<>();
    private final Map<String, ClassNode> loaded = new HashMap<>();
    private int failures;
    private int checks;

    public static void main(String[] args) throws Exception {
        var check = new MixinCheck();
        for (var entry : args[1].split(":"))
            if (!entry.isEmpty())
                check.classPath.add(new ZipFile(entry));
        try (var mod = new ZipFile(args[0])) {
            check.run(mod);
        }
        System.out.println(check.failures == 0 ? "MIXINS OK: " + check.checks + " checks"
            : check.failures + " MIXIN FAILURES (" + check.checks + " checks)");
        System.exit(check.failures == 0 ? 0 : 1);
    }

    private void run(ZipFile mod) throws IOException {
        var manifest = new String(mod.getInputStream(mod.getEntry("META-INF/MANIFEST.MF")).readAllBytes(),
            StandardCharsets.UTF_8);
        var configName = manifest.lines().filter(line -> line.startsWith("MixinConfigs:")).findFirst()
            .map(line -> line.substring("MixinConfigs:".length()).trim()).orElseThrow();
        var config = JsonParser.parseReader(new InputStreamReader(mod.getInputStream(mod.getEntry(configName)),
            StandardCharsets.UTF_8)).getAsJsonObject();
        var pkg = config.get("package").getAsString().replace('.', '/');
        var listed = new ArrayList<String>();
        for (var side : List.of("mixins", "client", "server"))
            if (config.has(side))
                for (var name : (JsonArray)config.get(side))
                    listed.add(name.getAsString());
        var present = mod.stream().map(entry -> entry.getName())
            .filter(name -> name.startsWith(pkg + "/") && name.endsWith(".class") && !name.contains("$"))
            .map(name -> name.substring(pkg.length() + 1, name.length() - 6)).sorted().toList();
        for (var name : present)
            result(listed.contains(name), "listed in " + configName + ": " + name);
        for (var name : listed) {
            var entry = mod.getEntry(pkg + "/" + name.replace('.', '/') + ".class");
            if (!result(entry != null, "mixin class exists: " + name))
                continue;
            checkMixin(name, read(mod.getInputStream(entry).readAllBytes()));
        }
    }

    private void checkMixin(String name, ClassNode mixin) {
        var annotation = annotation(mixin.visibleAnnotations, mixin.invisibleAnnotations, MIXIN);
        if (!result(annotation != null, name + " has @Mixin"))
            return;
        var targets = new ArrayList<String>();
        for (var value : list(annotation, "value"))
            targets.add(((Type)value).getInternalName());
        for (var value : list(annotation, "targets"))
            targets.add(((String)value).replace('.', '/'));
        for (var targetName : targets) {
            var target = load(targetName);
            if (!result(target != null, name + " target class " + targetName))
                continue;
            for (var field : mixin.fields)
                if (annotation(field.visibleAnnotations, field.invisibleAnnotations, SHADOW) != null)
                    checkShadowField(name, target, field);
            for (var method : mixin.methods) {
                if (annotation(method.visibleAnnotations, method.invisibleAnnotations, SHADOW) != null)
                    checkShadowMethod(name, target, method);
                var accessor = annotation(method.visibleAnnotations, method.invisibleAnnotations, ACCESSOR);
                if (accessor != null)
                    checkAccessor(name, target, method, accessor);
                var inject = annotation(method.visibleAnnotations, method.invisibleAnnotations, INJECT);
                if (inject != null)
                    for (var selector : list(inject, "method"))
                        checkInject(name, target, method, (String)selector, list(inject, "at"));
                var redirect = annotation(method.visibleAnnotations, method.invisibleAnnotations, REDIRECT);
                if (redirect != null)
                    for (var selector : list(redirect, "method"))
                        checkRedirect(name, target, method, (String)selector, (AnnotationNode)value(redirect, "at"));
                var modify = annotation(method.visibleAnnotations, method.invisibleAnnotations, MODIFY_VARIABLE);
                if (modify != null)
                    for (var selector : list(modify, "method"))
                        checkModifyVariable(name, target, method, (String)selector, modify);
            }
        }
    }

    private void checkShadowField(String mixin, ClassNode target, FieldNode field) {
        var found = target.fields.stream().filter(f -> f.name.equals(field.name) && f.desc.equals(field.desc))
            .findFirst().orElse(null);
        var what = mixin + " @Shadow field " + target.name + "." + field.name + ":" + field.desc;
        if (!result(found != null, what))
            return;
        result(isStatic(found.access) == isStatic(field.access), what + " static modifier");
        if (annotation(field.visibleAnnotations, field.invisibleAnnotations, FINAL) != null)
            result((found.access & Opcodes.ACC_FINAL) != 0, what + " is final");
    }

    private void checkShadowMethod(String mixin, ClassNode target, MethodNode method) {
        var found = find(target, method.name, method.desc);
        var what = mixin + " @Shadow method " + target.name + "." + method.name + method.desc;
        if (result(found.size() == 1, what))
            result(isStatic(found.get(0).access) == isStatic(method.access), what + " static modifier");
    }

    /** The supported form: an argument of the target picked by its type, at HEAD (argsOnly, no ordinal/index/name). */
    private void checkModifyVariable(String mixin, ClassNode target, MethodNode handler, String selector,
        AnnotationNode modify) {
        var targets = select(target, selector);
        var what = mixin + " @ModifyVariable " + target.name + "." + selector;
        if (!result(targets.size() == 1, what + " matches exactly one method (found " + targets.size() + ")"))
            return;
        var method = targets.get(0);
        var at = (AnnotationNode)value(modify, "at");
        checkAt(mixin, target, method, at);
        var args = Type.getArgumentTypes(handler.desc);
        var type = Type.getReturnType(handler.desc);
        var form = Boolean.TRUE.equals(value(modify, "argsOnly")) && "HEAD".equals(value(at, "value"))
            && value(modify, "ordinal") == null && value(modify, "index") == null && value(modify, "name") == null
            && args.length == 1 && args[0].equals(type) && type.getSort() == Type.OBJECT;
        if (result(form, what + " handler " + handler.name + handler.desc + " is (T)T on an argument at HEAD"))
            result(Arrays.stream(Type.getArgumentTypes(method.desc)).filter(type::equals).count() == 1,
                what + " has exactly one argument of type " + type.getClassName());
        result(isStatic(handler.access) == isStatic(method.access), what + " handler static modifier");
    }

    private void checkAccessor(String mixin, ClassNode target, MethodNode method, AnnotationNode accessor) {
        var fieldName = (String)value(accessor, "value");
        var args = Type.getArgumentTypes(method.desc);
        var returns = Type.getReturnType(method.desc);
        var desc = args.length == 0 ? returns.getDescriptor() : args.length == 1 && returns == Type.VOID_TYPE
            ? args[0].getDescriptor() : null;
        var found = target.fields.stream().filter(f -> f.name.equals(fieldName) && f.desc.equals(desc)).findFirst();
        result(found.isPresent(), mixin + " @Accessor " + target.name + "." + fieldName + ":" + desc);
    }

    private void checkInject(String mixin, ClassNode target, MethodNode handler, String selector, List<Object> ats) {
        var targets = select(target, selector);
        var what = mixin + " @Inject " + target.name + "." + selector;
        if (!result(targets.size() == 1, what + " matches exactly one method (found " + targets.size() + ")"))
            return;
        var method = targets.get(0);
        for (var at : ats)
            checkAt(mixin, target, method, (AnnotationNode)at);
        var returns = Type.getReturnType(method.desc);
        var expected = new ArrayList<>(Arrays.asList(Type.getArgumentTypes(method.desc)));
        expected.add(returns == Type.VOID_TYPE ? CALLBACK_INFO : CALLBACK_INFO_RETURNABLE);
        var actual = Arrays.asList(Type.getArgumentTypes(handler.desc));
        result(actual.equals(expected) && Type.getReturnType(handler.desc) == Type.VOID_TYPE,
            what + " handler " + handler.name + handler.desc + " expects " + Type.getMethodDescriptor(Type.VOID_TYPE,
                expected.toArray(Type[]::new)));
        result(isStatic(handler.access) == isStatic(method.access), what + " handler static modifier");
    }

    private void checkRedirect(String mixin, ClassNode target, MethodNode handler, String selector, AnnotationNode at) {
        var targets = select(target, selector);
        var what = mixin + " @Redirect " + target.name + "." + selector;
        if (!result(targets.size() == 1, what + " matches exactly one method (found " + targets.size() + ")"))
            return;
        var method = targets.get(0);
        var invoke = checkAt(mixin, target, method, at);
        if (invoke == null)
            return;
        var expected = new ArrayList<Type>();
        if (invoke.getOpcode() != Opcodes.INVOKESTATIC)
            expected.add(Type.getObjectType(invoke.owner));
        expected.addAll(Arrays.asList(Type.getArgumentTypes(invoke.desc)));
        var targetArgs = Type.getArgumentTypes(method.desc);
        var actual = Type.getArgumentTypes(handler.desc);
        var ok = Type.getReturnType(handler.desc).equals(Type.getReturnType(invoke.desc))
            && actual.length >= expected.size() && actual.length <= expected.size() + targetArgs.length;
        for (var i = 0; ok && i < actual.length; i++) {
            var want = i < expected.size() ? expected.get(i) : targetArgs[i - expected.size()];
            ok = actual[i].equals(want) || coerced(handler, i) && actual[i].getSort() == Type.OBJECT;
        }
        result(ok, what + " handler " + handler.name + handler.desc + " expects " + Type.getMethodDescriptor(
            Type.getReturnType(invoke.desc), expected.toArray(Type[]::new)) + " [+ leading target args]");
        result(isStatic(handler.access) == isStatic(method.access), what + " handler static modifier");
    }

    /** Checks one @At; returns the matched invocation for INVOKE points. */
    private MethodInsnNode checkAt(String mixin, ClassNode target, MethodNode method, AnnotationNode at) {
        var point = (String)value(at, "value");
        var where = mixin + " @At(" + point + ") in " + target.name + "." + method.name + method.desc;
        if (List.of("HEAD", "RETURN", "TAIL").contains(point)) {
            result(true, where);
            return null;
        }
        if (!result("INVOKE".equals(point), where + " is a supported injection point"))
            return null;
        var reference = (String)value(at, "target");
        var semicolon = reference.indexOf(';');
        var paren = reference.indexOf('(');
        var owner = reference.substring(1, semicolon);
        var name = reference.substring(semicolon + 1, paren);
        var desc = reference.substring(paren);
        var ordinal = value(at, "ordinal") instanceof Integer index ? index : -1;
        var calls = new ArrayList<MethodInsnNode>();
        for (var insn : method.instructions)
            if (insn instanceof MethodInsnNode call && call.owner.equals(owner) && call.name.equals(name)
                && call.desc.equals(desc))
                calls.add(call);
        var ok = ordinal < 0 ? !calls.isEmpty() : ordinal < calls.size();
        result(ok, where + " target " + reference + " found " + calls.size() + "x");
        return ok ? calls.get(Math.max(ordinal, 0)) : null;
    }

    /** Mixin target selector: {@code name} or {@code name(desc)}. */
    private static List<MethodNode> select(ClassNode target, String selector) {
        var paren = selector.indexOf('(');
        return paren < 0 ? find(target, selector, null)
            : find(target, selector.substring(0, paren), selector.substring(paren));
    }

    private static List<MethodNode> find(ClassNode target, String name, String desc) {
        return target.methods.stream().filter(m -> m.name.equals(name) && (desc == null || m.desc.equals(desc)))
            .toList();
    }

    private static boolean coerced(MethodNode handler, int parameter) {
        for (var annotations : new List<?>[] {parameterAnnotations(handler.visibleParameterAnnotations, parameter),
            parameterAnnotations(handler.invisibleParameterAnnotations, parameter)})
            if (annotations != null)
                for (var annotation : annotations)
                    if (((AnnotationNode)annotation).desc.equals(COERCE))
                        return true;
        return false;
    }

    private static List<AnnotationNode> parameterAnnotations(List<AnnotationNode>[] all, int parameter) {
        return all == null || parameter >= all.length ? null : all[parameter];
    }

    private ClassNode load(String internalName) {
        if (loaded.containsKey(internalName))
            return loaded.get(internalName);
        ClassNode node = null;
        for (var jar : classPath) {
            var entry = jar.getEntry(internalName + ".class");
            if (entry == null)
                continue;
            try (var in = jar.getInputStream(entry)) {
                node = read(in.readAllBytes());
            } catch (IOException failure) {
                throw new IllegalStateException(failure);
            }
            break;
        }
        loaded.put(internalName, node);
        return node;
    }

    private static ClassNode read(byte[] bytes) {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        return node;
    }

    private static AnnotationNode annotation(List<AnnotationNode> visible, List<AnnotationNode> invisible, String desc) {
        for (var list : List.of(visible == null ? List.<AnnotationNode>of() : visible,
            invisible == null ? List.<AnnotationNode>of() : invisible))
            for (var annotation : list)
                if (annotation.desc.equals(desc))
                    return annotation;
        return null;
    }

    private static Object value(AnnotationNode annotation, String name) {
        if (annotation.values != null)
            for (var i = 0; i + 1 < annotation.values.size(); i += 2)
                if (name.equals(annotation.values.get(i)))
                    return annotation.values.get(i + 1);
        return null;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(AnnotationNode annotation, String name) {
        var value = value(annotation, name);
        return value == null ? List.of() : value instanceof List<?> list ? (List<Object>)list : List.of(value);
    }

    private static boolean isStatic(int access) {
        return (access & Opcodes.ACC_STATIC) != 0;
    }

    private boolean result(boolean ok, String what) {
        checks++;
        System.out.println((ok ? "OK   " : "FAIL ") + what);
        if (!ok)
            failures++;
        return ok;
    }
}
