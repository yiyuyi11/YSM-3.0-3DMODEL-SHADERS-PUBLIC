package com.elfmcys.ysm.model.catalog.source;

import com.elfmcys.ysm.model.domain.CatalogRootIdentity;

import com.elfmcys.ysm.model.domain.CatalogRootKind;

import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.natives.NativeArchive;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(NativeLibraryExtension.class)
class SourceReuseObservationTest {
    @TempDir
    Path temp;

    @ParameterizedTest
    @ValueSource(strings = {"ysm.json", "main.json"})
    void rawObservationTracksMemberMetadata(String entryName) throws Exception {
        var raw = Files.createDirectories(temp.resolve("raw"));
        var entry = Files.writeString(raw.resolve(entryName), "{\"a\":1}");
        Files.writeString(raw.resolve("model.json"), "payload");
        var first = observed(raw, ModelSourceKind.CURRENT_RAW_DIRECTORY);
        var stamp = Files.getLastModifiedTime(entry);
        Files.writeString(entry, "{\"a\":2}");
        Files.setLastModifiedTime(entry, stamp);
        assertEquals(first.nio(), observed(raw, ModelSourceKind.CURRENT_RAW_DIRECTORY).nio());
        Files.setLastModifiedTime(entry, FileTime.fromMillis(stamp.toMillis() + 2_000));
        var changed = observed(raw, ModelSourceKind.CURRENT_RAW_DIRECTORY);
        assertNotEquals(first.nio(), changed.nio());
        Files.writeString(raw.resolve("new-member"), "");
        var added = observed(raw, ModelSourceKind.CURRENT_RAW_DIRECTORY);
        assertNotEquals(changed.nio(), added.nio());
        Files.delete(raw.resolve("model.json"));
        assertNotEquals(added.nio(), observed(raw, ModelSourceKind.CURRENT_RAW_DIRECTORY).nio());
    }

