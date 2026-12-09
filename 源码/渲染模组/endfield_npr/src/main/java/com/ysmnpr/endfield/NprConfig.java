package com.ysmnpr.endfield;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import net.minecraftforge.fml.loading.FMLPaths;

/**
 * config/endfield_npr/endfield_npr.properties: renderer-global settings only (LOD, shadows, exposure, debug, and the
 * "global" group standing in for the game's _CharacterParams0..16, whose real values are set per scene by the game and
 * are not stored in any asset). Everything per model (ramps, LUT, face SDF/mask/highlight, iris matcap, overlay
 * layers, material values) ships inside the model as its NPR package (ModelPackages).
 */
public final class NprConfig {
    private static final Map<String, String> DEFAULTS = new LinkedHashMap<>();

    /**
     * Bumped whenever defaults change meaning (0.4.0: display transform, linear mixes, eye adaptation; 0.5.0: overlay
     * layers from the model profile, self-shadow, ambient occlusion, retuned scene shadow; 6: crowd LOD tiers,
     * animation LOD, GPU storage, lodDistance replaced by lodYsmDistance; 7: per-model material values moved into the
     * model's NPR package; 8: eye adaptation retuned against Bliss, adaptStrength 1.3 -> 0.9, adaptWeather 0; 9: rain
     * drops about 2.2x smaller, rainTiling 2.25 -> 5; 10: rainDropSpeed 1 -> 3; 9 and 10 are targeted updates, see
     * {@link #load}). Files of the versions in
     * {@link #MIGRATE_RESET} are migrated in place (backed up as endfield_npr.properties.v&lt;old&gt;.bak, the user's
     * values kept except the listed keys, which take the current defaults; keys the code no longer knows are dropped).
     * Any other version is moved to the backup and replaced by the current defaults, so stale values from an older
     * package never override tested defaults.
     */
    static final String CONFIG_VERSION = "15";
    /** Migratable versions and the keys whose defaults changed meaning since them. */
    private static final Map<String, java.util.List<String>> MIGRATE_RESET = Map.of(
        // 8 and 9 are not listed: load() updates rainTiling / rainDropSpeed in place only where they hold the old default
        "7", java.util.List.of("adaptStrength"), // 8: the gain no longer follows rain/thunder (adaptWeather), 0.9 fits
        "6", java.util.List.of("adaptStrength"), // 7 drops the material keys (skin ... outlineColorHairEye): they are per model now
        "5", java.util.List.of("adaptStrength"), // 6 only adds keys; lodDistance (handed characters to YSM at 48 blocks) is dropped
        "4", java.util.List.of("sceneShadowStrength", "adaptStrength")); // 0.5.0 retuned it (0.6 -> 0.5) with sceneShadowAmbient

