#!/usr/bin/env python3
"""make_npr.py <model folder> [--model FILE] [--donor ENDFIELD.vrm] [--iris MATERIAL] [--face MATERIAL] [--no-sclera]
              [--no-maps] [--stockings NAMES|none] [--skin-ramp auto|donor|ww|FILE]
              [--game auto|ww|other]

Writes an endfield_npr render package beside a PMX model (YSM v19.12+ reads endfield_npr.json for non-VRM models):
the Endfield shading values, the seven diffuse/specular ramps, the skin LUT and the iris matcap, copied from a donor
Endfield VRM's ENDFIELD_npr extension into <folder>/npr/*.png; per material whose texture has maps beside it
("<base>_rmo", "<base>_n"), its metallic/specular/occlusion/smoothness map and normal map (material_maps); a face
SDF set baked from the model's own face (make_face_sdf.py; --face names the face skin material, --face none omits
it); and the eye-white layers (make_sclera.py, endfield_npr 0.8.22+; --no-sclera omits them). The donor's face
highlight map and eye-shadow overlay cards are left out: they only fit the donor's own face. The iris material is
guessed from the material names (eye / eyes / 瞳 ..., not white, lash, brow, shadow, highlight); --iris overrides,
--iris none omits it.

Stockings (endfield_npr 0.8.33+, YSM CONVERTED_CACHE pelica.69+): the materials YSM's importer classes as stockings
(names with Socks, Stocking, Tights, Pantyhose, 丝袜, 黑丝, 裤袜, 袜 ...; humanoid.json "stockings" lists them instead,
--stockings here too) are listed as "stockings", with "stocking_skin": the skin tone under them, measured from the
model's skin materials (skin_tone), which endfield_npr's _SILK_STOCKINGS port takes as the input albedo. A package's
own "silkStockings" (Endfield _SilkStockings* values by Unity name, set by hand per model) is kept when it is
written again.

Skin ramp (skinRD): a Wuthering Waves model (--game ww, or 鸣潮 / Wuthering in the folder or model name, or a Kuro
skin ramp in the folder) gets its own skin ramp when it ships one (Kuro's T_*_Skin.png, an MMD conversion's
toon_skin.png) and else a generic warm one (ww_skin_ramp); other models keep the donor's. --skin-ramp donor / ww / a
ramp file in the folder overrides.
"""
import argparse
import glob
import json
import os
import re
import struct
import sys
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import pmxinfo  # noqa: E402
import make_face_sdf  # noqa: E402
import make_sclera  # noqa: E402

DONOR = os.path.expanduser("~/ysm/efdata/models-v15/pelica/pelica.vrm")
SIDECAR = "endfield_npr.json"
IRIS_WORDS = re.compile(r"eye|瞳|iris|pupil|目玉|眼球", re.I)
IRIS_NOT = re.compile(r"white|白|bai|shadow|影|lid|lash|睫|まつ|brow|眉|hi\b|hi\d|_hi|ハイライト|highlight|\+|add|mul|emo|"
                      r"blush|tear|涙|泪", re.I)
# Stockings, tights and pantyhose: the rule of YSM's importer (HumanoidImport.STOCKING_NAME), which classes these
# materials' texels as stockings in the class map; endfield_npr shades that class as nylon over skin.
STOCKING_NAME = re.compile(r"sock|stocking|tights|pantyhose|丝袜|黑丝|裤袜|袜|ストッキング|タイツ|ニーソ|靴下|ソックス", re.I)
# Skin materials whose texels give the skin tone under the stockings (YSM's SKIN_NAME), else the face's (FACE_SKIN).
SKIN_NAME = re.compile(r"肌|皮肤|皮膚|skin|hada", re.I)
FACE_NAME = re.compile(r"颜|顔|脸|臉|face|kao", re.I)
# Wuthering Waves models and their own skin ramps (skin_ramp).
WW_NAME = re.compile(r"鸣潮|鳴潮|wuthering|(^|[^a-z])ww([^a-z]|$)", re.I)
KURO_RAMP = re.compile(r"^t_.*_skin\.png$", re.I)
TOON_RAMP = re.compile(r"^toon_skin\.png$", re.I)


def glb(path):
    data = open(path, "rb").read()
    if data[:4] != b"glTF":
        raise SystemExit("%s is not a GLB/VRM" % path)
    at, document, binary = 12, None, None
    while at + 8 <= len(data):
        size, kind = struct.unpack_from("<II", data, at)
        chunk = data[at + 8:at + 8 + size]
        if kind == 0x4E4F534A:
            document = json.loads(chunk)
        elif kind == 0x004E4942 and binary is None:
            binary = chunk
        at += 8 + size
    return document, binary


