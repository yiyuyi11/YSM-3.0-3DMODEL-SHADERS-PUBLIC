import com.elfmcys.ysm.AssetDirectoryPlatform;
import com.elfmcys.ysm.AssetPaths;
import com.elfmcys.ysm.model.storage.ModelStorageInfra;
import com.elfmcys.ysm.natives.NativeRuntime;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;

/** Opens YSM's cache storage the way the game does at startup: StorageProbe <native library> <game directory>. */
public class StorageProbe {
    public static void main(String[] args) throws Exception {
        NativeRuntime.load(args[0]);
        NativeRuntime.initialize(NativeRuntime.JavaConfig.fromLog4j(org.apache.logging.log4j.Level.DEBUG));
        // The user's game folder name, built here because Windows command lines lose CJK characters under Wine.
        Path game = args.length > 2 && args[2].equals("ascii") ? Path.of(args[1]).resolve("pvp-ascii")
            : Path.of(args[1]).resolve("1.20.1\u5b50\u5f39\u547c\u5578PVP\u5305by \u55b5\u7684\u51fb\u4e2d\u53cb\u519b");
        Files.createDirectories(game);
        System.out.println("discover " + game);
        var paths = AssetPaths.discover(game, game.resolve("config"), game.resolve("builtin"),
            new HashMap<>(System.getenv()), AssetDirectoryPlatform.current(), null);
        System.out.println("game cache " + paths.gameCacheRoot() + ", global " + paths.global().map(Object::toString)
            .orElse("none") + ", diagnostics " + paths.diagnostics());
        for (int round = 1; round <= 2; round++) {
            try (var infra = ModelStorageInfra.open(paths)) {
                System.out.println("round " + round + ": storage open OK");
            }
            System.out.println("round " + round + ": closed OK");
        }
    }
}