    static {
        d("configVersion", CONFIG_VERSION, "Config format version (older files are migrated or backed up and replaced by the current defaults)");
        d("enabled", "true", "Draw YSM humanoid-import models with the Endfield NPR program");
        d("outline", "true", "Draw the screen-space Endfield outline shell");
        d("fadeMode", "alpha", "How characters fade with distance and water: alpha = smooth opacity (a fading character is drawn after the opaque ones, back to front, over her own depth prepass, single-sample; water refraction needs it), dither = a stable screen-space dither of whole pixels (opaque, antialiased as the others)");
        d("fogFadeStart", "0.18", "Characters start to fade at this fraction of the game's fog distance: the render distance, or the shorter fog of blindness, darkness, lava, powder snow or the Nether");
        d("fogFadeEnd", "0.40", "... and are gone at this fraction of it (smoothstep between; past it not even YSM's fallback draws them)");
        d("fogStrength", "1.0", "Strength of the distance fade (0 = off, 1 = gone at fogFadeEnd / underwaterFadeEnd)");
        d("fogTint", "0.2", "How far a fading character's colour leans toward the game's fog colour as she fades (aerial perspective; 0 = none)");
        d("distanceGradeStart", "8", "Distance grade (aerial perspective): characters farther than this many blocks from the camera (divided by any zoom, as lodMidDistance) start to blend into the scene like distant scenery: less saturation and contrast, a lean toward the haze, a softer rim light and outline (body and outline, every LOD tier); nearer ones are exactly as without it, live");
        d("distanceGradeEnd", "48", "... and take all of it at this many blocks (smoothstep between); the distance fade (fogFadeStart) and its fogTint still come on top, live");
        d("distanceGradeStrength", "1.0", "Share of the distance grade applied (0 = off, 1 = the distanceGrade* values below at distanceGradeEnd), live");
        d("distanceGradeSaturation", "0.75", "Saturation of a fully graded character, as a share of her ungraded saturation (toward her own luminance, which stays; 1 = unchanged), live");
        d("distanceGradeContrast", "0.8", "Luminance contrast kept at full grade: her brightness ratios to the scene level (the displayed brightness of a mid-grey surface lit as her lit side, by her key light and lightmap ambient at her exposure: lower at night and in caves) shrink to this power, as a colour grade's contrast around its mid grey (a light/shadow ratio of 2 becomes 1.74 at 0.8; dark cloth stays dark); 1 = unchanged, live");
        d("distanceGradeHaze", "0.1", "How far a fully graded character's colour leans toward the haze: the game's fog colour where she is under the sky (as fogTint; with a shader pack the one Iris hands the pack, which exposes none of its own), the grey of the scene level in caves and under roofs, where the daylight fog colour would make her glow; none with the camera in water; 0 = none, live");
        d("distanceGradeRain", "0.5", "Extra haze in bad weather: distanceGradeHaze grows by this share of itself with the rain level, and by as much again with the thunder level (0 = the same in all weather), live");
        d("distanceGradeRim", "0.5", "Share of the rim light kept at full grade (1 = unchanged), live");
        d("distanceGradeOutline", "0.5", "Share of the outline's darkening kept at full grade: the model's outline brightness and saturation ease toward 1, so the shell takes on the body's own colour (1 = unchanged), live");
        d("underwaterFadeStartBlocks", "8", "Camera in water: characters start to fade this many blocks from the camera (0 = underwaterFadeStart of the underwater fog distance)");
        d("underwaterFadeEndBlocks", "20", "... and are gone this many blocks from it, at most vanilla's underwater fog distance (0 = underwaterFadeEnd of it)");
        d("underwaterFadeStart", "0.2", "Camera in water, with underwaterFadeStartBlocks 0: characters start to fade at this fraction of vanilla's underwater fog distance (96 blocks x water vision, at least 24; 0.85 of that in swamps)");
        d("underwaterFadeEnd", "0.5", "... with underwaterFadeEndBlocks 0: and are gone at this fraction of it");
        d("underwaterStrength", "1.0", "Scale on the water a character is seen through (her water tint, the underwater fade, the submerged fade and the refraction); 0 = no water effects, up to 4");
        d("submergedFadeStart", "0.3", "Camera above the water: a character's part under water starts to fade after this many blocks of water on the view ray");
        d("submergedFadeEnd", "4.0", "... and reaches submergedMinOpacity after this many");
        d("submergedMinOpacity", "0.0", "The least opacity of her part under water seen from above (0: a long view path through the water hides her, as it hides the ground)");
        d("waterRefraction", "1.0", "Screen-space refraction of a character seen through water (fadeMode alpha): a ripple of up to this many x 10 px (at 1080p, scaled with the screen height) growing with the depth below the surface as real refraction does: 0 at the waterline (soft over 0.1 block), linear to all of it at 2 blocks deep; her outline moves with it; a third with the camera in water (0 = off)");
        d("waterRippleScale", "1.0", "Spatial frequency of the refraction ripple (1 = about 5 waves per screen height)");
        d("waterRippleSpeed", "1.0", "Speed of the refraction ripple");
        d("antiAliasing", "msaa", "Antialiasing of the close-up NPR characters (drawn after the shader pack's TAA, so otherwise aliased): msaa = shaded per pixel (edges antialiased; the shading thresholds have their own ~1 px antialiasing), ssaa = shaded per sample in a shared multisampled target (edges and shading; up to aaSamples x the fragment cost of a close-up: an Arc B390 at 3120x1939 spent 21.5 ms of GPU on one character against 9.7 ms with msaa; needs GL 4.0 or ARB_sample_shading, else msaa), off = no antialiasing for anyone");
        d("aaSamples", "4", "Samples per pixel for antiAliasing (2, 4 or 8, clamped to the GPU's limits); ssaa costs about this many times a close-up's fragment shading");
        d("aaHeroSize", "0.25", "A FULL character at least this tall on screen (fraction of the screen height, after any scope/spyglass zoom) is a close-up and gets antiAliasing; others within half the largest close-up's height join it (the local player on this size alone)");
        d("aaOthers", "msaa", "Antialiasing of the other characters: msaa = per pixel in the same multisampled target and depth as the close-ups (a passer-by in front of a close-up occludes it correctly), off = none (drawn straight into the main target first: cheapest, aliased edges)");
        d("lodYsmDistance", "0", "Beyond this many blocks from the camera (divided by any zoom, as lodMidDistance) a character goes back to YSM's own path (0 = never; replaces the old lodDistance, which handed characters to YSM at 48 blocks)");
        d("lodTiers", "true", "Multiplayer LOD tiers by distance and count: FULL (near: everything), REDUCED (mid: body with the depth prepass; no outline, overlay layers, self-shadow, AO, scene-shadow PCF, catchlights, brow pass, face highlight or iris matcap, by default no face SDF, hair anisotropy or sheer-cloth pass), MINIMAL (far: body with diffuse ramp, ambient, exposure and display transform only, no prepass) (false = FULL for every character)");
        d("lodMidDistance", "10", "REDUCED (mid) tier beyond this many blocks from the camera, divided by any zoom narrower than the FOV setting (spyglass, scope); with lodHysteresis 0.15 a character turns mid beyond 11.5 and back within 8.5 (0 = off)");
        d("lodFarDistance", "20", "MINIMAL (far) tier beyond this many blocks, the same way (far beyond 23, back within 17; 0 = off)");
        d("lodMaxFull", "4", "At most this many FULL characters, nearest first (the rest REDUCED); the local player is always FULL and counts");
        d("lodMaxNpr", "12", "At most this many FULL + REDUCED characters (nearest first; the rest MINIMAL; at most 128 NPR characters in all, any beyond go to YSM's path)");
        d("lodMidMeshLevel", "1", "REDUCED characters use YSM mesh LOD level 1-3 or coarser (0 = YSM's own choice by screen error; needs a YSM with MeshLodRuntime.requestMinLevel)");
        d("lodFarMeshLevel", "2", "MINIMAL characters use YSM mesh LOD level 1-3 or coarser (0 = YSM's own choice)");
        d("lodMidOutline", "0", "Outline shell of REDUCED characters as a fraction of the FULL width (0 = none; e.g. 0.5 = a half-width single pass)");
        d("lodMidSheer", "false", "REDUCED characters draw sheer cloth in its own blended pass as FULL does (false = YSM's dither, drawn opaque by the body pass as at MINIMAL)");
        d("lodMidHairAniso", "false", "REDUCED characters keep the hair's anisotropic highlights (primary and secondary)");
        d("lodMidFaceSdf", "false", "REDUCED characters keep the face SDF shading (false = the plain face ramp on the mesh normal)");
        d("lodHysteresis", "0.15", "Tier/interval boundaries move by +-this fraction around the current state (and the cap ranking favours the current state by it), so characters near a boundary do not pop");
        d("animLod", "true", "Animation LOD: YSM's pose extraction (bones, morphs, springs) runs every 1/2/4/8 frames by projected size, staggered per character; off-screen characters only every animLodOffscreenInterval frames; shadow/main-pass repeats of a frame's extract are skipped; NPR characters reuse their last skin between updates");
        d("animLodSizes", "0.12,0.06,0.03", "Projected-height thresholds for update intervals 1 | 2 | 4 | 8 frames");
        d("animLodMaxFullRate", "8", "At most this many characters update every frame (largest first; the rest at least every 2nd frame); the local player is never throttled");
        d("animLodOffscreenInterval", "8", "Pose extraction interval (frames) of characters not rendered last frame; also the most frames a pose can be old when a character comes back into view");
        d("gpuPersistentBuffers", "true", "Vertex storage as persistently mapped ARB_buffer_storage pages (YSM writes REDUCED/MINIMAL skins straight into GPU-visible memory, FULL skins via a CPU copy; fenced double buffers); false or no extension = glBufferSubData");
        d("gpuCoherentMapping", "true", "Persistent pages mapped MAP_COHERENT (false = MAP_FLUSH_EXPLICIT with glFlushMappedBufferRange per capture)");
        d("gpuMultiDraw", "true", "One glMultiDrawElementsIndirect per batched group of REDUCED/MINIMAL characters (ARB_multi_draw_indirect + ARB_base_instance); false or missing = one glDrawElementsBaseVertex per character");
        d("gpuDirectStateAccess", "true", "Create and edit the mod's own framebuffers, textures, buffers and vertex arrays by name (GL 4.5 / ARB_direct_state_access: no bind-to-edit); false or missing = bind-to-edit");
        d("debugTiming", "false", "Log averaged per-frame ms (frame, capture, upload, draw CPU/GPU, YSM clone draws, pose extracts) every debugTimingSeconds seconds, with the GPU time split by pass (setup, self-shadow map, body, brows + overlay layers, outline, crack fill, AA resolve), then once that frame's antialiasing classes and eye adaptation; nothing per frame");
        d("debugTimingSeconds", "10", "Seconds between debugTiming log lines (each averages the frames in between)");
        d("debugClones", "0", "Debug crowd: draw this many extra copies of the local player's character in 5-wide rows ahead of it (each with its own LOD tier, skin and draw)");
        d("debugCloneSpacing", "1.5", "Spacing of the debug copies in blocks");
        d("debugView", "0", "0 off; 1 view-space normal as colour; 2 raw N.L (grey); 3 N.L of the flat triangle normal (dFdx/dFdy); 4 r = ramp lit alpha, g = view alpha, b = rim + back light; 5 r = self-shadow Y, g = ambient occlusion, b = scene shadow X; 6 the normal-mapped shading normal as colour (1 = the mesh normal); 7 raw N.L of the normal-mapped normal; 8 surface classes: eye magenta, face yellow (eye whites included), skin orange, hair green, cloth blue, metal grey, iris texels the class map does not call eye purple (EYE by their iris rectangle), the iris disc cyan (light violet when its class came from the rectangle), catchlight texels white; the whole character half red without a class map, pale in the MINIMAL tier");
        d("debugFaceCrack", "0", "Test input of faceCrackFill: cut a vertical crack this many pixels wide through every FULL character's face (0 = off)");
        d("debugDepthOffset", "false", "Diagnostic: true = the 0.6.2 depth handling under a shader pack (prepassed characters drawn with a polygon offset against an exact copy of the pack depth, which let hidden surfaces such as the mouth cavity through as dots); false = no offset, the copy is pushed back by its local slope");
        // global (_CharacterParams stand-ins)
        d("exposure", "1.0", "Final multiplier (cb1[27].y)");
        d("tonemap", "true", "Apply the game's display transform to the character (ACES_modified post LUT, neutral grading); the pack's tonemap ran before this pass");
        d("tonemapExposure", "1.3", "Linear exposure into the ACES_modified curve (tuned under Bliss clear daylight against ref 07: lit cheek sat 0.09-0.10 / val 0.90-0.92)");
        d("tonemapSaturation", "0.93", "Saturation inside the post LUT (0.93 in the game's LutBuilder)");
        d("postSaturation", "0.85", "Display-space saturation after the transform, standing in for the game's uncaptured colour grade (tuned: hair sat 0.07-0.08, body 0.07, as ref 07)");
        d("highlightSatBoost", "1.0", "Weight of the highlight saturation boost (1 = full, 0 = off)");
        d("linearColorMath", "true", "Skin edge tint, ramp chroma tint and highlight saturation boost in linear colour, as the game does (false = the 0.3.x display-space mixes)");
        d("skinRampTint", "0.5", "Strength of the skin ramp's colour at the light/shadow edge (the red band on skin and face): scales the ramp chroma tint of SKIN and FACE texels; 1 = as the game's ramp, 0 = neutral grey ramp, live");
        d("adaptExposure", "true", "Eye adaptation like the shader pack's auto exposure: gain = (adaptReference / light level)^adaptStrength, so a sunset is not underexposed against the adapted world");
        d("adaptReference", "1.337", "Own light level at clear noon under open sky (key luminance + 0.35 x ambient)");
        d("adaptStrength", "0.9", "Exponent of the adaptation (fitted in Bliss: character vs grass at sunset, time 12500, as at clear noon; 0.6.2 used 1.3, which lifted her 1.5x too bright at sunset)");
        d("adaptWeather", "0.0", "Share of the rain/thunder dimming the adaptation compensates (0 = none: Bliss keeps rain and thunder dark, the character darkens with the rain-dimmed key light and lightmap; 1 = 0.6.2, which lifted her 2.5-2.9x and left her 2.8-3.7x too bright against the grass)");
        d("adaptLegacy", "false", "A/B switch: true = the 0.6.2 adaptation (adaptStrength 1.3, adaptWeather 1) whatever those keys say");
        d("adaptRange", "0.5,8.0", "Clamp of the adaptation gain (min, max)");
        d("adaptNightMax", "2.5", "Adaptation ceiling with the sun below the horizon (blends to adaptRange max over sunrise/sunset), so nights stay night-like");
        d("adaptTime", "1.0", "Eye adaptation time constant in seconds: the shared light level eases toward the viewer's surroundings like the pack's smoothed auto exposure (0 = instant). A per-character, per-frame light level made running figures flicker");
        d("eyeBrightness", "1.0", "Multiplier on the final colour of eye-class texels (iris and brows; the sclera is face class), after the iris matcap and before the display transform; never on the outline");
        d("eyeNightBrightness", "1.0", "Extra eye multiplier at night, blended in with the sun like adaptNightMax (1 at day, this value with the sun below the horizon); 0.8 until 0.8.14 (the eyes were never eye class in game then: no class map), live");
        d("scleraBrightness", "1.0", "Multiplier on the visible brightness of the separate eye-white layers a model's package lists (PMX eye whites, tools/onboard/make_sclera.py), applied to the displayed colour, so 0.8 = 80 %; Endfield's sclera, painted in face_01's texture, is shown as face and takes no sclera key; never on the outline; 1 = unchanged, live");
        d("scleraNightBrightness", "0.9", "Extra multiplier at night for those eye-white layers, blended in with the sun like eyeNightBrightness (1 by day, this value with the sun below the horizon), e.g. 0.8 to dim the whites with the iris; 1 = unchanged, live");
        d("eyeNightGlow", "0.3", "A little self-lit iris by night: this share of the iris colour (linear) is added after exposure; blended with the sun into eyeDayGlow (this value with the sun below the horizon); iris disc only, never the brows or the outline; 0 = off, live");
        d("eyeDayGlow", "0.05", "Self-lit iris by day: share of the linear iris colour added after exposure by day (eyeNightGlow is the night value; blended with the sun); iris disc only; 0 = off, live");
        d("eyeShadow", "0.3", "How much of the body pass's own shading the iris keeps (separate eye-white layers have scleraShadow; Endfield's painted sclera is face; not the brows): toon ramp, self-shadow and AO (the pack's sun shadow is eyeSceneShadow's); 0 = fully lit with only the eyelid shadow of the OverlayShadow eye-white card (FULL tier), 1 = as 0.8.2 (the blob-like shadow under the iris); live");
        d("scleraShadow", "0.6", "How much of the body pass's own shading a package's separate eye-white layers keep (PMX eye whites; like eyeShadow, which is the iris's): 0 = fully lit, 1 = shaded like the face; Endfield's sclera, painted in face_01's texture, is always shaded as face; live");
        d("eyeSceneShadow", "1.0", "How much of the shader pack's sun shadow (trees, walls) the eyeball takes (iris and separate eye-white layers): 1 = like the face, as the game's Eye program does (EFL_SourceEyeSceneDiffuse with SceneShadowX), so the eye whites no longer stay lit in the shade; 0 = ignored, as 0.8.12 at eyeShadow 0; live");
        d("eyeHighlightBoost", "0.4", "Brightness of the eyes' catchlights (the white dots: iris-texture texels outside the iris circle, the game's highlight part): adds texel x _EyeHighLightColor x this in linear colour after exposure, scaled by how lit the catchlight already is, for the HDR headroom and bloom the game gives them; near white wherever the eye gets some light, dark in the dark (not a self-glow); 0 = off, live");
        d("eyeHighlightOverShadow", "true", "Catchlights are not darkened by the eyelid shadow over the iris (OverlayShadow stencil 20): in the game their HDR _EyeHighLightColor keeps them white through it, here the overlay multiplies the finished colour and turned them grey; false = as 0.8.8, live");
        d("eyeHighlightMinPx", "1.5", "Visible catchlights: each eye catchlight (the white dots: small polygons of the iris material in front of the iris) stays at least this many pixels wide. Its own pixels take the brightest catchlight texel of their footprint (YSM's atlas has no mipmaps: a sub-pixel dot showed whichever texel its pixel centre hit), and a catchlight smaller than this is painted onto the iris at this size (FULL tier: centres from the CPU skin), fading out as its own polygon reaches twice the width; 0 = off (0.8.12), live");
        d("eyeHighlightHalo", "0.5", "Soft halo around each catchlight standing in for the game's bloom of its HDR light: strength x eyeHighlightBoost x _EyeHighLightColor luminance, white tinted halfway to _EyeHighLightColor, light-following like the boost (dark without light), on the iris pixels only (FULL tier); 0 = off, live");
        d("eyeHighlightHaloPx", "1.0", "Radius of the catchlight halo in pixels (Gaussian beyond the dot's edge), at most 0.15 of the eye's size on screen, live");
        d("irisBrightness", "1.1", "Multiplier on the iris disc's colour (like eyeBrightness, which also takes the brows: before the display transform, so 1.2 = noticeably brighter but paler, 1.5 = much brighter); not the brows, not the catchlights; by day and night (eyeNightBrightness still applies at night); 1 = unchanged, live");
        d("irisTerms", "true", "Iris terms of HGRP/CharacterNPR_Eye from the model's iris material (materials.<iris>.params): the _ParallaxScale uv shift toward the view, _EyeHighLightColor outside the iris circle and _EyeScatteringColor by the iris alpha (baseAlpha map). Models without those params are unchanged");
        d("irisFilter", "true", "Prefiltered irises: the iris colour trilinear between the mip levels of YSM's atlas (read by hand: YSM samples it nearest within a level and stops at level 4), the mean of 4 x 4 taps past the last level, and the iris matcap trilinear (it has mipmaps since 0.8.54); a distant iris showed one texel of each per pixel, a different one with every sub-pixel move of her head or the camera (the speckle noise in the eyes); false = 0.8.53, live");
        d("irisLodBias", "0.0", "LOD bias of the prefiltered iris (irisFilter): below 0 sharper with more shimmer, above 0 softer, live");
        d("eyeFilter", "true", "Eyes of imported models (PMX, VRM: eye-class texels the package's material table does not describe, such as Girls' Frontline 2's irises and their Eyes+ glow and catchlight layer): the colour prefiltered as irisFilter's, and the partial alpha YSM's importer bakes into a 4 x 4 dither (every PMX material, VRM BLEND) drawn at its source alpha, blended over the eye drawn before it; that screen door of opaque texels shimmered and, past YSM's first mip levels, turned into opaque dark blobs over the iris (the noise in imported eyes). A package's own iris and brows are unchanged; false = 0.8.54, live");
        d("eyeGlowLayers", "true", "With eyeFilter: an imported eye layer whose colour is premultiplied by its alpha (Girls' Frontline 2's Eyes+: an additive glow converted for MMD, black where it is transparent) is drawn as a glow over the iris (its colour normalised, at its brightest channel as alpha) instead of as a straight-alpha layer, which dimmed the lit lower iris under it grey; layers with a straight colour (3.1 Rem's glare band) or a dark one are unchanged; false = 0.8.56's colour, live");
        d("classMapUpload", "true", "With a shader pack, YSM's specular texture (it carries the material class codes: eye, face, skin, hair, cloth) is uploaded by the pack's PBR loader, which only runs when YSM draws the model in the pack's gbuffer pass, which this mod replaces: it can stay empty, and then every texel is cloth (no eye keys, no face or skin shading). true = such a texture is uploaded through YSM's own toonSpecular() (the loader of the no-pack path: same texture, same image; a later load by the pack uploads the same image again); false = read as found (0.8.12), live");
        d("classFromMaterials", "true", "Material class (eye, hair, skin, face, cloth) from the model package's material table (the game shader of each material: Eye, Hair, Skin, Cloth) instead of YSM's class map, which YSM only makes when the model's texture entry names a specular map (the v14 ysm.json files name none, so every texel was cloth or a skin-tone guess: no eye keys, no face SDF). The face texture, which face_01 shares with the brows, keeps the class map, or without one: skin tones face, the rest eye-white rules; false = 0.8.12, live");
        d("browThroughHair", "true", "Brows (and iris) show through the bangs where the hair's _HairBrowMask allows it (_DrawUnderBrow = 1; FULL tier): the eye-material quads are drawn again over hair texels with mask.r < _HairBrowMaskThreshold. Models without a browMask map are unchanged");
        d("browRevealDepth", "0.04", "How far behind the masked bangs (blocks) a brow may lie and still show through them; Pelica's bangs sit 6-37 mm in front of her brows across views (tools/eyebrow_eval.py)");
        d("sceneShadow", "true", "Receive the shader pack's sun shadows (trees, walls, overhangs) as Endfield's scene shadow X (needs Oculus/Iris with a shadow map)");
        d("packShadowCast", "true", "NPR characters are drawn into the shader pack's shadow map by YSM, so they cast shadows into the world; false = skip that draw (no world shadow from them; saves YSM's second skinning and the pack's shadow-pass work for each of them: compare the debugTiming frame time), live");
        d("sceneShadowStrength", "0.5", "X = lerp(1, shadow map, strength) (EFL_SourceSceneShadowX; the game's per-scene value is not captured). Tuned in Bliss at noon under a 7x7 roof: body -40% (0.85 gave -62%, 0.6 -44%)");
        d("sceneShadowAmbient", "0.85", "Ambient left in the pack's sun shadow under open sky (1 = the sky-light ambient as in the open; the lightmap does not see the canopy)");
        d("sceneShadowSelfDistance", "1.0", "Occluders closer than this (blocks, toward the sun) are the character herself and are ignored (her own shadow is the self-shadow map); with singleShadow and her self-shadow map (FULL) her own box along the sun ray replaces it (sceneShadowSelfMargin): the first-person arms and characters without the map keep it");
        d("sceneShadowSoftness", "1.5", "3x3 PCF tap spacing in shadow-map texels");
        d("sceneShadowDistort", "1.8,0.04,0.61,6.0", "Pack shadow-map distortion k, d0, d1, z divisor (Bliss lib/Shadow_Params.glsl + shadow.vsh at shadowDistance 128)");
        d("singleShadow", "true", "One direct-light shadow per texel, as engines combine the shadow terms of one light (UE5, Unity HDRP/URP, Bliss): the sky-light gate and the shader pack's sun shadow map by min (up to 0.8.53 multiplied: the map's shade under a partly covered sky got darker twice); the self-shadow Y only on the key light's share of her light (0.8.53 also drew it where the key does not reach her, inside the pack's shade, in caves and indoors: a second shadow of her hair and arms from a light that is not there; the toon terminator no longer tints the ambient there either); the pack map's occluders inside her own self-shadow box ignored (her own body is Y's; 0.8.53 ignored everything within sceneShadowSelfDistance, so she stayed lit beside a wall in its shadow, with a false edge across her); and her face, where the forehead's OverlayShadow hair card is drawn, takes Y by the game's face receiver mask (the bangs' shadow was on the forehead twice); false = 0.8.53, live");
        d("sceneShadowSelfMargin", "0.15", "singleShadow: occluders in the shader pack's shadow map within her own self-shadow box along the sun ray, widened by this many blocks on every side, are her own body (YSM draws her into the pack's map, packShadowCast) and are ignored; anything farther shadows her, a wall or roof within a block included; without her self-shadow map (selfShadow off, the first-person arms) sceneShadowSelfDistance applies, live");
        d("shadowFilter", "true", "Percentage-closer filtering of the shader pack's sun shadow map and the self-shadow map: every texel compared, then weighted bilinearly (ARB_texture_gather when present), so the edges are smooth and hold still as she or the camera moves (0.8.53 compared one filtered or nearest texel per tap); and a self-shadow receiver offset scaled to her map: at least a texel toward the light and, along the normal, the filter's reach x sin(angle to the light), which keeps the taps off the receiver's own surface (0.8.53's fixed millimetres, times 1 - N.L, left acne arcs on the coarse map of a character a few hundred pixels tall); false = 0.8.53, live");
        d("selfShadow", "true", "Character self-shadow Y (hair on face, arms on body) from her own shadow map along the shading light, as Endfield's character shadow atlas");
        d("selfShadowResolution", "1536", "Largest self-shadow map in texels (256-4096; orthographic, fitted to the mesh each frame): each FULL character draws into a corner of it sized 2 texels per pixel of her height on screen, at least 256");
        d("selfShadowStrength", "1.0", "Y = lerp(1, map, strength); Y switches the shadowed texels to the toon shadow colour like the ramp's own terminator");
        d("selfShadowBias", "0.006,0.004", "Receiver offset toward the light and along the normal (blocks), scaled by 1 - clamp(N.L, 0, 0.9) (EndfieldMainSelfShadowMask.usf); with shadowFilter the least, see there");
        d("selfShadowSoftness", "1.0", "Self-shadow 4x4 filter tap spacing in map texels");
        d("depthPrepass", "true", "Write her depth into the shader pack's gbuffer depth so its SSAO and contact shadows see her (ground AO at her feet); needs Oculus with a pack");
        d("translucentSeeThrough", "0.8", "With the depth prepass: where glass or water lies in front of her she is drawn at this opacity over the pack's translucent image (the pack's translucent layer cannot be re-applied on top)");
        d("particleOcclusion", "true", "World particles (smoke grenades, campfire smoke, explosions) in front of her cover her like a vanilla entity: with Fancy/Fast and no shader pack she is drawn before the level's translucent particles and her depth goes into the scene depth (clouds and rain blend over her too); with Fabulous or a shader pack her pixels take the scene's own particles (as the pack lit them) by the coverage of vanilla-sheet particles in front of her, and smoke no longer counts as translucent cover; false = the 0.8.41 order (she is drawn over all particles)");
        d("boatWaterPatch", "true", "Without a shader pack: a boat with a passenger draws vanilla's water patch (the depth-only box that keeps the water out of the hull, its top at the rim) after her opaque depth snapshot instead of before it, so her legs and hips inside the hull are drawn; false = the 0.8.44-0.8.48 order (everything of a rider below the rim missing, the floor showing), live");
        d("boatWaterPatchPack", "false", "Under a shader pack: a boat with a passenger still draws vanilla's water patch (true); false = no patch for it, so the pack's water fog, refraction and lighting are not painted over the rider's legs below the boat's rim, at the cost of the pack drawing the water surface inside the hull. Any boat out of the water draws none either way (0.8.51), live");
        d("ambientOcclusion", "1.0", "Strength of the scene-consistent AO on her ambient light: the pack's own SSAO (Bliss composite.fsh SSAO, 7 taps on depthtex1) evaluated for her pixels; 0 = off");
        d("aoCurve", "2.0", "Exponent on the AO before it scales her ambient (Bliss uses pow(SSAO, 6) on temporally denoised AO; on her single-frame AO 6 darkened the whole figure and showed tap patterns, 2 keeps contact AO only)");
        d("aoSelfOcclusion", "false", "Her own body occludes her scene AO (0.8.53: the 7 fixed AO taps on her own arms, hair and chin drew shifted copies of their outlines as bands across her, strongest in the shade and in caves); false = only the world (ground, walls) occludes it: taps inside her self-shadow box and at or behind her first surface along the key light are skipped (FULL, with selfShadow), live");
        d("characterLight", "1.0", "CP1.w blend from the sun toward the CharInfo camera-follow key light (pitch >= 32 deg, yaw +12 deg; 0 = sun only)");
        d("sunScale", "1.0", "Main light intensity at full daylight");
        d("netherLight", "1.0", "Key light in the Nether and other sky-less dimensions without the End sky (where sky light 0 closed the key): the camera-follow key at this strength x the local lightmap ambient (1 = the overworld noon key-to-ambient ratio; it follows the local light level), no day/night (eye settings and exposure ceiling halfway between night and day); 0 = the 0.8.7 look (ambient only, night settings), live");
        d("netherLightColor", "0,0,0", "Nether key colour (r,g,b; normalised, netherLight sets the strength); 0,0,0 = the local biome's fog hue (crimson red, warped violet, soul sand teal, basalt grey, wastes red), 60% hue + 40% white, live");
        d("endLight", "1.0", "Key light in the End (End sky): endLightColor at this strength x the local lightmap ambient (1 = the overworld noon key-to-ambient ratio) from the shader pack's light direction (its shadow matrices), without a pack from a fixed oblique direction (53 deg up); no day/night (eye settings and exposure ceiling halfway); 0 = the 0.8.7 look, live");
        d("endLightColor", "0.72,0.62,1.0", "End key colour (r,g,b; normalised, endLight sets the strength): a cool purple, live");
        d("fillLight", "0.6", "Virtual fill light for dark scenes (night, caves): a point light 1.75 blocks from a FULL character's head on the camera side (yaw +12 deg, at least 30 deg up), shaded like the local lights (Type0, face SDF), unshadowed. Lit-side luminance fillLight x clamp((fillTarget - L) / fillTarget, 0, 1) x fillTarget, L = her light level (key + 0.35 ambient where the key reaches, else ambient: the adaptation measure); the eye adaptation counts it too. Takes a local-light slot only when one is free (localLightCount < 4 or fewer than 4 blocks found); 0 = off, live");
        d("fillTarget", "0.5", "Light level below which the fill light starts (clear noon 1.34, sunset ~0.6, clear night ~0.33, unlit cave 0): daylight gets no fill, live");
        d("fillColor", "0.92,0.96,1.0", "Fill light colour (r,g,b; normalised to luminance 1): neutral, slightly cool, live");
        d("ambientScale", "1.0", "Lightmap ambient multiplier");
        d("lightScale", "1.0", "CP0.y direct-light multiplier");
        d("shadowScale", "1.0", "CP0.z shadow albedo / minimum lit factor");
        d("shadowAmbScale", "1.0", "CP0.w shadow-side ambient multiplier");
        d("ambToWhite", "1.0", "CP1.y lit side: ambient hue -> white");
        d("ndotlBias", "0.0", "CP11.w*CP12.x N.L bias before the ramp");
        d("backlight", "1.0", "1-CP12.x back-light wrap / dark-silhouette lift");
        d("specScale", "1.0", "CP13.w specular multiplier");
        d("rimColor", "1.0,1.0,1.0", "CP8.rgb rim colour");
        d("rimIntensity", "0.35", "CP8.a rim intensity");
        d("rimScreenDir", "0.3,1.0", "CP9.xy rim offset; rim axis = cross(camBack, offset) = (-y, x): (0.3,1) puts the rim on the screen-left edges as in refs 14/16 (negating it is the same as swapping the cross order)");
        d("rimAlbedo", "0.5", "CP9.z rim tinted by albedo");
        d("rimWidth", "0.5", "CP9.w rim width");
        d("rimDepth", "true", "Hair rim gated by screen-space depth like the game's opaque hair: the scene depth rimWidth x 0.006 of the screen height away along the screen normal must lie rimDepthRange blocks behind the pixel, so the rim lights the silhouette against what is behind it and never the inside of the hair; needs her depth prepass under a shader pack (otherwise, and with false, the 1 - |N.V| angle gate)");
        d("rimDepthRange", "0.1,0.2", "rimDepth smoothstep range of the depth difference in blocks (0.1, 0.2 m in the game)");
        d("sdfBias", "0.0", "CP16.w face SDF threshold bias");
        d("outlineScale", "1.0", "Multiplier on every model's outline widths");
        d("normalMapStrength", "1.0", "Multiplier on every material's _BumpScale / _SpecBumpScale (normal maps and the hair split normal of the model package's materials data; 0 = off, the mesh normal)");
        d("useShadowLut", "true", "Skin/face/brow shadow colour from the model package's skin LUT (read V-flipped: PNG rows are top-down, Unity GPU rows bottom-up)");
        d("overlay", "true", "Draw the model package's OverlayShadow layers (eye-white shadow, eyeshadow, bangs shadow) multiplied over the face");
        d("overlayGameOrder", "true", "The OverlayShadow layers multiply the colour before the tonemap, as in the game (its overlay pass draws into the HDR scene colour; ours lands on the displayed colour): the body pass stores its pre-tonemap luminance in the receiver target and each layer applies tone(Y x layer) / tone(Y). Lighter in bright light, e.g. at noon the eye-white shadow 0.33 -> 0.75, the eyelid shadow over the iris 0.37 -> 0.43, the bangs shadow on the face 0.75 -> 0.94; about the same in the dark; false = 0.8.10, live");
        d("faceCrackFill", "true", "Fill crack pixels in faces (an unwelded seam showing hair, the head's inside, the outline shell or the sky) with the surrounding face colour: a non-face, non-eye pixel with face pixels within 2 px in at least 6 of 8 directions, each nearer than it by more than faceCrackDepth; needs GL 4.5 / a texture barrier");
        d("faceCrackDepth", "0.003", "faceCrackFill: how much farther than the face around it (view-space blocks, 0.003 = 3 mm) a pixel must be to count as a crack; lashes, the lip line and highlights lie in front of or level with the face and are never filled");
        d("clothDepthBias", "0.01", "How much nearer the camera cloth (the class map's cloth, accessories included; not skin, face, hair or eyes) is depth-tested, in blocks along its own view ray, so it covers the same pixels: skin that pokes up to this far through the clothes stays hidden (in the anti-clip harness 99% of garment vertex-frames lie less than 0.8 cm inside the body). Too large and fingers resting on clothes get covered; 0 = off, live");
        d("sheerFabric", "true", "Sheer cloth (cloth and hair texels the texture leaves partly transparent, alpha 0.1-0.9: gauze, lace, sheer dresses, veils, soft strand tips) of a model whose package says sheer is drawn in a second pass over the body at its own alpha, so the body shows through; under a shader pack her depth prepass leaves such texels out of the pack's depth, so the pack shades what lies behind them; not at the MINIMAL tier, where it stays opaque; false = opaque everywhere, live");
        d("stockingShading", "true", "Stockings, tights and pantyhose (the class map's stocking class: YSM classes materials named Socks, Stocking, Tights, Pantyhose, 丝袜, 黑丝, 裤袜, 袜..., or humanoid.json \"stockings\") are shaded with Endfield's _SILK_STOCKINGS cloth math (its normal branch): the skin under them (the package's stocking_skin) where the leg faces the view, up to _SilkStockingsMaxAffect of the stocking colour toward grazing angles, a two-axis anisotropic specular and the additional silk specular; values per model in the package's silkStockings, else Endfield's pelica cloth_04; at the MINIMAL tier and in the outline they are plain cloth; false = plain cloth everywhere, live");
        // ---- FpArms: the first-person arms ----
        d("fpArms", "true", "First-person arms (the arm model of a humanoid-import YSM model, TACZ hand poses included) drawn with the NPR shading of the model's package instead of YSM's toon look or the shader pack's lighting: under a pack after its final pass, depth-tested against the held item, without one in vanilla's hand pass; antialiased like a close-up (antiAliasing), no self-shadow, overlay layers or scene AO on them; false = YSM draws them as before, live");
        d("fpArmsOutline", "1.0", "Width factor of the outline shell on the first-person arms (on top of outlineScale; with the hand's 70 deg projection the shell is about 1.5-3 px at 1080p: it stays constant in NDC up to ~0.36 blocks from the eye, then thins); 0 = no outline on the arms, live");
        d("fpArmsSceneShadow", "true", "The shader pack's sun shadows (sceneShadow) on the first-person arms, read where the arms are in front of the eyes (her own head and body, within sceneShadowSelfDistance, are skipped); false = the arms ignore them, live");
        d("localLights", "true", "Light-emitting blocks near a FULL character (torches, lanterns, glowstone, lava...) shade her as the game's NPR local lights (Type0 Default: lit side vs back contrast 0.25 cloth/hair/eye, 0.5 skin/face) with the share localLightShare of the lightmap's block light taken out of her ambient, so the average brightness stays the same");
        d("localLightShare", "0.75", "Share of the lightmap's block light (the part the found lights explain) re-aimed from the ambient at the light blocks (0 = ambient only; 1 = all of it: cave contrast lit/dark 3.5 on cloth, 1.9 on skin at a torch 1 block away)");
        d("localLightIntensity", "1.0", "Multiplier on the local lights (1 = energy-neutral: averaged over all normals they return exactly the ambient they took)");
        d("localLightSpecular", "1.0", "Multiplier on the local lights' GGX highlight (cloth, skin, face; the game's specular intensity P7.z)");
        d("localLightCount", "4", "Most local lights per character (0-4; the strongest at her eyes that she can see)");
        d("localLightRadius", "8", "Scan radius in blocks around her eyes (1-15; a box of (2r+1)^3 blocks, only chunk sections whose palette holds an emitter are read)");
        d("localLightRefresh", "4", "Rescan a character's lights every this many ticks (and at once when her eyes move more than a block)");
        // ---- PropMaps: per-material maps of the model package (NprMaps) ----
        d("materialMaps", "true", "A/B switch for the model package's per-material maps (materials.*.maps: property/gloss, emission, hair line, normal and split normal, outline mask, brow mask, cloth parallax): false = drawn as if the package had none (per-class constants, generic outline widths, no brow reveal), live");
        d("hairGlossFallback", "0.6", "Hair _MetallicGlossMap.G stand-in for models whose package has no prop map and sets no hairSpecMask (scales the primary Kajiya highlight and its RS lookup; Endfield's hair RS ramps are black below u = 0.52, so <= 0.5 means no primary highlight). 0.6: 1.5x the energy, 0.33x the peak of Pelica's real map (tools/hair_gloss_eval.py)");
        d("emissionScale", "1.0", "Multiplier on the package's per-material emission (_EmissionMap x _EmissionColor x _EmissionBrightness); 0 = off");
        d("propMetal", "1.0", "Multiplier on the cloth _MetallicGlossMap R (metal) of the model package (0 = no metal; only materials drawn by the game's cloth shader), live");
        d("propShadowWeight", "1.0", "How much the _MetallicGlossMap B (property shadow weight: receiver x B, lit = min(.., B), H2 1601-1602) darkens hair and cloth: 1 = as in the game, 0 = ignored, live");
        d("envReflection", "1.0", "Cloth environment reflection (the game's cube IBL x EnvBRDF, Gens2_11058832 1895-1927) with the light reaching the surface standing in for the reflection probe; lights metal cloth (_MetallicGlossMap R), which is otherwise black; 0 = off, live");
        d("mapResolution", "2048", "Largest side of the composited per-material map layers (atlas-aligned array, one layer per map group); applies to packages loaded afterwards");
        d("mapBudgetMB", "48", "Budget per model for the per-material maps (layers with mipmaps + tiled sheet), counted as RGBA8: the layer resolution drops until they fit (BC7 layers, mapBc7, then take a quarter of it on the GPU); applies to packages loaded afterwards");
        d("mapCacheMB", "256", "Disk cache of the composited per-material maps (.ysm/endfield_npr/cache in the game directory), so a model loaded again skips its map PNG decodes and compositing; least recently used entries go beyond this size (about 2-6 MB per model); 0 = off");
        d("mapBc7", "true", "Per-material map layers as BC7 on GPUs that sample it (GL 4.2 or ARB_texture_compression_bptc): a quarter of the video memory of RGBA8 at the same resolution; encoded once per model into the map cache, so its first load takes about a second longer; false = RGBA8 as before; applies to packages loaded afterwards");
        // ---- ModelPackages, GpuArena: package read-ahead, the packages' GPU budget, empty vertex pages ----
        d("packagePreload", "false", "Read ahead the NPR packages of the models YSM's background preload holds (the server's and local models the content policy permits, never YSM's builtins, the first ModelRetentionCount by path), every 5 s in a world: only the per-material map cache entry of each is built and stored (mapCacheMB; no texture decode, nothing on the GPU), the package itself is read when its model is first drawn; the JVM argument -Dysm.preload=false keeps it off whatever this says; false = no read-ahead, live");
        d("packageBudgetMB", "256", "GPU memory for the models' NPR packages (lookup textures, ramp atlas, per-material map layers with their mipmaps and tiled sheet: about 46 MB for a model with maps at mapBudgetMB 48, about 14 MB with mapBc7): above it the packages drawn least recently are freed, never one drawn in the last 2 s; a freed package is read again when its model is next drawn (its maps from the map cache), showing the generic look until that read is uploaded; 0 = only the packages drawn in the last 2 s stay, live");
        d("packageIdleSeconds", "180", "A model package not drawn for this many seconds is freed from the GPU whatever packageBudgetMB allows; read again when its model is next drawn (its maps from the map cache), with the generic look until then; 0 = never freed for idling, live");
        d("arenaIdleSeconds", "30", "An empty vertex page (the skinned meshes of up to 4 NPR characters, two copies each) is kept this many seconds for reuse, then freed, the last one too, and with the last one the shared quad index buffer; 0 = freed at the end of the frame it empties in, live");
        // ---- RainWet: the game's character rain and wetness (npr_rain.glsl); the state machine's constants are ours ----
        d("rainEffect", "true", "Endfield character rain and wetness: the game's wet darkening, drops, streaks and face drips (HGRP/CharacterNPR, _Skin, _Hair) driven per character by Minecraft's rain where her head is rained on (sky visible, a raining biome, not snow), wading and swimming; live");
        d("rainStrength", "1.0", "Multiplier on the instant rain (byte 0: animated drops, streaks, face drips), live");
        d("wetStrength", "1.0", "Multiplier on the accumulated wetness (byte 2: wet darkening, patches, glossier cloth), live");
        d("wadeStrength", "1.0", "Multiplier on the water-line wetness (byte 1: wet below the water line after wading), live");
        d("rainSmoothTime", "0.5", "Time constant (s) of the instant rain when the rain on her head starts or stops (stepping under a roof)");
        d("wetDrenchTime", "30", "Time constant (s) of getting wet in full rain (divided by the rain level); ours, the game's rainIntensityToDrenchSmoothTimeCurve is not in any asset we have");
        d("wetMax", "1.0", "Most wetness reached in rain, times the rain level (ours, for the game's rainIntensityToMaxWetnessCurve)");
        d("wetDryDelay", "20", "Seconds out of the rain (or the water) before she starts to dry (ours, for dryDrenchedAfterSeconds)");
        d("wetDrySmoothTime", "60", "Time constant (s) of drying (ours, for dryDrenchedSmoothTime)");
        d("rainTiling", "5", "Rain texture tiling per block (the shaders' cb1[120].z): size of the drops, wet patches and streaks on body, hair and cloth; 5 = the size chosen in the first in-game rain test, 2.2x smaller than the game's HGRainPresettingAsset characterRainTextureTiling 2.25; live");
        d("rainDebug", "-1,0,0,0,-1", "Debug override like the game's global cb1[120]: four bytes 0-255 (instant rain, water-line wetness, wetness, snow) and the water line above the feet in blocks (< 0 = none) for every character, optionally a sixth value: the drip after the water (ours, 0-1; > 0 = forced, else off so the bytes show the game's response alone); first value < 0 = off, live");
        d("rainGlint", "1.0", "Strength of the drop glints on skin and hair (the light x glint term of Skin 1185-1214 / Hair 1273-1304); the wet sheen weights stay; 1 = as the game, 0 = off, live");
        d("rainMatcap", "1.0", "Strength of the face's wet matcap highlight (rain_04 A sampled by the view-space normal, Skin 770-789); 1 = as the game, 0 = off, live");
        d("rainDropSpeed", "3.0", "Speed of every drop and streak (body, hair, cloth and the face drips) relative to the game (1 = the game's _Time.x pace, which looks almost still; 3 = a drop appears and fades in about 2 s on the body), live");
        d("rainFaceDripSpeed", "1.0", "Extra speed factor of the face drips on top of rainDropSpeed (1 = the same speed as the body), live");
        d("rainDropDensity", "0.5", "Ours: share of the drops kept on skin, hair and cloth on top of the game's wetness threshold; each drop keeps a fixed random value of its grid cell and is culled whole; the cloth's texture drops and streaks are thinned by a low-frequency mask instead (no visible tile repeat); 1 = the game's drops, live");
        d("rainDropJitter", "1.0", "Ours: position and size jitter of the procedural drops on skin, hair and cloth (0 = the game's layout, +-0.25 cell and fixed sizes; 1 = anywhere the drop fits whole in its cell, size x0.7-1.3), live");
        d("rainDropSpeedJitter", "0.4", "Ours: per-drop random speed of the procedural drops in falling rain, +- this share of rainDropSpeed (0.4 = 0.6-1.4x; 0 = all at one speed as in the game), live");
        d("rainDropSlide", "0.05", "Ours: in falling rain the procedural drops of skin, hair and cloth slide down the body at this speed in blocks per second (each column of drops x0.6-1.4 with rainDropSpeedJitter), growing in and shrinking away over their life; 0 = the game's drops, which appear and fade in place, live");
        d("rainSheen", "1.0", "Strength of the specular sheen of skin and hair in rain: the game's skin GGX (Skin 1168-1184, on the normal from before the drops) and hair primary highlight (Hair 1240-1261) that the wet block weights, times this as the game's _CharacterParams13.w (value unknown, 1 assumed; specScale applies as well); live");
        d("rainWetReflection", "1.0", "Ours, not the game's: a water-film reflection on wet skin and hair (the light reaching the surface x EnvBRDF of water, F0 0.02, roughness 0.15, x wetness), standing in for the game's separate reflection pass (SSR / probes) that its character programs only feed a wet flag; 0 = off, live");
        d("waterDrip", "1.0", "Ours: the drips after the water. Once she rises out of it (leaves it, or it drops a quarter block below her wet line) the skin the water wetted gets rain of this strength (0-1): the drops run and slide and the face drips flow as in rain, thinning out to none over waterDripTime; there the drops never freeze (the game's still drops stay for rain only); 0 = off (still drops after wading and swimming, as 0.8.12), live");
        d("waterDripTime", "20", "Seconds the drips after the water take to fade from waterDrip to none (linear; the drops are gone after about 7/8 of it), live");
        d("waterLineHold", "true", "Ours: the wet line stays at the highest water of the wet spell (walking out no longer drags it down to her feet) and covers all of her once her eyes were under water, until she is dry; false = the line is the water surface of her last tick in the water (0.8.12), live");
    }