def image(document, binary, index):
    view = document["bufferViews"][document["images"][index]["bufferView"]]
    offset = view.get("byteOffset", 0)
    return binary[offset:offset + view["byteLength"]]


def guess_iris(materials):
    """The used material most likely to be the iris: name says eye, not one of the eye's other parts."""
    candidates = [m for m in materials if m["faces"] > 0 and IRIS_WORDS.search(m["name"]) and not IRIS_NOT.search(m["name"])]
    if not candidates:
        return None
    exact = [m for m in candidates if re.fullmatch(r"(?i)\W*(eye|eyes|iris|瞳)\W*_?", m["name"])]
    return (exact or sorted(candidates, key=lambda m: -m["faces"]))[0]["name"]


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("folder")
    parser.add_argument("--model", help="model file in the folder (default: the largest .pmx)")
    parser.add_argument("--donor", default=DONOR, help="Endfield VRM with an ENDFIELD_npr extension")
    parser.add_argument("--iris", help="iris material name, or 'none'")
    parser.add_argument("--face", help="face skin material for the face SDF, or 'none'")
    parser.add_argument("--no-sclera", action="store_true", help="no eye-white layers (make_sclera.py)")
    parser.add_argument("--no-maps", action="store_true", help="no per-material metallic/normal maps")
    parser.add_argument("--stockings", help="stocking materials, comma-separated, or 'none' (default: humanoid.json "
                        "\"stockings\", else the name rule)")
    parser.add_argument("--skin-ramp", default="auto", help="auto, donor, ww (the generic warm ramp) or a ramp file "
                        "in the folder")
    parser.add_argument("--game", default="auto", choices=("auto", "ww", "other"),
                        help="ww: a Wuthering Waves model (own or generic WW skin ramp); auto: by name")
    args = parser.parse_args()

    model = args.model or max((f for f in os.listdir(args.folder) if f.lower().endswith(".pmx")),
                              key=lambda f: os.path.getsize(os.path.join(args.folder, f)), default=None)
    if model is None:
        raise SystemExit("no .pmx in %s (pass --model)" % args.folder)
    info = pmxinfo.read(os.path.join(args.folder, model), with_materials=True)
    document, binary = glb(args.donor)
    donor = document.get("extensions", {}).get("ENDFIELD_npr")
    if donor is None:
        raise SystemExit("%s has no ENDFIELD_npr extension" % args.donor)

    out_dir = os.path.join(args.folder, "npr")
    os.makedirs(out_dir, exist_ok=True)

    def png(name, marker):
        data = image(document, binary, marker["image"])
        if data[:4] != b"\x89PNG":
            raise SystemExit("donor image %s is not a PNG" % marker["image"])
        open(os.path.join(out_dir, name + ".png"), "wb").write(data)
        return {"png": "npr/%s.png" % name}

    package = {"format": 1, "shading": donor["shading"]}
    package["ramps"] = {key: png("ramp_" + key, marker) for key, marker in donor.get("ramps", {}).items()}
    ramp_kind, ramp = skin_ramp(args.folder, model, args.skin_ramp, args.game)
    if ramp is not None:
        ramp.save(os.path.join(out_dir, "ramp_skinRD.png"), optimize=True)
        package["ramps"]["skinRD"] = {"png": "npr/ramp_skinRD.png"}
    if "skinLut" in donor:
        package["skinLut"] = png("skin_lut", donor["skinLut"])
    iris = args.iris if args.iris else guess_iris(info["material_table"])
    if iris and iris.lower() != "none" and "iris" in donor:
        if iris not in [m["name"] for m in info["material_table"] if m["faces"] > 0]:
            raise SystemExit("iris material %r is not a used material of %s" % (iris, model))
        source = donor["iris"]
        package["iris"] = {"material": iris, "matcap": png("iris_matcap", source["matcap"])}
        for key in ("matcapColor", "matcapNormalScale"):
            if key in source:
                package["iris"][key] = source[key]
    materials = material_maps(args.folder, info["material_table"], out_dir) if not args.no_maps else {}
    if materials:
        package["materials"] = materials
    face = None
    if (args.face or "").lower() != "none":
        face = make_face_sdf.face_block(args.folder, os.path.join(args.folder, model), out_dir, args.face,
                                        log=lambda line: print(line, file=sys.stderr))
        if face:
            package["face"] = face
    sclera = None
    if not args.no_sclera and "iris" in package:
        sclera = make_sclera.sclera_block(args.folder, os.path.join(args.folder, model), package["iris"]["material"],
                                          face["material"] if face else args.face,
                                          log=lambda line: print(line, file=sys.stderr))
        if sclera:
            package["sclera"] = sclera
    humanoid = humanoid_json(args.folder)
    stockings = stocking_materials(info["material_table"], humanoid, args.stockings)
    if stockings:
        package["stockings"] = stockings
        skin = skin_tone(args.folder, os.path.join(args.folder, model), stockings)
        if skin:
            package["stocking_skin"] = skin
    previous = os.path.join(args.folder, SIDECAR)
    if os.path.exists(previous):
        with open(previous, encoding="utf-8") as handle:
            silk = json.load(handle).get("silkStockings")
        if silk:
            package["silkStockings"] = silk
    with open(os.path.join(args.folder, SIDECAR), "w", encoding="utf-8") as handle:
        json.dump(package, handle, ensure_ascii=False, indent=1)
    print(json.dumps({"model": model, "iris": package.get("iris", {}).get("material"),
                      "ramps": sorted(package["ramps"]), "skinRamp": ramp_kind, "skinLut": "skinLut" in package,
                      "face": face["material"] if face else None,
                      "sclera": sorted({entry["material"] for entry in sclera}) if sclera else None,
                      "stockings": stockings or None, "stockingSkin": package.get("stocking_skin"),
                      "materials": {name: sorted(entry["maps"]) for name, entry in materials.items()}},
                     ensure_ascii=False))


