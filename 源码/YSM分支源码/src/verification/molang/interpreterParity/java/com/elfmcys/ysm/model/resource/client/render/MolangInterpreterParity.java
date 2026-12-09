package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.expression.aot.BooleanProgram;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.expression.aot.ExpressionArtifactStore;
import com.elfmcys.ysm.expression.aot.ExpressionEngineMetrics;
import com.elfmcys.ysm.expression.aot.FloatExpression;
import com.elfmcys.ysm.expression.aot.RenderTargetExpressionModuleFactory;
import com.elfmcys.ysm.expression.aot.UserFunctionProgram;
import com.elfmcys.ysm.expression.aot.VoidProgram;
import com.elfmcys.ysm.expression.host.AnimationExecutionState;
import com.elfmcys.ysm.expression.host.ComponentScope;
import com.elfmcys.ysm.expression.host.ControllerExecutionState;
import com.elfmcys.ysm.expression.host.ExpressionHost;
import com.elfmcys.ysm.expression.host.HostAvailability;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.expression.inventory.ModelProgramInventory;
import com.elfmcys.ysm.expression.inventory.MolangEventCatalog;
import com.elfmcys.ysm.format.parser.DefaultAnimationFilter;
import com.elfmcys.ysm.format.parser.ModelParser;
import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent;
import com.elfmcys.ysm.geckolib3.core.processor.MinecraftRuntimeInputs;
import com.elfmcys.ysm.model.catalog.content.DefaultAnimationKey;
import com.elfmcys.ysm.model.catalog.source.CatalogLocation;
import com.elfmcys.ysm.model.catalog.source.CatalogRootKind;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.model.resource.client.AnimationStore;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.model.storage.ManagedContainer;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
import com.elfmcys.ysm.util.NativeLibUtil;
import dev.semaweave.ProgramArguments;
import dev.semaweave.ProgramShape;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Interpreter/AOT parity of a converted model's Molang (player target, MAIN and FP_ARM) on the production FULL path: on
 * an empty expression cache the target starts on the interpreter over the persisted Portable Programs
 * (interpreter-first) while its artifact compiles in the background; once that is done the same target is prepared
 * again, now on the AOT artifact. Their roaming layouts must be equal, and every program location (float, boolean, void,
 * event and user function) runs on both in the same order on sampled inputs: entity tick count and partial tick,
 * animation time, controller finished flags. The entity subject is absent (no world offline), so entity queries take
 * their missing values on both sides (subject-free binding); variable writes carry over between programs and samples
 * identically on both sides. Floats must
 * agree bit for bit (NaN equal to NaN) or within 1e-6 relative; booleans, user-function results and failure presence
 * must agree exactly.
 *
 * <p>
 * Usage: MolangInterpreterParity [--samples N] <model directory | container.mxc>... (YSM_NATIVE_PATH set). Exit 0 when
 * every comparison agrees.
 */
public final class MolangInterpreterParity {
    private static final float RELATIVE = 1e-6f;

    public static void main(String[] args) throws Exception {
        NativeLibUtil.load();
        var samples = 6;
        var mismatches = 0L;
        var work = Files.createTempDirectory("ysm-molang-parity");
        try {
            var host = ExpressionHost.create(HostAvailability.none());
            for (var index = 0; index < args.length; index++) {
                if (args[index].equals("--samples")) {
                    samples = Integer.parseInt(args[++index]);
                    continue;
                }
                var container = container(Path.of(args[index]), work);
                for (var set : new ExpressionSet[] {ExpressionSet.MAIN, ExpressionSet.FP_ARM}) {
                    mismatches += compare(host, container, set, samples, work.resolve("cache-" + index + set.id()));
                }
            }
        } finally {
            try (var walk = Files.walk(work)) {
                walk.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
            }
        }
        System.out.println(mismatches == 0 ? "PARITY OK" : "PARITY FAILED: " + mismatches + " mismatches");
        System.exit(mismatches == 0 ? 0 : 1);
    }

    /** A model directory is converted as the server does (capture, then compile from the captured copy). */
    private static Path container(Path input, Path work) throws Exception {
        if (Files.isRegularFile(input))
            return input;
        var out = Files.createDirectories(work.resolve("converted-" + input.getFileName()));
        try (var vfs = new Directory(input); var captured = ModelParser.capture(vfs)) {
            return ModelParser.compile(captured.data().asVirtualFileSystem(), out, DefaultAnimationFilter.keepAll(),
                captured.originVer()).stagedContainer();
        }
    }

    private record Bound(ModelProgramInventory.SemanticLocation location, Object program) {
    }

