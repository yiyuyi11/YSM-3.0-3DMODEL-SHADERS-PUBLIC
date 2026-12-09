package com.elfmcys.ysm.format.parser;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.jetbrains.annotations.Nullable;

/**
 * Carries a VRM's {@code ENDFIELD_npr} glTF extension (the endfield_npr render mod's per-model package: lookup textures,
 * face/iris/overlay-card placement and material parameters) through the humanoid import into the converted model, so
 * it reaches clients with the model itself (the player render target's data blob, entry {@link #GEO_KEY}), under
 * YSM's own transfer, authorization and cache.
 *
 * <p>The extension is copied as it is with two rewrites, so this class knows nothing of the render mod's schema:
 * <ul>
 * <li>an object with {@code "material": "<glTF material name>"} gains {@code "rect": [x, y, w, h]}, that material's
 * region in the atlas this import built, in atlas texels; an optional {@code "uv": [u, v, w, h]} narrows it to that
 * part of the material's own 0..1 texture space;</li>
 * <li>an object with {@code "image": <glTF image index>} gets {@code "file": "images/<index>.png"} instead, and the
 * image's PNG bytes are stored under that name.</li>
 * </ul>
 * The top level gains {@code "atlas": [width, height]}. The result is a ZIP of {@code profile.json} and the images.
 * A malformed extension fails the import with a message naming the problem (shown by {@code /ysm model errors}).
 *
 * <p>A model format without glTF extensions (PMX, PMD, XPS), or a VRM without one, takes the same package from
 * {@link #SIDECAR} beside the model file: the extension's JSON as a file, with {@code {"png": "<path>"}} (a PNG file
 * relative to the model's folder) where a VRM writes {@code {"image": <index>}}. A model without either has no
 * package, as before.
 */
final class EndfieldNprPackage {
    static final String EXTENSION = "ENDFIELD_npr";
    /** The package of a model without the extension, beside the model file like humanoid.json. */
    static final String SIDECAR = "endfield_npr.json";
    /** Key of the package in the player target's {@code ModelData.geo_models}; YSM only reads "main" and "arm". */
    static final String GEO_KEY = "endfield_npr";
    private static final int GLB_MAGIC = 0x46546C67;
    private static final int CHUNK_JSON = 0x4E4F534A;
    private static final int CHUNK_BIN = 0x004E4942;
    private static final byte[] PNG = {(byte)0x89, 'P', 'N', 'G'};

    private EndfieldNprPackage() {}

    /** Where a package's images come from; loads the marker's image into images and returns its index there. */
    private interface ImageTable {
        int load(JsonObject marker, String path, Map<Integer, byte[]> images) throws IOException;
    }