    private static final Properties VALUES = new Properties();
    /** Parsed values; cleared on every (re)load so the per-frame getters never parse strings. */
    private static final Map<String, float[]> PARSED = new HashMap<>();
    /** Word values (lower case), cleared with {@link #PARSED}. */
    private static final Map<String, String> WORDS = new HashMap<>();

    private NprConfig() {}

    private static void d(String key, String value, String comment) {
        DEFAULTS.put(key, value + "\t# " + comment);
    }

    public static Path dir() {
        return FMLPaths.CONFIGDIR.get().resolve(EndfieldNpr.MOD_ID);
    }

    private static long loadedStamp;

    /** Re-reads the properties when the file changed on disk (live tuning without a restart). */
    static void reloadIfChanged() {
        try {
            var stamp = Files.getLastModifiedTime(dir().resolve("endfield_npr.properties")).toMillis();
            if (stamp != loadedStamp) {
                VALUES.clear();
                PARSED.clear();
                WORDS.clear();
                load();
            }
        } catch (IOException ignored) {
            // missing file: keep the current values
        }
    }

    static void load() {
        var file = dir().resolve("endfield_npr.properties");
        var migrated = false;
        try {
            Files.createDirectories(dir());
            warnLegacyFiles();
            if (Files.exists(file)) {
                loadedStamp = Files.getLastModifiedTime(file).toMillis();
                try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    VALUES.load(reader);
                }
                var version = VALUES.getProperty("configVersion", "0").split("#", 2)[0].trim();
                if ("8".equals(version) || "9".equals(version) || "10".equals(version) || "11".equals(version)
                    || "12".equals(version) || "13".equals(version) || "14".equals(version)) {
                    // 9 moved rainTiling's default (2.25 -> 5), 10 rainDropSpeed's (1 -> 3), 11 the eye defaults chosen
                    // once the eyes were eye class in game (0.8.14), 12 antiAliasing's (ssaa -> msaa, 0.8.16), 13 to 15
                    // the distance and water fades' (0.8.37, 0.8.38, 0.8.40): every value is kept, no backup; these
                    // keys take the new default only where they still hold an old one (a value the user chose stays)
                    var updated = new java.util.ArrayList<String>();
                    if ("8".equals(version) && holds("rainTiling", 2.25f)) {
                        updated.add("rainTiling 2.25 -> 5");
                    }
                    if (("8".equals(version) || "9".equals(version)) && holds("rainDropSpeed", 1f)) {
                        updated.add("rainDropSpeed 1 -> 3");
                    }
                    var eyes = "8".equals(version) || "9".equals(version) || "10".equals(version);
                    if (!"12".equals(version) && !"13".equals(version) && !"14".equals(version)
                        && "ssaa".equals(VALUES.getProperty("antiAliasing", "").split("#", 2)[0].trim())) {
                        updated.add("antiAliasing ssaa -> msaa");
                    }
                    if (eyes && holds("eyeNightBrightness", 0.8f)) {
                        updated.add("eyeNightBrightness 0.8 -> 1.0");
                    }
                    if (eyes && holds("eyeNightGlow", 0.15f)) {
                        updated.add("eyeNightGlow 0.15 -> 0.3");
                    }
                    if (eyes && holds("eyeShadow", 0f)) {
                        updated.add("eyeShadow 0 -> 0.3");
                    }
                    if (eyes && holds("scleraNightBrightness", 1f)) {
                        updated.add("scleraNightBrightness 1 -> 0.9");
                    }
                    if (holds("fogFadeStart", 0.6f) || holds("fogFadeStart", 0.35f) || holds("fogFadeStart", 0.25f)) {
                        updated.add("fogFadeStart -> 0.18");
                    }
                    if (holds("fogFadeEnd", 0.95f) || holds("fogFadeEnd", 0.75f) || holds("fogFadeEnd", 0.55f)) {
                        updated.add("fogFadeEnd -> 0.40");
                    }
                    if (holds("underwaterFadeStartBlocks", 10f)) {
                        updated.add("underwaterFadeStartBlocks 10 -> 8");
                    }
                    if (holds("underwaterFadeEndBlocks", 30f)) {
                        updated.add("underwaterFadeEndBlocks 30 -> 20");
                    }
                    if (holds("underwaterFadeStart", 0.3f)) {
                        updated.add("underwaterFadeStart 0.3 -> 0.2");
                    }
                    if (holds("underwaterFadeEnd", 0.65f)) {
                        updated.add("underwaterFadeEnd 0.65 -> 0.5");
                    }
                    if (holds("submergedFadeStart", 1f) || holds("submergedFadeStart", 0.5f)) {
                        updated.add("submergedFadeStart -> 0.3");
                    }
                    if (holds("submergedFadeEnd", 8f) || holds("submergedFadeEnd", 6f)) {
                        updated.add("submergedFadeEnd -> 4");
                    }
                    if (holds("submergedMinOpacity", 0.15f)) {
                        updated.add("submergedMinOpacity 0.15 -> 0");
                    }
                    updated.forEach(u -> VALUES.remove(u.split(" ", 2)[0]));
                    VALUES.setProperty("configVersion", CONFIG_VERSION);
                    migrated = true;
                    EndfieldNpr.LOG.info("Endfield NPR: config version {} -> {} in place (updated: {})", version,
                        CONFIG_VERSION, updated);
                } else if (!CONFIG_VERSION.equals(version)) {
                    var backup = dir().resolve("endfield_npr.properties.v" + version + ".bak");
                    var reset = MIGRATE_RESET.get(version);
                    if (reset != null) {
                        Files.copy(file, backup, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        reset.forEach(VALUES::remove);
                        VALUES.setProperty("configVersion", CONFIG_VERSION);
                        migrated = true;
                        EndfieldNpr.LOG.info("Endfield NPR: migrated config version {} to {} (backup {}; reset to "
                            + "defaults: {})", version, CONFIG_VERSION, backup.getFileName(), reset);
                    } else {
                        Files.move(file, backup, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        VALUES.clear();
                        EndfieldNpr.LOG.warn("Endfield NPR: config version {} is outdated (current {}); moved it to {} "
                            + "and wrote the current defaults", version, CONFIG_VERSION, backup.getFileName());
                    }
                }
            }
            var rewrite = migrated || DEFAULTS.keySet().stream().anyMatch(k -> !VALUES.containsKey(k))
                || VALUES.stringPropertyNames().stream().anyMatch(k -> !DEFAULTS.containsKey(k)); // stale keys
            if (rewrite) {
                try (Writer writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
                    writer.write("# Endfield NPR for YSM: renderer-global settings. Ramps, LUT, face SDF, overlay\n"
                        + "# textures and material values ship inside each model (VRM extension ENDFIELD_npr).\n");
                    for (var e : DEFAULTS.entrySet()) {
                        var current = VALUES.getProperty(e.getKey());
                        // the stored value still carries its old "# comment" (Properties keeps inline text): drop it
                        var line = current != null
                            ? current.split("#", 2)[0].trim() + "\t# " + e.getValue().split("\t# ", 2)[1]
                            : e.getValue();
                        writer.write(e.getKey() + "=" + line + "\n");
                    }
                }
                loadedStamp = Files.getLastModifiedTime(file).toMillis();
            }
        } catch (IOException failure) {
            EndfieldNpr.LOG.warn("Could not read/write {}: {}", file, failure.toString());
        }
    }

    /** The loaded file holds this (old default) value for the key. */
    private static boolean holds(String key, float value) {
        try {
            return Float.parseFloat(VALUES.getProperty(key, "").split("#", 2)[0].trim()) == value;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static boolean legacyChecked;

    /**
     * Before 0.6 the per-model data lived here (ramps, LUT, SDF, overlay PNGs, models/*.properties, material keys).
     * It is no longer read; say so once, so nobody tunes files that have no effect.
     */
    private static void warnLegacyFiles() {
        if (legacyChecked) {
            return;
        }
        legacyChecked = true;
        try (var files = Files.list(dir())) {
            var legacy = files.map(f -> f.getFileName().toString())
                .filter(n -> n.endsWith(".png") || n.equals("models")).sorted().toList();
            if (!legacy.isEmpty()) {
                EndfieldNpr.LOG.warn("Endfield NPR: {} in {} are no longer used (NPR textures and model profiles now ship "
                    + "inside each model as its NPR package); they can be deleted", legacy, dir());
            }
        } catch (IOException ignored) {
            // unreadable directory: nothing to report
        }
    }

    private static String raw(String key) {
        var v = VALUES.getProperty(key);
        if (v == null) {
            v = DEFAULTS.get(key);
        }
        return v.split("#", 2)[0].trim();
    }

    /** A word value (trimmed, lower case), e.g. antiAliasing; cached until the next reload. */
    public static String word(String key) {
        var cached = WORDS.get(key);
        if (cached == null) {
            cached = raw(key).toLowerCase(java.util.Locale.ROOT);
            WORDS.put(key, cached);
        }
        return cached;
    }

    public static boolean bool(String key) {
        return vec(key, 1)[0] != 0f;
    }

    public static float f(String key) {
        return vec(key, 1)[0];
    }

    /**
     * A comma-separated vector, padded with zeros to at least n (and at least 4) components; booleans parse to 1/0.
     * A value that is neither (a typo in the hand-edited file) falls back to the key's default with a warning, never an
     * exception: this runs inside entity rendering. The returned array is cached and shared: callers must not modify it.
     */
    public static float[] vec(String key, int n) {
        var cached = PARSED.get(key);
        if (cached != null && cached.length >= n) {
            return cached;
        }
        var text = raw(key);
        var out = parse(text, n);
        if (out == null) {
            var fallback = DEFAULTS.get(key).split("\t", 2)[0].trim();
            EndfieldNpr.LOG.warn("Endfield NPR config: {}={} is not a number list or true/false, using the default {}",
                key, text, fallback);
            out = parse(fallback, n);
        }
        PARSED.put(key, out);
        return out;
    }

    /** {@link #vec} of one value, or null when it is neither booleans nor numbers. */
    private static float @org.jetbrains.annotations.Nullable [] parse(String text, int n) {
        var parts = text.split(",");
        var out = new float[Math.max(Math.max(n, 4), parts.length)];
        if (parts.length == 1 && (text.equalsIgnoreCase("true") || text.equalsIgnoreCase("false"))) {
            out[0] = Boolean.parseBoolean(text) ? 1f : 0f;
            return out;
        }
        try {
            for (var i = 0; i < parts.length; i++) {
                out[i] = Float.parseFloat(parts[i].trim());
            }
        } catch (NumberFormatException e) {
            return null;
        }
        return out;
    }
}