def humanoid_json(folder):
    """The model's humanoid.json (YSM's per-model overrides), {} without one."""
    path = os.path.join(folder, "humanoid.json")
    if not os.path.exists(path):
        return {}
    with open(path, encoding="utf-8") as handle:
        return json.load(handle)


def stocking_materials(materials, humanoid, override):
    """The stocking materials as YSM classes them: --stockings, else humanoid.json "stockings", else the name rule."""
    used = list(dict.fromkeys(m["name"] for m in materials if m["faces"] > 0))
    if override is not None:
        names = [] if override.lower() == "none" else [n.strip() for n in override.split(",") if n.strip()]
    elif "stockings" in humanoid:
        names = list(humanoid["stockings"])
    else:
        return [n for n in used if STOCKING_NAME.search(n)]
    missing = [n for n in names if n not in used]
    if missing:
        raise SystemExit("stocking materials %s are not used materials of the model" % missing)
    return names


def skin_toned(rgb):
    """YSM's SpecularAtlas.isSkinTone per row of rgb (0..1): light, warm, moderately saturated."""
    import numpy as np
    top = rgb.max(1)
    span = top - rgb.min(1)
    hue = 60 * (rgb[:, 1] - rgb[:, 2]) / np.maximum(span, 1e-6)
    saturation = span / np.maximum(top, 1e-6)
    return (top >= 0.55) & (rgb[:, 0] >= top) & (saturation >= 0.06) & (saturation <= 0.5) & (hue >= 0) & (hue <= 45)


def skin_tone(folder, pmx_path, stockings):
    """The skin tone under the stockings (sRGB 0..1): the median of the skin-toned texels the skin materials' triangles
    cover (肌, 皮肤, skin ...; without any, the face's), textures scaled to 512; None when there are too few."""
    import numpy as np
    from PIL import Image, ImageDraw
    model = make_face_sdf.read_pmx(pmx_path)
    for pattern in (SKIN_NAME, FACE_NAME):
        texels = []
        for material in model["materials"]:
            if (material["count"] == 0 or not material["texture"] or material["name"] in stockings
                    or not pattern.search(material["name"])):
                continue
            path = pmxinfo.resolve(folder, material["texture"])
            if path is None:
                continue
            image = Image.open(path).convert("RGB")
            image.thumbnail((512, 512), Image.BOX)
            mask = Image.new("L", image.size, 0)
            draw = ImageDraw.Draw(mask)
            points = model["uv"] * np.array(image.size, np.float32)
            for triangle in model["faces"][material["first"]:material["first"] + material["count"]]:
                draw.polygon([tuple(points[k]) for k in triangle], fill=255)
            rgb = np.asarray(image, np.float32)[np.asarray(mask) > 0] / 255
            texels.append(rgb[skin_toned(rgb)])
        texels = np.concatenate(texels) if texels else np.zeros((0, 3), np.float32)
        if len(texels) >= 64:
            return [round(float(v), 3) for v in np.median(texels, axis=0)]
    return None


