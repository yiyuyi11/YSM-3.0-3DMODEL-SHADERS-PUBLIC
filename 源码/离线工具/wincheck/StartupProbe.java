import com.elfmcys.ysm.AssetDirectoryPlatform;
import com.elfmcys.ysm.AssetPaths;
import com.elfmcys.ysm.model.ModelSystem;
import com.elfmcys.ysm.natives.NativeRuntime;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.TreeSet;

/**
 * YSM's model system started the way the game starts it, outside Minecraft: storage, builtin models, then a catalog
 * scan that converts and stores the local models. Two rounds: a fresh cache, then the existing one.
 * StartupProbe <native library> <ysm jar> <parent dir> <models source dir> <model>...
 */
public class StartupProbe {
    public static void main(String[] args) throws Exception {
        NativeRuntime.load(args[0]);
        NativeRuntime.initialize(NativeRuntime.JavaConfig.fromLog4j(org.apache.logging.log4j.Level.INFO));
        var jar = FileSystems.newFileSystem(Path.of(args[1]));
        Path builtin = jar.getPath("assets", "ysm", "builtin");
        // The user's game folder name, built here because Windows command lines lose CJK characters under Wine.
        Path game = Path.of(args[2]).resolve("1.20.1\u5b50\u5f39\u547c\u5578PVP\u5305by \u55b5\u7684\u51fb\u4e2d\u53cb\u519b");
        Path models = game.resolve("ysm").resolve("models");
        Files.createDirectories(models);
        for (int i = 4; i < args.length; i++) {
            Path source = Path.of(args[3]).resolve(args[i]);
            Path target = models.resolve(args[i]);
            if (Files.exists(target))
                continue;
            try (var files = Files.walk(source)) {
                for (Path file : (Iterable<Path>) files::iterator) {
                    Path copy = target.resolve(source.relativize(file).toString());
                    if (Files.isDirectory(file))
                        Files.createDirectories(copy);
                    else
                        Files.copy(file, copy);
                }
            }
        }
        var paths = AssetPaths.discover(game, game.resolve("config"), builtin, new HashMap<>(System.getenv()),
            AssetDirectoryPlatform.current(), null);
        System.out.println("paths: cache " + paths.gameCacheRoot() + ", global " + paths.globalEnabled());
        for (int round = 1; round <= 2; round++) {
            long start = System.nanoTime();
            var system = ModelSystem.openDefault(paths);
            System.out.println("round " + round + ": system open");
            var catalog = system.catalog();
            catalog.activate();
            while (catalog.busy()) {
                system.tickCatalog();
                Thread.sleep(50);
            }
            var reload = catalog.reload();
            while (!reload.isDone()) {
                system.tickCatalog();
                Thread.sleep(50);
            }
            var result = reload.get();
            var locations = new TreeSet<String>();
            catalog.current().byLocation().keySet().forEach(location -> locations.add(location.toString()));
            System.out.printf("round %d: %s, %d models, %d errors, %s; %d warnings; %.1f s%n", round,
                result.status(), result.modelCount(), result.errorCount(), result.message(), result.warnings().size(),
                (System.nanoTime() - start) / 1e9);
            System.out.println("round " + round + ": local models " + locations.stream()
                .filter(location -> location.startsWith("local:")).toList());
            system.close();
            System.out.println("round " + round + ": closed");
        }
    }
}
