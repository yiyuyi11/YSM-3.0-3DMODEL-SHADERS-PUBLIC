import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipFile;

/**
 * Initializes every top-level class of a jar under a package prefix, against Forge's production (SRG) classes and no
 * running game: InitAll <jar> <package prefix, e.g. com/elfmcys/ysm/>. Static registries that reject duplicate entries
 * (v19: two protocol messages with id 37) and linkage errors between merged code fail here; classes that need a
 * bootstrapped game, a mod's optional dependency or Forge's capability transformer are expected to fail and only
 * counted. Exit 1 on a duplicate or a linkage error.
 */
public class InitAll {
    public static void main(String[] args) throws Exception {
        List<String> names = new ArrayList<>();
        try (var zip = new ZipFile(args[0])) {
            zip.stream().map(entry -> entry.getName())
                .filter(name -> name.startsWith(args[1]) && name.endsWith(".class") && !name.contains("$"))
                .forEach(name -> names.add(name.substring(0, name.length() - 6).replace('/', '.')));
        }
        int initialized = 0, expected = 0, broken = 0;
        for (String name : names) {
            try {
                Class.forName(name, true, InitAll.class.getClassLoader());
                initialized++;
            } catch (Throwable failure) {
                Throwable root = failure;
                while (root.getCause() != null)
                    root = root.getCause();
                String text = String.valueOf(root);
                boolean duplicate = text.toLowerCase().contains("duplicat") || text.contains("already registered");
                boolean linkage = root instanceof IncompatibleClassChangeError || root instanceof VerifyError
                    || root instanceof ClassFormatError;
                if (duplicate || linkage) {
                    System.out.println("BROKEN " + name + ": " + text);
                    broken++;
                } else {
                    expected++;
                }
            }
        }
        System.out.println("initialized " + initialized + ", needing the game " + expected + ", broken " + broken);
        System.exit(broken == 0 ? 0 : 1);
    }
}