def smoothstep(lo, hi, x):
    import numpy as np
    t = np.clip((x - lo) / (hi - lo), 0, 1)
    return t * t * (3 - 2 * t)


def rd_ramp(shadow, terminator, width):
    """A skin RD ramp as the renderer reads it (256 x 1, u = N.L * 0.5 + 0.5): alpha the lit mask, a smooth step
    across the terminator; colour the tint whose hue the renderer takes (it restores the luminance): the shadow colour
    (256 x 3, 0..1) up to the terminator, white on the lit side."""
    import numpy as np
    from PIL import Image
    x = np.linspace(0, 1, 256)
    lit = smoothstep(terminator, terminator + 1.5 * width, x)[:, None]
    rgb = shadow * (1 - lit) + lit
    alpha = smoothstep(terminator - width, terminator + width, x)[:, None]
    texels = np.round(np.concatenate([rgb, alpha], 1) * 255).astype(np.uint8)
    return Image.fromarray(texels[None], "RGBA")


def ww_skin_ramp():
    """The generic Wuthering Waves style skin ramp, for a WW model without its own: a warm salmon shadow deepening to
    red-orange at the terminator, a narrower light/shadow edge than Endfield's."""
    import numpy as np
    x = np.linspace(0, 1, 256)
    salmon = np.array([238, 142, 118], np.float32) / 255
    ember = np.array([242, 98, 72], np.float32) / 255
    k = smoothstep(0.30, 0.50, x)[:, None]
    return rd_ramp(salmon * (1 - k) + ember * k, 0.5, 0.1)