    @Test
    void legacyZipNameDisablesReuseAndKeepsOtherEntriesReadable() throws Exception {
        var path = temp.resolve("legacy-encoding.zip");
        try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(path), Charset.forName("IBM437"))) {
            for (var name : java.util.List.of("plain.txt", "\u00e9.txt")) {
                zip.putNextEntry(new java.util.zip.ZipEntry(name));
                zip.write(1);
                zip.closeEntry();
            }
        }
        var source = sourceObservation(path, ModelSourceKind.CURRENT_RAW_ARCHIVE);
        try (var archive = NativeArchive.open(path.toString())) {
            assertTrue(SourceReuseObservation.capture(source, archive).isEmpty());
            assertNotNull(archive.getFile("plain.txt"));
        }
    }

    @Test
    void legacyObservationReadsOnlyFooterHint() throws Exception {
        var file = Files.write(temp.resolve("legacy.ysm"), new byte[64]);
        var first = observed(file, ModelSourceKind.LEGACY_ARCHIVE);
        var bytes = Files.readAllBytes(file);
        bytes[20] = 1;
        Files.write(file, bytes);
        assertEquals(first.nio(), observed(file, ModelSourceKind.LEGACY_ARCHIVE).nio());
        bytes[63] = 1;
        Files.write(file, bytes);
        assertNotEquals(first.nio(), observed(file, ModelSourceKind.LEGACY_ARCHIVE).nio());
    }

    @Test
    void archiveHintsUseTheWholeOriginalMemberSetAndIgnoreDirectoryOrder() throws Exception {
        var path = temp.resolve("members.zip");
        zip(path, java.util.List.of("root/a", "root/b"), "value");
        var original = observed(path, ModelSourceKind.CURRENT_RAW_ARCHIVE);
        zip(path, java.util.List.of("root/b", "root/a"), "value");
        assertEquals(original.nio(), observed(path, ModelSourceKind.CURRENT_RAW_ARCHIVE).nio());
        for (var names : java.util.List.of(java.util.List.of("root/a", "root/c"), java.util.List.of("root/a"),
            java.util.List.of("root/a", "root/b", "root/c"))) {
            zip(path, names, "value");
            assertNotEquals(original.nio(), observed(path, ModelSourceKind.CURRENT_RAW_ARCHIVE).nio());
        }
        zip(path, java.util.List.of("root/a", "root/b"), "other");
        assertNotEquals(original.nio(), observed(path, ModelSourceKind.CURRENT_RAW_ARCHIVE).nio(),
            "CRC changes at equal size");
        zip(path, java.util.List.of("root/a", "root/b"), "longer");
        assertNotEquals(original.nio(), observed(path, ModelSourceKind.CURRENT_RAW_ARCHIVE).nio(), "member size");
        zip(path, java.util.List.of("root/a", "root/b", "other/unread"), "value");
        assertNotEquals(original.nio(), observed(path, ModelSourceKind.CURRENT_RAW_ARCHIVE).nio(),
            "members outside the folded model root");
    }

    @Test
    void archiveHintSupportsLongNamesWithSupplementaryCharacters() throws Exception {
        var path = temp.resolve("long-name.zip");
        var name = "\uD83D\uDE00".repeat(11_000);
        zip(path, java.util.List.of(name + ".jpg"), "value");
        var first = observed(path, ModelSourceKind.CURRENT_RAW_ARCHIVE);
        zip(path, java.util.List.of(name + ".png"), "value");
        assertNotEquals(first.nio(), observed(path, ModelSourceKind.CURRENT_RAW_ARCHIVE).nio());
    }

    @Test
    void humanoidFolderHintIsPresentInItsOwnFormatAndStable() throws Exception {
        var folder = humanoidFolder();
        var first = observed(folder, ModelSourceKind.CURRENT_RAW_DIRECTORY);
        assertEquals(5, first.nio().getInt(0), "humanoid folders have their own observation format");
        for (var capture = 0; capture < 3; capture++)
            assertEquals(first.nio(), observed(folder, ModelSourceKind.CURRENT_RAW_DIRECTORY).nio());
    }

    @Test
    void humanoidFolderHintChangesWithSmallFileContentAtTheSameSizeAndTime() throws Exception {
        var folder = humanoidFolder();
        var before = observed(folder, ModelSourceKind.CURRENT_RAW_DIRECTORY);
        rewriteKeepingSizeAndTime(folder.resolve("humanoid.json"), "{\"hips\":\"B\"}");
        assertNotEquals(before.nio(), observed(folder, ModelSourceKind.CURRENT_RAW_DIRECTORY).nio());
    }

    @Test
    void humanoidFolderHintChangesWithTheNprPackage() throws Exception {
        var folder = humanoidFolder();
        var before = observed(folder, ModelSourceKind.CURRENT_RAW_DIRECTORY);
        rewriteKeepingSizeAndTime(folder.resolve("npr/maps/face.png"), "face-v2");
        var changed = observed(folder, ModelSourceKind.CURRENT_RAW_DIRECTORY);
        assertNotEquals(before.nio(), changed.nio());
        Files.writeString(folder.resolve("npr/added.json"), "{}");
        assertNotEquals(changed.nio(), observed(folder, ModelSourceKind.CURRENT_RAW_DIRECTORY).nio());
    }

    @Test
    void largeFilesEnterTheHumanoidFolderHintBySizeTimeAndBothEnds() throws Exception {
        var folder = humanoidFolder();
        var atlas = folder.resolve("atlas.png");
        var bytes = new byte[SourceReuseObservation.FULL_DIGEST_BYTES + 1];
        Files.write(atlas, bytes);
        var time = Files.getLastModifiedTime(atlas);
        var original = observed(folder, ModelSourceKind.CURRENT_RAW_DIRECTORY);
        bytes[bytes.length / 2] = 1;
        Files.write(atlas, bytes);
        Files.setLastModifiedTime(atlas, time);
        assertEquals(original.nio(), observed(folder, ModelSourceKind.CURRENT_RAW_DIRECTORY).nio(),
            "the middle of a large file is not read");
        bytes[bytes.length - SourceReuseObservation.SAMPLE_BYTES] = 1;
        Files.write(atlas, bytes);
        Files.setLastModifiedTime(atlas, time);
        assertNotEquals(original.nio(), observed(folder, ModelSourceKind.CURRENT_RAW_DIRECTORY).nio());
    }

    @Test
    void manifestAndPlainFoldersTakeTheStandardHint() throws Exception {
        var folder = humanoidFolder();
        var legacy = Files.writeString(folder.resolve("main.json"), "{}");
        assertEquals(4, observed(folder, ModelSourceKind.CURRENT_RAW_DIRECTORY).nio().getInt(0));
        Files.delete(legacy);
        Files.writeString(folder.resolve("ysm.json"), "{}");
        assertEquals(4, observed(folder, ModelSourceKind.CURRENT_RAW_DIRECTORY).nio().getInt(0));
        var plain = Files.createDirectories(temp.resolve("plain"));
        Files.writeString(plain.resolve("readme.txt"), "no model file at the root");
        Files.createDirectories(plain.resolve("nested"));
        Files.write(plain.resolve("nested/probe.pmx"), new byte[] {'P', 'M', 'X', ' '});
        assertEquals(4, observed(plain, ModelSourceKind.CURRENT_RAW_DIRECTORY).nio().getInt(0));
    }

    private Path humanoidFolder() throws Exception {
        var folder = Files.createDirectories(temp.resolve("humanoid"));
        Files.write(folder.resolve("probe.pmx"), new byte[] {'P', 'M', 'X', ' ', 0, 0, 0, 64});
        Files.writeString(folder.resolve("humanoid.json"), "{\"hips\":\"A\"}");
        Files.createDirectories(folder.resolve("npr/maps"));
        Files.writeString(folder.resolve("npr/maps/face.png"), "face-v1");
        Files.write(folder.resolve("empty.txt"), new byte[0]);
        return folder;
    }

    private static void rewriteKeepingSizeAndTime(Path file, String content) throws Exception {
        var size = Files.size(file);
        var time = Files.getLastModifiedTime(file);
        Files.writeString(file, content);
        Files.setLastModifiedTime(file, time);
        assertEquals(size, Files.size(file));
        assertEquals(time, Files.getLastModifiedTime(file));
    }

    private static void zip(Path path, java.util.List<String> names, String data) throws Exception {
        try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(path))) {
            for (var name : names) {
                zip.putNextEntry(new java.util.zip.ZipEntry(name));
                zip.write(data.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
    }

    private com.elfmcys.ysm.buffer.SharedArrayBuffer observed(Path path, ModelSourceKind kind) throws Exception {
        return SourceReuseObservation.capture(sourceObservation(path, kind)).orElseThrow();
    }

    private SourceObservation sourceObservation(Path path, ModelSourceKind kind) throws Exception {
        var key = new ModelSourceKey(new CatalogRootIdentity(CatalogRootKind.MODELS, temp),
            new ModelPath(path.getFileName().toString()), kind);
        SourceStamp stamp =
            Files.isDirectory(path) ? SourceStamp.captureDirectory(path) : SourceStamp.captureFile(path);
        return new SourceObservation(key, path, path, stamp, 0);
    }
}