    private static long compare(ExpressionHost host, Path container, ExpressionSet set, int samples, Path cache)
        throws Exception {
        var content = ManagedContainer.openDirect(container,
            new CatalogLocation(CatalogRootKind.MODELS, new ModelPath("parity-model")));
        try (var shared = new AtomicSharedCache(Files.createDirectories(cache))) {
            var input = new Input(content, set);
            var factory = new RenderTargetExpressionModuleFactory(new ExpressionArtifactStore(cache, shared),
                new AnimationInputStore(cache, shared), host, new ExpressionEngineMetrics());
            // no player entity exists offline, and AOT roots bound to AbstractClientPlayer reject a null subject:
            // both sides use the subject-free binding (entity queries resolve to their missing values on both)
            var binding = factory.expressionBinding(false);
            var locations = ModelProgramInventory.prepare("player", set, input.definition, input.functions,
                content.view().getMetadata().getSettings(), MolangEventCatalog.production()).locations();
            var aotBound = new ArrayList<Bound>();
            var interpretedBound = new ArrayList<Bound>();
            // the production FULL path on an empty cache: the interpreter-first store, then (its background compile
            // done) the same target again, now on the AOT artifact
            var started = System.nanoTime();
            var interpreted = input.store(factory, binding, ModelResourcePurpose.FULL, locations, interpretedBound);
            var firstStoreMs = (System.nanoTime() - started) / 1e6;
            var compiled = interpreted.compiled();
            if (!interpreted.interpreted() || compiled == null) {
                interpreted.close();
                throw new IllegalStateException("FULL on an empty cache did not start on the interpreter");
            }
            compiled.join();
            var compileMs = (System.nanoTime() - started) / 1e6;
            var swapStarted = System.nanoTime();
            try (interpreted;
                var aot = input.store(factory, binding, ModelResourcePurpose.FULL, locations, aotBound);
                var aotRuntime = new EntityExpressionRuntime();
                var interpretedRuntime = new EntityExpressionRuntime()) {
                // the swap's preparation: what a consumer's handoff off the provisional target prepares on a worker
                var swapPrepareMs = (System.nanoTime() - swapStarted) / 1e6;
                if (aot.interpreted())
                    throw new IllegalStateException("the compiled artifact was not used after the background compile");
                if (!aot.roamingFields().equals(interpreted.roamingFields()))
                    throw new IllegalStateException("roaming layouts differ: AOT " + aot.roamingFields()
                        + ", interpreter " + interpreted.roamingFields());
                System.out.printf(
                    "%s %s: interpreter-first store %.0f ms, AOT ready %.0f ms, swap prepare %.0f ms, roaming fields %s%n",
                    container.getFileName(), set.id(), firstStoreMs, compileMs, swapPrepareMs, aot.roamingFields());
                aotRuntime.replace(aot, new HarnessScope(host));
                interpretedRuntime.replace(interpreted, new HarnessScope(host));
                long compared = 0;
                long mismatches = 0;
                long failures = 0;
                var distinct = new HashSet<Integer>();
                for (var sample = 0; sample < samples; sample++) {
                    var animation = new AnimationExecutionState();
                    animation.setAnimTime(sample * 0.37f);
                    var controller = new ControllerExecutionState(false);
                    controller.setAllAnimationsFinished(sample % 3 == 2);
                    controller.setAnyAnimationFinished(sample % 2 == 1);
                    var inputs = inputs(sample);
                    for (var i = 0; i < aotBound.size(); i++) {
                        var a = run(aotRuntime, inputs, animation, controller, aotBound.get(i).program());
                        var b = run(interpretedRuntime, inputs, animation, controller, interpretedBound.get(i).program());
                        compared++;
                        if (a instanceof Throwable && b instanceof Throwable)
                            failures++;
                        if (a instanceof Float value)
                            distinct.add(Float.floatToIntBits(value));
                        if (!same(a, b)) {
                            if (mismatches < 20)
                                System.out.println("  MISMATCH " + set.id() + " sample " + sample + " "
                                    + aotBound.get(i).location() + ": aot " + describe(a) + ", interpreter "
                                    + describe(b));
                            mismatches++;
                        }
                    }
                }
                System.out.printf("%s %s: %d programs x %d samples = %d comparisons, %d mismatches, %d failing on both "
                    + "sides, %d distinct float results%n", container.getFileName(), set.id(), aotBound.size(), samples,
                    compared, mismatches, failures, distinct.size());
                return mismatches;
            }
        } finally {
            content.representation().close();
        }
    }