    /**
     * The package of {@link #SIDECAR} (its bytes), reading the PNG files it names through files.
     *
     * @param materials the import's materials, indexed as the atlas regions
     */
    static byte[] buildSidecar(ByteBuffer json, List<HumanoidSource.Material> materials, TextureAtlas atlas,
        HumanoidImport.TextureResolver files, boolean sheer) throws IOException {
        var profile = sidecarProfile(json);
        var indices = new java.util.HashMap<String, Integer>();
        ImageTable table = (marker, path, images) -> {
            if (marker.has("image")) {
                throw new IOException(SIDECAR + ": " + path + " uses a glTF image index; name a PNG file with \"png\"");
            }
            var element = marker.get("png");
            if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
                throw new IOException(SIDECAR + ": " + path + ".png must be a file path");
            }
            var file = element.getAsString();
            var known = indices.get(file);
            if (known != null) {
                return known;
            }
            var data = files.read(file);
            if (data == null) {
                throw new IOException(SIDECAR + ": " + path + " names '" + file + "', which is not beside the model");
            }
            var bytes = new byte[data.remaining()];
            data.duplicate().get(bytes);
            if (!isPng(bytes)) {
                throw new IOException(SIDECAR + ": '" + file + "' is not a PNG");
            }
            var index = indices.size();
            indices.put(file, index);
            images.put(index, bytes);
            return index;
        };
        return pack(profile, materials, atlas, table, sheer);
    }

    /** The PNG files {@link #SIDECAR} names, which the conversion will read. */
    static List<String> sidecarFiles(ByteBuffer json) throws IOException {
        var files = new java.util.ArrayList<String>();
        collectPngs(sidecarProfile(json), files);
        return files;
    }

    private static JsonObject sidecarProfile(ByteBuffer json) throws IOException {
        var bytes = new byte[json.remaining()];
        json.duplicate().get(bytes);
        try {
            var element = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
            if (!element.isJsonObject()) {
                throw new IOException(SIDECAR + " is not a JSON object");
            }
            return element.getAsJsonObject();
        } catch (com.google.gson.JsonParseException invalid) {
            throw new IOException(SIDECAR + " is not valid JSON: " + invalid.getMessage(), invalid);
        }
    }

    private static void collectPngs(JsonElement element, List<String> files) {
        if (element.isJsonArray()) {
            element.getAsJsonArray().forEach(child -> collectPngs(child, files));
        } else if (element.isJsonObject()) {
            var object = element.getAsJsonObject();
            var png = object.get("png");
            if (png != null && png.isJsonPrimitive() && png.getAsJsonPrimitive().isString()) {
                files.add(png.getAsString());
            }
            object.entrySet().forEach(entry -> collectPngs(entry.getValue(), files));
        }
    }

    private static boolean isPng(byte[] bytes) {
        if (bytes.length < PNG.length) {
            return false;
        }
        for (var i = 0; i < PNG.length; i++) {
            if (bytes[i] != PNG[i]) {
                return false;
            }
        }
        return true;
    }

    /**
     * The package of a VRM file, or null without the extension.
     *
     * @param materials the import's materials, indexed as the atlas regions (names are glTF material names)
     */
    @Nullable
    static byte[] build(ByteBuffer glb, List<HumanoidSource.Material> materials, TextureAtlas atlas, boolean sheer)
        throws IOException {
        var data = glb.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        var base = data.position();
        if (data.remaining() < 20 || data.getInt(base) != GLB_MAGIC) {
            return null;
        }
        JsonObject document = null;
        ByteBuffer binary = null;
        var length = Math.min(data.getInt(base + 8), data.remaining());
        for (var at = 12; at + 8 <= length; ) {
            var size = data.getInt(base + at);
            var kind = data.getInt(base + at + 4);
            if (size < 0 || at + 8 + size > length) {
                throw new IOException(EXTENSION + ": truncated GLB chunk");
            }
            var chunk = data.slice(base + at + 8, size).order(ByteOrder.LITTLE_ENDIAN);
            if (kind == CHUNK_JSON) {
                var bytes = new byte[size];
                chunk.get(bytes);
                document = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
            } else if (kind == CHUNK_BIN && binary == null) {
                binary = chunk;
            }
            at += 8 + size;
        }
        if (document == null || !document.has("extensions")
            || !document.getAsJsonObject("extensions").has(EXTENSION)) {
            return null;
        }
        var profile = document.getAsJsonObject("extensions").getAsJsonObject(EXTENSION).deepCopy();
        return pack(profile, materials, atlas, new GlbImages(document, binary), sheer);
    }

    /**
     * The profile with its markers rewritten and the atlas size added, zipped with the images it names. With sheer
     * (SpecularAtlas.sheerCloth) the profile says {@code "sheer": true}: endfield_npr then draws the model's partly
     * transparent cloth in a second, blended pass over the body (sheerFabric).
     */
    private static byte[] pack(JsonObject profile, List<HumanoidSource.Material> materials, TextureAtlas atlas,
        ImageTable table, boolean sheer) throws IOException {
        var images = new TreeMap<Integer, byte[]>();
        new Rewriter(materials, atlas, images, table).walk(profile, "extension");
        var atlasSize = new JsonArray();
        atlasSize.add(atlas.width);
        atlasSize.add(atlas.height);
        profile.add("atlas", atlasSize);
        if (sheer) {
            profile.addProperty("sheer", true);
        }

        var out = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(out)) {
            // Entry times fixed (as MeshLod's): the same model makes the same bytes, which endfield_npr keys its map
            // cache by, so a model converted again reuses its built maps.
            var profileEntry = new ZipEntry("profile.json");
            profileEntry.setTime(0L);
            zip.putNextEntry(profileEntry);
            zip.write(new Gson().toJson(profile).getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            for (Map.Entry<Integer, byte[]> image : images.entrySet()) {
                var entry = new ZipEntry(imageFile(image.getKey()));
                entry.setMethod(ZipEntry.DEFLATED);
                entry.setTime(0L);
                zip.putNextEntry(entry);
                zip.write(image.getValue());
                zip.closeEntry();
            }
        }
        return out.toByteArray();
    }

    private static String imageFile(int index) {
        return "images/" + index + ".png";
    }

    private static int integer(JsonElement element, String path) throws IOException {
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {
            throw new IOException(EXTENSION + ": " + path + " must be an index");
        }
        return element.getAsInt();
    }

    private record Rewriter(List<HumanoidSource.Material> materials, TextureAtlas atlas, Map<Integer, byte[]> images,
        ImageTable table) {
        void walk(JsonElement element, String path) throws IOException {
            if (element.isJsonArray()) {
                var array = element.getAsJsonArray();
                for (var i = 0; i < array.size(); i++) {
                    walk(array.get(i), path + "[" + i + "]");
                }
                return;
            }
            if (!element.isJsonObject()) {
                return;
            }
            var object = element.getAsJsonObject();
            for (var key : List.copyOf(object.keySet())) {
                walk(object.get(key), path + "." + key);
            }
            if (object.has("material")) {
                object.add("rect", rect(object, path));
            }
            if (object.has("image") || object.has("png")) {
                var index = table.load(object, path, images);
                object.remove("image");
                object.remove("png");
                object.addProperty("file", imageFile(index));
            }
        }

        /**
         * The atlas texels of the named material's uv 0..1 (first used material of that name; one tile of a repeating
         * texture's region, TextureAtlas.Tiling), narrowed by "uv".
         */
        private JsonArray rect(JsonObject object, String path) throws IOException {
            var name = object.get("material").getAsString();
            var out = new float[6];
            var found = false;
            for (var i = 0; i < materials.size() && !found; i++) {
                if (!name.equals(materials.get(i).name())) {
                    continue;
                }
                try {
                    atlas.tile(i, out);
                    found = true;
                } catch (NullPointerException unused) {
                    // a material no triangle uses has no region; a later one of the same name may
                }
            }
            if (!found) {
                throw new IOException(EXTENSION + ": " + path + " names material '" + name
                    + "', which is not a used material of this model");
            }
            float x = Math.round(out[0] * atlas.width);
            float y = Math.round(out[1] * atlas.height);
            var w = Math.round(out[2] * atlas.width) - x;
            var h = Math.round(out[3] * atlas.height) - y;
            var uv = new float[] {0f, 0f, 1f, 1f};
            if (object.has("uv")) {
                var array = object.getAsJsonArray("uv");
                if (array.size() != 4) {
                    throw new IOException(EXTENSION + ": " + path + ".uv must be [u, v, width, height]");
                }
                for (var i = 0; i < 4; i++) {
                    uv[i] = array.get(i).getAsFloat();
                }
            }
            var rect = new JsonArray();
            rect.add(x + uv[0] * w);
            rect.add(y + uv[1] * h);
            rect.add(uv[2] * w);
            rect.add(uv[3] * h);
            return rect;
        }
    }

    /** A VRM's images: PNGs embedded in its GLB buffer, by glTF image index. */
    private record GlbImages(JsonObject document, @Nullable ByteBuffer binary) implements ImageTable {
        @Override
        public int load(JsonObject marker, String path, Map<Integer, byte[]> images) throws IOException {
            if (marker.has("png")) {
                throw new IOException(EXTENSION + ": " + path + " names a PNG file, which only " + SIDECAR + " may");
            }
            var index = integer(marker.get("image"), path + ".image");
            images.put(index, image(index, path));
            return index;
        }

        private byte[] image(int index, String path) throws IOException {
            var list = document.getAsJsonArray("images");
            if (list == null || index < 0 || index >= list.size()) {
                throw new IOException(EXTENSION + ": " + path + " refers to missing image " + index);
            }
            var image = list.get(index).getAsJsonObject();
            if (!image.has("bufferView") || binary == null) {
                throw new IOException(EXTENSION + ": image " + index + " is not embedded in the GLB buffer");
            }
            var view = document.getAsJsonArray("bufferViews")
                .get(integer(image.get("bufferView"), "images[" + index + "].bufferView")).getAsJsonObject();
            if (view.has("buffer") && view.get("buffer").getAsInt() != 0) {
                throw new IOException(EXTENSION + ": image " + index + " is not in the GLB buffer");
            }
            var offset = view.has("byteOffset") ? view.get("byteOffset").getAsInt() : 0;
            var size = view.get("byteLength").getAsInt();
            if (offset < 0 || size < PNG.length || offset + size > binary.limit()) {
                throw new IOException(EXTENSION + ": image " + index + " lies outside the GLB buffer");
            }
            var bytes = new byte[size];
            binary.get(offset, bytes);
            if (!isPng(bytes)) {
                throw new IOException(EXTENSION + ": image " + index + " is not a PNG");
            }
            return bytes;
        }
    }
}