def kuro_ramp(path):
    """A Kuro skin ramp (T_*_Skin.png, 512 x 25: five bands of five rows; band 0 the skin's shadow colour across N.L,
    with its red terminator): band 0's middle row, the terminator at its most saturated texel."""
    import numpy as np
    from PIL import Image
    rgb = np.asarray(Image.open(path).convert("RGB"), np.float32) / 255
    h, w = rgb.shape[:2]
    row = rgb[(h // (5 if h % 5 == 0 else 1)) // 2]
    x = np.linspace(0, 1, 256)
    row = np.stack([np.interp(x * (w - 1), np.arange(w), row[:, c]) for c in range(3)], 1)
    saturation = row.max(1) - row.min(1)
    centre = (x > 0.25) & (x < 0.75)
    return rd_ramp(row, float(x[centre][np.argmax(saturation[centre])]), 0.08)


def toon_ramp(path):
    """An MMD toon texture (toon_skin.png: top lit, bottom shadow): its shadow colour (the bottom eighth), at the
    generic WW terminator (MMD places its edge for MMD's own light)."""
    import numpy as np
    from PIL import Image
    rgb = np.asarray(Image.open(path).convert("RGB"), np.float32) / 255
    shadow = rgb[-max(1, rgb.shape[0] // 8):].reshape(-1, 3).mean(0)
    return rd_ramp(np.tile(shadow, (256, 1)), 0.5, 0.1)


def own_skin_ramp(folder):
    """The model's own skin ramp: a Kuro T_*_Skin.png (ramp-shaped: at least 4:1, at most 64 rows; Up_Skin.png and
    Down_Skin.png are body textures), else an MMD toon_skin.png (spa_skin.png is a sphere map, not a ramp)."""
    from PIL import Image
    found = []
    for path in glob.glob(os.path.join(folder, "**", "*.png"), recursive=True):
        name = os.path.basename(path)
        if KURO_RAMP.match(name):
            w, h = Image.open(path).size
            if w >= 4 * h and h <= 64:
                found.append((0, len(path), path))
        elif TOON_RAMP.match(name):
            found.append((1, len(path), path))
    return min(found)[2] if found else None


def skin_ramp(folder, model, choice, game):
    """(kind, the skinRD ramp image or None for the donor's): see the module notes."""
    if choice == "donor":
        return "donor", None
    if choice == "ww":
        return "ww", ww_skin_ramp()
    if choice != "auto":
        path = pmxinfo.resolve(folder, choice)
        if path is None:
            raise SystemExit("skin ramp %s is not in %s" % (choice, folder))
        return "own:" + choice, toon_ramp(path) if TOON_RAMP.match(os.path.basename(path)) else kuro_ramp(path)
    own = own_skin_ramp(folder)
    ww = game == "ww" or game == "auto" and (
        bool(WW_NAME.search(os.path.basename(os.path.abspath(folder))) or WW_NAME.search(model))
        or own is not None and KURO_RAMP.match(os.path.basename(own)) is not None)
    if not ww:
        return "donor", None
    if own is None:
        return "ww", ww_skin_ramp()
    relative = os.path.relpath(own, folder)
    return "own:" + relative, toon_ramp(own) if TOON_RAMP.match(os.path.basename(own)) else kuro_ramp(own)


# A material's own texture "<base>_d.png" (or _da, _diffuse, _albedo, _basecolor, _col) with "<base>_rmo.png"
# (roughness, metallic, occlusion) and "<base>_n.png" (tangent normal) beside it: Girls' Frontline 2 exports,
# AssetStudio exports. Some exports date their files ("..._rmo_11_11_2025.png"): the date is ignored.
DIFFUSE_SUFFIX = re.compile(r"(?i)[_-](d|da|diff|diffuse|albedo|basecolor|base|col|color)$")
DATE_SUFFIX = re.compile(r"_\d{2}_\d{2}_\d{4}$")
MAP_SIZE = 1024
# Girls' Frontline 2's RMO metallic gives fabrics 0.1-0.35 (a sheen in the game's own shader) and metal parts
# 0.6-0.8 (pearls 0.4-0.5); Endfield's cloth shader treats metal as metal (darker diffuse, albedo-tinted specular), so
# fabric turned grey. Metal = (metallic - METAL_FROM) / (METAL_TO - METAL_FROM), clamped: fabric 0, gold 1.
METAL_FROM, METAL_TO = 0.3, 0.7


def material_maps(folder, materials, out_dir):
    """materials entries for the endfield_npr renderer: the cloth property map (_MetallicGlossMap: r metal, g specular,
    b shadow weight, a smoothness) from an RMO map, and the normal map with _BumpScale 1. The renderer reads the
    property map only on cloth texels; maps travel with the model to every client, so they are scaled to MAP_SIZE.
    The RMO's own alpha is dropped before scaling: PIL scales RGBA premultiplied, and a fully transparent alpha (some
    exports have one) zeroed the map, which read as smoothness 1, shadow weight 0 (always in shadow) and no wetness."""
    from PIL import Image
    index = {}
    for path in glob.glob(os.path.join(folder, "**", "*"), recursive=True):
        stem, ext = os.path.splitext(os.path.basename(path))
        if ext.lower() in (".png", ".tga", ".jpg", ".jpeg", ".bmp"):
            index.setdefault(stem.lower(), path)
            index.setdefault(DATE_SUFFIX.sub("", stem.lower()), path)
    span = (METAL_TO - METAL_FROM) * 255
    out, made = {}, {}
    for material in materials:
        if material["faces"] == 0 or not material["texture"] or material["name"] in out:
            continue
        stem = os.path.splitext(os.path.basename(material["texture"].replace("\\", "/")))[0].lower()
        base = DIFFUSE_SUFFIX.sub("", DATE_SUFFIX.sub("", stem))
        rmo = index.get(base + "_rmo")
        normal = index.get(base + "_n") or index.get(base + "_normal") or index.get(base + "_nrm")
        maps = {}
        if rmo:
            if rmo not in made:
                image = Image.open(rmo).convert("RGB")
                image.thumbnail((MAP_SIZE, MAP_SIZE), Image.LANCZOS)
                r, g, b = image.split()
                metal = g.point(lambda v: max(0, min(255, round((v - METAL_FROM * 255) * 255 / span))))
                prop = Image.merge("RGBA", (metal, Image.new("L", image.size, 255), b, r.point(lambda v: 255 - v)))
                name = "prop_%s.png" % re.sub(r"[^0-9A-Za-z_]+", "_", base)
                prop.save(os.path.join(out_dir, name), optimize=True)
                made[rmo] = "npr/" + name
            maps["prop"] = {"png": made[rmo]}
        if normal:
            if normal not in made:
                image = Image.open(normal).convert("RGB")
                image.thumbnail((MAP_SIZE, MAP_SIZE), Image.LANCZOS)
                name = "normal_%s.png" % re.sub(r"[^0-9A-Za-z_]+", "_", base)
                image.save(os.path.join(out_dir, name), optimize=True)
                made[normal] = "npr/" + name
            maps["normal"] = {"png": made[normal]}
        if maps:
            entry = {"material": material["name"], "maps": maps}
            if normal:
                entry["params"] = {"_BumpScale": 1.0, "_UseBumpMap": 1.0}
            out[material["name"]] = entry
    return out


if __name__ == "__main__":
    main()