    private static Object run(EntityExpressionRuntime runtime, EntityExpressionRuntime.InvocationInputs inputs,
        AnimationExecutionState animation, ControllerExecutionState controller, Object program) {
        try {
            return runtime.update(inputs, evaluation -> {
                evaluation.setAnimationContext(animation);
                evaluation.setControllerContext(controller);
                try {
                    if (program instanceof FloatExpression.Program value)
                        return evaluation.evaluate(value);
                    if (program instanceof BooleanProgram value)
                        return evaluation.evaluate(value);
                    if (program instanceof VoidProgram value) {
                        evaluation.execute(value);
                        return "void";
                    }
                    return Objects.toString(evaluation.execute((UserFunctionProgram)program, ProgramArguments.empty()));
                } finally {
                    evaluation.endAnimationContext();
                    evaluation.setControllerContext(null);
                }
            });
        } catch (Throwable failure) {
            return failure;
        }
    }

    private static boolean same(Object a, Object b) {
        if (a instanceof Throwable || b instanceof Throwable)
            return a instanceof Throwable && b instanceof Throwable;
        if (a instanceof Float x && b instanceof Float y) {
            if (Float.floatToIntBits(x) == Float.floatToIntBits(y) || x.isNaN() && y.isNaN())
                return true;
            return Math.abs(x - y) <= RELATIVE * Math.max(1f, Math.max(Math.abs(x), Math.abs(y)));
        }
        return Objects.equals(a, b);
    }

    private static String describe(Object value) {
        if (value instanceof Throwable failure) {
            var root = failure;
            while (root.getCause() != null && root.getCause() != root)
                root = root.getCause();
            return failure.getClass().getSimpleName() + ": " + failure.getMessage() + " <- " + root;
        }
        return String.valueOf(value);
    }

    private static EntityExpressionRuntime.InvocationInputs inputs(int sample) {
        var event = new AnimationEvent<>(null, sample * 7, sample * 0.25f % 1f, sample * 0.25f % 1f,
            com.elfmcys.ysm.geckolib3.geo.RenderContext.levelImmutable(),
            new com.elfmcys.ysm.geckolib3.model.provider.data.EntityModelData(), null);
        return new EntityExpressionRuntime.InvocationInputs(new MinecraftRuntimeInputs<net.minecraft.world.entity.Entity>() {
            @Override
            public com.elfmcys.ysm.client.entity.AnimatableEntity<?> animatable() {
                return null;
            }

            @Override
            public AnimationEvent<?> animationEvent() {
                return event;
            }

            @Override
            public net.minecraft.util.RandomSource randomSource() {
                return null;
            }

            @Override
            public ControllerExecutionState controllerState() {
                return null;
            }

            @Override
            public AnimationExecutionState animationState() {
                return null;
            }
        });
    }

    /** No owner entity offline: no components, no providers. */
    private record HarnessScope(ExpressionHost host) implements ComponentScope {
        @Override
        public com.elfmcys.ysm.client.entity.AnimatableEntity<?> owner() {
            return null;
        }

        @Override
        public net.minecraft.world.entity.Entity subject() {
            return null;
        }

        @Override
        public void setRenderTarget(com.elfmcys.ysm.model.resource.client.ModelRenderTarget target,
            BooleanSupplier current) {
        }

        @Override
        public void evaluate(AnimationEvent<?> event, BooleanSupplier current, Runnable body) {
            body.run();
        }

        @Override
        public void tick(int previousTick, int currentTick, BooleanSupplier current) {
        }

        @Override
        public void update(float previousTime, float currentTime, float partialTicks, BooleanSupplier current) {
        }

        @Override
        public void invalidate() {
        }

        @Override
        public <T> java.util.Optional<T> exact(Class<T> type) {
            return java.util.Optional.empty();
        }

        @Override
        public dev.semaweave.ProviderInstanceTable providers(ExpressionHost host,
            dev.semaweave.compilation.BindingPlan plan) {
            return dev.semaweave.ProviderInstanceTable.create(host.registry(), plan, Map.of());
        }
    }

    /** The definition closure, merged functions and fallback split exactly as DefaultBuildStage.prepareSet builds them. */
    private static final class Input {
        private final ManagedContainer content;
        private final ExpressionSet set;
        private final ModelDataProto local;
        private final ModelDataProto definition;
        private final ModelDataProto fallbackDefinition;
        private final StringDataProto strings;
        private final StringDataProto functions;

