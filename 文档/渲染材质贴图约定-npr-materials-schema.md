# ENDFIELD_npr: per-material maps and parameters (shared contract, owner: Main)

Decided by Main on 2026-11-18 so that the data tool (NprPatch) and the renderer agents (PropMaps, EyeBrow, NormalOutline)
agree from the start. Changes go through Main. All keys are optional: a model without them renders exactly as today
(except the documented hair-gloss fallback).

## Source data (read-only)
- `~/ysm/efdata/props/`: the user's export for all 24 characters.
  - `bindings.json`: rows of {role, material (Unity, lower case), part, slot, path_id, scale, offset, use_flag, status,
    archive_path}.
  - `textures/<path_id>/<name>.png`: the textures, stored by path id. Match by id.
  - `materials/<role>/<material>.json`: Unity materials, with m_Floats, m_Colors and texture slots.
  - `ysm-materials.json`: VRM material name → {material: original Unity material name, base, alpha}.
  - `summary.json` and `README.md`.
  - Slots exported: `_MetallicGlossMap _EmissionMap _BumpMap _SplitNormalMap _LineMap _OutlineMask _HairBrowMask
    _ParallaxTex _MatcapTex`.
  - Not exported: `_EmotionMap`, ramps, and the overlay masks. Ramps and overlays are already in the VRMs.
- `~/ysm/efdata/models-20261118/<role>/<role>.vrm` (+ ysm.json, main.animation.json, humanoid.json): the user's
  current 24 installed models, which already carry ENDFIELD_npr format 1.

## Facts that constrain the design
- `_LineMap` is **tiled**: scale up to 30×30, non-zero offsets. `_ParallaxTex` is tiled too (1×1, 2×2, 3×1, 3×5, 4×4,
  10×1). Every other slot is scale 1, offset 0, so it is atlas-alignable.
- `use_flag` is the material's `_Use…`/`_Enable…` switch for that slot (null when the slot has none).
- `status` is found, `unity_default` (empty reference) or `unresolved` (not exported).
- Normal maps (`_BumpMap`) are two-channel tangent-space: RG with B = 0, so reconstruct z.
- `_SplitNormalMap` (hair, used with `_UseSpecBumpMap`) is RGBA. Its channel meaning comes from the H2 bytecode.
- Sizes are up to 2048². Pelica's cloth `_n` PNG is 6.7 MB and `_p` 5 MB.
- YSM's colour atlas places each material's base texture whole into one rectangle, with uv remapped linearly. The
  existing FaceRect/IrisRect rely on this.

## Format (inside `extensions.ENDFIELD_npr`, next to the existing format-1 keys)
```json
"materials": {
  "<glTF material name>": {
    "material": "<the same glTF material name>",
    "source": "m_actor_aglina_hair_01",
    "maps": {
      "<kind>": {"image": <glTF image index>, "scale": [sx, sy], "offset": [ox, oy]}
    },
    "params": {"<Unity property>": <number> | [r, g, b, a]}
  }
}
```
- `"material"` is the existing importer marker. The importer adds `"rect": [x, y, w, h]`, the material's atlas texels.
  The import FAILS if the material is not used by any triangle, so only list used materials. Never put a non-material
  value under a key literally named `material`.
- `"image"` is the existing image marker; the importer turns it into `"file"`. One glTF image may be shared by several
  materials or kinds.
- `scale`/`offset` are the Unity `_ST` tiling for that slot, as in bindings.json. Omit them when 1,1 / 0,0.
- `params` holds the original material's **m_Floats and m_Colors, verbatim**: colours as [r,g,b,a], all of them. The
  renderer picks what it needs, such as `_UseEmission`, `_EmissionColor`, `_EmissionBrightness`, `_BumpScale`, the line
  parameters, `_ParallaxScale`, the eye colours and `_OutlineWidth`/`_OutlineOffsetZ`. Read the exact names from the
  materials JSON.

| kind | Unity slot | atlas-aligned | renderer owner |
|---|---|---|---|
| `prop` | `_MetallicGlossMap` | yes | PropMaps |
| `emission` | `_EmissionMap` | yes | PropMaps |
| `line` | `_LineMap` | **no** (tiled) | PropMaps |
| `normal` | `_BumpMap` | yes | NormalOutline |
| `splitNormal` | `_SplitNormalMap` | yes | NormalOutline |
| `outlineMask` | `_OutlineMask` | yes | NormalOutline |
| `browMask` | `_HairBrowMask` | yes | EyeBrow |
| `parallax` | `_ParallaxTex` | **no** (tiled) | EyeBrow, as the CLOTH effect: CharacterNPR `_UseParallax` (t_fx_flow / crystal noise on jsspsi cloth_02, lastrite cloth_05, liino cloth_05/09, typhoea cloth_04, zhuangfy cloth_03). The eye has no parallax texture: its parallax is a uv shift by the iris material's `params._ParallaxScale` |
| `baseAlpha` | alpha of the material's own `_BaseMap` (taken from the VRM's embedded base image, written as grey) | yes | EyeBrow. Iris scattering uses `a = base.a * _BaseColor.a`, and the cloth parallax is masked by `base.a * _BaseColor.a` (Gens2_14753404 1597, 2061-2069). NprPatch emits it for iris/eye materials **and** for every material with `_UseParallax`=1. YSM's atlas is opaque, so this alpha is lost otherwise; the VRM images keep it (iris alpha mean 5–134 across the 24 models) |

**Every** used glTF material that maps to a Unity material is listed, with `params` always, including brows, irises and
materials that have no maps: the brow-reveal pass finds eye-class quads by their rects. A map is included only when its
binding status is `found` and its `use_flag` is not 0. `_MatcapTex` stays where format 1 has it (`iris.matcap`).

## Renderer infrastructure (owner: PropMaps; the others consume it)
- **One sampler for all atlas-aligned kinds: Sampler11.** It is either a GL_TEXTURE_2D_ARRAY with one layer per kind,
  or a single 2D sheet of layers. MC's ShaderInstance binds GL_TEXTURE_2D, so bind an array yourself or use a sheet.
  - It is composited on a worker thread from the material rects at a capped resolution (config, about half the atlas).
  - The GPU budget is about 48 MB per model.
  - Default per kind: neutral values, e.g. normal (0.5,0.5), outlineMask 1, browMask 0, prop = today's constants,
    emission 0, baseAlpha 0.
  - Per-material parameters that vary per texel (emission colour × brightness, line parameters) need either baking
    into the layer or a material-id channel plus a small uniform table. PropMaps decides and documents it.
- **One sampler for the tiled kinds: Sampler12.** It holds the line and parallax textures with a per-material table
  (rect, scale, offset, sub-rect), and the shader wraps with fract() and a half-texel guard.
- GLSL helpers live in one include, e.g. `npr_maps.glsl`: `vec4 nprAlignedMap(int kind, vec2 atlasUv)`,
  `bool nprHasMap(int kind)`, and `vec4 nprTiledMap(int kind, vec2 atlasUv)`.
- No other agent adds samplers. Total units: the existing 12 plus 11 and 12 = 14.

## Data tool (owner: NprPatch)
- One Python library and CLI that writes `materials` into any VRM from the export: the 24 user models, and Pelica
  through `fix_pelica.py`, which calls the same library. Nobody hand-writes these keys elsewhere.
- Images are downscaled to a cap (default 1024 for the atlas-aligned kinds; tiled maps keep their size), deduplicated
  and re-encoded as PNG.