        private Input(ManagedContainer content, ExpressionSet set) throws Exception {
            this.content = content;
            this.set = set;
            var target = content.view().requireRenderTarget("player");
            local = set.select(target.readDefinition(() -> false, content.chunks()));
            strings = content.view().getCommon().readStringData(() -> false, content.chunks());
            var builtinRoot = Path.of(Objects.requireNonNull(
                MolangInterpreterParity.class.getResource("/assets/ysm/builtin/default")).toURI());
            try (var directory = new Directory(builtinRoot)) {
                var builtin = ManagedContainer.openResidentDefault(ModelParser.parseBuiltinDefaultMemory(directory)
                    .bytes(), new CatalogLocation(CatalogRootKind.BUILTIN, new ModelPath("default")));
                try (var representation = builtin.representation()) {
                    var domain = DefaultAnimationKey.domain(target.descriptor(), set.id());
                    var fallbackTarget = builtin.view().getRenderTargets().stream()
                        .filter(c -> DefaultAnimationKey.domain(c.descriptor(), set.id()).equals(domain))
                        .findFirst().orElseThrow();
                    var fallback = new DefaultAnimationRuntime.Source(representation.containerId(),
                        fallbackTarget.id(), set, set.select(fallbackTarget.readDefinition(() -> false,
                            builtin.chunks())), builtin.view().getCommon().readStringData(() -> false,
                                builtin.chunks()));
                    var closure = local.toBuilder();
                    var fallbackOnly = ModelDataProto.newBuilder();
                    fallback.definition().animationFiles().forEach((file, value) -> {
                        closure.putAnimationFiles(fallback.prefix() + file, value);
                        fallbackOnly.putAnimationFiles(fallback.prefix() + file, value);
                    });
                    definition = closure.build();
                    fallbackDefinition = fallbackOnly.build();
                    functions = (StringDataProto)stageMethod("mergeFunctions", StringDataProto.class,
                        DefaultAnimationRuntime.Source.class).invoke(null, strings, fallback);
                }
            }
        }

        /** Prepares and initializes a store as prepareSet does; binds every location into {@code bound}. */
        private AnimationStore store(RenderTargetExpressionModuleFactory factory,
            com.elfmcys.ysm.expression.host.ExpressionBinding binding, ModelResourcePurpose purpose,
            List<ModelProgramInventory.LocatedProgram> locations, List<Bound> bound) throws Exception {
            var store = ModelRenderTargetLoader.prepareExpressions(factory, () -> false,
                content.representation().containerId(), "player", set, binding, definition, functions,
                content.view().getMetadata().getSettings(), false, purpose,
                content.view().requireRenderTarget("player").kind(),
                content.view().getMetadata().expressionOptions()).store();
            try (var preparation = store.prepare()) {
                var binder = preparation.programBinder();
                var fallback = preparation.animations(fallbackDefinition.animationFiles().keySet());
                var animations = preparation.animations(local.animationFiles().keySet());
                @SuppressWarnings("unchecked")
                var controllers = (Map<String, com.elfmcys.ysm.geckolib3.file.AnimationControllerFile>)stageMethod(
                    "controllerFiles", ModelDataProto.class, AnimationProtoMapper.ProgramBinder.class)
                    .invoke(null, local, binder);
                Set<String> localEvents = new HashSet<>();
                if (strings != null)
                    strings.userFunctions().forEach(f -> localEvents.add(f.name()));
                var programs = stageMethod("bindPrograms", AnimationStore.Preparation.class, String.class,
                    ExpressionSet.class, StringDataProto.class, Set.class)
                    .invoke(null, preparation, "player", set, functions, localEvents);
                var functionsOf = programs.getClass().getDeclaredMethod("functions");
                var eventsOf = programs.getClass().getDeclaredMethod("events");
                functionsOf.setAccessible(true);
                eventsOf.setAccessible(true);
                for (var located : locations) {
                    var location = located.location();
                    Object program = switch (location.role()) {
                        case USER_FUNCTION -> preparation.requireUserFunctionProgram(location);
                        default -> location.role().shape() == ProgramShape.F32
                            ? preparation.requireFloatProgram(location)
                            : location.role().shape() == ProgramShape.BOOLEAN
                                ? preparation.requireBooleanProgram(location)
                                : preparation.requireVoidProgram(location);
                    };
                    bound.add(new Bound(location, program));
                }
                @SuppressWarnings({"unchecked", "rawtypes"})
                Map<String, UserFunctionProgram> functionPrograms = (Map)functionsOf.invoke(programs);
                @SuppressWarnings({"unchecked", "rawtypes"})
                Map<String, List<com.elfmcys.ysm.expression.aot.EventProgram>> events = (Map)eventsOf.invoke(programs);
                preparation.initialize(animations, fallback, controllers, functionPrograms, events);
            } catch (Throwable failure) {
                store.close();
                throw failure;
            }
            return store;
        }
    }

    private static java.lang.reflect.Method stageMethod(String name, Class<?>... types) throws Exception {
        var method = Class.forName(ModelRenderTargetLoader.class.getName() + "$DefaultBuildStage")
            .getDeclaredMethod(name, types);
        method.setAccessible(true);
        return method;
    }

    private MolangInterpreterParity() {
    }
}
